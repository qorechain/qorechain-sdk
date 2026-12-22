//! The two official ML-DSA-87 derivation rules (phrase rule, path rule), the
//! legacy key and the resolver.
//!
//! - Every key of every case in the shared vector file
//!   `test-vectors/pqc-derivation-rules.json` (read at run time, not copied) is
//!   reproduced from its seed and through `derive_pqc_key_by_rule`, for every
//!   address input.
//! - The published spec literals are hard-coded too.
//! - The resolver runs against a tiny local mock REST server (no real network).

use std::collections::HashMap;
use std::convert::Infallible;
use std::sync::{Arc, Mutex};

use base64::Engine as _;
use http_body_util::Full;
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::net::TcpListener;

use qorechain::authenticator::{derive_pqc_canonical, derive_pqc_legacy, derive_pqc_raw_spelling};
use qorechain::pqc::pqc_keypair_from_seed;
use qorechain::pqc_rules::{
    derive_pqc_key_by_rule, derive_pqc_next_rotation, derive_pqc_path_rule,
    derive_pqc_path_rule_from_node_key, derive_pqc_phrase_rule, fetch_registered_pqc_public_key,
    next_pqc_key_rotation, pqc_key_search_order, pqc_path_rule_hd_path, pqc_path_rule_node_key,
    resolve_pqc_key, resolve_pqc_key_offline, PqcAccountIndexMismatchError,
    PqcGenerationExhaustedError, PqcKeyNotFoundError, PqcKeyNotFoundReason, PqcKeyRule,
    PqcKeyRuleMatch, ResolvePqcKeyOptions, PQC_MAX_GENERATION, PQC_PATH_RULE_BRANCH,
};
use qorechain::{
    Error, RestClient, KIND_PQC_ACCOUNT_INDEX_MISMATCH, KIND_PQC_GENERATION_EXHAUSTED,
    KIND_PQC_KEY_NOT_FOUND,
};

// ---------------------------------------------------------------------------
// Vectors
// ---------------------------------------------------------------------------

fn vectors() -> Value {
    let path = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../test-vectors/pqc-derivation-rules.json"
    );
    serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap()
}

fn case(name: &str) -> Value {
    vectors()["cases"]
        .as_array()
        .unwrap()
        .iter()
        .find(|c| c["name"] == name)
        .unwrap_or_else(|| panic!("no case {name}"))
        .clone()
}

fn s(v: &Value, k: &str) -> String {
    v[k].as_str()
        .unwrap_or_else(|| panic!("missing string {k}"))
        .to_string()
}

fn sha256_hex(b: &[u8]) -> String {
    hex::encode(Sha256::digest(b))
}

fn rule_of(name: &str) -> PqcKeyRule {
    name.parse().unwrap()
}

fn spec() -> (String, String) {
    let c = case("spec-24-word");
    (s(&c, "address"), s(&c, "phrase"))
}

fn m(rule: PqcKeyRule, generation: u32) -> PqcKeyRuleMatch {
    PqcKeyRuleMatch::new(rule, generation)
}

fn not_found(err: &Error) -> PqcKeyNotFoundError {
    assert_eq!(err.kind(), Some(KIND_PQC_KEY_NOT_FOUND), "{err}");
    PqcKeyNotFoundError::from_error(err).expect("a not-found error")
}

#[test]
fn rule2_generation_0_and_1_match_the_published_values() {
    let (address, phrase) = spec();
    let n0 = derive_pqc_path_rule(&address, &phrase, 0, 0).unwrap();
    assert_eq!(
        hex::encode(&n0.public_key[..16]),
        "cca02668df442156df6aefdc861adec2"
    );
    assert_eq!(
        sha256_hex(&n0.public_key),
        "6e3abda4323844c217a63c7a3893aa8e9ab3227b7c4bd32ef208cdd08599c722"
    );
    let n1 = derive_pqc_path_rule(&address, &phrase, 0, 1).unwrap();
    assert_eq!(
        hex::encode(&n1.public_key[..16]),
        "7966f79915e00c211cab80039c4b622c"
    );
    assert_eq!(
        sha256_hex(&n1.public_key),
        "0d68838756ea98e46a8f770d36b7a052836846325de131c2b12a5cee2896e102"
    );
}

#[test]
fn rule1_generation_0_is_the_existing_derive_pqc_canonical_vector() {
    let c = case("sdk-12-word");
    let (address, phrase) = (s(&c, "address"), s(&c, "phrase"));
    let kp = derive_pqc_phrase_rule(&address, &phrase, 0).unwrap();
    assert_eq!(
        sha256_hex(&kp.public_key),
        "3d7bd2b98be09288b43a2fa18049789782d35c408f93099724417249707d1585"
    );
    assert_eq!(
        kp.public_key,
        derive_pqc_canonical(&address, &phrase).unwrap().public_key
    );
}

#[test]
fn the_path_rule_node_is_on_the_20561_branch() {
    assert_eq!(PQC_PATH_RULE_BRANCH, 20561);
    assert_eq!(pqc_path_rule_hd_path(0).unwrap(), "m/44'/118'/0'/20561'/0'");
    assert_eq!(pqc_path_rule_hd_path(7).unwrap(), "m/44'/118'/0'/20561'/7'");
    assert!(pqc_path_rule_hd_path(0x8000_0000).is_err());
    assert_eq!(
        vectors()["pathRuleHdPath"],
        "m/44'/118'/0'/20561'/{accountIndex}'"
    );
}

#[test]
fn shared_vector_file_every_key_every_address_input() {
    let v = vectors();
    assert_eq!(v["maxGeneration"], json!(PQC_MAX_GENERATION));
    let mut checked = 0;
    for c in v["cases"].as_array().unwrap() {
        let phrase = s(c, "phrase");
        let index = c["accountIndex"].as_u64().unwrap() as u32;
        let inputs: Vec<String> = c["addressInputs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| x.as_str().unwrap().to_string())
            .collect();
        assert!(!inputs.is_empty());
        for k in c["keys"].as_array().unwrap() {
            let label = format!(
                "{} {} {}",
                s(c, "name"),
                s(k, "rule"),
                k["generation"].as_u64().unwrap()
            );
            let seed: [u8; 32] = hex::decode(s(k, "seed")).unwrap().try_into().unwrap();
            let from_seed = pqc_keypair_from_seed(&seed);
            assert_eq!(
                hex::encode(&from_seed.public_key[..16]),
                s(k, "publicKeyPrefix"),
                "{label}"
            );
            assert_eq!(
                sha256_hex(&from_seed.public_key),
                s(k, "publicKeySha256"),
                "{label}"
            );
            let km = m(
                rule_of(&s(k, "rule")),
                k["generation"].as_u64().unwrap() as u32,
            );
            for input in &inputs {
                let kp = derive_pqc_key_by_rule(input, &phrase, km, index).unwrap();
                assert_eq!(
                    sha256_hex(&kp.public_key),
                    s(k, "publicKeySha256"),
                    "{label} via {input}"
                );
                assert_eq!(kp.public_key, from_seed.public_key, "{label} via {input}");
            }
            checked += 1;
        }
    }
    assert!(checked >= 20, "only {checked} keys checked");
}

#[test]
fn the_path_rule_from_the_node_key_equals_the_path_rule_from_the_phrase() {
    let (address, phrase) = spec();
    let node = pqc_path_rule_node_key(&phrase, 0).unwrap();
    assert_eq!(
        derive_pqc_path_rule_from_node_key(&address, &node, 1)
            .unwrap()
            .public_key,
        derive_pqc_path_rule(&address, &phrase, 0, 1)
            .unwrap()
            .public_key
    );
}

#[test]
fn phrase_and_path_rules_use_the_canonical_phrase_legacy_the_phrase_as_given() {
    let (address, phrase) = spec();
    let typed = format!("  {} ", phrase.to_uppercase().replace(' ', "   "));
    assert_eq!(
        derive_pqc_phrase_rule(&address, &typed, 3)
            .unwrap()
            .public_key,
        derive_pqc_phrase_rule(&address, &phrase, 3)
            .unwrap()
            .public_key
    );
    assert_eq!(
        derive_pqc_path_rule(&address, &typed, 0, 2)
            .unwrap()
            .public_key,
        derive_pqc_path_rule(&address, &phrase, 0, 2)
            .unwrap()
            .public_key
    );
    assert_eq!(
        derive_pqc_key_by_rule(&address, &typed, m(PqcKeyRule::Legacy, 0), 0)
            .unwrap()
            .public_key,
        derive_pqc_legacy(&typed).public_key
    );
}

#[test]
fn refuses_a_generation_outside_0_to_32_and_a_bad_phrase() {
    let (address, phrase) = spec();
    assert!(matches!(
        derive_pqc_phrase_rule(&address, &phrase, 33),
        Err(Error::InvalidInput(e)) if e.contains("generation")
    ));
    assert!(matches!(
        derive_pqc_path_rule(&address, &phrase, 0, 33),
        Err(Error::InvalidInput(e)) if e.contains("generation")
    ));
    assert!(derive_pqc_key_by_rule(&address, &phrase, m(PqcKeyRule::Legacy, 1), 0).is_err());
    assert!(matches!(
        derive_pqc_path_rule(&address, "abandon abandon abandon", 0, 0),
        Err(Error::InvalidMnemonic)
    ));
    assert!(matches!(
        derive_pqc_path_rule_from_node_key(&address, &[0u8; 31], 0),
        Err(Error::InvalidInput(e)) if e.contains("32 bytes")
    ));
    assert!(derive_pqc_path_rule(&address, &phrase, 0x8000_0000, 0).is_err());
    assert!("bogus".parse::<PqcKeyRule>().is_err());
}

#[test]
fn search_order_is_phrase_0_to_32_path_0_to_32_legacy_raw_spelling() {
    let order = pqc_key_search_order();
    assert_eq!(order.len(), 3 * (PQC_MAX_GENERATION as usize + 1) + 1);
    assert_eq!(order.len(), 100);
    assert_eq!(order[0], m(PqcKeyRule::Phrase, 0));
    assert_eq!(order[32], m(PqcKeyRule::Phrase, 32));
    assert_eq!(order[33], m(PqcKeyRule::Path, 0));
    assert_eq!(order[65], m(PqcKeyRule::Path, 32));
    assert_eq!(order[66], m(PqcKeyRule::Legacy, 0));
    assert_eq!(order[67], m(PqcKeyRule::RawSpelling, 0));
    assert_eq!(order[68], m(PqcKeyRule::RawSpelling, 1));
    assert_eq!(order[99], m(PqcKeyRule::RawSpelling, 32));
    assert_eq!(PqcKeyRule::RawSpelling.as_str(), "raw-spelling");
    assert_eq!(
        "raw-spelling".parse::<PqcKeyRule>().unwrap(),
        PqcKeyRule::RawSpelling
    );
    assert_eq!(PqcKeyRule::Phrase.as_str(), "phrase");
    assert_eq!(PqcKeyRule::Path.as_str(), "path");
    assert_eq!(PqcKeyRule::Legacy.as_str(), "legacy");
}

// ---------------------------------------------------------------------------
// Mock REST
// ---------------------------------------------------------------------------

struct MockRest {
    base_url: String,
    hits: Arc<Mutex<Vec<String>>>,
    _stop: tokio::sync::oneshot::Sender<()>,
}

/// Serves `(status, body)` for every request and records the paths asked.
async fn mock_rest(status: u16, body: String) -> MockRest {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base_url = format!("http://{}", listener.local_addr().unwrap());
    let hits: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let (tx, mut rx) = tokio::sync::oneshot::channel::<()>();
    let hits_c = hits.clone();
    tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = &mut rx => break,
                accepted = listener.accept() => {
                    let Ok((stream, _)) = accepted else { continue };
                    let (hits, body) = (hits_c.clone(), body.clone());
                    tokio::spawn(async move {
                        let svc = service_fn(move |req: Request<hyper::body::Incoming>| {
                            let (hits, body) = (hits.clone(), body.clone());
                            async move {
                                hits.lock().unwrap().push(req.uri().path().to_string());
                                let mut r = Response::new(Full::new(Bytes::from(body)));
                                *r.status_mut() = StatusCode::from_u16(status).unwrap();
                                Ok::<_, Infallible>(r)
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
    MockRest {
        base_url,
        hits,
        _stop: tx,
    }
}

async fn serving(registered: Option<&[u8]>) -> MockRest {
    let body = match registered {
        None => json!({ "found": false }),
        Some(pk) => json!({
            "found": true,
            "account": {
                "public_key": base64::engine::general_purpose::STANDARD.encode(pk),
                "algorithm_id": 1
            }
        }),
    };
    mock_rest(200, body.to_string()).await
}

fn account_path(address: &str) -> String {
    format!("/qorechain/pqc/v1/account/{address}")
}

// ---------------------------------------------------------------------------
// Resolver
// ---------------------------------------------------------------------------

#[tokio::test]
async fn resolve_finds_every_rule_and_generation() {
    let (address, phrase) = spec();
    for t in [
        m(PqcKeyRule::Phrase, 0),
        m(PqcKeyRule::Phrase, 1),
        m(PqcKeyRule::Phrase, 32),
        m(PqcKeyRule::Path, 0),
        m(PqcKeyRule::Path, 1),
        m(PqcKeyRule::Path, 32),
        m(PqcKeyRule::Legacy, 0),
    ] {
        let registered = derive_pqc_key_by_rule(&address, &phrase, t, 0)
            .unwrap()
            .public_key;
        let mock = serving(Some(&registered)).await;
        // A trailing slash on the base URL is fine.
        let rest = RestClient::new(format!("{}/", mock.base_url));
        let got = resolve_pqc_key(&rest, &address, &phrase, Default::default())
            .await
            .unwrap();
        assert_eq!(got.rule_match(), t);
        assert_eq!(got.keypair.public_key, registered);
        assert_eq!(*mock.hits.lock().unwrap(), vec![account_path(&address)]);
    }
}

#[tokio::test]
async fn resolve_reads_a_0x_address_as_its_qor1_form() {
    let c = case("spec-24-word");
    let (address, phrase) = (s(&c, "address"), s(&c, "phrase"));
    let hex_input = c["addressInputs"][2].as_str().unwrap().to_string();
    assert!(hex_input.starts_with("0x"));
    let registered = derive_pqc_path_rule(&address, &phrase, 0, 2)
        .unwrap()
        .public_key;
    let mock = serving(Some(&registered)).await;
    let rest = RestClient::new(&mock.base_url);
    let got = resolve_pqc_key(&rest, &hex_input, &phrase, Default::default())
        .await
        .unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Path, 2));
    assert_eq!(mock.hits.lock().unwrap()[0], account_path(&address));
}

#[tokio::test]
async fn resolve_uses_the_account_index_for_the_path_rule() {
    let c = case("spec-24-word-index-1");
    let (address, phrase) = (s(&c, "address"), s(&c, "phrase"));
    let k = c["keys"]
        .as_array()
        .unwrap()
        .iter()
        .find(|k| k["rule"] == "path" && k["generation"] == 5)
        .unwrap()
        .clone();
    let registered = derive_pqc_path_rule(&address, &phrase, 1, 5)
        .unwrap()
        .public_key;
    assert_eq!(sha256_hex(&registered), s(&k, "publicKeySha256"));
    let mock = serving(Some(&registered)).await;
    let rest = RestClient::new(&mock.base_url);
    let got = resolve_pqc_key(
        &rest,
        &address,
        &phrase,
        ResolvePqcKeyOptions {
            account_index: 1,
            cache: None,
        },
    )
    .await
    .unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Path, 5));

    let err = resolve_pqc_key(&rest, &address, &phrase, Default::default())
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_PQC_ACCOUNT_INDEX_MISMATCH), "{err}");
    assert_eq!(
        PqcKeyNotFoundError::from_error(&err).unwrap().reason,
        PqcKeyNotFoundReason::NoMatch
    );
}

#[test]
fn every_vector_key_is_found_by_the_resolver() {
    let v = vectors();
    for c in v["cases"].as_array().unwrap() {
        let phrase = s(c, "phrase");
        let index = c["accountIndex"].as_u64().unwrap() as u32;
        let kind = s(c, "addressKind");
        for k in c["keys"].as_array().unwrap() {
            let km = m(
                rule_of(&s(k, "rule")),
                k["generation"].as_u64().unwrap() as u32,
            );
            if km.rule == PqcKeyRule::Path {
                assert!(kind == "cosmos" || kind == "eth-style", "{}", s(c, "name"));
            }
            let seed: [u8; 32] = hex::decode(s(k, "seed")).unwrap().try_into().unwrap();
            let registered = pqc_keypair_from_seed(&seed).public_key;
            for input in c["addressInputs"].as_array().unwrap() {
                let got = resolve_pqc_key_offline(
                    input.as_str().unwrap(),
                    &phrase,
                    &registered,
                    ResolvePqcKeyOptions {
                        account_index: index,
                        cache: None,
                    },
                )
                .unwrap();
                assert_eq!(got.rule_match(), km, "{} via {input}", s(c, "name"));
            }
        }
    }
}

#[tokio::test]
async fn the_path_rule_is_only_for_m44_118_addresses() {
    // sdk-12-word's address is the eth-native m/44'/60'/0'/0/0 address: rule 2
    // is not defined for it.
    let eth = case("sdk-12-word");
    assert_eq!(s(&eth, "addressKind"), "eth-native");
    let off_spec = derive_pqc_path_rule(&s(&eth, "address"), &s(&eth, "phrase"), 0, 0)
        .unwrap()
        .public_key;
    let err = resolve_pqc_key_offline(
        &s(&eth, "address"),
        &s(&eth, "phrase"),
        &off_spec,
        Default::default(),
    )
    .unwrap_err();
    assert_eq!(not_found(&err).reason, PqcKeyNotFoundReason::NoMatch);

    // Both forms of the m/44'/118'/0'/0/0 address find the path rule, also
    // from a 0x input.
    for name in ["sdk-12-word-cosmos", "sdk-12-word-eth-style"] {
        let c = case(name);
        let (address, phrase) = (s(&c, "address"), s(&c, "phrase"));
        let registered = derive_pqc_path_rule(&address, &phrase, 0, 1)
            .unwrap()
            .public_key;
        for input in c["addressInputs"].as_array().unwrap() {
            let mock = serving(Some(&registered)).await;
            let rest = RestClient::new(&mock.base_url);
            let got = resolve_pqc_key(&rest, input.as_str().unwrap(), &phrase, Default::default())
                .await
                .unwrap();
            assert_eq!(
                got.rule_match(),
                m(PqcKeyRule::Path, 1),
                "{name} via {input}"
            );
            assert_eq!(mock.hits.lock().unwrap()[0], account_path(&address));
        }
    }
}

#[tokio::test]
async fn resolve_account_index_mismatch_is_a_typed_error() {
    let c = case("spec-24-word-index-1");
    let (address, phrase) = (s(&c, "address"), s(&c, "phrase"));
    let other = pqc_keypair_from_seed(&[5u8; 32]).public_key;
    let mock = serving(Some(&other)).await;
    let rest = RestClient::new(&mock.base_url);
    let err = resolve_pqc_key(&rest, &address, &phrase, Default::default())
        .await
        .unwrap_err();
    assert_eq!(err.kind(), Some("pqc_account_index_mismatch"), "{err}");
    let mm = PqcAccountIndexMismatchError::from_error(&err).expect("a mismatch error");
    assert_eq!(mm.address, address);
    assert_eq!(mm.account_index, 0);
    assert_eq!(mm.kind(), "pqc_account_index_mismatch");
    assert!(err.to_string().contains("account index 0"));
    assert!(!err.to_string().contains("abandon"));
    let nf = PqcKeyNotFoundError::from_error(&err).expect("read as a no-match");
    assert_eq!(nf.address, address);
    assert_eq!(nf.reason, PqcKeyNotFoundReason::NoMatch);

    // At the right index it is a plain no-match.
    let err = resolve_pqc_key(
        &rest,
        &address,
        &phrase,
        ResolvePqcKeyOptions {
            account_index: 1,
            cache: None,
        },
    )
    .await
    .unwrap_err();
    assert_eq!(not_found(&err).reason, PqcKeyNotFoundReason::NoMatch);
    assert!(PqcAccountIndexMismatchError::from_error(&err).is_none());

    // An eth-native m/44'/60'/0'/0/i address at its index is a plain no-match too.
    let eth = case("sdk-12-word");
    let err = resolve_pqc_key_offline(
        &s(&eth, "address"),
        &s(&eth, "phrase"),
        &other,
        Default::default(),
    )
    .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_PQC_KEY_NOT_FOUND));

    // The phrase rule does not depend on the index: its keys are still found.
    let r1 = derive_pqc_phrase_rule(&address, &phrase, 3)
        .unwrap()
        .public_key;
    let got = resolve_pqc_key_offline(&address, &phrase, &r1, Default::default()).unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Phrase, 3));
}

#[tokio::test]
async fn resolve_no_match_is_a_typed_error_without_the_phrase() {
    let (address, phrase) = spec();
    let other = pqc_keypair_from_seed(&[7u8; 32]).public_key;
    let mock = serving(Some(&other)).await;
    let rest = RestClient::new(&mock.base_url);
    let err = resolve_pqc_key(&rest, &address, &phrase, Default::default())
        .await
        .unwrap_err();
    let nf = not_found(&err);
    assert_eq!(nf.reason, PqcKeyNotFoundReason::NoMatch);
    assert_eq!(nf.reason.as_str(), "no-match");
    assert_eq!(nf.kind(), "pqc_key_not_found");
    assert_eq!(nf.address, address);
    assert!(!err.to_string().contains("abandon"));
    assert!(!format!("{err:?}").contains("abandon"));
}

#[tokio::test]
async fn resolve_not_registered_is_a_typed_error() {
    let (address, phrase) = spec();
    let mock = serving(None).await;
    let rest = RestClient::new(&mock.base_url);
    let err = resolve_pqc_key(&rest, &address, &phrase, Default::default())
        .await
        .unwrap_err();
    let nf = not_found(&err);
    assert_eq!(nf.reason, PqcKeyNotFoundReason::NotRegistered);
    assert_eq!(nf.reason.as_str(), "not-registered");
    assert_eq!(nf.address, address);
    assert!(!err.to_string().contains("abandon"));
    assert_eq!(
        fetch_registered_pqc_public_key(&rest, &address)
            .await
            .unwrap(),
        None
    );
}

#[tokio::test]
async fn resolve_retries_an_unreadable_answer_once_then_errors() {
    let (address, phrase) = spec();
    for (status, body) in [
        (502u16, "{}".to_string()),
        (200, "{}".to_string()),
        (200, json!({ "found": true, "account": {} }).to_string()),
        (200, "not json".to_string()),
    ] {
        let mock = mock_rest(status, body.clone()).await;
        let rest = RestClient::new(&mock.base_url);
        let err = resolve_pqc_key(&rest, &address, &phrase, Default::default())
            .await
            .unwrap_err();
        assert!(
            matches!(&err, Error::InvalidResponse(e) if e.contains("cannot read the registered PQC key")),
            "{status} {body}: {err}"
        );
        assert!(PqcKeyNotFoundError::from_error(&err).is_none());
        assert_eq!(mock.hits.lock().unwrap().len(), 2, "{status} {body}");
    }
}

#[tokio::test]
async fn resolve_cache_stores_uses_replaces_and_ignores_malformed() {
    let (address, phrase) = spec();
    let mut cache: HashMap<String, PqcKeyRuleMatch> = HashMap::new();
    let registered = derive_pqc_path_rule(&address, &phrase, 0, 4)
        .unwrap()
        .public_key;
    let mock = serving(Some(&registered)).await;
    let rest = RestClient::new(&mock.base_url);
    // An upper-case address is cached under its lower-case qor1 form.
    resolve_pqc_key(
        &rest,
        &address.to_uppercase(),
        &phrase,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(&mut cache),
        },
    )
    .await
    .unwrap();
    assert_eq!(cache.get(&address), Some(&m(PqcKeyRule::Path, 4)));

    // The cached match is used first: plant one the full search would only
    // reach late (path 4 is reached after 33 phrase keys; the cache hit skips
    // them). Same result either way; this checks it still resolves.
    let got = resolve_pqc_key_offline(
        &address,
        &phrase,
        &registered,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(&mut cache),
        },
    )
    .unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Path, 4));

    // A stale entry (the key was rotated) is replaced after the full search.
    let rotated = derive_pqc_phrase_rule(&address, &phrase, 1)
        .unwrap()
        .public_key;
    let got = resolve_pqc_key_offline(
        &address,
        &phrase,
        &rotated,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(&mut cache),
        },
    )
    .unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Phrase, 1));
    assert_eq!(cache.get(&address), Some(&m(PqcKeyRule::Phrase, 1)));

    // Malformed entries are ignored.
    for bad in [m(PqcKeyRule::Path, 99), m(PqcKeyRule::Legacy, 3)] {
        cache.insert(address.clone(), bad);
        let got = resolve_pqc_key_offline(
            &address,
            &phrase,
            &rotated,
            ResolvePqcKeyOptions {
                account_index: 0,
                cache: Some(&mut cache),
            },
        )
        .unwrap();
        assert_eq!(got.rule_match(), m(PqcKeyRule::Phrase, 1));
        assert_eq!(cache.get(&address), Some(&m(PqcKeyRule::Phrase, 1)));
    }
}

#[test]
fn cache_hit_is_tried_before_the_search_order() {
    // A cache that claims legacy: when it matches, the result is legacy even
    // though legacy is last in the search order. A cache that records every
    // lookup proves it was asked.
    struct Recording {
        inner: HashMap<String, PqcKeyRuleMatch>,
        gets: std::cell::Cell<usize>,
        sets: usize,
    }
    impl qorechain::pqc_rules::PqcKeyRuleCache for Recording {
        fn get(&self, address: &str) -> Option<PqcKeyRuleMatch> {
            self.gets.set(self.gets.get() + 1);
            self.inner.get(address).copied()
        }
        fn set(&mut self, address: &str, m: PqcKeyRuleMatch) {
            self.sets += 1;
            self.inner.insert(address.to_string(), m);
        }
        fn remove(&mut self, address: &str) {
            self.inner.remove(address);
        }
    }
    let (address, phrase) = spec();
    let registered = derive_pqc_legacy(&phrase).public_key;
    let mut cache = Recording {
        inner: HashMap::from([(address.clone(), m(PqcKeyRule::Legacy, 0))]),
        gets: std::cell::Cell::new(0),
        sets: 0,
    };
    let got = resolve_pqc_key_offline(
        &address,
        &phrase,
        &registered,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(&mut cache),
        },
    )
    .unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Legacy, 0));
    assert_eq!(cache.gets.get(), 1);
    assert_eq!(cache.sets, 1);
}

struct Removing {
    inner: HashMap<String, PqcKeyRuleMatch>,
    removed: Vec<String>,
}

impl qorechain::pqc_rules::PqcKeyRuleCache for Removing {
    fn get(&self, address: &str) -> Option<PqcKeyRuleMatch> {
        self.inner.get(address).copied()
    }
    fn set(&mut self, address: &str, m: PqcKeyRuleMatch) {
        self.inner.insert(address.to_string(), m);
    }
    fn remove(&mut self, address: &str) {
        self.removed.push(address.to_string());
        self.inner.remove(address);
    }
}

fn resolve_with(
    address: &str,
    phrase: &str,
    key: &[u8],
    cache: &mut Removing,
) -> Result<PqcKeyRuleMatch, Error> {
    resolve_pqc_key_offline(
        address,
        phrase,
        key,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(cache),
        },
    )
    .map(|r| r.rule_match())
}

#[test]
fn cache_drops_entry_when_registered_key_differs() {
    let (address, phrase) = spec();
    let mut cache = Removing {
        inner: HashMap::new(),
        removed: Vec::new(),
    };
    let gen0 = derive_pqc_phrase_rule(&address, &phrase, 0)
        .unwrap()
        .public_key;
    assert_eq!(
        resolve_with(&address, &phrase, &gen0, &mut cache).unwrap(),
        m(PqcKeyRule::Phrase, 0)
    );
    // Same registered key: kept, nothing removed.
    assert_eq!(
        resolve_with(&address, &phrase, &gen0, &mut cache).unwrap(),
        m(PqcKeyRule::Phrase, 0)
    );
    assert!(cache.removed.is_empty());

    // The key on chain moved to generation 2: removed, then the new match stored.
    let gen2 = derive_pqc_phrase_rule(&address, &phrase, 2)
        .unwrap()
        .public_key;
    assert_eq!(
        resolve_with(&address, &phrase, &gen2, &mut cache).unwrap(),
        m(PqcKeyRule::Phrase, 2)
    );
    assert_eq!(cache.removed, vec![address.clone()]);
    assert_eq!(cache.inner.get(&address), Some(&m(PqcKeyRule::Phrase, 2)));

    // No candidate matches: no entry is left.
    let other = pqc_keypair_from_seed(&[9u8; 32]).public_key;
    let err = resolve_with(&address, &phrase, &other, &mut cache).unwrap_err();
    assert_eq!(err.kind(), Some(KIND_PQC_KEY_NOT_FOUND));
    assert!(!cache.inner.contains_key(&address));
}

#[tokio::test]
async fn cache_has_no_entry_after_not_registered() {
    let (address, phrase) = spec();
    let mut cache: HashMap<String, PqcKeyRuleMatch> =
        HashMap::from([(address.clone(), m(PqcKeyRule::Phrase, 0))]);
    let mock = serving(None).await;
    let rest = RestClient::new(&mock.base_url);
    let err = resolve_pqc_key(
        &rest,
        &address,
        &phrase,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(&mut cache),
        },
    )
    .await
    .unwrap_err();
    assert_eq!(err.kind(), Some(KIND_PQC_KEY_NOT_FOUND));
    assert!(!cache.contains_key(&address));
}

#[test]
fn resolve_offline_takes_the_registered_key_directly() {
    let (address, phrase) = spec();
    let registered = derive_pqc_legacy(&phrase).public_key;
    let got = resolve_pqc_key_offline(&address, &phrase, &registered, Default::default()).unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Legacy, 0));
    assert_eq!(got.keypair.public_key, registered);

    let err =
        resolve_pqc_key_offline(&address, &phrase, &[0u8; 2592], Default::default()).unwrap_err();
    let nf = not_found(&err);
    assert_eq!(nf.reason, PqcKeyNotFoundReason::NoMatch);
    assert_eq!(nf.address, address);

    assert!(matches!(
        resolve_pqc_key_offline(&address, "abandon abandon", &registered, Default::default()),
        Err(Error::InvalidMnemonic)
    ));
}

// ---------------------------------------------------------------------------
// Raw-spelling key
// ---------------------------------------------------------------------------

#[tokio::test]
async fn resolve_finds_the_raw_spelling_key_last_from_the_phrase_as_typed() {
    let c = case("raw-spelling-24-word");
    let (address, typed) = (s(&c, "address"), s(&c, "phrase"));
    let k = c["keys"]
        .as_array()
        .unwrap()
        .iter()
        .find(|k| k["rule"] == "raw-spelling" && k["generation"] == 0)
        .unwrap()
        .clone();
    let registered = derive_pqc_raw_spelling(&address, &typed)
        .unwrap()
        .public_key;
    assert_eq!(sha256_hex(&registered), s(&k, "publicKeySha256"));
    let mock = serving(Some(&registered)).await;
    let rest = RestClient::new(&mock.base_url);
    let got = resolve_pqc_key(&rest, &address, &typed, Default::default())
        .await
        .unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::RawSpelling, 0));
    assert_eq!(got.keypair.public_key, registered);

    // The canonical spelling cannot reach it: it is recognised from the typed
    // phrase only.
    let (_, canonical_phrase) = spec();
    let err = resolve_pqc_key_offline(&address, &canonical_phrase, &registered, Default::default())
        .unwrap_err();
    assert_eq!(not_found(&err).reason, PqcKeyNotFoundReason::NoMatch);
    assert!(err.to_string().contains("raw-spelling keys"));

    // For a typed phrase, the phrase rule still matches first when it is the
    // registered key.
    let canonical = derive_pqc_canonical(&address, &typed).unwrap().public_key;
    let got = resolve_pqc_key_offline(&address, &typed, &canonical, Default::default()).unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Phrase, 0));
}

#[test]
fn legacy_and_raw_spelling_require_a_valid_bip39_phrase() {
    let (address, _) = spec();
    let junk = "not a valid phrase at all";
    assert!(matches!(
        resolve_pqc_key_offline(
            &address,
            junk,
            &derive_pqc_legacy(junk).public_key,
            Default::default()
        ),
        Err(Error::InvalidMnemonic)
    ));
    assert!(matches!(
        derive_pqc_key_by_rule(&address, junk, m(PqcKeyRule::Legacy, 0), 0),
        Err(Error::InvalidMnemonic)
    ));
    assert!(matches!(
        derive_pqc_key_by_rule(&address, junk, m(PqcKeyRule::RawSpelling, 0), 0),
        Err(Error::InvalidMnemonic)
    ));
    let (_, phrase) = spec();
    assert!(matches!(
        derive_pqc_key_by_rule(&address, &phrase, m(PqcKeyRule::RawSpelling, 33), 0),
        Err(Error::InvalidInput(e)) if e.contains("generation")
    ));
}

#[tokio::test]
async fn resolve_finds_raw_spelling_rotations_from_the_phrase_as_stored() {
    let c = case("raw-spelling-24-word");
    let (address, typed) = (s(&c, "address"), s(&c, "phrase"));
    let (_, canonical_phrase) = spec();
    for k in c["keys"].as_array().unwrap() {
        let g = k["generation"].as_u64().unwrap() as u32;
        if k["rule"] != "raw-spelling" || g == 0 {
            continue;
        }
        let expected = {
            use sha3::digest::{ExtendableOutput, Update, XofReader};
            let mut h = sha3::Shake256::default();
            h.update(format!("qorechain:pqc:rotate:v1|{address}|{g}|{typed}").as_bytes());
            let mut out = [0u8; 32];
            h.finalize_xof().read(&mut out);
            out
        };
        assert_eq!(hex::encode(expected), s(k, "seed"));
        let registered = derive_pqc_key_by_rule(&address, &typed, m(PqcKeyRule::RawSpelling, g), 0)
            .unwrap()
            .public_key;
        assert_eq!(sha256_hex(&registered), s(k, "publicKeySha256"));
        let mock = serving(Some(&registered)).await;
        let rest = RestClient::new(&mock.base_url);
        let got = resolve_pqc_key(&rest, &address, &typed, Default::default())
            .await
            .unwrap();
        assert_eq!(got.rule_match(), m(PqcKeyRule::RawSpelling, g));
        // Recognised from the phrase as stored only, never from the canonical spelling.
        let err =
            resolve_pqc_key_offline(&address, &canonical_phrase, &registered, Default::default())
                .unwrap_err();
        assert_eq!(not_found(&err).reason, PqcKeyNotFoundReason::NoMatch);
    }
    // The cache keeps a raw-spelling generation like any other.
    let mut cache: HashMap<String, PqcKeyRuleMatch> = HashMap::new();
    let gen2 = derive_pqc_key_by_rule(&address, &typed, m(PqcKeyRule::RawSpelling, 2), 0)
        .unwrap()
        .public_key;
    resolve_pqc_key_offline(
        &address,
        &typed,
        &gen2,
        ResolvePqcKeyOptions {
            account_index: 0,
            cache: Some(&mut cache),
        },
    )
    .unwrap();
    assert_eq!(cache.get(&address), Some(&m(PqcKeyRule::RawSpelling, 2)));
}

// ---------------------------------------------------------------------------
// Next rotation
// ---------------------------------------------------------------------------

#[test]
fn next_rotation_continues_within_the_rule_of_the_current_key() {
    let next = |r, g| next_pqc_key_rotation(m(r, g)).unwrap();
    assert_eq!(next(PqcKeyRule::Phrase, 0), m(PqcKeyRule::Phrase, 1));
    assert_eq!(next(PqcKeyRule::Phrase, 31), m(PqcKeyRule::Phrase, 32));
    assert_eq!(next(PqcKeyRule::Path, 31), m(PqcKeyRule::Path, 32));
    assert_eq!(next(PqcKeyRule::Legacy, 0), m(PqcKeyRule::Phrase, 0));
    assert_eq!(next(PqcKeyRule::RawSpelling, 0), m(PqcKeyRule::Phrase, 0));
    // A raw-spelling key rotates to the canonical rule 1 key of the same generation.
    assert_eq!(next(PqcKeyRule::RawSpelling, 5), m(PqcKeyRule::Phrase, 5));
    assert_eq!(next(PqcKeyRule::RawSpelling, 32), m(PqcKeyRule::Phrase, 32));
    assert!(next_pqc_key_rotation(m(PqcKeyRule::RawSpelling, 33)).is_err());
    let raw = case("raw-spelling-24-word");
    let (_, canonical_phrase) = spec();
    let rot = derive_pqc_next_rotation(
        &s(&raw, "address"),
        &s(&raw, "phrase"),
        m(PqcKeyRule::RawSpelling, 1),
        0,
    )
    .unwrap();
    assert_eq!(rot.rule_match(), m(PqcKeyRule::Phrase, 1));
    assert_eq!(
        rot.keypair.public_key,
        derive_pqc_phrase_rule(&s(&raw, "address"), &canonical_phrase, 1)
            .unwrap()
            .public_key
    );

    let (address, phrase) = spec();
    let got = derive_pqc_next_rotation(&address, &phrase, m(PqcKeyRule::Path, 1), 0).unwrap();
    assert_eq!(got.rule_match(), m(PqcKeyRule::Path, 2));
    assert_eq!(
        got.keypair.public_key,
        derive_pqc_path_rule(&address, &phrase, 0, 2)
            .unwrap()
            .public_key
    );
}

#[test]
fn next_rotation_past_generation_32_is_a_typed_error_without_wrap_around() {
    let (address, phrase) = spec();
    for rule in [PqcKeyRule::Phrase, PqcKeyRule::Path] {
        let err = derive_pqc_next_rotation(&address, &phrase, m(rule, 32), 0).unwrap_err();
        assert_eq!(err.kind(), Some(KIND_PQC_GENERATION_EXHAUSTED), "{err}");
        assert_eq!(err.kind(), Some("pqc_generation_exhausted"));
        let ex = PqcGenerationExhaustedError::from_error(&err).expect("exhausted error");
        assert_eq!(ex.rule, rule);
        assert_eq!(ex.generation, 32);
        assert_eq!(ex.kind(), "pqc_generation_exhausted");
        let msg = err.to_string();
        assert!(
            msg.to_lowercase()
                .contains("move the funds to a new account"),
            "{msg}"
        );
        assert!(msg.contains("the last one"), "{msg}");
        assert!(!msg.contains("abandon"));
        assert!(!format!("{err:?}").contains("abandon"));
        assert!(PqcKeyNotFoundError::from_error(&err).is_none());
    }
    assert!(matches!(
        next_pqc_key_rotation(m(PqcKeyRule::Phrase, 33)),
        Err(Error::InvalidInput(e)) if e.contains("generation")
    ));
}
