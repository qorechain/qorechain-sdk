//! `qor_getPQCKeyStatus` answer shapes: the node answers
//! `{"found":true,"account":{..,"public_key":"<base64>",..}}` for a registered
//! key, `{}` when there is none, and takes only a `qor1` address. These tests
//! pin the reader to those shapes, the `0x` input conversion, and the refusal
//! of unreadable answers. A tiny local mock serves the canned answers; no real
//! network access is used.

use std::convert::Infallible;
use std::sync::{Arc, Mutex};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response};
use hyper_util::rt::TokioIo;
use serde_json::Value;
use tokio::net::TcpListener;

use qorechain::accounts::derive_native_account;
use qorechain::address::{bech32_to_hex, hex_to_bech32};
use qorechain::pqc_dx::{clear_pqc_status_cache, fetch_pqc_status, PqcDx};
use qorechain::query::QorClient;
use qorechain::signbytes::SignBytesMode;
use qorechain::tx::{BroadcastMode, Coin, Fee};

const TEST_MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

#[derive(Debug, Clone)]
struct Recorded {
    path: String,
    body: String,
}

struct Mock {
    url: String,
    recorded: Arc<Mutex<Vec<Recorded>>>,
    _shutdown: tokio::sync::oneshot::Sender<()>,
}

impl Mock {
    /// Every request is answered with `body` verbatim.
    async fn start(body: String) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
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
                        let body = body.clone();
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                                let rec = rec.clone();
                                let body = body.clone();
                                async move {
                                    let path = req.uri().path().to_string();
                                    let bytes = req.into_body().collect().await.unwrap().to_bytes();
                                    rec.lock().unwrap().push(Recorded {
                                        path,
                                        body: String::from_utf8_lossy(&bytes).to_string(),
                                    });
                                    Ok::<_, Infallible>(Response::new(Full::new(Bytes::from(body))))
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
        Mock {
            url,
            recorded,
            _shutdown: tx,
        }
    }

    /// A JSON-RPC envelope whose `result` is `result`.
    async fn rpc(result: &str) -> Self {
        Self::start(format!(r#"{{"jsonrpc":"2.0","id":1,"result":{result}}}"#)).await
    }

    fn sent_params(&self) -> Vec<Value> {
        self.recorded
            .lock()
            .unwrap()
            .iter()
            .map(|r| serde_json::from_str::<Value>(&r.body).unwrap()["params"].clone())
            .collect()
    }

    fn paths(&self) -> Vec<String> {
        self.recorded
            .lock()
            .unwrap()
            .iter()
            .map(|r| r.path.clone())
            .collect()
    }
}

fn dx(qor_url: &str) -> PqcDx {
    let acc = derive_native_account(TEST_MNEMONIC, 0).unwrap();
    PqcDx {
        sender: acc.address.clone(),
        private_key: acc.private_key.clone(),
        public_key: acc.public_key.clone(),
        pqc_public_key: vec![7u8; 2592],
        pqc_secret_key: vec![9u8; 4896],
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
        rest_url: "http://127.0.0.1:0".into(),
        mode: BroadcastMode::Sync,
        qor: Some(QorClient::new(qor_url.to_string())),
        sign_bytes: SignBytesMode::Auto,
    }
}

const ADDR: &str = "qor16zaknu6paaazt073zswlrdppt0efc5prfajezj";

/// The registered answer, in the exact shape the node sends.
fn found_answer(key: &[u8]) -> String {
    format!(
        r#"{{"found":true,"account":{{"address":"{ADDR}","public_key":"{}","algorithm_id":1,"algorithm_name":"dilithium5","ecdsa_pubkey":"A5u9tC5ljKQayAevNV8lmHaPUmIYDGOapedwNY+DDB8w","key_type":"hybrid","created_at_height":11870182,"classical_key_source":"auth_account","possession_proven":true}}}}"#,
        BASE64.encode(key)
    )
}

#[tokio::test]
async fn reads_a_registered_key_in_the_found_account_shape() {
    let key: Vec<u8> = (0..2592u32).map(|i| (i % 251) as u8).collect();
    let m = Mock::rpc(&found_answer(&key)).await;
    let s = dx(&m.url).get_pqc_status(ADDR).await.unwrap();
    assert!(s.registered);
    assert_eq!(s.algorithm_id, Some(1));
    assert_eq!(s.pubkey.as_deref(), Some(key.as_slice()));
    assert_eq!(s.possession_proven, Some(true));
    assert_eq!(m.sent_params(), vec![serde_json::json!([ADDR])]);
}

#[tokio::test]
async fn a_base64_key_that_looks_like_hex_is_read_as_base64() {
    // "deadbeef" is valid base64 AND valid hex; this shape is base64.
    let m =
        Mock::rpc(r#"{"found":true,"account":{"public_key":"deadbeef","algorithm_id":1}}"#).await;
    let s = dx(&m.url).get_pqc_status(ADDR).await.unwrap();
    assert_eq!(s.pubkey, Some(BASE64.decode("deadbeef").unwrap()));
}

#[tokio::test]
async fn an_empty_object_is_not_registered() {
    let m = Mock::rpc("{}").await;
    let d = dx(&m.url);
    let s = d.get_pqc_status(ADDR).await.unwrap();
    assert!(!s.registered);
    assert_eq!(s.pubkey, None);
    assert!(!d.is_pqc_registered(ADDR).await.unwrap());
}

#[tokio::test]
async fn found_false_is_not_registered() {
    let m = Mock::rpc(r#"{"found":false}"#).await;
    let s = dx(&m.url).get_pqc_status(ADDR).await.unwrap();
    assert!(!s.registered);
}

#[tokio::test]
async fn a_0x_address_is_sent_as_qor1() {
    let hex = bech32_to_hex(ADDR).unwrap();
    assert_eq!(hex_to_bech32(&hex, "qor").unwrap(), ADDR);
    let m = Mock::rpc(&found_answer(&[1, 2, 3])).await;
    let d = dx(&m.url);
    assert!(d.get_pqc_status(&hex).await.unwrap().registered);
    let upper = format!("0X{}", hex[2..].to_uppercase());
    assert!(d.get_pqc_status(&upper).await.unwrap().registered);
    // The low-level client converts too.
    QorClient::new(m.url.clone())
        .get_pqc_key_status(&hex)
        .await
        .unwrap();
    assert_eq!(
        m.sent_params(),
        vec![
            serde_json::json!([ADDR]),
            serde_json::json!([ADDR]),
            serde_json::json!([ADDR])
        ]
    );
}

#[tokio::test]
async fn an_invalid_0x_address_is_an_error_and_sends_nothing() {
    let m = Mock::rpc("{}").await;
    assert!(dx(&m.url).get_pqc_status("0xzz").await.is_err());
    assert!(QorClient::new(m.url.clone())
        .get_pqc_key_status("0x12zz")
        .await
        .is_err());
    assert!(m.sent_params().is_empty());
}

#[tokio::test]
async fn unreadable_answers_are_errors_never_not_registered() {
    for result in [
        "null",
        "[]",
        r#""registered""#,
        "7",
        r#"{"found":"yes"}"#,
        r#"{"found":true}"#,
        r#"{"found":true,"account":null}"#,
        r#"{"found":true,"account":{"algorithm_id":1}}"#,
        r#"{"found":true,"account":{"public_key":""}}"#,
        r#"{"found":true,"account":{"public_key":"!!not base64!!"}}"#,
        r#"{"found":true,"account":{"public_key":7}}"#,
        r#"{"status":"ok"}"#,
    ] {
        let m = Mock::rpc(result).await;
        let err = dx(&m.url).get_pqc_status(ADDR).await;
        assert!(err.is_err(), "{result} must not be read: {err:?}");
        let msg = err.unwrap_err().to_string();
        assert!(msg.contains("cannot tell"), "{result}: {msg}");
    }
}

#[tokio::test]
async fn the_legacy_registered_flag_still_reads() {
    let m = Mock::rpc(r#"{"registered":true,"algorithm_id":1,"public_key":"0xdeadbeef"}"#).await;
    let s = dx(&m.url).get_pqc_status(ADDR).await.unwrap();
    assert!(s.registered);
    assert_eq!(s.pubkey, Some(vec![0xde, 0xad, 0xbe, 0xef]));
    let m = Mock::rpc(r#"{"registered":false}"#).await;
    assert!(!dx(&m.url).get_pqc_status(ADDR).await.unwrap().registered);
}

#[tokio::test]
async fn the_rest_reader_converts_a_0x_address() {
    clear_pqc_status_cache();
    let m = Mock::start(r#"{"found":false}"#.to_string()).await;
    let hex = bech32_to_hex(ADDR).unwrap();
    let s = fetch_pqc_status(&m.url, &hex).await.unwrap();
    assert!(!s.registered);
    assert_eq!(m.paths(), vec![format!("/qorechain/pqc/v1/account/{ADDR}")]);
}
