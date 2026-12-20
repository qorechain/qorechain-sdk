//! The multi-signer builders compare each signer's key with its registered key.
//!
//! A tiny hyper mock serves the REST account route
//! (`/qorechain/pqc/v1/account/{addr}`) from an address -> key map and counts
//! the reads. No real network access.

use std::collections::HashMap;
use std::convert::Infallible;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use cosmrs::proto::cosmos::bank::v1beta1::MsgSend;
use cosmrs::proto::cosmos::base::v1beta1::Coin as ProtoCoin;
use cosmrs::proto::traits::Message;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use tokio::net::TcpListener;

use qorechain::accounts::{derive_native_account, Secp256k1Account};
use qorechain::pqc::{pqc_keypair_from_seed, PqcKeypair};
use qorechain::signbytes::SignBytesVersion;
use qorechain::tx::{
    build_multi_signer_hybrid_tx, build_multi_signer_hybrid_tx_checked,
    check_multi_signer_registered_keys, BuildMultiSignerHybridTxParams, Coin, Fee, HybridSigner,
    Message as TxMessage, MultiSignerRegisteredKey,
};
use qorechain::Error;

/// Public test mnemonic only (BIP-39 test vector); never a real secret.
const TEST_MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

struct Mock {
    url: String,
    reads: Arc<AtomicUsize>,
    _shutdown: tokio::sync::oneshot::Sender<()>,
}

/// `registered`: address -> key; `None` makes every read answer HTTP 500.
async fn mock(registered: Option<HashMap<String, Vec<u8>>>) -> Mock {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let reads = Arc::new(AtomicUsize::new(0));
    let registered = Arc::new(registered);
    let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
    let counter = reads.clone();
    tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = &mut rx => break,
                accepted = listener.accept() => {
                    let Ok((stream, _)) = accepted else { continue };
                    let (counter, registered) = (counter.clone(), registered.clone());
                    tokio::spawn(async move {
                        let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                            let (counter, registered) = (counter.clone(), registered.clone());
                            async move {
                                let path = req.uri().path().to_string();
                                let _ = req.into_body().collect().await;
                                let mut resp = Response::new(Full::new(Bytes::new()));
                                if path == "/qorechain/pqc/v1/protocol_features" {
                                    // The network verifies the v2 sign-bytes form.
                                    *resp.body_mut() = Full::new(Bytes::from(
                                        r#"{"features":[{"name":"pqc-sign-bytes-v2","enabled":true,"known":true}],"height":"9"}"#,
                                    ));
                                    return Ok::<_, Infallible>(resp);
                                }
                                let Some(addr) = path.strip_prefix("/qorechain/pqc/v1/account/") else {
                                    *resp.status_mut() = StatusCode::NOT_FOUND;
                                    return Ok::<_, Infallible>(resp);
                                };
                                counter.fetch_add(1, Ordering::SeqCst);
                                let body = match registered.as_ref() {
                                    None => {
                                        *resp.status_mut() = StatusCode::INTERNAL_SERVER_ERROR;
                                        "{}".to_string()
                                    }
                                    Some(map) => match map.get(addr) {
                                        Some(k) => format!(
                                            r#"{{"found":true,"account":{{"public_key":"{}"}}}}"#,
                                            BASE64.encode(k)
                                        ),
                                        None => r#"{"found":false,"account":null}"#.to_string(),
                                    },
                                };
                                *resp.body_mut() = Full::new(Bytes::from(body));
                                Ok(resp)
                            }
                        });
                        let _ = hyper::server::conn::http1::Builder::new()
                            .serve_connection(TokioIo::new(stream), svc)
                            .await;
                    });
                }
            }
        }
    });
    Mock {
        url,
        reads,
        _shutdown: tx,
    }
}

fn accounts() -> Vec<Secp256k1Account> {
    (0..3)
        .map(|i| derive_native_account(TEST_MNEMONIC, i).unwrap())
        .collect()
}

fn k(seed: u8) -> PqcKeypair {
    pqc_keypair_from_seed(&[seed; 32])
}

fn params(
    accs: &[Secp256k1Account],
    keys: &[Option<PqcKeypair>],
) -> BuildMultiSignerHybridTxParams {
    BuildMultiSignerHybridTxParams {
        signers: accs
            .iter()
            .zip(keys)
            .enumerate()
            .map(|(i, (a, k))| HybridSigner {
                private_key: a.private_key.clone(),
                public_key: a.public_key.clone(),
                account_number: i as u64,
                sequence: i as u64,
                pqc_keypair: k.clone(),
            })
            .collect(),
        messages: accs
            .iter()
            .map(|a| TxMessage {
                type_url: "/cosmos.bank.v1beta1.MsgSend".into(),
                value: MsgSend {
                    from_address: a.address.clone(),
                    to_address: a.address.clone(),
                    amount: vec![ProtoCoin {
                        denom: "uqor".into(),
                        amount: "1".into(),
                    }],
                }
                .encode_to_vec(),
            })
            .collect(),
        fee: Fee {
            amount: vec![Coin {
                denom: "uqor".into(),
                amount: "5000".into(),
            }],
            gas: "400000".into(),
            granter: String::new(),
            payer: String::new(),
        },
        chain_id: "qorechain-diana".into(),
        memo: String::new(),
        timeout_height: 0,
        sign_bytes_version: Some(SignBytesVersion::V2),
        allow_keyless_signers: false,
    }
}

fn registry(accs: &[Secp256k1Account], keys: &[Option<PqcKeypair>]) -> HashMap<String, Vec<u8>> {
    accs.iter()
        .zip(keys)
        .filter_map(|(a, k)| {
            k.as_ref()
                .map(|k| (a.address.clone(), k.public_key.clone()))
        })
        .collect()
}

fn addrs(accs: &[Secp256k1Account]) -> Vec<String> {
    accs.iter().map(|a| a.address.clone()).collect()
}

fn refused(err: Error, want: &str, address: &str) {
    let msg = err.to_string();
    assert!(msg.contains(want), "{msg}");
    assert!(msg.contains(address), "{msg}");
}

#[tokio::test]
async fn matching_registered_keys_pass() {
    let accs = accounts();
    let keys = vec![Some(k(1)), Some(k(1)), Some(k(1))];
    let m = mock(Some(registry(&accs, &keys))).await;
    let built = build_multi_signer_hybrid_tx_checked(
        params(&accs, &keys),
        &format!("{}/", m.url),
        &addrs(&accs),
    )
    .await
    .unwrap();
    assert_eq!(built.pqc_signatures.len(), 1);
    assert_eq!(m.reads.load(Ordering::SeqCst), 3);

    // A keyless signer with nothing registered passes when keyless signers are allowed.
    let keys = vec![Some(k(1)), None];
    let m = mock(Some(registry(&accs[..2], &keys))).await;
    let mut p = params(&accs[..2], &keys);
    p.allow_keyless_signers = true;
    build_multi_signer_hybrid_tx_checked(p, &m.url, &addrs(&accs[..2]))
        .await
        .unwrap();
}

#[tokio::test]
async fn supplied_key_differs_from_registered() {
    let accs = accounts();
    let m = mock(Some(registry(&accs[..2], &[Some(k(1)), Some(k(1))]))).await;
    let err = build_multi_signer_hybrid_tx_checked(
        params(&accs[..2], &[Some(k(1)), Some(k(2))]),
        &m.url,
        &addrs(&accs[..2]),
    )
    .await
    .unwrap_err();
    refused(err, "differs from the key registered", &accs[1].address);
}

#[tokio::test]
async fn supplied_key_with_nothing_registered() {
    let accs = accounts();
    let m = mock(Some(registry(&accs[..2], &[Some(k(1)), None]))).await;
    let err = build_multi_signer_hybrid_tx_checked(
        params(&accs[..2], &[Some(k(1)), Some(k(2))]),
        &m.url,
        &addrs(&accs[..2]),
    )
    .await
    .unwrap_err();
    refused(err, "has no registered post-quantum key", &accs[1].address);
}

#[tokio::test]
async fn no_supplied_key_but_one_registered() {
    let accs = accounts();
    let m = mock(Some(registry(&accs[..2], &[Some(k(1)), Some(k(2))]))).await;
    let mut p = params(&accs[..2], &[Some(k(1)), None]);
    p.allow_keyless_signers = true;
    let err = build_multi_signer_hybrid_tx_checked(p, &m.url, &addrs(&accs[..2]))
        .await
        .unwrap_err();
    refused(err, "has a registered post-quantum key", &accs[1].address);
}

#[tokio::test]
async fn the_plain_builder_skips_the_check() {
    let accs = accounts();
    // Registered keys that would be refused; the plain builder reads nothing.
    let built =
        build_multi_signer_hybrid_tx(params(&accs[..2], &[Some(k(1)), Some(k(1))])).unwrap();
    assert_eq!(built.pqc_signatures.len(), 1);
    // Two distinct keys: refused before signing (one post-quantum signature
    // per transaction from chain v3.3.0).
    let err =
        build_multi_signer_hybrid_tx(params(&accs[..2], &[Some(k(1)), Some(k(2))])).unwrap_err();
    assert_eq!(
        err.kind(),
        Some(qorechain::KIND_PQC_SINGLE_HYBRID_EXTENSION)
    );
}

#[tokio::test]
async fn distributed_check() {
    let accs = accounts();
    let m = mock(Some(registry(&accs[..2], &[Some(k(1)), Some(k(2))]))).await;
    let ok = vec![
        MultiSignerRegisteredKey {
            address: accs[0].address.clone(),
            pqc_public_key: Some(k(1).public_key),
        },
        MultiSignerRegisteredKey {
            address: accs[1].address.clone(),
            pqc_public_key: Some(k(2).public_key),
        },
    ];
    check_multi_signer_registered_keys(&m.url, &ok)
        .await
        .unwrap();
    let bad = vec![
        ok[0].clone(),
        MultiSignerRegisteredKey {
            address: accs[1].address.clone(),
            pqc_public_key: Some(k(1).public_key),
        },
    ];
    let err = check_multi_signer_registered_keys(&m.url, &bad)
        .await
        .unwrap_err();
    refused(err, "differs", &accs[1].address);
}

#[tokio::test]
async fn unreadable_registration_is_an_error() {
    let accs = accounts();
    let m = mock(None).await;
    let err = check_multi_signer_registered_keys(
        &m.url,
        &[MultiSignerRegisteredKey {
            address: accs[0].address.clone(),
            pqc_public_key: Some(k(1).public_key),
        }],
    )
    .await
    .unwrap_err();
    refused(
        err,
        "cannot read the registered post-quantum key of",
        &accs[0].address,
    );
}

#[tokio::test]
async fn the_checked_builder_resolves_the_sign_bytes_form_from_the_network() {
    // No explicit version on a chain whose form depends on an upgrade: the
    // checked builder has the REST URL, so it asks the network (as the
    // TypeScript SDK does) instead of refusing.
    let accs = accounts();
    let keys = vec![Some(k(1)), Some(k(1))];
    let m = mock(Some(registry(&accs[..2], &keys))).await;
    let mut p = params(&accs[..2], &keys);
    p.sign_bytes_version = None;
    let built = build_multi_signer_hybrid_tx_checked(p, &m.url, &addrs(&accs[..2]))
        .await
        .unwrap();
    assert_eq!(built.sign_bytes_version, SignBytesVersion::V2);

    // The plain builder has no REST URL: an error, never a panic.
    let mut p = params(&accs[..2], &keys);
    p.sign_bytes_version = None;
    assert!(build_multi_signer_hybrid_tx(p).is_err());
}
