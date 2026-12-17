//! `MsgProvePQCKeyPossession`: the message encoding, the builder's proof, and
//! `PqcDx::ensure_pqc_possession_proven` against a local mock of the PQC
//! account route, the protocol features route and the broadcast route.
//! No real network access is used.

use std::convert::Infallible;
use std::sync::{Arc, Mutex};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use cosmrs::proto::cosmos::tx::v1beta1::{TxBody, TxRaw};
use cosmrs::proto::traits::Message as ProstMessage;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response};
use hyper_util::rt::TokioIo;
use serde_json::Value;
use tokio::net::TcpListener;

use qorechain::accounts::derive_native_account;
use qorechain::key_integrity::{build_prove_pqc_key_possession_msg, verify_proof_of_possession};
use qorechain::msg::pqc::{
    prove_pqc_key_possession, prove_pqc_key_possession_any, PROVE_PQC_KEY_POSSESSION,
};
use qorechain::pqc::{pqc_keypair_from_seed, PqcKeypair};
use qorechain::pqc_dx::PqcDx;
use qorechain::proto::qorechain::pqc::v1::MsgProvePqcKeyPossession;
use qorechain::signbytes::SignBytesMode;
use qorechain::tx::{BroadcastMode, Coin, Fee};
use qorechain::Error;

const TEST_MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const CHAIN_ID: &str = "qorechain-diana";
const BROADCAST_PATH: &str = "/cosmos/tx/v1beta1/txs";

fn keypair() -> PqcKeypair {
    pqc_keypair_from_seed(&[3u8; 32])
}

// ---------------------------------------------------------------- encoding

#[test]
fn type_url_is_the_chain_message_name() {
    assert_eq!(
        PROVE_PQC_KEY_POSSESSION,
        "/qorechain.pqc.v1.MsgProvePQCKeyPossession"
    );
}

#[test]
fn message_encodes_to_golden_bytes_and_round_trips() {
    let m = prove_pqc_key_possession("qor1abc", vec![1, 2, 3]);
    let bytes = m.encode_to_vec();
    let mut golden = vec![0x0a, 7];
    golden.extend_from_slice(b"qor1abc");
    golden.extend_from_slice(&[0x12, 3, 1, 2, 3]);
    assert_eq!(bytes, golden);
    let back = MsgProvePqcKeyPossession::decode(bytes.as_slice()).unwrap();
    assert_eq!(back, m);

    let any = prove_pqc_key_possession_any("qor1abc", vec![1, 2, 3]);
    assert_eq!(any.type_url, PROVE_PQC_KEY_POSSESSION);
    assert_eq!(any.value, golden);
}

#[test]
fn builder_signs_a_proof_that_verifies_against_the_key() {
    let kp = keypair();
    let address = derive_native_account(TEST_MNEMONIC, 0).unwrap().address;
    let any = build_prove_pqc_key_possession_msg(&address, &kp, CHAIN_ID).unwrap();
    assert_eq!(any.type_url, PROVE_PQC_KEY_POSSESSION);
    let m = MsgProvePqcKeyPossession::decode(any.value.as_slice()).unwrap();
    assert_eq!(m.sender, address);
    assert_eq!(m.proof_of_possession.len(), 4627);
    assert!(verify_proof_of_possession(
        CHAIN_ID,
        &address,
        &kp.public_key,
        &m.proof_of_possession
    ));
    // Bound to the chain and the account.
    assert!(!verify_proof_of_possession(
        "qorechain-vladi",
        &address,
        &kp.public_key,
        &m.proof_of_possession
    ));
}

#[test]
fn builder_refuses_missing_inputs_and_degenerate_keys() {
    let kp = keypair();
    assert!(build_prove_pqc_key_possession_msg("", &kp, CHAIN_ID).is_err());
    assert!(build_prove_pqc_key_possession_msg("qor1abc", &kp, "").is_err());
    let empty = PqcKeypair {
        public_key: Vec::new(),
        secret_key: kp.secret_key.clone(),
    };
    assert!(build_prove_pqc_key_possession_msg("qor1abc", &empty, CHAIN_ID).is_err());
    let mut degenerate = kp.public_key.clone();
    for b in degenerate.iter_mut().skip(32) {
        *b = 0;
    }
    let degenerate = PqcKeypair {
        public_key: degenerate,
        secret_key: kp.secret_key,
    };
    assert!(build_prove_pqc_key_possession_msg("qor1abc", &degenerate, CHAIN_ID).is_err());
}

// ---------------------------------------------------------------- helper

#[derive(Debug, Clone)]
struct Recorded {
    path: String,
    body: String,
}

struct MockServer {
    base_url: String,
    recorded: Arc<Mutex<Vec<Recorded>>>,
    _shutdown: tokio::sync::oneshot::Sender<()>,
}

impl MockServer {
    /// `account` answers the PQC account route, `features` the protocol
    /// features route; the broadcast route accepts with code 0.
    async fn start(account: String, features: String) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base_url = format!("http://{}", listener.local_addr().unwrap());
        let recorded: Arc<Mutex<Vec<Recorded>>> = Arc::new(Mutex::new(Vec::new()));
        let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
        let rec = recorded.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut rx => break,
                    accepted = listener.accept() => {
                        let (stream, _) = match accepted { Ok(v) => v, Err(_) => continue };
                        let io = TokioIo::new(stream);
                        let rec = rec.clone();
                        let account = account.clone();
                        let features = features.clone();
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                                let rec = rec.clone();
                                let account = account.clone();
                                let features = features.clone();
                                async move {
                                    let path = req.uri().path().to_string();
                                    let bytes = req.into_body().collect().await.unwrap().to_bytes();
                                    let body = String::from_utf8_lossy(&bytes).to_string();
                                    rec.lock().unwrap().push(Recorded { path: path.clone(), body });
                                    let resp = if path == BROADCAST_PATH {
                                        r#"{"tx_response":{"code":0,"txhash":"PROVE"}}"#.to_string()
                                    } else if let Some(hash) = path.strip_prefix("/cosmos/tx/v1beta1/txs/") {
                                        // The tx-by-hash route polled after CheckTx: included.
                                        format!(r#"{{"tx_response":{{"txhash":"{hash}","height":"7","code":0}}}}"#)
                                    } else if path.starts_with("/qorechain/pqc/v1/account/") {
                                        account
                                    } else if path == "/qorechain/pqc/v1/protocol_features" {
                                        features
                                    } else if path == "/cosmos/base/tendermint/v1beta1/node_info" {
                                        format!(r#"{{"default_node_info":{{"network":"{CHAIN_ID}"}}}}"#)
                                    } else {
                                        "{}".to_string()
                                    };
                                    Ok::<_, Infallible>(Response::new(Full::new(Bytes::from(resp))))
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
        MockServer {
            base_url,
            recorded,
            _shutdown: tx,
        }
    }

    fn broadcasts(&self) -> Vec<Recorded> {
        self.recorded
            .lock()
            .unwrap()
            .iter()
            .filter(|r| r.path == BROADCAST_PATH)
            .cloned()
            .collect()
    }
}

fn account_body(public_key: &[u8], proven: Option<bool>) -> String {
    let proven = match proven {
        Some(p) => format!(r#","possession_proven":{p}"#),
        None => String::new(),
    };
    format!(
        r#"{{"found":true,"account":{{"public_key":"{}","algorithm_id":"1"{proven}}}}}"#,
        BASE64.encode(public_key)
    )
}

fn features_body(enabled: bool) -> String {
    format!(
        r#"{{"features":[{{"name":"pqc-possession-proof","enabled":{enabled},"known":true,"staged":false}}],"height":"10"}}"#
    )
}

fn make_dx(url: String, kp: &PqcKeypair) -> PqcDx {
    let acc = derive_native_account(TEST_MNEMONIC, 0).unwrap();
    PqcDx {
        sender: acc.address.clone(),
        private_key: acc.private_key.clone(),
        public_key: acc.public_key.clone(),
        pqc_public_key: kp.public_key.clone(),
        pqc_secret_key: kp.secret_key.clone(),
        chain_id: CHAIN_ID.into(),
        account_number: 1,
        sequence: 0,
        fee: Fee {
            amount: vec![Coin {
                denom: "uqor".into(),
                amount: "5000".into(),
            }],
            gas: "300000".into(),
            granter: String::new(),
            payer: String::new(),
        },
        key_type: String::new(),
        rest_url: url,
        mode: BroadcastMode::Sync,
        qor: None,
        sign_bytes: SignBytesMode::V2,
    }
}

fn decode_prove_msg(r: &Recorded) -> (TxRaw, MsgProvePqcKeyPossession) {
    let v: Value = serde_json::from_str(&r.body).unwrap();
    let tx_bytes = BASE64.decode(v["tx_bytes"].as_str().unwrap()).unwrap();
    let tx_raw = TxRaw::decode(tx_bytes.as_slice()).unwrap();
    let body = TxBody::decode(tx_raw.body_bytes.as_slice()).unwrap();
    assert_eq!(body.messages.len(), 1);
    assert_eq!(body.messages[0].type_url, PROVE_PQC_KEY_POSSESSION);
    // A hybrid transaction: the post-quantum signature rides in an extension.
    assert!(!body.extension_options.is_empty() || !body.non_critical_extension_options.is_empty());
    let m = MsgProvePqcKeyPossession::decode(body.messages[0].value.as_slice()).unwrap();
    (tx_raw, m)
}

#[tokio::test]
async fn proven_key_sends_nothing() {
    let kp = keypair();
    let server = MockServer::start(
        account_body(&kp.public_key, Some(true)),
        features_body(true),
    )
    .await;
    let dx = make_dx(server.base_url.clone(), &kp);
    let r = dx.ensure_pqc_possession_proven().await.unwrap();
    assert!(r.already_proven);
    assert!(r.tx_hash.is_none());
    assert!(server.broadcasts().is_empty());
}

#[tokio::test]
async fn unproven_key_sends_one_hybrid_proof_that_verifies() {
    let kp = keypair();
    let server = MockServer::start(
        account_body(&kp.public_key, Some(false)),
        features_body(true),
    )
    .await;
    let dx = make_dx(server.base_url.clone(), &kp);
    let r = dx.ensure_pqc_possession_proven().await.unwrap();
    assert!(!r.already_proven);
    assert_eq!(r.tx_hash.as_deref(), Some("PROVE"));
    let sent = server.broadcasts();
    assert_eq!(sent.len(), 1);
    let (_, m) = decode_prove_msg(&sent[0]);
    assert_eq!(m.sender, dx.sender);
    assert!(verify_proof_of_possession(
        CHAIN_ID,
        &dx.sender,
        &kp.public_key,
        &m.proof_of_possession
    ));
}

#[tokio::test]
async fn absent_flag_is_read_as_unproven() {
    let kp = keypair();
    let server = MockServer::start(account_body(&kp.public_key, None), features_body(true)).await;
    let dx = make_dx(server.base_url.clone(), &kp);
    let r = dx.ensure_pqc_possession_proven().await.unwrap();
    assert!(!r.already_proven);
    assert_eq!(server.broadcasts().len(), 1);
}

#[tokio::test]
async fn other_registered_key_is_a_mismatch_and_sends_nothing() {
    let kp = keypair();
    let other = pqc_keypair_from_seed(&[4u8; 32]);
    let server = MockServer::start(
        account_body(&other.public_key, Some(false)),
        features_body(true),
    )
    .await;
    let dx = make_dx(server.base_url.clone(), &kp);
    let err = dx.ensure_pqc_possession_proven().await.unwrap_err();
    match err {
        Error::PqcKeyMismatch(e) => {
            assert_eq!(e.registered_public_key, other.public_key);
            assert_eq!(e.public_key, kp.public_key);
        }
        other => panic!("expected PqcKeyMismatch, got {other:?}"),
    }
    assert!(server.broadcasts().is_empty());
}

#[tokio::test]
async fn unregistered_account_points_to_registration_and_sends_nothing() {
    let kp = keypair();
    let server = MockServer::start(r#"{"found":false}"#.to_string(), features_body(true)).await;
    let dx = make_dx(server.base_url.clone(), &kp);
    let err = dx.ensure_pqc_possession_proven().await.unwrap_err();
    assert!(err.to_string().contains("ensure_pqc_registered"), "{err}");
    assert!(server.broadcasts().is_empty());
}

#[tokio::test]
async fn feature_off_refuses_and_sends_nothing() {
    let kp = keypair();
    let server = MockServer::start(
        account_body(&kp.public_key, Some(false)),
        features_body(false),
    )
    .await;
    let dx = make_dx(server.base_url.clone(), &kp);
    let err = dx.ensure_pqc_possession_proven().await.unwrap_err();
    assert!(err.to_string().contains("nothing was sent"), "{err}");
    assert!(server.broadcasts().is_empty());
}

#[tokio::test]
async fn feature_not_listed_refuses_and_sends_nothing() {
    let kp = keypair();
    let server = MockServer::start(
        account_body(&kp.public_key, Some(false)),
        r#"{"features":[],"height":"10"}"#.to_string(),
    )
    .await;
    let dx = make_dx(server.base_url.clone(), &kp);
    assert!(dx.ensure_pqc_possession_proven().await.is_err());
    assert!(server.broadcasts().is_empty());
}

#[tokio::test]
async fn unreadable_account_is_an_error_not_a_guess() {
    let kp = keypair();
    let server = MockServer::start(r#"{"nothing":1}"#.to_string(), features_body(true)).await;
    let dx = make_dx(server.base_url.clone(), &kp);
    assert!(dx.ensure_pqc_possession_proven().await.is_err());
    assert!(server.broadcasts().is_empty());
}

#[tokio::test]
async fn empty_chain_id_is_read_from_the_node() {
    let kp = keypair();
    let server = MockServer::start(
        account_body(&kp.public_key, Some(false)),
        features_body(true),
    )
    .await;
    let mut dx = make_dx(server.base_url.clone(), &kp);
    dx.chain_id = String::new();
    dx.ensure_pqc_possession_proven().await.unwrap();
    let sent = server.broadcasts();
    assert_eq!(sent.len(), 1);
    let (_, m) = decode_prove_msg(&sent[0]);
    assert!(verify_proof_of_possession(
        CHAIN_ID,
        &dx.sender,
        &kp.public_key,
        &m.proof_of_possession
    ));
}

#[test]
fn hint_for_231_names_the_proving_helper() {
    let e = qorechain::tx::decode_tx_error(231, "pqc", "the key is never proven").unwrap();
    assert!(
        e.reason.contains("ensure_pqc_possession_proven"),
        "{}",
        e.reason
    );
}
