//! `qorechain.crossvm.v1` message composers.

use crate::msg::to_any;
use crate::proto::qorechain::crossvm::v1 as pb;
use cosmrs::proto::cosmos::base::v1beta1::Coin;
use cosmrs::Any;

/// `/qorechain.crossvm.v1.MsgCrossVMCall` type URL.
pub const CROSS_VM_CALL: &str = "/qorechain.crossvm.v1.MsgCrossVMCall";
/// `/qorechain.crossvm.v1.MsgProcessQueue` type URL.
pub const PROCESS_QUEUE: &str = "/qorechain.crossvm.v1.MsgProcessQueue";

/// `/qorechain.crossvm.v1.MsgUpdateParams` type URL (chain v3.2.5, governance
/// only).
pub const UPDATE_PARAMS: &str = "/qorechain.crossvm.v1.MsgUpdateParams";

/// `/qorechain.crossvm.v1.MsgCrossVMCallResponse` type URL - the `Msg` service
/// response the chain returns for a [`CROSS_VM_CALL`].
pub const CROSS_VM_CALL_RESPONSE: &str = "/qorechain.crossvm.v1.MsgCrossVMCallResponse";

/// Builds `MsgCrossVMCall`. `source_vm` / `target_vm` are the VM-type strings
/// (e.g. `"VM_TYPE_EVM"`, `"VM_TYPE_SVM"`, `"VM_TYPE_WASM"`).
///
/// `source_vm` is **not used for routing** (chain v3.1.97 and later): the origin
/// lane is derived from the execution context, not from what the caller claims to
/// be. It must still differ from `target_vm`: the chain refuses a call whose
/// source and target VM are the same. This composer does not check it;
/// [`crate::cross_vm::CrossVm`] does, before signing.
///
/// `queue` maps to the proto's `async` field (a Rust keyword, emitted by prost as
/// `r#async`). The default, `false`, executes the call inside this transaction
/// and returns the callee's answer in `MsgCrossVMCallResponse`; `true` only
/// enqueues it for a later `MsgProcessQueue` dispatch, so no result is available
/// yet.
pub fn cross_vm_call(
    sender: impl Into<String>,
    source_vm: impl Into<String>,
    target_vm: impl Into<String>,
    target_contract: impl Into<String>,
    payload: Vec<u8>,
    funds: Vec<Coin>,
    queue: bool,
) -> pb::MsgCrossVmCall {
    pb::MsgCrossVmCall {
        sender: sender.into(),
        source_vm: source_vm.into(),
        target_vm: target_vm.into(),
        target_contract: target_contract.into(),
        payload,
        funds,
        r#async: queue,
        // Async CosmWasm gas (v3.2.8): 0 keeps the chain defaults; set them
        // with `cross_vm_call_async`.
        async_gas_limit: 0,
        async_max_factor: 0,
    }
}

/// The CosmWasm gas an async call may use when `async_gas_limit` is 0.
pub const DEFAULT_ASYNC_GAS_LIMIT: u64 = 500_000;
/// The smallest `async_gas_limit` the chain accepts when one is set.
pub const MIN_ASYNC_GAS_LIMIT: u64 = 250_000;
/// The largest `async_gas_limit` the chain accepts.
pub const MAX_ASYNC_GAS_LIMIT: u64 = 10_000_000;
/// `async_max_factor` unit: 1,000,000 = 1x the base wasm price.
pub const ASYNC_FACTOR_ONE: u64 = 1_000_000;
/// How many queued calls one sender may have pending at a time (chain
/// default from v3.2.8).
pub const MAX_PENDING_PER_SENDER: u32 = 100;

/// Whether a target VM string names CosmWasm (`"cosmwasm"`, `"wasm"`,
/// `"VM_TYPE_WASM"`, `"VM_TYPE_COSMWASM"`, any case).
pub fn is_cosmwasm_vm(vm: &str) -> bool {
    matches!(
        vm.trim().to_ascii_lowercase().as_str(),
        "cosmwasm" | "wasm" | "vm_type_wasm" | "vm_type_cosmwasm"
    )
}

/// Checks the async CosmWasm gas fields of a `MsgCrossVMCall` (chain v3.2.8):
/// both are only for a queued (`queue = true`) call into CosmWasm, and a set
/// `async_gas_limit` is in `250,000..=10,000,000`. Zero means the chain
/// default for either.
///
/// # Errors
///
/// [`Error::InvalidInput`](crate::Error::InvalidInput) naming the rule.
pub fn validate_async_gas(
    target_vm: &str,
    queue: bool,
    async_gas_limit: u64,
    async_max_factor: u64,
) -> crate::Result<()> {
    if async_gas_limit == 0 && async_max_factor == 0 {
        return Ok(());
    }
    let bad = |m: String| crate::Error::InvalidInput(format!("cross-VM call: {m}"));
    if !queue {
        return Err(bad(
            "async_gas_limit / async_max_factor apply only to a queued (async) call".into(),
        ));
    }
    if !is_cosmwasm_vm(target_vm) {
        return Err(bad(format!(
            "async_gas_limit / async_max_factor apply only to calls into CosmWasm, not {target_vm:?}"
        )));
    }
    if async_gas_limit != 0
        && !(MIN_ASYNC_GAS_LIMIT..=MAX_ASYNC_GAS_LIMIT).contains(&async_gas_limit)
    {
        return Err(bad(format!(
            "async_gas_limit {async_gas_limit} is outside {MIN_ASYNC_GAS_LIMIT}..={MAX_ASYNC_GAS_LIMIT} \
             (0 means {DEFAULT_ASYNC_GAS_LIMIT})"
        )));
    }
    Ok(())
}

/// Builds a queued (async) `MsgCrossVMCall` into CosmWasm with its gas terms
/// (chain v3.2.8).
///
/// `async_gas_limit` is the contract execution the call may use, in base gas
/// (0 = 500,000; a set value is 250,000..=10,000,000). `async_max_factor` is
/// the highest wasm congestion factor the sender accepts, in millionths
/// (1,000,000 = 1x; 0 = four times the factor at submission). The call holds an
/// escrow of `async_gas_limit x factor x gas price` (about 0.2 QOR with the
/// defaults) that is refunded, less what it used, when it finishes; it also
/// pays a queue-slot fee, and a sender may have at most
/// [`MAX_PENDING_PER_SENDER`] calls pending.
///
/// # Errors
///
/// As [`validate_async_gas`] (the target must be CosmWasm).
#[allow(clippy::too_many_arguments)]
pub fn cross_vm_call_async(
    sender: impl Into<String>,
    source_vm: impl Into<String>,
    target_vm: impl Into<String>,
    target_contract: impl Into<String>,
    payload: Vec<u8>,
    funds: Vec<Coin>,
    async_gas_limit: u64,
    async_max_factor: u64,
) -> crate::Result<pb::MsgCrossVmCall> {
    let target_vm = target_vm.into();
    if !is_cosmwasm_vm(&target_vm) {
        return Err(crate::Error::InvalidInput(format!(
            "cross-VM call: async gas terms apply only to calls into CosmWasm, not {target_vm:?}"
        )));
    }
    validate_async_gas(&target_vm, true, async_gas_limit, async_max_factor)?;
    let mut m = cross_vm_call(
        sender,
        source_vm,
        target_vm,
        target_contract,
        payload,
        funds,
        true,
    );
    m.async_gas_limit = async_gas_limit;
    m.async_max_factor = async_max_factor;
    Ok(m)
}

/// Builds `MsgCrossVMCall` packed into an `Any`. See [`cross_vm_call`] for the
/// meaning of `source_vm` (not used for routing, but it must differ from
/// `target_vm`) and `queue` (the proto `async`).
#[allow(clippy::too_many_arguments)]
pub fn cross_vm_call_any(
    sender: impl Into<String>,
    source_vm: impl Into<String>,
    target_vm: impl Into<String>,
    target_contract: impl Into<String>,
    payload: Vec<u8>,
    funds: Vec<Coin>,
    queue: bool,
) -> Any {
    to_any(
        &cross_vm_call(
            sender,
            source_vm,
            target_vm,
            target_contract,
            payload,
            funds,
            queue,
        ),
        CROSS_VM_CALL,
    )
}

/// Builds `MsgProcessQueue`.
pub fn process_queue(authority: impl Into<String>) -> pb::MsgProcessQueue {
    pb::MsgProcessQueue {
        authority: authority.into(),
    }
}

/// Builds `MsgProcessQueue` packed into an `Any`.
pub fn process_queue_any(authority: impl Into<String>) -> Any {
    to_any(&process_queue(authority), PROCESS_QUEUE)
}

pub use pb::BridgeTargetPin;

/// Declares a params-update struct whose every field is an `Option`: `None`
/// is "not given", which the composer refuses, naming the field. Fields in
/// the trailing `optional { .. }` group are not required: `None` there means
/// the field's zero value (a newer release's field an older node lacks).
macro_rules! params_update {
    ($(#[$meta:meta])* $name:ident { $($(#[$fmeta:meta])* $field:ident : $ty:ty),+ $(,)? }
     $(optional { $($(#[$ometa:meta])* $ofield:ident : $oty:ty),+ $(,)? })?) => {
        $(#[$meta])*
        #[derive(Debug, Clone, Default, PartialEq)]
        pub struct $name {
            $($(#[$fmeta])* pub $field: Option<$ty>,)+
            $($($(#[$ometa])* pub $ofield: Option<$oty>,)+)?
        }

        impl $name {
            /// The names of the required fields that are not given (`None`).
            pub fn missing(&self) -> Vec<&'static str> {
                let mut out = Vec::new();
                $(if self.$field.is_none() { out.push(stringify!($field)); })+
                out
            }

            /// Returns `self` with every field `changes` gives (`Some`) replaced.
            pub fn merged(mut self, changes: &Self) -> Self {
                $(if let Some(v) = &changes.$field { self.$field = Some(v.clone()); })+
                $($(if let Some(v) = &changes.$ofield { self.$ofield = Some(v.clone()); })+)?
                self
            }
        }
    };
}
pub(crate) use params_update;

params_update! {
    /// Every field of crossvm `MsgUpdateParams` except `authority` (chain
    /// v3.2.8 shape, fields 2..18). The message replaces the parameters
    /// wholesale, so [`update_params`] requires each one to be given
    /// explicitly (`Some`, zero allowed where the chain allows it): a field
    /// left out would be set to zero, which for example wipes
    /// `bridge_target_pins`. Build it from the chain with
    /// [`fetch_params_update`] / [`update_params_from_current`].
    CrossvmParamsUpdate {
        /// Field 2.
        max_message_size: u64,
        /// Field 3.
        max_queue_size: u32,
        /// Field 4.
        queue_timeout_blocks: i64,
        /// Field 5.
        enabled: bool,
        /// Field 6: `"<vm>:<contract>"` entries; empty keeps the bridge shut.
        bridge_allowed_targets: Vec<String>,
        /// Field 7: pins of allowlist entries to a code id.
        bridge_target_pins: Vec<BridgeTargetPin>,
        /// Field 8 (0 = default).
        max_pending_per_sender: u32,
        /// Field 9 (0 = default 50,000,000).
        max_cosmos_tx_gas: u64,
        /// Field 10 (0 = default).
        record_retention_blocks: u64,
        /// Field 11 (0 = default).
        max_block_wasm_gas: u64,
        /// Field 12 (0 = default).
        max_tx_wasm_share_bps: u32,
        /// Field 13 (0 = default).
        max_block_level_wasm_gas: u64,
        /// Field 14 (0 = default).
        queue_wasm_reserve_bps: u32,
        /// Field 15 (0 = default).
        wasm_congestion_max_factor: u32,
        /// Field 16 (0 = default).
        wasm_congestion_target_bps: u32,
        /// Field 17 (0 = default).
        max_block_upload_bps: u32,
        /// Field 18 (0 = default).
        max_queue_timeouts_per_block: u32,
    }
    optional {
        /// Field 19 (chain v3.2.10): `svm:` allowlist entries in strict CPI
        /// mode. `None` = empty. Copied from the chain by
        /// [`update_params_from_current`], so an update keeps them.
        bridge_svm_strict_cpi: Vec<String>,
        /// Field 20 (chain v3.2.10): must be `true` for an update that takes
        /// an entry out of strict CPI mode while it stays listed, or relists
        /// an entry taken off the allowlist while strict without strict mode.
        /// `None` = `false`.
        clear_bridge_svm_strict_cpi: bool,
    }
}

impl CrossvmParamsUpdate {
    /// Every field from a typed `Query/Params` answer (the values in force).
    pub fn from_query(q: &pb::QueryParamsResponse) -> Self {
        Self {
            max_message_size: Some(q.max_message_size),
            max_queue_size: Some(q.max_queue_size),
            queue_timeout_blocks: Some(q.queue_timeout_blocks),
            enabled: Some(q.enabled),
            bridge_allowed_targets: Some(q.bridge_allowed_targets.clone()),
            bridge_target_pins: Some(q.bridge_target_pins.clone()),
            max_pending_per_sender: Some(q.max_pending_per_sender),
            max_cosmos_tx_gas: Some(q.max_cosmos_tx_gas),
            record_retention_blocks: Some(q.record_retention_blocks),
            max_block_wasm_gas: Some(q.max_block_wasm_gas),
            max_tx_wasm_share_bps: Some(q.max_tx_wasm_share_bps),
            max_block_level_wasm_gas: Some(q.max_block_level_wasm_gas),
            queue_wasm_reserve_bps: Some(q.queue_wasm_reserve_bps),
            wasm_congestion_max_factor: Some(q.wasm_congestion_max_factor),
            wasm_congestion_target_bps: Some(q.wasm_congestion_target_bps),
            max_block_upload_bps: Some(q.max_block_upload_bps),
            max_queue_timeouts_per_block: Some(q.max_queue_timeouts_per_block),
            bridge_svm_strict_cpi: Some(q.bridge_svm_strict_cpi.clone()),
            clear_bridge_svm_strict_cpi: None,
        }
    }

    /// Every field from the REST `/qorechain/crossvm/v1/params` JSON. The
    /// answer lists the values in force (defaults substituted for zero), so
    /// copying them is correct. A field the answer lacks stays `None`, which
    /// [`update_params`] then refuses (an older node).
    ///
    /// # Errors
    ///
    /// [`Error::InvalidResponse`](crate::Error::InvalidResponse) when a number
    /// does not parse.
    pub fn from_rest_json(v: &serde_json::Value) -> crate::Result<Self> {
        use crate::msg::json_num as n;
        let v = params_object(v);
        let pins = match v.get("bridge_target_pins") {
            None | Some(serde_json::Value::Null) => None,
            Some(list) => Some(
                list.as_array()
                    .map(|a| {
                        a.iter()
                            .map(|p| {
                                Ok(BridgeTargetPin {
                                    target: p["target"].as_str().unwrap_or_default().to_string(),
                                    code_id: n::<u64>(p, "code_id")?.unwrap_or(0),
                                    history_len: n::<u64>(p, "history_len")?.unwrap_or(0),
                                    // Chain v3.2.10 SVM pins: bytes come as base64 over REST.
                                    svm_code_hash: base64_field(p, "svm_code_hash")?,
                                    svm_deploy_slot: n::<u64>(p, "svm_deploy_slot")?.unwrap_or(0),
                                })
                            })
                            .collect::<crate::Result<Vec<_>>>()
                    })
                    .transpose()?
                    .unwrap_or_default(),
            ),
        };
        Ok(Self {
            max_message_size: n(v, "max_message_size")?,
            max_queue_size: n(v, "max_queue_size")?,
            queue_timeout_blocks: n(v, "queue_timeout_blocks")?,
            enabled: v.get("enabled").and_then(serde_json::Value::as_bool),
            bridge_allowed_targets: v.get("bridge_allowed_targets").and_then(|a| {
                a.as_array().map(|a| {
                    a.iter()
                        .filter_map(|t| t.as_str().map(str::to_string))
                        .collect()
                })
            }),
            bridge_target_pins: pins,
            max_pending_per_sender: n(v, "max_pending_per_sender")?,
            max_cosmos_tx_gas: n(v, "max_cosmos_tx_gas")?,
            record_retention_blocks: n(v, "record_retention_blocks")?,
            max_block_wasm_gas: n(v, "max_block_wasm_gas")?,
            max_tx_wasm_share_bps: n(v, "max_tx_wasm_share_bps")?,
            max_block_level_wasm_gas: n(v, "max_block_level_wasm_gas")?,
            queue_wasm_reserve_bps: n(v, "queue_wasm_reserve_bps")?,
            wasm_congestion_max_factor: n(v, "wasm_congestion_max_factor")?,
            wasm_congestion_target_bps: n(v, "wasm_congestion_target_bps")?,
            max_block_upload_bps: n(v, "max_block_upload_bps")?,
            max_queue_timeouts_per_block: n(v, "max_queue_timeouts_per_block")?,
            bridge_svm_strict_cpi: string_list(v, "bridge_svm_strict_cpi"),
            clear_bridge_svm_strict_cpi: None,
        })
    }
}

/// The params object of a REST answer: the answer itself, or its `params`
/// member when it wraps them.
fn params_object(v: &serde_json::Value) -> &serde_json::Value {
    match v.get("params") {
        Some(p) if p.is_object() => p,
        _ => v,
    }
}

fn string_list(v: &serde_json::Value, field: &str) -> Option<Vec<String>> {
    v.get(field).and_then(|a| {
        a.as_array().map(|a| {
            a.iter()
                .filter_map(|t| t.as_str().map(str::to_string))
                .collect()
        })
    })
}

fn base64_field(v: &serde_json::Value, field: &str) -> crate::Result<Vec<u8>> {
    use base64::Engine as _;
    match v.get(field) {
        None | Some(serde_json::Value::Null) => Ok(Vec::new()),
        Some(serde_json::Value::String(s)) if s.is_empty() => Ok(Vec::new()),
        Some(serde_json::Value::String(s)) => base64::engine::general_purpose::STANDARD
            .decode(s)
            .map_err(|_| {
                crate::Error::InvalidResponse(format!("params field {field:?} is not base64"))
            }),
        Some(_) => Err(crate::Error::InvalidResponse(format!(
            "params field {field:?} is not base64"
        ))),
    }
}

/// The entries taken off the bridge allowlist while in strict CPI mode
/// (`bridge_svm_strict_delisted`, Query/Params field 20, chain v3.2.10) from
/// the REST `/qorechain/crossvm/v1/params` JSON. Not part of
/// `MsgUpdateParams`. Empty when the node does not report it.
pub fn strict_delisted_from_rest_json(v: &serde_json::Value) -> Vec<String> {
    string_list(params_object(v), "bridge_svm_strict_delisted").unwrap_or_default()
}

/// Reads `bridge_svm_strict_delisted` (see [`strict_delisted_from_rest_json`]).
///
/// # Errors
///
/// Transport / HTTP errors.
pub async fn fetch_strict_delisted(rest: &crate::query::RestClient) -> crate::Result<Vec<String>> {
    Ok(strict_delisted_from_rest_json(
        &rest.get(PARAMS_PATH, &[]).await?,
    ))
}

/// The protocol switch that opens the EVM bridge to SVM programs (chain
/// v3.2.10).
pub const CROSSVM_BRIDGE_SVM_FEATURE: &str = "crossvm-bridge-svm";

/// Programs the SVM runtime runs natively (System, SPL Token, associated
/// token, Memo, address lookup tables). The bridge lists them unpinned only,
/// and the chain refuses them in strict CPI mode.
pub const SVM_BRIDGE_BUILTIN_PROGRAMS: &[&str] = &[
    "11111111111111111111111111111111",
    "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
    "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL",
    "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr",
    "AddressLookupTab1e1111111111111111111111111",
];

/// Whether the network behind `rest` admits `svm:` bridge entries. The
/// protocol switch [`CROSSVM_BRIDGE_SVM_FEATURE`] decides (a network may skip
/// straight to a later release); only when the node does not list it does
/// this fall back to the exact upgrade plan
/// [`crate::upgrades::CHAIN_UPGRADE_V3_2_10`].
///
/// # Errors
///
/// When the network cannot be asked: never read that as "off".
pub async fn is_crossvm_bridge_svm_enabled(rest: &crate::query::RestClient) -> crate::Result<bool> {
    use crate::protocol_features::{read_protocol_feature, ProtocolFeatureState};
    match read_protocol_feature(rest, CROSSVM_BRIDGE_SVM_FEATURE).await? {
        ProtocolFeatureState::Enabled => Ok(true),
        ProtocolFeatureState::Disabled => Ok(false),
        ProtocolFeatureState::NotServed => {
            crate::upgrades::is_upgrade_applied(rest, crate::upgrades::CHAIN_UPGRADE_V3_2_10, None)
                .await
        }
    }
}

/// What [`update_params_with`] knows about the network beyond the message.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CrossvmValidateOptions {
    /// The network runs chain v3.2.10 (`crossvm-bridge-svm`, see
    /// [`is_crossvm_bridge_svm_enabled`]): `svm:<program>` entries, their pins
    /// and `bridge_svm_strict_cpi` are admitted. Off (the default), they are
    /// refused as the chain below v3.2.10 refuses them.
    pub svm_bridge: bool,
    /// `bridge_svm_strict_cpi` in force. When given, an update that keeps a
    /// strict entry listed but drops it from strict mode is refused unless
    /// `clear_bridge_svm_strict_cpi` is set, as the chain refuses it.
    pub current_strict_cpi: Option<Vec<String>>,
    /// `bridge_svm_strict_delisted` in force: entries taken off the allowlist
    /// while strict. When given, relisting one without strict mode is refused
    /// unless `clear_bridge_svm_strict_cpi` is set, as the chain refuses it.
    pub current_strict_delisted: Option<Vec<String>>,
}

impl CrossvmParamsUpdate {
    /// Whether the update touches the SVM bridge at all: an `svm:` entry, a
    /// strict CPI entry or the clear flag.
    pub fn has_svm_bridge_entries(&self) -> bool {
        self.bridge_allowed_targets
            .as_deref()
            .unwrap_or_default()
            .iter()
            .any(|t| t.starts_with("svm:"))
            || !self
                .bridge_svm_strict_cpi
                .as_deref()
                .unwrap_or_default()
                .is_empty()
            || self.clear_bridge_svm_strict_cpi == Some(true)
    }
}

/// The REST path of the crossvm parameters.
pub const PARAMS_PATH: &str = "/qorechain/crossvm/v1/params";

/// Reads the crossvm parameters in force over REST as a
/// [`CrossvmParamsUpdate`] with every field given.
///
/// # Errors
///
/// Transport / HTTP errors, or
/// [`Error::InvalidResponse`](crate::Error::InvalidResponse).
pub async fn fetch_params_update(
    rest: &crate::query::RestClient,
) -> crate::Result<CrossvmParamsUpdate> {
    CrossvmParamsUpdate::from_rest_json(&rest.get(PARAMS_PATH, &[]).await?)
}

/// The way to build a crossvm params proposal: reads the parameters in force
/// ([`fetch_params_update`]), applies the fields `changes` gives (`Some`) and
/// builds `MsgUpdateParams` with [`update_params`], so nothing is reset by
/// accident.
///
/// # Errors
///
/// As [`fetch_params_update`] and [`update_params`].
///
/// From chain v3.2.10 the update is also checked against the SVM bridge rules
/// (see [`update_params_from_current_with`]); whether the network admits
/// `svm:` entries is asked from it only when the update carries any.
pub async fn update_params_from_current(
    rest: &crate::query::RestClient,
    authority: impl Into<String>,
    changes: &CrossvmParamsUpdate,
) -> crate::Result<pb::MsgUpdateParams> {
    update_params_from_current_with(rest, authority, changes, None).await
}

/// [`update_params_from_current`] with the SVM bridge decision given:
/// `svm_bridge` `Some(on)` says whether the network admits `svm:` entries
/// (chain v3.2.10); `None` asks the network
/// ([`is_crossvm_bridge_svm_enabled`]) when the update carries an `svm:`
/// entry, a strict CPI entry or the clear flag, and otherwise needs no answer
/// (the SVM rules have nothing to check).
///
/// The strict CPI list in force is copied, and an update that takes a listed
/// entry out of strict mode, or relists an entry taken off the allowlist while
/// strict (`bridge_svm_strict_delisted`) without strict mode, is refused
/// unless `clear_bridge_svm_strict_cpi` is set, as the chain refuses it.
///
/// # Errors
///
/// As [`fetch_params_update`], [`is_crossvm_bridge_svm_enabled`] and
/// [`update_params_with`].
pub async fn update_params_from_current_with(
    rest: &crate::query::RestClient,
    authority: impl Into<String>,
    changes: &CrossvmParamsUpdate,
    svm_bridge: Option<bool>,
) -> crate::Result<pb::MsgUpdateParams> {
    let body = rest.get(PARAMS_PATH, &[]).await?;
    let current = CrossvmParamsUpdate::from_rest_json(&body)?;
    let current_strict_cpi = current.bridge_svm_strict_cpi.clone().unwrap_or_default();
    let value = current.merged(changes);
    let svm_bridge = match svm_bridge {
        Some(on) => on,
        None if value.has_svm_bridge_entries() => is_crossvm_bridge_svm_enabled(rest).await?,
        None => false,
    };
    let opts = CrossvmValidateOptions {
        svm_bridge,
        current_strict_cpi: Some(current_strict_cpi),
        current_strict_delisted: svm_bridge.then(|| strict_delisted_from_rest_json(&body)),
    };
    update_params_with(authority, &value, &opts)
}

/// Builds crossvm `MsgUpdateParams` (chain v3.2.5, fields 7..18 from v3.2.8):
/// replace every crossvm parameter at once, among them the allowlist of
/// targets the EVM bridge precompile may call (`bridge_allowed_targets`, each
/// `"<vm>:<contract>"`, e.g. `"cosmwasm:qor1..."`; empty keeps the bridge shut)
/// and the code pins of those targets. Governance only: `authority` is the gov
/// module account.
///
/// Every field of `params` must be given (`Some`): the message replaces the
/// parameters wholesale, and a field left out would be zero (pins wiped).
/// Build a proposal with [`update_params_from_current`].
///
/// # Errors
///
/// [`Error::InvalidInput`](crate::Error::InvalidInput) naming the fields not
/// given, or when `authority` is empty, `max_message_size`, `max_queue_size`
/// or `queue_timeout_blocks` is not positive, a target is not
/// `"<vm>:<contract>"`, or a pin names a target that is not listed.
///
/// This is [`update_params_with`] with the default options: a network below
/// chain v3.2.10, where `svm:` entries and strict CPI mode are refused.
pub fn update_params(
    authority: impl Into<String>,
    params: &CrossvmParamsUpdate,
) -> crate::Result<pb::MsgUpdateParams> {
    update_params_with(authority, params, &CrossvmValidateOptions::default())
}

/// Builds crossvm `MsgUpdateParams` like [`update_params`], with the SVM
/// bridge rules of chain v3.2.10 decided by `opts`:
///
/// - `svm:` entries need `opts.svm_bridge` and a canonical base58 program
///   address; off, they are refused (they need chain v3.2.10), and so are a
///   non-empty `bridge_svm_strict_cpi` and the clear flag.
/// - A pin of an `svm:` entry has `code_id == 0`, `history_len == 0` and a
///   32-byte `svm_code_hash` (see
///   [`crate::crossvm_svm::bridge_svm_allowlist_entry`]); a pin of any other
///   entry has no SVM code hash and `svm_deploy_slot == 0`.
/// - Each strict CPI entry is a listed `svm:` entry, given once, and not a
///   built-in program ([`SVM_BRIDGE_BUILTIN_PROGRAMS`]).
/// - Unless `clear_bridge_svm_strict_cpi` is set: an entry of
///   `opts.current_strict_cpi` that stays listed must stay strict, and an
///   entry of `opts.current_strict_delisted` listed again must be strict.
///
/// # Errors
///
/// As [`update_params`], plus the rules above.
pub fn update_params_with(
    authority: impl Into<String>,
    params: &CrossvmParamsUpdate,
    opts: &CrossvmValidateOptions,
) -> crate::Result<pb::MsgUpdateParams> {
    let authority = authority.into();
    let bad = |m: String| crate::Error::InvalidInput(format!("crossvm update_params: {m}"));
    if authority.is_empty() {
        return Err(bad("authority is required".into()));
    }
    let missing = params.missing();
    if !missing.is_empty() {
        return Err(bad(format!(
            "every field must be given (the message replaces all parameters); missing: {}. \
             Copy the current values with update_params_from_current",
            missing.join(", ")
        )));
    }
    let p = params.clone();
    let (max_message_size, max_queue_size, queue_timeout_blocks) = (
        p.max_message_size.unwrap_or_default(),
        p.max_queue_size.unwrap_or_default(),
        p.queue_timeout_blocks.unwrap_or_default(),
    );
    if max_message_size == 0 || max_queue_size == 0 || queue_timeout_blocks <= 0 {
        return Err(bad(
            "max_message_size, max_queue_size and queue_timeout_blocks must be positive".into(),
        ));
    }
    let bridge_allowed_targets = p.bridge_allowed_targets.unwrap_or_default();
    for t in &bridge_allowed_targets {
        match t.split_once(':') {
            Some(("svm", program)) if !program.is_empty() => {
                if !opts.svm_bridge {
                    return Err(bad(format!(
                        "bridge target {t:?}: svm: entries need chain v3.2.10 \
                         (set CrossvmValidateOptions::svm_bridge on such a network)"
                    )));
                }
                if !crate::crossvm_svm::is_canonical_svm_program(program) {
                    return Err(bad(format!(
                        "bridge target {t:?}: invalid program address (canonical base58 of 32 bytes)"
                    )));
                }
            }
            Some((vm, contract)) if !vm.is_empty() && !contract.is_empty() => {}
            _ => {
                return Err(bad(format!(
                    "bridge target {t:?} is not \"<vm>:<contract>\""
                )))
            }
        }
    }
    let bridge_target_pins = p.bridge_target_pins.unwrap_or_default();
    for pin in &bridge_target_pins {
        if !bridge_allowed_targets.contains(&pin.target) {
            return Err(bad(format!(
                "pin target {:?} is not listed in bridge_allowed_targets",
                pin.target
            )));
        }
        if pin.target.starts_with("svm:") {
            if pin.code_id != 0 || pin.history_len != 0 {
                return Err(bad(format!(
                    "pin {:?} names an SVM program and cannot carry a CosmWasm code",
                    pin.target
                )));
            }
            if pin.svm_code_hash.len() != 32 {
                return Err(bad(format!(
                    "pin {:?} has no 32-byte SVM code hash",
                    pin.target
                )));
            }
            continue;
        }
        if !pin.svm_code_hash.is_empty() || pin.svm_deploy_slot != 0 {
            return Err(bad(format!(
                "pin {:?} names no SVM program and cannot carry an SVM code hash",
                pin.target
            )));
        }
        if pin.code_id == 0 {
            return Err(bad(format!("pin {:?} has no code_id", pin.target)));
        }
    }
    let bridge_svm_strict_cpi = p.bridge_svm_strict_cpi.unwrap_or_default();
    let clear_bridge_svm_strict_cpi = p.clear_bridge_svm_strict_cpi.unwrap_or_default();
    if !bridge_svm_strict_cpi.is_empty() && !opts.svm_bridge {
        return Err(bad("bridge_svm_strict_cpi needs chain v3.2.10 \
             (set CrossvmValidateOptions::svm_bridge on such a network)"
            .into()));
    }
    if clear_bridge_svm_strict_cpi && !opts.svm_bridge {
        return Err(bad("clear_bridge_svm_strict_cpi needs chain v3.2.10".into()));
    }
    let mut strict_seen: Vec<&str> = Vec::new();
    for e in &bridge_svm_strict_cpi {
        if !e.starts_with("svm:") || !bridge_allowed_targets.contains(e) {
            return Err(bad(format!(
                "bridge strict CPI entry {e:?} names no listed svm: entry"
            )));
        }
        if strict_seen.contains(&e.as_str()) {
            return Err(bad(format!(
                "bridge strict CPI entry {e:?} is listed twice"
            )));
        }
        if SVM_BRIDGE_BUILTIN_PROGRAMS.contains(&&e["svm:".len()..]) {
            return Err(bad(format!(
                "{e} is a built-in program; strict CPI mode is refused for built-in programs"
            )));
        }
        strict_seen.push(e);
    }
    if !clear_bridge_svm_strict_cpi {
        let not_strict = |list: &Option<Vec<String>>| -> Vec<String> {
            list.as_deref()
                .unwrap_or_default()
                .iter()
                .filter(|e| {
                    bridge_allowed_targets.contains(e) && !strict_seen.contains(&e.as_str())
                })
                .cloned()
                .collect()
        };
        let relisted = not_strict(&opts.current_strict_delisted);
        if !relisted.is_empty() {
            return Err(bad(format!(
                "{} was taken off the allowlist while in strict CPI mode; \
                 list it in bridge_svm_strict_cpi again, or set clear_bridge_svm_strict_cpi",
                relisted.join(", ")
            )));
        }
        let dropped = not_strict(&opts.current_strict_cpi);
        if !dropped.is_empty() {
            return Err(bad(format!(
                "the update takes {} out of strict CPI mode while it stays listed; \
                 set clear_bridge_svm_strict_cpi if that is intended",
                dropped.join(", ")
            )));
        }
    }
    Ok(pb::MsgUpdateParams {
        authority,
        max_message_size,
        max_queue_size,
        queue_timeout_blocks,
        enabled: p.enabled.unwrap_or_default(),
        bridge_allowed_targets,
        bridge_target_pins,
        max_pending_per_sender: p.max_pending_per_sender.unwrap_or_default(),
        max_cosmos_tx_gas: p.max_cosmos_tx_gas.unwrap_or_default(),
        record_retention_blocks: p.record_retention_blocks.unwrap_or_default(),
        max_block_wasm_gas: p.max_block_wasm_gas.unwrap_or_default(),
        max_tx_wasm_share_bps: p.max_tx_wasm_share_bps.unwrap_or_default(),
        max_block_level_wasm_gas: p.max_block_level_wasm_gas.unwrap_or_default(),
        queue_wasm_reserve_bps: p.queue_wasm_reserve_bps.unwrap_or_default(),
        wasm_congestion_max_factor: p.wasm_congestion_max_factor.unwrap_or_default(),
        wasm_congestion_target_bps: p.wasm_congestion_target_bps.unwrap_or_default(),
        max_block_upload_bps: p.max_block_upload_bps.unwrap_or_default(),
        max_queue_timeouts_per_block: p.max_queue_timeouts_per_block.unwrap_or_default(),
        bridge_svm_strict_cpi,
        clear_bridge_svm_strict_cpi,
    })
}

/// Packs a crossvm `MsgUpdateParams` into an `Any`.
pub fn update_params_any(params: &pb::MsgUpdateParams) -> Any {
    to_any(params, UPDATE_PARAMS)
}
