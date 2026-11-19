//! Client support for chain v3.2.9: the SVM authorisation window and its
//! ed25519 key proof, MsgSolanaTransaction, the QCB user side, the EVM window
//! scope lists, the new REST reads and the local refusal of SVM writes on
//! mainnet.
//!
//! Network reads run against a small hyper mock that answers from a closure.
//! No real network access.

use std::convert::Infallible;
use std::sync::{Arc, Mutex};

use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use prost::Message as _;
use serde_json::json;
use tokio::net::TcpListener;

use qorechain::evm_window::parse_evm_window;
use qorechain::msg::{self, from_any};
use qorechain::proto::qorechain::bridge::v1 as bpb;
use qorechain::proto::qorechain::pqc::v1 as ppb;
use qorechain::proto::qorechain::svm::v1 as spb;
use qorechain::query::RestClient;
use qorechain::svm_window::*;
use qorechain::tx::{
    build_hybrid_tx, send_messages, BuildHybridTxParams, Fee, Message, SendMessagesParams,
};
use qorechain::{
    sign_classical_eth, to_qcb_hex32, Error, EthSignParams, QcbHex32Input, QcbWithdrawParams,
    SignBytesVersion,
};

// The chain's published svm_key_proof vector (core TestSVMWindowKeyProofVector*).
const CHAIN: &str = "qorechain-diana";
const SENDER: &str = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d";
const SEED_HEX: &str = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20";
const PUB_HEX: &str = "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664";
const PUB58: &str = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj";
const MSG0_HEX: &str = "716f7265636861696e2d73766d2d77696e646f772d6b65792d76317c716f7265636861696e2d6469616e617c716f72317a7967337a7967337a7967337a7967337a7967337a7967337a7967337a796733346b717038647c3943366879626851364179636570396a61556e5036754c395a5976446a55703161536b46575055464a74706a";
const SIG0: &str = "786b449dcd4b85c2225819c9ac993fbe97a2cfdce7f9ffba07e6895fad0b9b8d3a0634aae5b21d28d366590b3858c7085c8c856a90770fd919ee1bff728b0801";
const SIG1: &str = "73cbac750db584e0d58e112c79e176e2b74ce3bab4553ceb004585e8cdac2a0eff59d609362be8dd12831cf697fd488085ff1f842196e4c274e72ea12e122403";
const SIGMAX: &str = "2a57b1f03459ca3d57ee285df9bdde96869a5e15b330c6e3166895ab3a5164b13d7d23faaeafc28bf7eb11e92dae99fb952bb24e0e88bf3d71358852ac3a480d";

fn seed() -> Vec<u8> {
    hex::decode(SEED_HEX).unwrap()
}

fn params(nonce: u64) -> SvmWindowKeyProofParams {
    SvmWindowKeyProofParams {
        chain_id: CHAIN.into(),
        sender: SENDER.into(),
        svm_pubkey: PUB58.into(),
        nonce,
    }
}

fn invalid(r: Result<impl std::fmt::Debug, Error>, needle: &str) {
    match r {
        Err(Error::InvalidInput(m)) | Err(Error::InvalidResponse(m)) => {
            assert!(m.contains(needle), "{m:?} does not contain {needle:?}")
        }
        other => panic!("expected a refusal containing {needle:?}, got {other:?}"),
    }
}

type Handler = Arc<dyn Fn(&str) -> (u16, String) + Send + Sync>;

/// A mock HTTP server answering every request from `handler(path_and_query)`.
struct Mock {
    base_url: String,
    seen: Arc<Mutex<Vec<String>>>,
    _shutdown: tokio::sync::oneshot::Sender<()>,
}

impl Mock {
    async fn start(handler: Handler) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base_url = format!("http://{}", listener.local_addr().unwrap());
        let seen: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
        let recorded = seen.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut rx => break,
                    accepted = listener.accept() => {
                        let (stream, _) = match accepted { Ok(v) => v, Err(_) => continue };
                        let io = TokioIo::new(stream);
                        let (recorded, handler) = (recorded.clone(), handler.clone());
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                                let (recorded, handler) = (recorded.clone(), handler.clone());
                                async move {
                                    let pq = req
                                        .uri()
                                        .path_and_query()
                                        .map(|p| p.as_str().to_string())
                                        .unwrap_or_default();
                                    let _ = req.into_body().collect().await;
                                    recorded.lock().unwrap().push(pq.clone());
                                    let (status, out) = handler(&pq);
                                    Ok::<_, Infallible>(
                                        Response::builder()
                                            .status(StatusCode::from_u16(status).unwrap())
                                            .body(Full::new(Bytes::from(out)))
                                            .unwrap(),
                                    )
                                }
                            });
                            let _ = hyper::server::conn::http1::Builder::new()
                                .serve_connection(io, svc)
                                .await;
                        });
                    }
                }
            }
        });
        Self {
            base_url,
            seen,
            _shutdown: tx,
        }
    }

    async fn json(status: u16, body: serde_json::Value) -> Self {
        let body = body.to_string();
        Self::start(Arc::new(move |_| (status, body.clone()))).await
    }

    fn rest(&self) -> RestClient {
        RestClient::new(format!("{}/", self.base_url))
    }

    fn seen(&self) -> Vec<String> {
        self.seen.lock().unwrap().clone()
    }
}

// --------------------------------------------------------------------------- //
// Key proof (chain vector)
// --------------------------------------------------------------------------- //

#[test]
fn vector_derives_the_published_public_key() {
    let sk = ed25519_dalek::SigningKey::from_bytes(&seed().try_into().unwrap());
    assert_eq!(hex::encode(sk.verifying_key().to_bytes()), PUB_HEX);
    assert_eq!(svm_pubkey_base58(&PUB58.into()).unwrap(), PUB58);
    assert_eq!(
        svm_pubkey_base58(&hex::decode(PUB_HEX).unwrap().into()).unwrap(),
        PUB58
    );
}

#[test]
fn vector_builds_the_n0_sign_bytes_exactly() {
    let b = svm_window_key_proof_sign_bytes(&params(0)).unwrap();
    assert_eq!(b.len(), 131);
    assert_eq!(hex::encode(&b), MSG0_HEX);
    let raw = SvmWindowKeyProofParams {
        svm_pubkey: hex::decode(PUB_HEX).unwrap().into(),
        ..params(0)
    };
    assert_eq!(
        hex::encode(svm_window_key_proof_sign_bytes(&raw).unwrap()),
        MSG0_HEX
    );
}

#[test]
fn vector_signs_like_the_chain() {
    for (n, len, sig) in [
        (0u64, 131usize, SIG0),
        (1, 133, SIG1),
        (u64::MAX, 152, SIGMAX),
    ] {
        let p = params(n);
        let bytes = svm_window_key_proof_sign_bytes(&p).unwrap();
        assert_eq!(bytes.len(), len, "N={n}");
        if n > 0 {
            assert!(String::from_utf8(bytes)
                .unwrap()
                .ends_with(&format!("|{n}")));
        }
        let got = sign_svm_window_key_proof(&seed(), &p).unwrap();
        assert_eq!(hex::encode(got), sig, "N={n}");
        assert!(verify_svm_window_key_proof(&got, &p));
        let other = params(if n == 0 { 1 } else { 0 });
        assert!(!verify_svm_window_key_proof(&got, &other));
    }
    // Malformed proofs answer false, never panic.
    assert!(!verify_svm_window_key_proof(&[0u8; 10], &params(0)));
    assert!(!verify_svm_window_key_proof(&[0u8; 64], &params(0)));
}

#[test]
fn key_proof_refuses_bad_inputs() {
    invalid(
        svm_window_key_proof_sign_bytes(&SvmWindowKeyProofParams {
            sender: SENDER.to_uppercase(),
            ..params(0)
        }),
        "canonical",
    );
    invalid(
        svm_window_key_proof_sign_bytes(&SvmWindowKeyProofParams {
            chain_id: String::new(),
            ..params(0)
        }),
        "chain_id",
    );
    invalid(
        svm_window_key_proof_sign_bytes(&SvmWindowKeyProofParams {
            svm_pubkey: vec![1u8; 31].into(),
            ..params(0)
        }),
        "32 bytes",
    );
    invalid(
        svm_window_key_proof_sign_bytes(&SvmWindowKeyProofParams {
            svm_pubkey: "0OIl".into(),
            ..params(0)
        }),
        "base58",
    );
    invalid(
        sign_svm_window_key_proof(&[9u8; 32], &params(0)),
        "does not match",
    );
    invalid(
        sign_svm_window_key_proof(&[9u8; 31], &params(0)),
        "32 bytes",
    );
}

// --------------------------------------------------------------------------- //
// Key proof nonce query
// --------------------------------------------------------------------------- //

#[tokio::test]
async fn prepare_reads_the_nonce_and_checks_the_node_bytes() {
    let text = String::from_utf8(svm_window_key_proof_sign_bytes(&params(1)).unwrap()).unwrap();
    let mock = Mock::json(
        200,
        json!({"svm_pubkey": PUB58, "nonce": "1", "key_proof_required": true, "sign_bytes": text, "chain_id": CHAIN}),
    )
    .await;
    let r = prepare_svm_window_key_proof(&mock.rest(), CHAIN, SENDER, &PUB58.into())
        .await
        .unwrap();
    assert_eq!(
        mock.seen(),
        vec![format!(
            "/qorechain/pqc/v1/svm_window_key_proof/{PUB58}?sender={SENDER}"
        )]
    );
    assert_eq!(r.info.nonce, 1);
    assert!(r.info.key_proof_required);
    assert_eq!(r.sign_bytes, text.as_bytes());
    assert_eq!(
        hex::encode(sign_svm_window_key_proof(&seed(), &r.params).unwrap()),
        SIG1
    );
}

#[tokio::test]
async fn prepare_accepts_an_empty_node_copy() {
    let mock = Mock::json(200, json!({"nonce": 0, "chain_id": ""})).await;
    let r = prepare_svm_window_key_proof(&mock.rest(), CHAIN, SENDER, &PUB58.into())
        .await
        .unwrap();
    assert_eq!(r.params.nonce, 0);
    assert_eq!(r.info.svm_pubkey, PUB58);
    assert_eq!(hex::encode(&r.sign_bytes), MSG0_HEX);
}

#[tokio::test]
async fn prepare_refuses_other_bytes_or_another_chain() {
    let mock = Mock::json(
        200,
        json!({"nonce": "0", "sign_bytes": "other", "chain_id": CHAIN}),
    )
    .await;
    invalid(
        prepare_svm_window_key_proof(&mock.rest(), CHAIN, SENDER, &PUB58.into()).await,
        "differ",
    );
    let mock = Mock::json(200, json!({"nonce": "0", "chain_id": "qorechain-vladi"})).await;
    invalid(
        prepare_svm_window_key_proof(&mock.rest(), CHAIN, SENDER, &PUB58.into()).await,
        "not qorechain-diana",
    );
    let mock = Mock::json(200, json!({"nonce": "18446744073709551616"})).await;
    invalid(
        fetch_svm_window_key_proof(&mock.rest(), &PUB58.into(), None).await,
        "out of range",
    );
}

#[tokio::test]
async fn key_proof_query_surfaces_transport_errors() {
    let mock = Mock::json(500, json!({})).await;
    let err = fetch_svm_window_key_proof(&mock.rest(), &PUB58.into(), None)
        .await
        .unwrap_err();
    assert!(matches!(err, Error::Http { status: 500, .. }), "{err:?}");
    assert_eq!(
        mock.seen(),
        vec![format!("/qorechain/pqc/v1/svm_window_key_proof/{PUB58}")]
    );
}

// --------------------------------------------------------------------------- //
// MsgOpenSVMWindow / MsgCloseSVMWindow
// --------------------------------------------------------------------------- //

fn open_ok() -> OpenSvmWindowParams {
    OpenSvmWindowParams {
        sender: SENDER.into(),
        svm_pubkey: PUB58.into(),
        blocks: 100,
        max_txs: 5,
        max_value: 1_000_000,
        svm_key_proof: hex::decode(SIG0).unwrap(),
        ..Default::default()
    }
}

#[test]
fn open_svm_window_encodes_fields_1_to_9() {
    let p = OpenSvmWindowParams {
        allowed_programs: vec![SPL_TOKEN_PROGRAM_ID.into()],
        on_behalf_max_txs: 2,
        on_behalf_max_value: Some(2800),
        ..open_ok()
    };
    let any = msg::pqc::open_svm_window_any(&p).unwrap();
    assert_eq!(any.type_url, "/qorechain.pqc.v1.MsgOpenSVMWindow");
    assert_eq!(any.type_url, msg::pqc::OPEN_SVM_WINDOW);
    let back: ppb::MsgOpenSvmWindow = from_any(&any).unwrap();
    assert_eq!(back.sender, SENDER);
    assert_eq!(hex::encode(&back.svm_pubkey), PUB_HEX);
    assert_eq!(back.blocks, 100);
    assert_eq!(back.max_txs, 5);
    assert_eq!(back.max_value, "1000000");
    assert_eq!(hex::encode(&back.svm_key_proof), SIG0);
    assert_eq!(back.on_behalf_max_txs, 2);
    assert_eq!(back.on_behalf_max_value, "2800");
    assert_eq!(
        back.allowed_programs,
        vec![SPL_TOKEN_PROGRAM_ID.to_string()]
    );
}

#[test]
fn open_svm_window_omits_fields_8_and_9_without_a_budget() {
    let bytes = msg::pqc::open_svm_window(&open_ok())
        .unwrap()
        .encode_to_vec();
    // The encoding ends with field 7 (tag 0x3a, length 64, the proof).
    let n = bytes.len();
    assert_eq!(bytes[n - 66], 0x3a);
    assert_eq!(bytes[n - 65], 64);
    assert_eq!(hex::encode(&bytes[n - 64..]), SIG0);
    // Raw key bytes give the same message as base58.
    let raw = OpenSvmWindowParams {
        svm_pubkey: hex::decode(PUB_HEX).unwrap().into(),
        ..open_ok()
    };
    assert_eq!(
        msg::pqc::open_svm_window(&raw).unwrap().encode_to_vec(),
        bytes
    );
}

#[test]
fn open_svm_window_checks_the_bounds() {
    let ok = open_ok();
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            svm_key_proof: vec![0; 10],
            ..ok.clone()
        }),
        "64-byte",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            blocks: 0,
            ..ok.clone()
        }),
        "blocks",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            max_txs: 0,
            ..ok.clone()
        }),
        "max_txs",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            svm_pubkey: vec![0u8; 31].into(),
            ..ok.clone()
        }),
        "32 bytes",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            allowed_programs: vec!["abc".into()],
            ..ok.clone()
        }),
        "allowed_programs",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            sender: SENDER.to_uppercase(),
            ..ok.clone()
        }),
        "canonical",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            on_behalf_max_txs: 3,
            on_behalf_max_value: Some(4000),
            svm_flat_fee: Some(1400),
            ..ok.clone()
        }),
        "4200 uqor",
    );
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            on_behalf_max_txs: 3,
            on_behalf_max_value: None,
            svm_flat_fee: Some(1),
            ..ok.clone()
        }),
        "3 uqor",
    );
    assert!(msg::pqc::open_svm_window(&OpenSvmWindowParams {
        on_behalf_max_txs: 3,
        on_behalf_max_value: Some(4200),
        svm_flat_fee: Some(1400),
        ..ok.clone()
    })
    .is_ok());
    invalid(
        msg::pqc::open_svm_window(&OpenSvmWindowParams {
            chain_id: Some("qorechain-vladi".into()),
            ..ok.clone()
        }),
        "not open on qorechain-vladi",
    );
    assert!(msg::pqc::open_svm_window(&OpenSvmWindowParams {
        chain_id: Some(CHAIN.into()),
        ..ok
    })
    .is_ok());
}

#[test]
fn close_svm_window_checks_the_sender() {
    let any = msg::pqc::close_svm_window_any(SENDER).unwrap();
    assert_eq!(any.type_url, "/qorechain.pqc.v1.MsgCloseSVMWindow");
    let back: ppb::MsgCloseSvmWindow = from_any(&any).unwrap();
    assert_eq!(back.sender, SENDER);
    invalid(
        msg::pqc::close_svm_window(&SENDER.to_uppercase()),
        "canonical",
    );
    invalid(msg::pqc::close_svm_window(""), "canonical");
}

// --------------------------------------------------------------------------- //
// Limits notice and refusal classifier
// --------------------------------------------------------------------------- //

#[test]
fn limits_notice_default_token_or_nothing() {
    let d = svm_window_limits_notice(&[]);
    assert_eq!(d.len(), 2);
    assert!(d[0].starts_with("Token amounts are not counted"));
    let t = svm_window_limits_notice(&[SPL_TOKEN_PROGRAM_ID.into()]);
    assert_eq!(t.len(), 1);
    assert!(t[0].contains("outlive the window"));
    assert_eq!(
        svm_window_limits_notice(&[SPL_TOKEN_2022_PROGRAM_ID.into()]),
        t
    );
    assert!(svm_window_limits_notice(&["11111111111111111111111111111111".into()]).is_empty());
}

#[test]
fn refusal_classifier_maps_lasting_grants() {
    assert_eq!(
        classify_svm_window_refusal(
            "svm window: cannot approve a delegate: the grant would outlive the window"
        ),
        Some(SVM_WINDOW_GRANT_REFUSED_TEXT)
    );
    assert_eq!(
        classify_svm_window_refusal("Cannot leave extension authorities on new mint"),
        Some(SVM_WINDOW_GRANT_REFUSED_TEXT)
    );
    assert_eq!(classify_svm_window_refusal("insufficient funds"), None);
    assert_eq!(classify_svm_window_refusal(""), None);
    let err = qorechain::QoreTxError {
        code: 1,
        codespace: "svm".into(),
        reason: String::new(),
        raw_log: "cannot hand over the ownership of token account".into(),
        tx_hash: String::new(),
    };
    assert_eq!(
        classify_svm_window_tx_error(&err),
        Some(SVM_WINDOW_GRANT_REFUSED_TEXT)
    );
}

// --------------------------------------------------------------------------- //
// SVM window reads and the flat fee
// --------------------------------------------------------------------------- //

#[tokio::test]
async fn svm_window_by_key_parses_exact_integers() {
    let mock = Mock::json(
        200,
        json!({
            "found": true,
            "address": SENDER,
            "svm_pubkey": PUB58,
            "live": true,
            "opened_height": "10",
            "expiry_height": "110",
            "max_txs": "5",
            "used_txs": "1",
            "max_value": "340282366920938463463374607431768211455",
            "used_value": "7",
            "remaining_blocks": "100",
            "remaining_txs": "4",
            "remaining_value": "9007199254740993",
            "allowed_programs": [SPL_TOKEN_PROGRAM_ID],
            "key_proven": true,
            "key_proof_required": true,
            "key_usable": true,
            "key_proof_nonce": "2"
        }),
    )
    .await;
    let w = fetch_svm_window_by_key(&mock.rest(), &PUB58.into())
        .await
        .unwrap();
    assert_eq!(
        mock.seen(),
        vec![format!("/qorechain/pqc/v1/svm_window_by_key/{PUB58}")]
    );
    assert!(w.found && w.live && w.key_usable && w.key_proven && w.key_proof_required);
    assert_eq!(w.address, SENDER);
    assert_eq!(w.svm_pubkey, PUB58);
    assert_eq!(w.opened_height, 10);
    assert_eq!(w.expiry_height, 110);
    assert_eq!(w.max_txs, 5);
    assert_eq!(w.used_txs, 1);
    assert_eq!(w.max_value, u128::MAX);
    assert_eq!(w.used_value, 7);
    assert_eq!(w.remaining_blocks, 100);
    assert_eq!(w.remaining_txs, 4);
    assert_eq!(w.remaining_value, 9_007_199_254_740_993);
    assert_eq!(w.allowed_programs, vec![SPL_TOKEN_PROGRAM_ID.to_string()]);
    assert_eq!(w.key_proof_nonce, 2);
}

#[tokio::test]
async fn svm_window_by_address_and_not_found() {
    let mock = Mock::json(200, json!({"found": false})).await;
    let w = fetch_svm_window(&mock.rest(), SENDER).await.unwrap();
    assert_eq!(w, SvmWindowStatus::default());
    assert_eq!(
        mock.seen(),
        vec![format!("/qorechain/pqc/v1/svm_window/{SENDER}")]
    );
    assert!(parse_svm_window(&json!({"max_txs": 1.5})).is_err());
    assert!(parse_svm_window(&json!({"max_txs": "18446744073709551616"})).is_err());
}

#[tokio::test]
async fn flat_fee_from_compute_budget_max() {
    let mock = Mock::json(200, json!({"params": {"compute_budget_max": "1400000"}})).await;
    assert_eq!(fetch_svm_flat_fee(&mock.rest()).await.unwrap(), 1400);
    assert_eq!(mock.seen(), vec![SVM_PARAMS_PATH.to_string()]);
    let mock = Mock::json(200, json!({"params": {"compute_budget_max": "10"}})).await;
    assert_eq!(fetch_svm_flat_fee(&mock.rest()).await.unwrap(), 1);
    assert_eq!(svm_flat_fee_from_compute_budget_max(0), 1);
    assert_eq!(svm_flat_fee_from_compute_budget_max(1999), 1);
    assert_eq!(svm_flat_fee_from_compute_budget_max(2000), 2);
}

// --------------------------------------------------------------------------- //
// MsgSolanaTransaction + QCB
// --------------------------------------------------------------------------- //

#[test]
fn solana_transaction_encodes() {
    let any = msg::svm::solana_transaction_any(SENDER, vec![1, 2, 3]);
    assert_eq!(any.type_url, "/qorechain.svm.v1.MsgSolanaTransaction");
    let back: spb::MsgSolanaTransaction = from_any(&any).unwrap();
    assert_eq!(back.relayer, SENDER);
    assert_eq!(back.transaction, vec![1, 2, 3]);
}

#[test]
fn qcb_hex32_normalises_and_pads() {
    let h = |s: &str| to_qcb_hex32(&s.into());
    assert_eq!(
        h(&format!("0x{}", "AB".repeat(32))).unwrap(),
        "ab".repeat(32)
    );
    assert_eq!(h(&"cd".repeat(32)).unwrap(), "cd".repeat(32));
    assert_eq!(
        h(&format!("0x{}", "11".repeat(20))).unwrap(),
        format!("{}{}", "0".repeat(24), "11".repeat(20))
    );
    assert_eq!(
        to_qcb_hex32(&QcbHex32Input::from([0x22u8; 20])).unwrap(),
        format!("{}{}", "0".repeat(24), "22".repeat(20))
    );
    assert_eq!(
        to_qcb_hex32(&QcbHex32Input::from([0xffu8; 32])).unwrap(),
        "ff".repeat(32)
    );
    invalid(h("0x1234"), "32 bytes");
    invalid(h(&"zz".repeat(32)), "not hex");
    invalid(to_qcb_hex32(&vec![1u8; 31].into()), "32 bytes");
}

#[test]
fn qcb_user_messages_build_and_encode() {
    let p = QcbWithdrawParams {
        sender: SENDER.into(),
        route: "ethereum".into(),
        token: format!("0x{}", "22".repeat(20)).into(),
        recipient: format!("0x{}", "33".repeat(20)).into(),
        amount: 5,
    };
    let any = msg::bridge::qcb_withdraw_any(&p).unwrap();
    assert_eq!(any.type_url, "/qorechain.bridge.v1.MsgQCBWithdraw");
    let back: bpb::MsgQcbWithdraw = from_any(&any).unwrap();
    assert_eq!(back.route, "ethereum");
    assert_eq!(back.amount, "5");
    assert_eq!(back.token, format!("{}{}", "0".repeat(24), "22".repeat(20)));
    assert_eq!(
        back.recipient,
        format!("{}{}", "0".repeat(24), "33".repeat(20))
    );
    invalid(
        msg::bridge::qcb_withdraw(&QcbWithdrawParams {
            amount: 0,
            ..p.clone()
        }),
        "positive",
    );
    invalid(
        msg::bridge::qcb_withdraw(&QcbWithdrawParams {
            route: String::new(),
            ..p.clone()
        }),
        "route",
    );
    invalid(
        msg::bridge::qcb_withdraw(&QcbWithdrawParams {
            sender: SENDER.to_uppercase(),
            ..p.clone()
        }),
        "canonical",
    );
    invalid(
        msg::bridge::qcb_withdraw(&QcbWithdrawParams {
            recipient: "0x12".into(),
            ..p
        }),
        "32 bytes",
    );

    let c = msg::bridge::qcb_cancel_withdrawal_any(SENDER, &"ff".repeat(32).into()).unwrap();
    assert_eq!(c.type_url, "/qorechain.bridge.v1.MsgQCBCancelWithdrawal");
    let back: bpb::MsgQcbCancelWithdrawal = from_any(&c).unwrap();
    assert_eq!(back.signer, SENDER);
    assert_eq!(back.subject, "ff".repeat(32));
    invalid(
        msg::bridge::qcb_cancel_withdrawal(&SENDER.to_uppercase(), &"ff".repeat(32).into()),
        "canonical",
    );
}

// --------------------------------------------------------------------------- //
// EVM window scope lists (chain v3.2.9 reports them)
// --------------------------------------------------------------------------- //

#[test]
fn evm_window_reports_scope_lists() {
    let w = parse_evm_window(&json!({
        "found": true,
        "live": true,
        "validators": ["0x1111111111111111111111111111111111111111", 7],
        "staking_validators": ["qorvaloper1abc"],
        "ibc_receivers": ["channel-0/cosmos1xyz"]
    }))
    .unwrap();
    assert_eq!(
        w.validators,
        vec!["0x1111111111111111111111111111111111111111".to_string()]
    );
    assert_eq!(w.staking_validators, vec!["qorvaloper1abc".to_string()]);
    assert_eq!(w.ibc_receivers, vec!["channel-0/cosmos1xyz".to_string()]);
    let old = parse_evm_window(&json!({"found": true})).unwrap();
    assert!(old.validators.is_empty() && old.staking_validators.is_empty());
    assert!(old.ibc_receivers.is_empty());
}

// --------------------------------------------------------------------------- //
// New REST reads
// --------------------------------------------------------------------------- //

#[tokio::test]
async fn new_rest_reads_hit_the_documented_routes() {
    let mock = Mock::json(200, json!({"ok": true})).await;
    let r = mock.rest();
    r.get_xqore_totals().await.unwrap();
    r.get_xqore_params().await.unwrap();
    r.get_qca_pool("qorvaloper1abc").await.unwrap();
    r.get_suggested_rollup_profile("dex games").await.unwrap();
    r.get_babylon_positions(SENDER, Some("a+b/c="), Some(100))
        .await
        .unwrap();
    r.get_babylon_positions(SENDER, None, None).await.unwrap();
    r.get_fairblock_config().await.unwrap();
    r.get_qcb_params().await.unwrap();
    r.get_qcb_routes().await.unwrap();
    r.get_qcb_assets("ethereum").await.unwrap();
    r.get_qcb_deposit("7").await.unwrap();
    r.get_qcb_withdrawal("8").await.unwrap();
    r.get_qcb_withdrawals("base", None, Some(10)).await.unwrap();
    r.get_pqc_svm_window(SENDER).await.unwrap();
    r.get_pqc_svm_window_by_key(PUB58).await.unwrap();
    assert_eq!(
        mock.seen(),
        vec![
            "/qorechain/xqore/v1/totals".to_string(),
            "/qorechain/xqore/v1/params".into(),
            "/qorechain/qca/v1/pool/qorvaloper1abc".into(),
            "/qorechain/rdk/v1/suggest_profile/dex%20games".into(),
            format!(
                "/qorechain/babylon/v1/positions/{SENDER}?pagination.key=a%2Bb%2Fc%3D&pagination.limit=100"
            ),
            format!("/qorechain/babylon/v1/positions/{SENDER}"),
            "/qorechain/fairblock/v1/config".into(),
            "/qorechain/bridge/v1/qcb/params".into(),
            "/qorechain/bridge/v1/qcb/routes".into(),
            "/qorechain/bridge/v1/qcb/assets/ethereum".into(),
            "/qorechain/bridge/v1/qcb/deposit/7".into(),
            "/qorechain/bridge/v1/qcb/withdrawal/8".into(),
            "/qorechain/bridge/v1/qcb/withdrawals/base?pagination.limit=10".into(),
            format!("/qorechain/pqc/v1/svm_window/{SENDER}"),
            format!("/qorechain/pqc/v1/svm_window_by_key/{PUB58}"),
        ]
    );
}

// --------------------------------------------------------------------------- //
// SVM writes refused on mainnet, before signing
// --------------------------------------------------------------------------- //

fn secp_keys() -> ([u8; 32], Vec<u8>) {
    let sk = [7u8; 32];
    let key = k256::ecdsa::SigningKey::from_bytes(&sk.into()).unwrap();
    let pk = key
        .verifying_key()
        .to_encoded_point(true)
        .as_bytes()
        .to_vec();
    (sk, pk)
}

fn fee() -> Fee {
    Fee {
        amount: vec![],
        gas: "200000".into(),
        ..Default::default()
    }
}

#[test]
fn svm_writes_are_refused_on_mainnet() {
    let mainnet = "qorechain-vladi";
    for url in SVM_WRITE_TYPE_URLS {
        invalid(
            refuse_svm_writes(mainnet, [*url]),
            "the SVM lane is not open on qorechain-vladi; SVM windows, programs and Solana transactions are refused there",
        );
        assert!(refuse_svm_writes(CHAIN, [*url]).is_ok());
    }
    assert!(refuse_svm_writes(mainnet, ["/cosmos.bank.v1beta1.MsgSend"]).is_ok());
    // Closing a window and registering an SVM PQC key are not writes to the lane.
    assert!(refuse_svm_writes(mainnet, [msg::pqc::CLOSE_SVM_WINDOW]).is_ok());
    invalid(
        assert_svm_writes_allowed(mainnet),
        "not open on qorechain-vladi",
    );
    assert!(assert_svm_writes_allowed(CHAIN).is_ok());

    let (sk, pk) = secp_keys();
    let solana = msg::svm::solana_transaction_any(SENDER, vec![1]);
    let params = |chain: &str| SendMessagesParams {
        private_key: sk.to_vec(),
        public_key: pk.clone(),
        messages: vec![solana.clone()],
        chain_id: chain.into(),
        account_number: 1,
        sequence: 0,
        fee: fee(),
        memo: String::new(),
        timeout_height: 0,
    };
    invalid(
        send_messages(params(mainnet)),
        "not open on qorechain-vladi",
    );
    assert!(send_messages(params(CHAIN)).is_ok());

    let pqc = qorechain::pqc_keypair_from_seed(&[4u8; 32]);
    let hybrid = |chain: &str| BuildHybridTxParams {
        private_key: sk.to_vec(),
        public_key: pk.clone(),
        pqc_secret_key: pqc.secret_key.clone(),
        pqc_public_key: pqc.public_key.clone(),
        messages: vec![Message {
            type_url: msg::svm::EXECUTE_PROGRAM.into(),
            value: vec![],
        }],
        fee: fee(),
        chain_id: chain.into(),
        account_number: 1,
        sequence: 0,
        memo: String::new(),
        timeout_height: 0,
        include_pqc_public_key: false,
        sign_bytes_version: Some(SignBytesVersion::V2),
    };
    invalid(
        build_hybrid_tx(hybrid(mainnet)),
        "not open on qorechain-vladi",
    );
    assert!(build_hybrid_tx(hybrid(CHAIN)).is_ok());

    let eth = EthSignParams {
        private_key: sk,
        public_key: pk.clone(),
        messages: vec![msg::svm::deploy_program_any(SENDER, vec![0])],
        chain_id: mainnet.into(),
        account_number: 1,
        sequence: 0,
        fee: fee(),
        memo: String::new(),
        timeout_height: 0,
        sign_bytes_version: None,
    };
    invalid(sign_classical_eth(eth), "not open on qorechain-vladi");
}
