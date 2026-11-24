//! Client support for chain v3.2.10: the EVM bridge to SVM programs. The
//! cross-VM SVM instruction payload, the bridge calldata, the bridge program
//! query and allowlist entries with pins, the crossvm `MsgUpdateParams` SVM
//! rules (strict CPI mode included), the SVM window's bridge budget and the
//! detection of the `crossvm-bridge-svm` switch.
//!
//! Network reads run against a small hyper mock that answers from a closure.
//! No real network access.

use std::convert::Infallible;
use std::sync::{Arc, Mutex};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine as _;
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use prost::Message as _;
use serde_json::json;
use tokio::net::TcpListener;

use qorechain::crossvm_svm::*;
use qorechain::msg::crossvm::{
    update_params, update_params_from_current, update_params_from_current_with, update_params_with,
    BridgeTargetPin, CrossvmParamsUpdate, CrossvmValidateOptions,
};
use qorechain::msg::{self, from_any};
use qorechain::proto::qorechain::pqc::v1 as ppb;
use qorechain::query::RestClient;
use qorechain::svm_window::{parse_svm_window, OpenSvmWindowParams};
use qorechain::{
    is_crossvm_bridge_svm_enabled, keccak256, Error, CHAIN_UPGRADE_V3_2_10,
    CROSSVM_BRIDGE_SVM_FEATURE, SVM_BRIDGE_BUILTIN_PROGRAMS,
};

const GOV: &str = "qor10d07y265gmmuvt4z0w9aw880jnsr700jfvkl8z";
const SENDER: &str = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d";
const SYSTEM: &str = "11111111111111111111111111111111";
const PROG: &str = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj";
const PROG2: &str = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb";
const DATA: [u8; 12] = [2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0];
// Produced by the chain's EncodeCrossVMInstruction (x/svm/types/crossvm_payload.go).
const VECTOR: &str = concat!(
    "0000000000000002",
    "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20",
    "03",
    "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0",
    "02",
    "000000000000000c",
    "0200000040420f0000000000"
);

fn a_bytes() -> Vec<u8> {
    (1..=32u8).collect()
}

fn b_bytes() -> Vec<u8> {
    (0..32u8).map(|i| 0xff - i).collect()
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

    /// Answers each path containing a key with its body, 404 otherwise.
    async fn routes(routes: Vec<(&'static str, u16, String)>) -> Self {
        Self::start(Arc::new(move |pq: &str| {
            routes
                .iter()
                .find(|(k, _, _)| pq.contains(k))
                .map(|(_, s, b)| (*s, b.clone()))
                .unwrap_or((404, r#"{"code":5,"message":"not found"}"#.into()))
        }))
        .await
    }

    fn rest(&self) -> RestClient {
        RestClient::new(format!("{}/", self.base_url))
    }

    fn seen(&self) -> Vec<String> {
        self.seen.lock().unwrap().clone()
    }
}

// --------------------------------------------------------------------------- //
// Payload codec
// --------------------------------------------------------------------------- //

fn meta(
    address: impl Into<qorechain::svm_window::SvmPubkeyInput>,
    s: bool,
    w: bool,
) -> SvmAccountMetaInput {
    SvmAccountMetaInput {
        address: address.into(),
        is_signer: s,
        is_writable: w,
    }
}

#[test]
fn payload_matches_the_chain_encoding() {
    let p = encode_crossvm_svm_instruction(
        &[meta(a_bytes(), true, true), meta(b_bytes(), false, true)],
        &DATA,
    )
    .unwrap();
    assert_eq!(hex::encode(&p), VECTOR);
    assert_eq!(
        encode_crossvm_svm_instruction_hex(&[], &[]).unwrap(),
        format!("0x{}", "00".repeat(16))
    );
    // Base58 addresses, leading zero bytes included.
    let p = encode_crossvm_svm_instruction(&[meta(SYSTEM, false, true)], &[1]).unwrap();
    assert_eq!(
        hex::encode(p),
        format!("0000000000000001{}02000000000000000101", "00".repeat(32))
    );
}

#[test]
fn payload_decodes_and_refuses_what_the_chain_refuses() {
    let d = decode_crossvm_svm_instruction(&hex::decode(VECTOR).unwrap()).unwrap();
    assert_eq!(d.accounts.len(), 2);
    assert!(d.accounts[0].is_signer && d.accounts[0].is_writable);
    assert_eq!(d.accounts[0].address, bs58::encode(a_bytes()).into_string());
    assert!(!d.accounts[1].is_signer && d.accounts[1].is_writable);
    assert_eq!(d.data, DATA);

    invalid(
        decode_crossvm_svm_instruction(&hex::decode(format!("{VECTOR}00")).unwrap()),
        "declares 12 data bytes but carries 13",
    );
    let bad_flag = format!("{}04{}", &VECTOR[..16 + 64], &VECTOR[16 + 66..]);
    invalid(
        decode_crossvm_svm_instruction(&hex::decode(bad_flag).unwrap()),
        "unknown flag bits",
    );
    invalid(
        decode_crossvm_svm_instruction(&hex::decode("00000000000000ff").unwrap()),
        "declares 255 accounts",
    );
    invalid(
        decode_crossvm_svm_instruction(&[0; 7]),
        "too short for the account count",
    );
    invalid(
        decode_crossvm_svm_instruction(&[0, 0, 0, 0, 0, 0, 0, 0, 0]),
        "too short for the data length",
    );
    invalid(
        encode_crossvm_svm_instruction(&[meta(vec![0u8; 31], false, false)], &DATA),
        "32 bytes",
    );
}

// --------------------------------------------------------------------------- //
// Allowlist entries
// --------------------------------------------------------------------------- //

#[test]
fn target_is_spelled_canonically() {
    assert_eq!(bridge_svm_target(SYSTEM).unwrap(), format!("svm:{SYSTEM}"));
    assert!(is_canonical_svm_program(PROG));
    assert!(!is_canonical_svm_program("abc"));
    assert!(!is_canonical_svm_program("0OIl"));
    invalid(bridge_svm_target(&format!("1{SYSTEM}")), "canonical");
}

fn answer() -> serde_json::Value {
    json!({
        "found": true,
        "builtin": false,
        "upgrade_authority": "8NfyW2mBxZ8UMmspqXgX2Fs6fYxkZ3a3t7z5DkJ2s4ab",
        "code_hash": "AB".repeat(32),
        "deploy_slot": "12345",
        "unpinned_allowed": false,
        "target": format!("svm:{PROG}"),
        "abi": "solana",
    })
}

#[tokio::test]
async fn program_query_builds_a_pinned_entry() {
    let mock = Mock::routes(vec![("bridge_svm_program", 200, answer().to_string())]).await;
    let info = fetch_bridge_svm_program(&mock.rest(), PROG).await.unwrap();
    assert_eq!(
        mock.seen(),
        vec![format!("/qorechain/crossvm/v1/bridge_svm_program/{PROG}")]
    );
    assert_eq!(info.deploy_slot, 12345);
    assert_eq!(info.code_hash, "ab".repeat(32));
    let e = bridge_svm_allowlist_entry(&info, BridgeSvmPinMode::Auto).unwrap();
    assert_eq!(e.target, format!("svm:{PROG}"));
    let pin = e.pin.unwrap();
    assert_eq!(pin.target, e.target);
    assert_eq!(pin.code_id, 0);
    assert_eq!(pin.history_len, 0);
    assert_eq!(pin.svm_deploy_slot, 12345);
    assert_eq!(hex::encode(pin.svm_code_hash), "ab".repeat(32));
    // A non-canonical program is refused before any request.
    invalid(
        fetch_bridge_svm_program(&mock.rest(), "abc").await,
        "canonical",
    );
    assert_eq!(mock.seen().len(), 1);
    // Numbers and camelCase are read too.
    let mut camel = answer();
    camel["deploy_slot"] = json!(7);
    let p = parse_bridge_svm_program(&camel).unwrap();
    assert_eq!(p.deploy_slot, 7);
    let p = parse_bridge_svm_program(&json!({"found": true, "unpinnedAllowed": true})).unwrap();
    assert!(p.unpinned_allowed);
    invalid(
        parse_bridge_svm_program(&json!({"deploy_slot": "x"})),
        "deploy_slot",
    );
}

#[test]
fn allowlist_entry_refuses_what_the_chain_would_refuse() {
    let info = parse_bridge_svm_program(&answer()).unwrap();
    invalid(
        bridge_svm_allowlist_entry(&info, BridgeSvmPinMode::Unpinned),
        "unpinned",
    );
    let legacy = BridgeSvmProgram {
        abi: "legacy".into(),
        ..info.clone()
    };
    invalid(
        bridge_svm_allowlist_entry(&legacy, BridgeSvmPinMode::Auto),
        "legacy-ABI",
    );
    let missing = BridgeSvmProgram {
        found: false,
        ..info.clone()
    };
    invalid(
        bridge_svm_allowlist_entry(&missing, BridgeSvmPinMode::Auto),
        "no deployed",
    );
    let no_hash = BridgeSvmProgram {
        code_hash: "ab".repeat(31),
        ..info.clone()
    };
    invalid(
        bridge_svm_allowlist_entry(&no_hash, BridgeSvmPinMode::Auto),
        "32-byte code hash",
    );
    let mut b = answer();
    b["builtin"] = json!(true);
    b["unpinned_allowed"] = json!(true);
    b["abi"] = json!("builtin");
    b["target"] = json!(format!("svm:{SYSTEM}"));
    let builtin = parse_bridge_svm_program(&b).unwrap();
    assert_eq!(
        bridge_svm_allowlist_entry(&builtin, BridgeSvmPinMode::Auto).unwrap(),
        BridgeSvmAllowlistEntry {
            target: format!("svm:{SYSTEM}"),
            pin: None
        }
    );
    invalid(
        bridge_svm_allowlist_entry(&builtin, BridgeSvmPinMode::Pinned),
        "built-in",
    );
}

// --------------------------------------------------------------------------- //
// crossvm MsgUpdateParams
// --------------------------------------------------------------------------- //

fn base(targets: Vec<String>) -> CrossvmParamsUpdate {
    CrossvmParamsUpdate {
        max_message_size: Some(1024),
        max_queue_size: Some(100),
        queue_timeout_blocks: Some(100),
        enabled: Some(true),
        bridge_allowed_targets: Some(targets),
        bridge_target_pins: Some(vec![]),
        max_pending_per_sender: Some(0),
        max_cosmos_tx_gas: Some(0),
        record_retention_blocks: Some(0),
        max_block_wasm_gas: Some(0),
        max_tx_wasm_share_bps: Some(0),
        max_block_level_wasm_gas: Some(0),
        queue_wasm_reserve_bps: Some(0),
        wasm_congestion_max_factor: Some(0),
        wasm_congestion_target_bps: Some(0),
        max_block_upload_bps: Some(0),
        max_queue_timeouts_per_block: Some(0),
        ..Default::default()
    }
}

fn target() -> String {
    format!("svm:{PROG}")
}

fn on() -> CrossvmValidateOptions {
    CrossvmValidateOptions {
        svm_bridge: true,
        ..Default::default()
    }
}

fn svm_pin() -> BridgeTargetPin {
    BridgeTargetPin {
        target: target(),
        code_id: 0,
        history_len: 0,
        svm_code_hash: vec![0; 32],
        svm_deploy_slot: 7,
    }
}

#[test]
fn svm_entries_need_v3_2_10() {
    let p = base(vec![target()]);
    invalid(update_params(GOV, &p), "need chain v3.2.10");
    let m = update_params_with(GOV, &p, &on()).unwrap();
    assert_eq!(m.bridge_allowed_targets, vec![target()]);
    invalid(
        update_params_with(GOV, &base(vec!["svm:abc".into()]), &on()),
        "invalid program address",
    );
    // A cosmwasm-only update is unchanged below v3.2.10.
    assert!(update_params(GOV, &base(vec!["cosmwasm:qor1c".into()])).is_ok());
}

#[test]
fn svm_pins_keep_their_shape() {
    let with = |pin: BridgeTargetPin| CrossvmParamsUpdate {
        bridge_target_pins: Some(vec![pin]),
        ..base(vec![target(), "cosmwasm:qor1c".into()])
    };
    let m = update_params_with(GOV, &with(svm_pin()), &on()).unwrap();
    assert_eq!(m.bridge_target_pins[0].svm_deploy_slot, 7);
    invalid(
        update_params_with(
            GOV,
            &with(BridgeTargetPin {
                code_id: 3,
                ..svm_pin()
            }),
            &on(),
        ),
        "cannot carry a CosmWasm code",
    );
    invalid(
        update_params_with(
            GOV,
            &with(BridgeTargetPin {
                svm_code_hash: vec![0; 31],
                ..svm_pin()
            }),
            &on(),
        ),
        "32-byte SVM code hash",
    );
    let cw = BridgeTargetPin {
        target: "cosmwasm:qor1c".into(),
        code_id: 12,
        history_len: 2,
        svm_code_hash: vec![],
        svm_deploy_slot: 0,
    };
    assert!(update_params_with(GOV, &with(cw.clone()), &on()).is_ok());
    invalid(
        update_params_with(
            GOV,
            &with(BridgeTargetPin {
                svm_deploy_slot: 1,
                ..cw.clone()
            }),
            &on(),
        ),
        "cannot carry an SVM code hash",
    );
    invalid(
        update_params_with(
            GOV,
            &with(BridgeTargetPin {
                svm_code_hash: vec![1; 32],
                ..cw
            }),
            &on(),
        ),
        "cannot carry an SVM code hash",
    );
}

#[test]
fn strict_cpi_entries_are_checked_and_a_silent_drop_refused() {
    let strict = |list: Vec<String>| CrossvmParamsUpdate {
        bridge_svm_strict_cpi: Some(list),
        ..base(vec![target()])
    };
    invalid(
        update_params_with(GOV, &strict(vec!["svm:other".into()]), &on()),
        "names no listed svm: entry",
    );
    invalid(
        update_params_with(GOV, &strict(vec![target(), target()]), &on()),
        "listed twice",
    );
    invalid(update_params(GOV, &strict(vec![target()])), "v3.2.10");
    let m = update_params_with(GOV, &strict(vec![target()]), &on()).unwrap();
    assert_eq!(m.bridge_svm_strict_cpi, vec![target()]);

    let current = CrossvmValidateOptions {
        current_strict_cpi: Some(vec![target()]),
        ..on()
    };
    invalid(
        update_params_with(GOV, &strict(vec![]), &current),
        "out of strict CPI mode",
    );
    let cleared = CrossvmParamsUpdate {
        clear_bridge_svm_strict_cpi: Some(true),
        ..strict(vec![])
    };
    let m = update_params_with(GOV, &cleared, &current).unwrap();
    assert!(m.clear_bridge_svm_strict_cpi);
    invalid(update_params(GOV, &cleared), "v3.2.10");
    // Delisting needs no flag.
    assert!(update_params_with(GOV, &base(vec![]), &current).is_ok());
}

#[test]
fn strict_mode_is_refused_for_built_in_programs() {
    assert_eq!(SVM_BRIDGE_BUILTIN_PROGRAMS.len(), 5);
    let sys = format!("svm:{SYSTEM}");
    let p = CrossvmParamsUpdate {
        bridge_svm_strict_cpi: Some(vec![sys.clone()]),
        ..base(vec![sys])
    };
    invalid(update_params_with(GOV, &p, &on()), "built-in");
}

#[test]
fn relisting_a_strict_delisted_entry_needs_strict_mode() {
    let opts = CrossvmValidateOptions {
        current_strict_delisted: Some(vec![target()]),
        ..on()
    };
    invalid(
        update_params_with(GOV, &base(vec![target()]), &opts),
        "taken off the allowlist while in strict CPI mode",
    );
    let strict = CrossvmParamsUpdate {
        bridge_svm_strict_cpi: Some(vec![target()]),
        ..base(vec![target()])
    };
    assert!(update_params_with(GOV, &strict, &opts).is_ok());
    let cleared = CrossvmParamsUpdate {
        clear_bridge_svm_strict_cpi: Some(true),
        ..base(vec![target()])
    };
    assert!(update_params_with(GOV, &cleared, &opts).is_ok());
}

fn params_json() -> String {
    json!({
        "max_message_size": "1024", "max_queue_size": 100, "queue_timeout_blocks": "100",
        "enabled": true,
        "bridge_allowed_targets": [target(), "cosmwasm:qor1c"],
        "bridge_target_pins": [
            {"target": target(), "code_id": "0", "history_len": "0",
             "svm_code_hash": BASE64.encode([7u8; 32]), "svm_deploy_slot": "9"},
            {"target": "cosmwasm:qor1c", "code_id": "12", "history_len": "2"}
        ],
        "max_pending_per_sender": 100, "max_cosmos_tx_gas": "50000000",
        "record_retention_blocks": "100000", "max_block_wasm_gas": "3000000",
        "max_tx_wasm_share_bps": 5000, "max_block_level_wasm_gas": "10000000",
        "queue_wasm_reserve_bps": 2500, "wasm_congestion_max_factor": 1000,
        "wasm_congestion_target_bps": 5000, "max_block_upload_bps": 5000,
        "max_queue_timeouts_per_block": 100,
        "bridge_svm_strict_cpi": [target()],
        "bridge_svm_strict_delisted": [format!("svm:{PROG2}")]
    })
    .to_string()
}

fn features(enabled: Option<bool>) -> String {
    match enabled {
        Some(e) => json!({"features": [{"name": CROSSVM_BRIDGE_SVM_FEATURE, "enabled": e, "known": true}], "height": "5"}),
        None => json!({"features": [], "height": "5"}),
    }
    .to_string()
}

#[tokio::test]
async fn from_current_copies_svm_pins_and_strict_entries() {
    let mock = Mock::routes(vec![("/qorechain/crossvm/v1/params", 200, params_json())]).await;
    let m = update_params_from_current_with(&mock.rest(), GOV, &Default::default(), Some(true))
        .await
        .unwrap();
    assert_eq!(m.bridge_target_pins[0].svm_deploy_slot, 9);
    assert_eq!(
        hex::encode(&m.bridge_target_pins[0].svm_code_hash),
        "07".repeat(32)
    );
    assert_eq!(m.bridge_target_pins[1].code_id, 12);
    assert!(m.bridge_target_pins[1].svm_code_hash.is_empty());
    assert_eq!(m.bridge_svm_strict_cpi, vec![target()]);
    assert!(!m.clear_bridge_svm_strict_cpi);

    let drop = CrossvmParamsUpdate {
        bridge_svm_strict_cpi: Some(vec![]),
        ..Default::default()
    };
    invalid(
        update_params_from_current_with(&mock.rest(), GOV, &drop, Some(true)).await,
        "out of strict CPI mode",
    );
    // The strict-delisted list comes from the same answer.
    let relist = CrossvmParamsUpdate {
        bridge_allowed_targets: Some(vec![
            target(),
            "cosmwasm:qor1c".into(),
            format!("svm:{PROG2}"),
        ]),
        ..Default::default()
    };
    invalid(
        update_params_from_current_with(&mock.rest(), GOV, &relist, Some(true)).await,
        "taken off the allowlist while in strict CPI mode",
    );
    let relist_strict = CrossvmParamsUpdate {
        bridge_svm_strict_cpi: Some(vec![target(), format!("svm:{PROG2}")]),
        ..relist.clone()
    };
    let m = update_params_from_current_with(&mock.rest(), GOV, &relist_strict, Some(true))
        .await
        .unwrap();
    assert_eq!(m.bridge_svm_strict_cpi.len(), 2);
    // Below v3.2.10 the svm: entries in force are refused.
    invalid(
        update_params_from_current_with(&mock.rest(), GOV, &Default::default(), Some(false)).await,
        "need chain v3.2.10",
    );
    // A wrapped answer reads the same.
    let wrapped: serde_json::Value =
        json!({"params": serde_json::from_str::<serde_json::Value>(&params_json()).unwrap()});
    let u = CrossvmParamsUpdate::from_rest_json(&wrapped).unwrap();
    assert!(u.missing().is_empty());
    assert_eq!(
        qorechain::strict_delisted_from_rest_json(&wrapped),
        vec![format!("svm:{PROG2}")]
    );
}

#[tokio::test]
async fn from_current_asks_the_switch_only_for_svm_updates() {
    let mock = Mock::routes(vec![
        ("/qorechain/crossvm/v1/params", 200, params_json()),
        ("protocol_features", 200, features(Some(true))),
    ])
    .await;
    let m = update_params_from_current(&mock.rest(), GOV, &Default::default())
        .await
        .unwrap();
    assert_eq!(m.bridge_svm_strict_cpi, vec![target()]);
    assert!(mock.seen().iter().any(|p| p.contains("protocol_features")));

    // A cosmwasm-only network needs no answer about the switch.
    let cw_only = Mock::routes(vec![(
        "/qorechain/crossvm/v1/params",
        200,
        json!({
            "max_message_size": "1024", "max_queue_size": 100, "queue_timeout_blocks": "100",
            "enabled": true, "bridge_allowed_targets": ["cosmwasm:qor1c"],
            "bridge_target_pins": [{"target": "cosmwasm:qor1c", "code_id": "12", "history_len": "2"}],
            "max_pending_per_sender": 100, "max_cosmos_tx_gas": "50000000",
            "record_retention_blocks": "100000", "max_block_wasm_gas": "3000000",
            "max_tx_wasm_share_bps": 5000, "max_block_level_wasm_gas": "10000000",
            "queue_wasm_reserve_bps": 2500, "wasm_congestion_max_factor": 1000,
            "wasm_congestion_target_bps": 5000, "max_block_upload_bps": 5000,
            "max_queue_timeouts_per_block": 100
        })
        .to_string(),
    )])
    .await;
    let m = update_params_from_current(&cw_only.rest(), GOV, &Default::default())
        .await
        .unwrap();
    assert!(m.bridge_svm_strict_cpi.is_empty());
    assert_eq!(cw_only.seen().len(), 1);

    // Switch off: svm: entries refused.
    let off = Mock::routes(vec![
        ("/qorechain/crossvm/v1/params", 200, params_json()),
        ("protocol_features", 200, features(Some(false))),
    ])
    .await;
    invalid(
        update_params_from_current(&off.rest(), GOV, &Default::default()).await,
        "need chain v3.2.10",
    );
}

// --------------------------------------------------------------------------- //
// Detecting the SVM bridge
// --------------------------------------------------------------------------- //

#[tokio::test]
async fn detection_reads_the_protocol_switch_first() {
    let on = Mock::routes(vec![("protocol_features", 200, features(Some(true)))]).await;
    assert!(is_crossvm_bridge_svm_enabled(&on.rest()).await.unwrap());
    assert_eq!(on.seen(), vec!["/qorechain/pqc/v1/protocol_features"]);
    let off = Mock::routes(vec![("protocol_features", 200, features(Some(false)))]).await;
    assert!(!is_crossvm_bridge_svm_enabled(&off.rest()).await.unwrap());
    assert_eq!(off.seen().len(), 1);
}

#[tokio::test]
async fn detection_falls_back_to_the_exact_plan_only_when_unlisted() {
    assert_eq!(CHAIN_UPGRADE_V3_2_10, "v3.2.10");
    let applied = Mock::routes(vec![
        ("protocol_features", 200, features(None)),
        ("applied_plan/v3.2.10", 200, r#"{"height":"123"}"#.into()),
    ])
    .await;
    assert!(is_crossvm_bridge_svm_enabled(&applied.rest())
        .await
        .unwrap());
    assert!(applied
        .seen()
        .contains(&"/cosmos/upgrade/v1beta1/applied_plan/v3.2.10".to_string()));
    let not_yet = Mock::routes(vec![
        ("protocol_features", 404, "{}".into()),
        ("applied_plan/v3.2.10", 200, r#"{"height":"0"}"#.into()),
    ])
    .await;
    assert!(!is_crossvm_bridge_svm_enabled(&not_yet.rest())
        .await
        .unwrap());
}

#[tokio::test]
async fn detection_does_not_guess_when_the_network_cannot_be_asked() {
    let down = Mock::routes(vec![("protocol_features", 500, "boom".into())]).await;
    assert!(is_crossvm_bridge_svm_enabled(&down.rest()).await.is_err());
    assert_eq!(down.seen().len(), 1);
    let plan_down = Mock::routes(vec![
        ("protocol_features", 200, features(None)),
        ("applied_plan", 503, "busy".into()),
    ])
    .await;
    assert!(is_crossvm_bridge_svm_enabled(&plan_down.rest())
        .await
        .is_err());
}

// --------------------------------------------------------------------------- //
// SVM window bridge budget
// --------------------------------------------------------------------------- //

const SIG0: &str = "786b449dcd4b85c2225819c9ac993fbe97a2cfdce7f9ffba07e6895fad0b9b8d3a0634aae5b21d28d366590b3858c7085c8c856a90770fd919ee1bff728b0801";

fn open_ok() -> OpenSvmWindowParams {
    OpenSvmWindowParams {
        sender: SENDER.into(),
        svm_pubkey: PROG.into(),
        blocks: 100,
        max_txs: 5,
        max_value: 1_000_000,
        svm_key_proof: hex::decode(SIG0).unwrap(),
        ..Default::default()
    }
}

#[test]
fn window_encodes_fields_10_and_11_and_omits_them_when_unset() {
    let p = OpenSvmWindowParams {
        bridge_max_txs: 3,
        bridge_max_value: Some(50_000),
        ..open_ok()
    };
    let any = msg::pqc::open_svm_window_any(&p).unwrap();
    let back: ppb::MsgOpenSvmWindow = from_any(&any).unwrap();
    assert_eq!(back.bridge_max_txs, 3);
    assert_eq!(back.bridge_max_value, "50000");
    let bytes = any.value;
    // Field 10 (varint) and field 11 (string) close the message.
    let tail = [0x50, 3, 0x5a, 5, b'5', b'0', b'0', b'0', b'0'];
    assert_eq!(&bytes[bytes.len() - tail.len()..], &tail);

    let plain = msg::pqc::open_svm_window(&open_ok())
        .unwrap()
        .encode_to_vec();
    // Ends with field 7, the 64-byte proof.
    assert_eq!(plain[plain.len() - 66], 0x3a);
    assert_eq!(
        plain,
        ppb::MsgOpenSvmWindow {
            bridge_max_txs: 0,
            bridge_max_value: String::new(),
            ..msg::pqc::open_svm_window(&open_ok()).unwrap()
        }
        .encode_to_vec()
    );
}

#[test]
fn window_bridge_budget_covers_the_flat_fee() {
    let p = |value: u128| OpenSvmWindowParams {
        bridge_max_txs: 3,
        bridge_max_value: Some(value),
        svm_flat_fee: Some(1400),
        ..open_ok()
    };
    invalid(msg::pqc::open_svm_window(&p(4000)), "4200 uqor");
    assert!(msg::pqc::open_svm_window(&p(4200)).is_ok());
    let none = OpenSvmWindowParams {
        bridge_max_value: None,
        ..p(0)
    };
    invalid(msg::pqc::open_svm_window(&none), "bridge_max_value");
    // Without the fee nothing is checked.
    assert!(msg::pqc::open_svm_window(&OpenSvmWindowParams {
        svm_flat_fee: None,
        ..none
    })
    .is_ok());
}

#[test]
fn window_query_reads_the_bridge_budget() {
    let w = parse_svm_window(&json!({
        "found": true, "bridge_max_txs": "3", "bridge_used_txs": "1",
        "bridge_max_value": "5000", "bridge_used_value": "1400"
    }))
    .unwrap();
    assert_eq!(w.bridge_max_txs, 3);
    assert_eq!(w.bridge_used_txs, 1);
    assert_eq!(w.bridge_max_value, 5000);
    assert_eq!(w.bridge_used_value, 1400);
    assert_eq!(w.bridge_remaining_txs, 2);
    assert_eq!(w.bridge_remaining_value, 3600);
    let w = parse_svm_window(&json!({"found": true})).unwrap();
    assert_eq!(w.bridge_max_txs, 0);
    assert_eq!(w.bridge_remaining_value, 0);
    let over = parse_svm_window(&json!({
        "bridge_max_txs": 1, "bridge_used_txs": 2, "bridge_max_value": "1", "bridge_used_value": "9"
    }))
    .unwrap();
    assert_eq!(over.bridge_remaining_txs, 0);
    assert_eq!(over.bridge_remaining_value, 0);
}

// --------------------------------------------------------------------------- //
// EVM bridge calldata
// --------------------------------------------------------------------------- //

#[test]
fn bridge_call_data_is_execute_cross_vm_call_2() {
    let accounts = [meta(a_bytes(), true, true)];
    let data = bridge_svm_call_data(SYSTEM, &accounts, &DATA).unwrap();
    let payload = encode_crossvm_svm_instruction(&accounts, &DATA).unwrap();
    assert_eq!(payload.len(), 61);
    let word = |i: usize| &data[4 + i * 32..4 + (i + 1) * 32];
    let num = |w: &[u8]| u64::from_be_bytes(w[24..].try_into().unwrap());
    assert_eq!(
        &data[..4],
        &keccak256(b"executeCrossVMCall(uint8,string,bytes)")[..4]
    );
    assert_eq!(
        CROSSVM_BRIDGE_CALL_SIGNATURE,
        "executeCrossVMCall(uint8,string,bytes)"
    );
    assert_eq!(num(word(0)), 2);
    assert_eq!(num(word(1)), 0x60);
    assert_eq!(num(word(2)), 0xa0);
    assert_eq!(num(word(3)), 32);
    assert_eq!(word(4), SYSTEM.as_bytes());
    assert_eq!(num(word(5)), 61);
    assert_eq!(&data[4 + 6 * 32..4 + 6 * 32 + 61], payload.as_slice());
    assert_eq!(data.len(), 4 + 8 * 32);
    assert!(data[4 + 6 * 32 + 61..].iter().all(|b| *b == 0));
    assert_eq!(
        CROSSVM_BRIDGE_PRECOMPILE,
        "0x0000000000000000000000000000000000000901"
    );
    assert_eq!(CROSSVM_BRIDGE_TARGET_VM_SVM, 2);

    invalid(
        bridge_svm_call_data(&format!("1{SYSTEM}"), &[], &[]),
        "canonical",
    );
    assert!(bridge_svm_call_data("0OIl", &[], &[]).is_err());
    invalid(
        bridge_svm_call_data(SYSTEM, &[meta(vec![0u8; 31], false, false)], &[]),
        "32 bytes",
    );
}

#[test]
fn bridge_answer_decodes_abi_bytes() {
    let mut ret = vec![0u8; 96];
    ret[31] = 0x20;
    ret[63] = 3;
    ret[64..67].copy_from_slice(&[1, 2, 3]);
    assert_eq!(decode_bridge_answer(&ret).unwrap(), vec![1, 2, 3]);
    assert!(decode_bridge_answer(&ret[..40]).is_err());
    let mut long = ret.clone();
    long[63] = 200;
    assert!(decode_bridge_answer(&long).is_err());
    let mut huge = ret;
    huge[0] = 1;
    assert!(decode_bridge_answer(&huge).is_err());
}

/// Golden calldata produced by @qorechain/evm `bridgeSvmCallData` for the same input.
#[test]
fn bridge_svm_call_data_matches_typescript() {
    let a: Vec<u8> = (1..=32).collect();
    let got = qorechain::crossvm_svm::bridge_svm_call_data(
        "11111111111111111111111111111111",
        &[qorechain::crossvm_svm::SvmAccountMetaInput {
            address: qorechain::svm_window::SvmPubkeyInput::Raw(a),
            is_signer: true,
            is_writable: true,
        }],
        &hex::decode("0200000040420f0000000000").unwrap(),
    )
    .unwrap();
    assert_eq!(hex::encode(got), "3c11078c0000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000");
}
