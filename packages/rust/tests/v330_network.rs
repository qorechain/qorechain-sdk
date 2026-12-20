//! Chain v3.3.0 client support against a local mock node: height-range search,
//! riding through an upgrade pause while waiting for a transaction, and the
//! EVM gas cap answer of `eth_estimateGas`. No network access.

use std::collections::HashMap;
use std::convert::Infallible;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use tokio::net::TcpListener;

use qorechain::tx::{
    broadcast_and_wait, height_range_query, search_txs, search_txs_by_height_range,
    search_txs_in_height_windows, tx_hash_of, wait_for_tx, WaitOptions,
};
use qorechain::{
    AiClient, PreflightTx, KIND_EVM_GAS_CAP_EXCEEDED, KIND_SEARCH_TOO_MANY_MATCHES,
    KIND_TX_INCLUSION_TIMEOUT,
};

/// One request as the mock saw it.
#[derive(Debug, Clone)]
struct Seen {
    method: String,
    path: String,
    query: HashMap<String, String>,
    body: String,
}

type Handler = Arc<dyn Fn(&Seen, usize) -> (u16, String) + Send + Sync>;

/// A mock node: `handler(request, n)` answers the n-th request (0-based).
struct Mock {
    url: String,
    seen: Arc<Mutex<Vec<Seen>>>,
}

impl Mock {
    async fn start(handler: Handler) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let seen: Arc<Mutex<Vec<Seen>>> = Arc::default();
        let seen_c = seen.clone();
        tokio::spawn(async move {
            loop {
                let Ok((stream, _)) = listener.accept().await else {
                    continue;
                };
                let (handler, seen) = (handler.clone(), seen_c.clone());
                tokio::spawn(async move {
                    let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                        let (handler, seen) = (handler.clone(), seen.clone());
                        async move {
                            let method = req.method().to_string();
                            let path = req.uri().path().to_string();
                            let query: HashMap<String, String> = req
                                .uri()
                                .query()
                                .map(|q| {
                                    reqwest::Url::parse(&format!("http://x/?{q}"))
                                        .unwrap()
                                        .query_pairs()
                                        .into_owned()
                                        .collect()
                                })
                                .unwrap_or_default();
                            let body = String::from_utf8(
                                req.into_body().collect().await.unwrap().to_bytes().to_vec(),
                            )
                            .unwrap();
                            let s = Seen {
                                method,
                                path,
                                query,
                                body,
                            };
                            let n = {
                                let mut g = seen.lock().unwrap();
                                g.push(s.clone());
                                g.len() - 1
                            };
                            let (status, body) = handler(&s, n);
                            Ok::<_, Infallible>(
                                Response::builder()
                                    .status(StatusCode::from_u16(status).unwrap())
                                    .body(Full::new(Bytes::from(body)))
                                    .unwrap(),
                            )
                        }
                    });
                    let _ = hyper::server::conn::http1::Builder::new()
                        .serve_connection(TokioIo::new(stream), svc)
                        .await;
                });
            }
        });
        Mock { url, seen }
    }

    fn seen(&self) -> Vec<Seen> {
        self.seen.lock().unwrap().clone()
    }
}

const TOO_MANY: &str = r#"{"code":2,"message":"the query matches too many results: more than 100000 transactions; narrow it (for example with a height range)","details":[]}"#;

fn wait(ms: u64) -> WaitOptions {
    WaitOptions {
        timeout: Some(Duration::from_millis(ms)),
        poll: Some(Duration::from_millis(10)),
    }
}

// ----------------------------------------------------------------- search

#[test]
fn height_range_query_appends_the_bounds() {
    assert_eq!(
        height_range_query("message.sender='qor1a'", 10, 20),
        "message.sender='qor1a' AND tx.height>=10 AND tx.height<=20"
    );
    assert_eq!(
        height_range_query("", 1, 1),
        "tx.height>=1 AND tx.height<=1"
    );
}

#[tokio::test]
async fn a_too_broad_search_is_typed() {
    let m = Mock::start(Arc::new(|_, _| (500, TOO_MANY.into()))).await;
    let err = search_txs(&m.url, &["message.sender=qor1a"], 1, 10)
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_SEARCH_TOO_MANY_MATCHES), "{err}");
    assert!(err.to_string().contains("height range"), "{err}");
    assert!(qorechain::is_search_too_many_matches(&err));
}

#[tokio::test]
async fn height_range_search_sends_the_range_oldest_first() {
    let m = Mock::start(Arc::new(|_, _| {
        (
            200,
            r#"{"tx_responses":[{"txhash":"A","height":"12","code":0}],"total":"1"}"#.into(),
        )
    }))
    .await;
    let r = search_txs_by_height_range(&m.url, &["message.sender=qor1a"], 10, 20, 2, 50)
        .await
        .unwrap();
    assert_eq!(r.txs[0].tx_hash, "A");
    let s = &m.seen()[0];
    assert_eq!(s.path, "/cosmos/tx/v1beta1/txs");
    assert_eq!(
        s.query["query"],
        "message.sender='qor1a' AND tx.height>=10 AND tx.height<=20"
    );
    assert_eq!(s.query["order_by"], "ORDER_BY_ASC");
    assert_eq!(
        (s.query["page"].as_str(), s.query["limit"].as_str()),
        ("2", "50")
    );
    assert!(search_txs_by_height_range(&m.url, &["a=b"], 21, 20, 1, 10)
        .await
        .is_err());
}

/// The heights a query asks for.
fn range_of(q: &str) -> (u64, u64) {
    let num = |key: &str| -> u64 {
        let at = q.find(key).unwrap() + key.len();
        q[at..]
            .chars()
            .take_while(char::is_ascii_digit)
            .collect::<String>()
            .parse()
            .unwrap()
    };
    (num("tx.height>="), num("tx.height<="))
}

#[tokio::test]
async fn windows_walk_the_span_halving_refused_windows() {
    // One tx per height, 150 txs at height 7 (two pages); a node that refuses
    // any range wider than 4 blocks.
    let m = Mock::start(Arc::new(|s: &Seen, _| {
        let (from, to) = range_of(&s.query["query"]);
        if to - from + 1 > 4 {
            return (500, TOO_MANY.into());
        }
        let mut all = Vec::new();
        for h in from..=to {
            let n = if h == 7 { 150 } else { 1 };
            for i in 0..n {
                all.push(serde_json::json!({"txhash": format!("H{h}-{i}"), "height": h.to_string(), "code": 0}));
            }
        }
        let page: usize = s.query["page"].parse().unwrap();
        let limit: usize = s.query["limit"].parse().unwrap();
        let chunk: Vec<_> = all.iter().skip((page - 1) * limit).take(limit).cloned().collect();
        (
            200,
            serde_json::json!({"tx_responses": chunk, "total": all.len().to_string()}).to_string(),
        )
    }))
    .await;
    let txs = search_txs_in_height_windows(&m.url, &["message.sender=qor1a"], 1, 25, Some(10))
        .await
        .unwrap();
    assert_eq!(txs.len(), 24 + 150);
    let heights: Vec<i64> = txs.iter().map(|t| t.height).collect();
    assert!(heights.windows(2).all(|w| w[0] <= w[1]), "oldest first");
    assert_eq!(heights[0], 1);
    assert_eq!(*heights.last().unwrap(), 25);

    // A single block still refused: the refusal comes back.
    let m = Mock::start(Arc::new(|_, _| (500, TOO_MANY.into()))).await;
    let err = search_txs_in_height_windows(&m.url, &["a=b"], 1, 3, Some(2))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_SEARCH_TOO_MANY_MATCHES));
}

// ----------------------------------------------------- upgrade ride-through

fn included(hash: &str) -> String {
    serde_json::json!({"tx_response": {"txhash": hash, "height": "4881501", "code": 0}}).to_string()
}

#[tokio::test]
async fn waiting_rides_through_a_node_pause() {
    // 502 / 503 / an unreadable body while the node is paused, then the tx.
    let m = Mock::start(Arc::new(|s: &Seen, n| match n {
        0 => (502, "bad gateway".into()),
        1 => (503, "<html>unavailable</html>".into()),
        2 => (200, "<html>maintenance</html>".into()),
        3 => (404, r#"{"code":5,"message":"tx not found"}"#.into()),
        _ => (200, included(s.path.rsplit('/').next().unwrap())),
    }))
    .await;
    let r = wait_for_tx(&m.url, "ABC", wait(5_000)).await.unwrap();
    assert_eq!(r.height, 4_881_501);
    assert_eq!(m.seen().len(), 5);
}

#[tokio::test]
async fn an_unreachable_node_times_out_with_the_hash() {
    let err = wait_for_tx("http://127.0.0.1:1", "DEADBEEF", wait(150))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_TX_INCLUSION_TIMEOUT), "{err}");
    assert_eq!(err.tx_hash(), Some("DEADBEEF"));
    let text = err.to_string();
    assert!(
        text.contains("DEADBEEF") && text.contains("do not send"),
        "{text}"
    );
}

#[tokio::test]
async fn a_lost_broadcast_answer_is_polled_never_resent() {
    let tx = b"signed tx bytes".to_vec();
    let hash = tx_hash_of(&tx);
    assert_eq!(hash, hex::encode_upper(qorechain::sha256(&tx)));
    let h = hash.clone();
    let m = Mock::start(Arc::new(move |s: &Seen, _| {
        if s.method == "POST" {
            return (504, "gateway timeout".into());
        }
        if s.path.ends_with(&h) {
            return (200, included(&h));
        }
        (404, "{}".into())
    }))
    .await;
    let r = broadcast_and_wait(&m.url, &tx, wait(5_000)).await.unwrap();
    assert_eq!(r.tx_hash, hash);
    let posts = m.seen().iter().filter(|s| s.method == "POST").count();
    assert_eq!(posts, 1, "sent exactly once");
}

#[tokio::test]
async fn already_in_mempool_is_polled() {
    let tx = b"tx".to_vec();
    let hash = tx_hash_of(&tx);
    let h = hash.clone();
    let m = Mock::start(Arc::new(move |s: &Seen, n| {
        if s.method == "POST" {
            return (
                200,
                serde_json::json!({"tx_response": {"txhash": h, "code": 19, "codespace": "sdk", "raw_log": "tx already in mempool"}}).to_string(),
            );
        }
        if n < 3 {
            return (500, "node restarting".into());
        }
        (200, included(&h))
    }))
    .await;
    let r = broadcast_and_wait(&m.url, &tx, wait(5_000)).await.unwrap();
    assert_eq!(r.tx_hash, hash);
    assert_eq!(m.seen().iter().filter(|s| s.method == "POST").count(), 1);
}

#[tokio::test]
async fn a_check_tx_refusal_fails_fast_and_an_unknown_send_times_out_with_the_hash() {
    let m = Mock::start(Arc::new(|s: &Seen, _| {
        if s.method == "POST" {
            return (
                200,
                r#"{"tx_response":{"txhash":"X","code":5,"codespace":"sdk","raw_log":"insufficient funds"}}"#.into(),
            );
        }
        (404, "{}".into())
    }))
    .await;
    let err = broadcast_and_wait(&m.url, b"t", wait(2_000))
        .await
        .unwrap_err();
    assert!(err.to_string().contains("insufficient funds"), "{err}");
    assert!(m.seen().iter().all(|s| s.method == "POST"));

    let tx = b"never seen".to_vec();
    let err = broadcast_and_wait("http://127.0.0.1:1", &tx, wait(150))
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_TX_INCLUSION_TIMEOUT));
    assert_eq!(err.tx_hash(), Some(tx_hash_of(&tx).as_str()));
    assert!(err.to_string().contains("may or may not"), "{err}");
}

// ------------------------------------------------------------- EVM gas cap

#[tokio::test]
async fn estimate_gas_above_the_cap_is_typed() {
    let m = Mock::start(Arc::new(|s: &Seen, _| {
        let req: serde_json::Value = serde_json::from_str(&s.body).unwrap();
        assert_eq!(req["method"], "eth_estimateGas");
        (
            200,
            serde_json::json!({"jsonrpc": "2.0", "id": req["id"], "error": {"code": -32000, "message": "gas required exceeds allowance (16777216)"}}).to_string(),
        )
    }))
    .await;
    let err = AiClient::new(m.url.clone())
        .simulate_with_risk_score(PreflightTx {
            from: "0x0000000000000000000000000000000000000001".into(),
            to: "0x0000000000000000000000000000000000000002".into(),
            data: vec![1],
            value: "0".into(),
        })
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_EVM_GAS_CAP_EXCEEDED), "{err}");
    assert!(err.to_string().contains("16,777,216"), "{err}");
    assert!(qorechain::is_evm_gas_cap_exceeded(&err));

    // Other errors pass through unchanged.
    let other = qorechain::Error::JsonRpc {
        code: -32000,
        message: "execution reverted".into(),
    };
    assert!(matches!(
        qorechain::classify_evm_estimate_error(other),
        qorechain::Error::JsonRpc { .. }
    ));
}

// ------------------------------------------------------ simulate refusals

#[tokio::test]
async fn simulate_refusals_come_back_typed() {
    for (body, cs, code) in [
        (
            r#"{"code":2,"message":"failed to execute message; message index: 0: proof rejected: codespace: pqc code: 231","details":[]}"#,
            "pqc",
            231u32,
        ),
        (
            r#"{"code":2,"message":"Query failed with (6): rpc error: code = Unknown desc = PQC account already registered","details":[]}"#,
            "pqc",
            7,
        ),
        (
            r#"{"code":2,"message":"rpc error: code = Unknown desc = PQC proof of possession does not verify: the key of qor1a is already proven: invalid request","details":[]}"#,
            "pqc",
            231,
        ),
    ] {
        let m = Mock::start(Arc::new(move |_, _| (500, body.to_string()))).await;
        let err = qorechain::tx::estimate_gas(&m.url, b"tx")
            .await
            .unwrap_err();
        match &err {
            qorechain::Error::Tx(e) => {
                assert_eq!((e.codespace.as_str(), e.code), (cs, code), "{body}")
            }
            other => panic!("{other:?}"),
        }
    }
    let m = Mock::start(Arc::new(|_, _| {
        (
            500,
            r#"{"code":2,"message":"rpc error: code = Unknown desc = the key of qor1a is already proven"}"#.into(),
        )
    }))
    .await;
    let err = qorechain::tx::estimate_gas(&m.url, b"tx")
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some("pqc_possession_already_proven"), "{err}");
}
