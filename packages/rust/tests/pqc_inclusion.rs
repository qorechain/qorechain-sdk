//! The ensure helpers wait for the block, not only for CheckTx.
//!
//! A registration or a proof can pass CheckTx and still be refused in the
//! block (for example pqc 231, with the fee charged). A tiny hyper mock serves
//! the account route, the protocol features, the broadcast POST and the
//! tx-by-hash route (a scripted number of "not found" answers, then the
//! delivered result). No real network access.

use std::convert::Infallible;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use tokio::net::TcpListener;

use qorechain::accounts::derive_native_account;
use qorechain::key_integrity::ProofOfPossessionMode;
use qorechain::pqc::{pqc_keypair_from_seed, PqcKeypair};
use qorechain::pqc_dx::PqcDx;
use qorechain::signbytes::SignBytesMode;
use qorechain::tx::{BroadcastMode, Coin, Fee, WaitOptions};
use qorechain::Error;

const TEST_MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const BROADCAST_PATH: &str = "/cosmos/tx/v1beta1/txs";
const REFUSED_231: &str =
    r#"{"code":231,"codespace":"pqc","raw_log":"PQC proof of possession does not verify"}"#;
const FEATURES: &str = r#"{"features":[{"name":"pqc-possession-flag","enabled":true,"known":true},{"name":"pqc-possession-proof","enabled":true,"known":true},{"name":"pqc-sign-bytes-v2","enabled":true,"known":true}],"height":"10"}"#;

fn keypair() -> PqcKeypair {
    pqc_keypair_from_seed(&[2u8; 32])
}

fn fast() -> WaitOptions {
    WaitOptions {
        timeout: Some(Duration::from_secs(2)),
        poll: Some(Duration::from_millis(10)),
    }
}

struct MockServer {
    base_url: String,
    paths: Arc<Mutex<Vec<String>>>,
    _shutdown: tokio::sync::oneshot::Sender<()>,
}

impl MockServer {
    /// `account` answers the account route; `delivered` is the tx result once
    /// included (`None`: never included), after `pending` "not found" answers.
    async fn start(account: String, delivered: Option<&'static str>, pending: usize) -> Self {
        Self::start_with_broadcast(
            account,
            delivered,
            pending,
            (200, r#"{"tx_response":{"code":0,"txhash":"C0FFEE"}}"#),
        )
        .await
    }

    /// As [`MockServer::start`], with the broadcast POST answering `broadcast`.
    async fn start_with_broadcast(
        account: String,
        delivered: Option<&'static str>,
        pending: usize,
        broadcast: (u16, &'static str),
    ) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base_url = format!("http://{}", listener.local_addr().unwrap());
        let paths: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        let tx_reads = Arc::new(Mutex::new(0usize));
        let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
        let rec = paths.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut rx => break,
                    accepted = listener.accept() => {
                        let (stream, _) = match accepted { Ok(v) => v, Err(_) => continue };
                        let io = TokioIo::new(stream);
                        let (rec, tx_reads, account) = (rec.clone(), tx_reads.clone(), account.clone());
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                                let (rec, tx_reads, account) = (rec.clone(), tx_reads.clone(), account.clone());
                                async move {
                                    let path = req.uri().path().to_string();
                                    let _ = req.into_body().collect().await;
                                    rec.lock().unwrap().push(path.clone());
                                    let (status, body) = if path == BROADCAST_PATH {
                                        (broadcast.0, broadcast.1.to_string())
                                    } else if let Some(hash) = path.strip_prefix("/cosmos/tx/v1beta1/txs/") {
                                        let mut n = tx_reads.lock().unwrap();
                                        *n += 1;
                                        match delivered {
                                            Some(d) if *n > pending => {
                                                let d: serde_json::Value = serde_json::from_str(d).unwrap();
                                                (200, serde_json::json!({"tx_response": {
                                                    "txhash": hash, "height": "12",
                                                    "code": d["code"], "codespace": d["codespace"],
                                                    "raw_log": d["raw_log"],
                                                }}).to_string())
                                            }
                                            _ => (404, r#"{"code":5,"message":"tx not found"}"#.to_string()),
                                        }
                                    } else if path.starts_with("/qorechain/pqc/v1/account/") {
                                        (200, account)
                                    } else if path == "/qorechain/pqc/v1/protocol_features" {
                                        (200, FEATURES.to_string())
                                    } else {
                                        (200, r#"{"height":"0"}"#.to_string())
                                    };
                                    let mut resp = Response::new(Full::new(Bytes::from(body)));
                                    *resp.status_mut() = StatusCode::from_u16(status).unwrap();
                                    Ok::<_, Infallible>(resp)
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
            paths,
            _shutdown: tx,
        }
    }

    fn count(&self, pred: impl Fn(&str) -> bool) -> usize {
        self.paths
            .lock()
            .unwrap()
            .iter()
            .filter(|p| pred(p))
            .count()
    }
    fn tx_reads(&self) -> usize {
        self.count(|p| p.starts_with("/cosmos/tx/v1beta1/txs/"))
    }
}

fn unregistered() -> String {
    r#"{"found":false,"account":null}"#.to_string()
}

fn registered_unproven(kp: &PqcKeypair) -> String {
    format!(
        r#"{{"found":true,"account":{{"public_key":"{}","algorithm_id":1,"possession_proven":false}}}}"#,
        BASE64.encode(&kp.public_key)
    )
}

fn make_dx(url: &str, kp: &PqcKeypair) -> PqcDx {
    let acc = derive_native_account(TEST_MNEMONIC, 0).unwrap();
    PqcDx {
        sender: acc.address.clone(),
        private_key: acc.private_key.clone(),
        public_key: acc.public_key.clone(),
        pqc_public_key: kp.public_key.clone(),
        pqc_secret_key: kp.secret_key.clone(),
        chain_id: "qorechain-diana".into(),
        account_number: 1,
        sequence: 0,
        fee: Fee {
            amount: vec![Coin {
                denom: "uqor".into(),
                amount: "5000".into(),
            }],
            gas: "200000".into(),
            granter: String::new(),
            payer: String::new(),
        },
        key_type: String::new(),
        rest_url: url.to_string(),
        mode: BroadcastMode::Sync,
        qor: None,
        sign_bytes: SignBytesMode::V2,
    }
}

fn tx_error(err: Error) -> qorechain::tx::QoreTxError {
    match err {
        Error::Tx(e) => e,
        other => panic!("expected a transaction error, got {other}"),
    }
}

#[tokio::test]
async fn registration_refused_in_the_block_is_the_decoded_error() {
    let kp = keypair();
    let server = MockServer::start(unregistered(), Some(REFUSED_231), 0).await;
    let dx = make_dx(&server.base_url, &kp);
    let err = dx.ensure_pqc_registered().await.unwrap_err();
    let e = tx_error(err);
    assert_eq!(e.code, 231);
    assert_eq!(e.codespace, "pqc");
    assert_eq!(e.tx_hash, "C0FFEE");
    assert_eq!(server.tx_reads(), 1);
}

#[tokio::test]
async fn registration_included_returns_the_hash_after_polling() {
    let kp = keypair();
    let server = MockServer::start(unregistered(), Some(r#"{"code":0}"#), 2).await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx
        .ensure_pqc_registered_with_wait(ProofOfPossessionMode::Auto, fast())
        .await
        .unwrap();
    assert!(!res.already_registered);
    assert_eq!(res.tx_hash.as_deref(), Some("C0FFEE"));
    assert_eq!(server.tx_reads(), 3);
}

#[tokio::test]
async fn registration_never_included_times_out() {
    let kp = keypair();
    let server = MockServer::start(unregistered(), None, 0).await;
    let dx = make_dx(&server.base_url, &kp);
    let wait = WaitOptions {
        timeout: Some(Duration::from_millis(50)),
        poll: Some(Duration::from_millis(10)),
    };
    let err = dx
        .ensure_pqc_registered_with_wait(ProofOfPossessionMode::Auto, wait)
        .await
        .unwrap_err();
    assert!(err.to_string().contains("C0FFEE"), "{err}");
}

#[tokio::test]
async fn already_registered_in_the_block_counts_as_registered() {
    let kp = keypair();
    let server = MockServer::start(
        unregistered(),
        Some(r#"{"code":7,"codespace":"pqc","raw_log":"PQC account already registered"}"#),
        0,
    )
    .await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx.ensure_pqc_registered().await.unwrap();
    assert!(res.already_registered);
}

#[tokio::test]
async fn possession_proof_refused_in_the_block_is_the_decoded_error() {
    let kp = keypair();
    let server = MockServer::start(registered_unproven(&kp), Some(REFUSED_231), 0).await;
    let dx = make_dx(&server.base_url, &kp);
    let e = tx_error(dx.ensure_pqc_possession_proven().await.unwrap_err());
    assert_eq!(e.code, 231);
    assert_eq!(e.tx_hash, "C0FFEE");
}

#[tokio::test]
async fn possession_proof_included_returns_the_hash() {
    let kp = keypair();
    let server = MockServer::start(registered_unproven(&kp), Some(r#"{"code":0}"#), 1).await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx
        .ensure_pqc_possession_proven_with_wait(fast())
        .await
        .unwrap();
    assert!(!res.already_proven);
    assert_eq!(res.tx_hash.as_deref(), Some("C0FFEE"));
    assert_eq!(server.tx_reads(), 2);
}

// --------------------------------------------------------------------------
// Proofs of possession are checked locally before anything is sent: a proof
// the block would refuse still costs the fee.
// --------------------------------------------------------------------------

const OTHER_ACCOUNT: &str = "qor1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq";

/// The bytes a multisig member key signs: another domain than the proof of
/// possession.
fn multisig_member_bytes(chain_id: &str, account: &str, public_key: &[u8]) -> Vec<u8> {
    let mut out = format!("qorechain-pqc-multisig-pop-v1|{chain_id}|").into_bytes();
    out.extend_from_slice(&1u32.to_be_bytes());
    out.extend_from_slice(format!("|{account}|").as_bytes());
    out.extend_from_slice(public_key);
    out
}

fn pop_refused(err: Error) {
    match err {
        Error::ProofOfPossessionMismatch(e) => {
            assert_eq!(e.kind(), "pqc_proof_of_possession_mismatch");
            assert!(
                e.to_string()
                    .contains("not for this account, key and message"),
                "{e}"
            );
        }
        other => panic!("expected ProofOfPossessionMismatch, got {other}"),
    }
}

#[tokio::test]
async fn pop_valid_proof_passes_and_is_sent() {
    let kp = keypair();
    let dx = make_dx("http://127.0.0.1:1", &kp);
    let proof = dx.proof_of_possession().unwrap();
    qorechain::key_integrity::assert_proof_of_possession(
        &dx.chain_id,
        &dx.sender,
        &kp.public_key,
        &proof,
    )
    .unwrap();
    dx.build_register_with_proof_of_possession(proof).unwrap();

    let server = MockServer::start(unregistered(), Some(r#"{"code":0}"#), 0).await;
    let dx = make_dx(&server.base_url, &kp);
    dx.ensure_pqc_registered_with_wait(ProofOfPossessionMode::Attach, fast())
        .await
        .unwrap();
    assert_eq!(server.count(|p| p == BROADCAST_PATH), 1);
}

#[tokio::test]
async fn pop_proof_for_another_account_is_refused() {
    let kp = keypair();
    let dx = make_dx("http://127.0.0.1:1", &kp);
    let proof = qorechain::key_integrity::sign_proof_of_possession(
        &dx.chain_id,
        OTHER_ACCOUNT,
        &kp.public_key,
        &kp.secret_key,
    )
    .unwrap();
    pop_refused(
        dx.build_register_with_proof_of_possession(proof)
            .unwrap_err(),
    );
}

#[tokio::test]
async fn pop_proof_over_multisig_member_bytes_is_refused() {
    let kp = keypair();
    let dx = make_dx("http://127.0.0.1:1", &kp);
    let proof = qorechain::pqc::pqc_sign(
        &kp.secret_key,
        &multisig_member_bytes(&dx.chain_id, &dx.sender, &kp.public_key),
    )
    .unwrap();
    pop_refused(
        dx.build_register_with_proof_of_possession(proof)
            .unwrap_err(),
    );
}

#[tokio::test]
async fn pop_corrupted_proof_is_refused() {
    let kp = keypair();
    let dx = make_dx("http://127.0.0.1:1", &kp);
    let mut proof = dx.proof_of_possession().unwrap();
    proof[10] ^= 0xff;
    pop_refused(
        dx.build_register_with_proof_of_possession(proof)
            .unwrap_err(),
    );
}

#[tokio::test]
async fn pop_mismatched_keypair_is_refused_and_nothing_is_sent() {
    // The bound secret key is not the public key's: both the registration and
    // the possession proof are refused before anything is broadcast.
    let kp = keypair();
    let other = pqc_keypair_from_seed(&[9u8; 32]);
    let server = MockServer::start(unregistered(), Some(r#"{"code":0}"#), 0).await;
    let mut dx = make_dx(&server.base_url, &kp);
    dx.pqc_secret_key = other.secret_key.clone();
    pop_refused(
        dx.ensure_pqc_registered_with_wait(ProofOfPossessionMode::Attach, fast())
            .await
            .unwrap_err(),
    );

    let server2 = MockServer::start(registered_unproven(&kp), Some(r#"{"code":0}"#), 0).await;
    let mut dx = make_dx(&server2.base_url, &kp);
    dx.pqc_secret_key = other.secret_key;
    pop_refused(
        dx.ensure_pqc_possession_proven_with_wait(fast())
            .await
            .unwrap_err(),
    );
    assert_eq!(server.count(|p| p == BROADCAST_PATH), 0);
    assert_eq!(server2.count(|p| p == BROADCAST_PATH), 0);
}

#[tokio::test]
async fn registration_whose_broadcast_answer_is_lost_is_polled_not_resent() {
    // A node paused for an upgrade: the broadcast gets a 503, the transaction
    // is then found by its locally computed hash. Sent exactly once.
    let kp = keypair();
    let server = MockServer::start_with_broadcast(
        unregistered(),
        Some(r#"{"code":0}"#),
        2,
        (503, "upstream unavailable"),
    )
    .await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx
        .ensure_pqc_registered_with_wait(ProofOfPossessionMode::Auto, fast())
        .await
        .unwrap();
    assert!(!res.already_registered);
    let hash = res.tx_hash.unwrap();
    assert_eq!(hash.len(), 64);
    assert_eq!(hash, hash.to_ascii_uppercase());
    assert_eq!(server.count(|p| p == BROADCAST_PATH), 1);
}

#[tokio::test]
async fn possession_proof_already_in_the_mempool_is_polled() {
    let kp = keypair();
    let server = MockServer::start_with_broadcast(
        registered_unproven(&kp),
        Some(r#"{"code":0}"#),
        1,
        (
            200,
            r#"{"tx_response":{"code":19,"codespace":"sdk","txhash":"C0FFEE","raw_log":"tx already in mempool"}}"#,
        ),
    )
    .await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx
        .ensure_pqc_possession_proven_with_wait(fast())
        .await
        .unwrap();
    assert_eq!(res.tx_hash.as_deref(), Some("C0FFEE"));
    assert_eq!(server.count(|p| p == BROADCAST_PATH), 1);
}

#[tokio::test]
async fn possession_proof_refused_as_already_proven_counts_as_proven() {
    const ALREADY: &str = r#"{"code":231,"codespace":"pqc","raw_log":"PQC proof of possession does not verify: the key of qor1x is already proven"}"#;
    let kp = keypair();
    // In the block.
    let server = MockServer::start(registered_unproven(&kp), Some(ALREADY), 0).await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx.ensure_pqc_possession_proven().await.unwrap();
    assert!(res.already_proven);
    assert!(res.tx_hash.is_none());
    // At CheckTx.
    let server = MockServer::start_with_broadcast(
        registered_unproven(&kp),
        None,
        0,
        (
            200,
            r#"{"tx_response":{"code":231,"codespace":"pqc","txhash":"C0FFEE","raw_log":"PQC proof of possession does not verify: the key of qor1x is already proven"}}"#,
        ),
    )
    .await;
    let dx = make_dx(&server.base_url, &kp);
    let res = dx.ensure_pqc_possession_proven().await.unwrap();
    assert!(res.already_proven);
    assert_eq!(server.tx_reads(), 0);
}

#[test]
fn a_proof_without_a_chain_id_is_refused_clearly() {
    let kp = keypair();
    let mut dx = make_dx("http://127.0.0.1:1", &kp);
    let proof = dx.proof_of_possession().unwrap();
    dx.chain_id = String::new();
    let err = dx
        .build_register_with_proof_of_possession(proof)
        .unwrap_err();
    assert!(err.to_string().contains("chain id is required"), "{err}");
}
