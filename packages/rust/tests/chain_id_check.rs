//! Client-side chain id check: the chain id a node reports must equal the one
//! the caller expects. Runs against a local mock of the node_info route; no real
//! network access is used.

use std::convert::Infallible;

use http_body_util::Full;
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response};
use hyper_util::rt::TokioIo;
use tokio::net::TcpListener;

use qorechain::client::ClientBuilder;
use qorechain::query::RestClient;
use qorechain::{
    accept_node_chain_id, check_chain_id, fetch_chain_id, preset_chain_id_for_rest_url, Error,
};

/// A mock node whose node_info reports `network`. Drops its task when dropped.
struct MockNode {
    base_url: String,
    _shutdown: tokio::sync::oneshot::Sender<()>,
}

impl MockNode {
    async fn start(network: &'static str) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base_url = format!("http://{}", listener.local_addr().unwrap());
        let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = &mut rx => break,
                    accepted = listener.accept() => {
                        let Ok((stream, _)) = accepted else { continue };
                        let io = TokioIo::new(stream);
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<hyper::body::Incoming>| async move {
                                let body = if req.uri().path()
                                    == "/cosmos/base/tendermint/v1beta1/node_info"
                                {
                                    format!(r#"{{"default_node_info":{{"network":"{network}"}}}}"#)
                                } else {
                                    "{}".to_string()
                                };
                                Ok::<_, Infallible>(Response::new(Full::new(Bytes::from(body))))
                            });
                            let _ = hyper::server::conn::http1::Builder::new()
                                .serve_connection(io, svc)
                                .await;
                        });
                    }
                }
            }
        });
        MockNode {
            base_url,
            _shutdown: tx,
        }
    }
}

#[tokio::test]
async fn fetch_chain_id_reads_node_info_network() {
    let node = MockNode::start("qorechain-diana").await;
    let rest = RestClient::new(node.base_url.clone());
    assert_eq!(fetch_chain_id(&rest).await.unwrap(), "qorechain-diana");
}

#[tokio::test]
async fn check_chain_id_passes_on_a_match() {
    let node = MockNode::start("qorechain-diana").await;
    let rest = RestClient::new(node.base_url.clone());
    check_chain_id(&rest, "qorechain-diana").await.unwrap();
}

#[tokio::test]
async fn check_chain_id_refuses_a_mismatch_with_a_typed_error() {
    let node = MockNode::start("other-chain").await;
    let rest = RestClient::new(node.base_url.clone());
    let err = check_chain_id(&rest, "qorechain-vladi").await.unwrap_err();
    match &err {
        Error::ChainIdMismatch { expected, reported } => {
            assert_eq!(expected, "qorechain-vladi");
            assert_eq!(reported, "other-chain");
        }
        other => panic!("expected ChainIdMismatch, got {other:?}"),
    }
    assert_eq!(
        err.to_string(),
        r#"node reports chain id "other-chain", client configured for "qorechain-vladi""#
    );
}

#[tokio::test]
async fn client_check_chain_id_uses_the_preset_chain_id() {
    let node = MockNode::start("qorechain-diana").await;
    let client = ClientBuilder::new()
        .network("testnet")
        .rest(node.base_url.clone())
        .build()
        .unwrap();
    client.check_chain_id().await.unwrap();

    let client = ClientBuilder::new()
        .network("mainnet")
        .rest(node.base_url.clone())
        .build()
        .unwrap();
    let err = client.check_chain_id().await.unwrap_err();
    assert!(matches!(
        err,
        Error::ChainIdMismatch { ref expected, ref reported }
            if expected == "qorechain-vladi" && reported == "qorechain-diana"
    ));
}

#[tokio::test]
async fn client_check_chain_id_honours_the_override() {
    let node = MockNode::start("my-local-chain").await;
    let client = ClientBuilder::new()
        .network("localnet")
        .rest(node.base_url.clone())
        .chain_id("my-local-chain")
        .build()
        .unwrap();
    client.check_chain_id().await.unwrap();

    let client = ClientBuilder::new()
        .network("localnet")
        .rest(node.base_url.clone())
        .build()
        .unwrap();
    assert!(matches!(
        client.check_chain_id().await.unwrap_err(),
        Error::ChainIdMismatch { .. }
    ));
}

#[test]
fn preset_rest_urls_map_to_their_chain_ids() {
    assert_eq!(
        preset_chain_id_for_rest_url("https://api.qore.host").as_deref(),
        Some("qorechain-vladi")
    );
    assert_eq!(
        preset_chain_id_for_rest_url("https://API.qore.host/").as_deref(),
        Some("qorechain-vladi")
    );
    assert_eq!(
        preset_chain_id_for_rest_url(" https://api-testnet.qore.host/ ").as_deref(),
        Some("qorechain-diana")
    );
    // Local and custom nodes are not pinned.
    assert_eq!(preset_chain_id_for_rest_url("http://localhost:1317"), None);
    assert_eq!(
        preset_chain_id_for_rest_url("https://my-node.example"),
        None
    );
    assert_eq!(preset_chain_id_for_rest_url(""), None);
}

#[test]
fn node_chain_id_is_accepted_only_if_it_matches_a_preset_url() {
    assert_eq!(
        accept_node_chain_id("https://api.qore.host", "qorechain-vladi").unwrap(),
        "qorechain-vladi"
    );
    let err = accept_node_chain_id("https://api.qore.host", "qorechain-diana").unwrap_err();
    assert!(matches!(
        err,
        Error::ChainIdMismatch { ref expected, ref reported }
            if expected == "qorechain-vladi" && reported == "qorechain-diana"
    ));
    assert!(matches!(
        accept_node_chain_id("https://api-testnet.qore.host", "x").unwrap_err(),
        Error::ChainIdMismatch { .. }
    ));
    // A custom node keeps the old behaviour: its answer is adopted.
    assert_eq!(
        accept_node_chain_id("http://127.0.0.1:1317", "anything").unwrap(),
        "anything"
    );
}
