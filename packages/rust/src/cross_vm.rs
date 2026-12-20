//! High-level unified cross-VM call helper for QoreChain's `x/crossvm` module.
//!
//! QoreChain runs multiple VMs (EVM, CosmWasm, SVM) over one state machine. The
//! `x/crossvm` module routes a single `MsgCrossVMCall` from a source VM to a
//! target VM - e.g. an EVM dApp triggering a CosmWasm contract, or an SVM
//! program calling into the EVM. This helper mirrors the canonical TypeScript
//! SDK's `crossVm` surface: it builds, signs, and broadcasts one (or many)
//! `MsgCrossVMCall` without the caller hand-assembling protobuf or remembering
//! the type URL.
//!
//! Construct a [`CrossVm`] with the signer's key material and account context
//! (chain id, account number, sequence), then:
//!
//! - [`CrossVm::call`] - build + sign + broadcast one cross-VM call.
//! - [`CrossVm::build_call`] - build + sign only (returns the
//!   [`BuiltTx`](crate::tx::BuiltTx) for inspection or deferred broadcast).
//! - [`CrossVm::call_atomic`] - pack N calls into **one** tx so they settle
//!   atomically (all-or-nothing in a single block).
//! - [`CrossVm::get_message`] - read a routed message's status via
//!   `qor_getCrossVMMessage`.
//! - [`CrossVm::call_with_responses`] / [`CrossVm::call_atomic_with_responses`] -
//!   the same writes, with the chain's [`CrossVmCallResponse`] decoded.
//!
//! ## Immediate vs queued (chain v3.1.97)
//!
//! A call executes **inside the transaction** by default and the chain returns
//! the callee's answer: [`CrossVmCallResponse::data`] carries the return value,
//! with `executed = true` and the `gas_used` it cost. Set
//! [`CallOptions::queue`] (the proto's `async` field) to only enqueue the message
//! for a later `MsgProcessQueue` dispatch; the response then carries just the
//! message id, and the outcome is read afterwards with [`CrossVm::get_message`].
//!
//! ## Payload
//!
//! [`Payload`] is either:
//! - [`Payload::Raw`] - opaque bytes, used as-is. This is the form for EVM
//!   targets: the SDK does not ABI-encode high-level EVM calls in Rust (that is
//!   TypeScript-only); pass already-encoded calldata.
//! - [`Payload::CosmWasm`] - a `serde_json::Value`, serialized to its compact
//!   UTF-8 JSON bytes (the execute-msg form a CosmWasm contract expects).
//!
//! ## VM types
//!
//! The accepted VM strings are [`VM_TYPE_EVM`], [`VM_TYPE_COSMWASM`], and
//! [`VM_TYPE_SVM`].
//!
//! From chain v3.1.97 the **source** VM is not used for routing: the chain
//! derives the origin lane from the execution context instead of trusting the
//! caller's self-description. It is still checked, though: the chain refuses a
//! call whose source VM equals its target VM. An unset (empty) source defaults
//! to [`VM_TYPE_EVM`], or to [`VM_TYPE_COSMWASM`] when the target is
//! [`VM_TYPE_EVM`] (see [`default_source_vm`]); a source set equal to the
//! target is refused locally, before anything is signed.
//!
//! ## Async gas terms need chain v3.2.8
//!
//! [`CallOptions::async_gas_limit`] (proto field 8) and
//! [`CallOptions::async_max_factor`] (proto field 9) exist only from chain
//! v3.2.8. A node below it cannot parse a message that sets them and refuses
//! the transaction with an unclear decoding error. Before signing a call that
//! sets either, the SDK reads the network's protocol feature switches
//! ([`require_async_gas_supported`]): field 8 needs
//! [`CROSSVM_ASYNC_GAS_PRICED_FEATURE`] on, field 9 needs
//! [`CROSSVM_ASYNC_ESCROW_FEATURE`] on. A switch that is off, absent or not
//! served means the network is older than v3.2.8, and the call is refused with
//! a clear error before anything is signed. The async `call*` methods and
//! [`CrossVm::build_atomic_auto`] run the check against [`CrossVm::rest_url`];
//! the network-free [`CrossVm::build_call`] / [`CrossVm::build_atomic`] refuse
//! the fields (they cannot ask), and [`CrossVm::build_call_unchecked`] /
//! [`CrossVm::build_atomic_unchecked`] are the explicit opt-out for a caller
//! who already knows the network runs v3.2.8. Calls that leave both fields at
//! 0 make no request.

use crate::error::{Error, Result};
use crate::msg::crossvm::{
    cross_vm_call, validate_async_gas, CROSS_VM_CALL, CROSS_VM_CALL_RESPONSE,
};
use crate::msg::to_any;
use crate::proto::qorechain::crossvm::v1 as pb;
use crate::query::QorClient;
use crate::tx::{
    broadcast, calculate_fee, send_messages, BroadcastMode, BuiltTx, Coin as TxCoin, Fee, GasPrice,
    SendMessagesParams, DEFAULT_GAS_PRICE, GAS_AUTO,
};
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use cosmrs::proto::cosmos::base::v1beta1::Coin as ProtoCoin;
use prost::Message;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// The protocol feature switch that must be on before a `MsgCrossVMCall` may
/// set `async_gas_limit` (proto field 8, chain v3.2.8).
pub const CROSSVM_ASYNC_GAS_PRICED_FEATURE: &str = "crossvm-async-gas-priced";

/// The protocol feature switch that must be on before a `MsgCrossVMCall` may
/// set `async_max_factor` (proto field 9, chain v3.2.8).
pub const CROSSVM_ASYNC_ESCROW_FEATURE: &str = "crossvm-async-escrow";

/// How long a successful switch answer for [`require_async_gas_supported`] is
/// cached per REST URL. Errors are never cached.
pub const CROSSVM_ASYNC_GAS_CACHE_TTL: Duration = Duration::from_secs(60);

/// `(rest_url, switch)` to `(on, when)`.
type AsyncGasCache = HashMap<(String, &'static str), (bool, Instant)>;

static ASYNC_GAS_CACHE: Mutex<Option<AsyncGasCache>> = Mutex::new(None);

/// Refuses, before anything is signed, a set of calls that sets
/// `async_gas_limit` (field 8) or `async_max_factor` (field 9) on a network
/// that does not accept them (below chain v3.2.8).
///
/// Field 8 needs [`CROSSVM_ASYNC_GAS_PRICED_FEATURE`] listed and enabled in the
/// node's protocol feature switches, field 9 needs
/// [`CROSSVM_ASYNC_ESCROW_FEATURE`]. There is no upgrade-plan fall back: a node
/// that does not serve the switches is older than v3.2.8. When both fields are
/// 0 on every call, no request is made. One request answers both switches;
/// successful answers are cached per REST URL for
/// [`CROSSVM_ASYNC_GAS_CACHE_TTL`].
///
/// # Errors
///
/// - [`Error::InvalidInput`] when a field is set and its switch is off,
///   absent or not served (HTTP 404 / 501, empty list), or when a field is set
///   and `rest_url` is empty.
/// - [`Error::Transport`] when the network could not be asked (transport
///   error, timeout, another HTTP error, unparsable answer).
pub async fn require_async_gas_supported(rest_url: &str, opts: &[CallOptions]) -> Result<()> {
    let mut needed: Vec<(&'static str, &'static str)> = Vec::new();
    if opts.iter().any(|o| o.async_gas_limit != 0) {
        needed.push((
            "async_gas_limit (field 8)",
            CROSSVM_ASYNC_GAS_PRICED_FEATURE,
        ));
    }
    if opts.iter().any(|o| o.async_max_factor != 0) {
        needed.push(("async_max_factor (field 9)", CROSSVM_ASYNC_ESCROW_FEATURE));
    }
    if needed.is_empty() {
        return Ok(());
    }
    let base = rest_url.trim().trim_end_matches('/');
    if base.is_empty() {
        return Err(Error::InvalidInput(format!(
            "MsgCrossVMCall {} requires chain v3.2.8, and with no REST URL the SDK cannot ask \
             the network whether it runs it; set rest_url, leave the field 0, or build with \
             build_atomic_unchecked if you know the network runs v3.2.8",
            needed[0].0
        )));
    }
    let mut states: Vec<bool> = Vec::with_capacity(needed.len());
    let mut missing: Vec<usize> = Vec::new();
    {
        let cache = ASYNC_GAS_CACHE.lock().unwrap_or_else(|p| p.into_inner());
        for (i, (_, switch)) in needed.iter().enumerate() {
            match cache
                .as_ref()
                .and_then(|m| m.get(&(base.to_string(), *switch)))
            {
                Some((on, at)) if at.elapsed() < CROSSVM_ASYNC_GAS_CACHE_TTL => states.push(*on),
                _ => {
                    states.push(false);
                    missing.push(i);
                }
            }
        }
    }
    if !missing.is_empty() {
        let rest = crate::query::RestClient::new(base.to_string());
        let answer = rest
            .get(crate::protocol_features::PROTOCOL_FEATURES_PATH, &[])
            .await;
        let cannot_ask = |e: Error| {
            Error::Transport(format!(
                "cannot ask {base} for its protocol feature switches ({e}), so the SDK cannot \
                 tell whether the network accepts MsgCrossVMCall async gas terms (chain \
                 v3.2.8); retry, or leave async_gas_limit and async_max_factor 0"
            ))
        };
        let body = match answer {
            Ok(body) => Some(body),
            // 404 / 501: the switches are not served, so none is on.
            Err(e) => match crate::protocol_features::classify_protocol_feature(
                Err(e),
                needed[missing[0]].1,
            ) {
                Ok(_) => None,
                Err(e) => return Err(cannot_ask(e)),
            },
        };
        let mut cache = ASYNC_GAS_CACHE.lock().unwrap_or_else(|p| p.into_inner());
        let map = cache.get_or_insert_with(HashMap::new);
        for i in missing {
            let switch = needed[i].1;
            let on = match &body {
                None => false,
                Some(b) => {
                    crate::protocol_features::classify_protocol_feature(Ok(b.clone()), switch)
                        .map_err(cannot_ask)?
                        == crate::protocol_features::ProtocolFeatureState::Enabled
                }
            };
            states[i] = on;
            map.insert((base.to_string(), switch), (on, Instant::now()));
        }
    }
    for ((field, switch), on) in needed.iter().zip(states) {
        if !on {
            return Err(Error::InvalidInput(format!(
                "MsgCrossVMCall {field} requires chain v3.2.8 (switch {switch} is not on at \
                 {base}); leave it 0 on this network"
            )));
        }
    }
    Ok(())
}

/// Forgets cached [`require_async_gas_supported`] answers (tests, network
/// switches).
pub fn clear_async_gas_cache() {
    *ASYNC_GAS_CACHE.lock().unwrap_or_else(|p| p.into_inner()) = None;
}

/// The EVM VM-type string.
pub const VM_TYPE_EVM: &str = "evm";
/// The CosmWasm VM-type string.
pub const VM_TYPE_COSMWASM: &str = "cosmwasm";
/// The SVM (Solana VM) VM-type string.
pub const VM_TYPE_SVM: &str = "svm";

/// The set of valid VM-type strings.
pub const VM_TYPES: &[&str] = &[VM_TYPE_EVM, VM_TYPE_COSMWASM, VM_TYPE_SVM];

/// The source VM used when [`CallOptions::source_vm`] is unset:
/// [`VM_TYPE_EVM`], or [`VM_TYPE_COSMWASM`] when the target is [`VM_TYPE_EVM`]
/// (the chain refuses a call whose source and target VM are the same).
pub fn default_source_vm(target_vm: &str) -> &'static str {
    if target_vm == VM_TYPE_EVM {
        VM_TYPE_COSMWASM
    } else {
        VM_TYPE_EVM
    }
}

/// The payload of a cross-VM call.
#[derive(Debug, Clone)]
pub enum Payload {
    /// Opaque bytes, used as-is (the form for EVM targets: pass ABI-encoded
    /// calldata).
    Raw(Vec<u8>),
    /// A JSON value serialized to compact UTF-8 bytes (the CosmWasm execute-msg
    /// form).
    CosmWasm(Value),
}

impl Payload {
    /// Resolves the payload to its on-wire bytes.
    pub fn to_bytes(&self) -> Result<Vec<u8>> {
        match self {
            Payload::Raw(b) => Ok(b.clone()),
            Payload::CosmWasm(v) => serde_json::to_vec(v)
                .map_err(|e| Error::InvalidResponse(format!("serialize cosmwasm payload: {e}"))),
        }
    }
}

impl From<Vec<u8>> for Payload {
    fn from(b: Vec<u8>) -> Self {
        Payload::Raw(b)
    }
}

impl From<Value> for Payload {
    fn from(v: Value) -> Self {
        Payload::CosmWasm(v)
    }
}

/// Options for a single cross-VM call.
#[derive(Debug, Clone)]
pub struct CallOptions {
    /// Source VM type. When empty, [`default_source_vm`] picks one that
    /// differs from the target ([`VM_TYPE_EVM`], or [`VM_TYPE_COSMWASM`] for an
    /// EVM target).
    ///
    /// **Not used for routing** (chain v3.1.97 and later): the chain derives the
    /// origin lane from the execution context rather than from the caller's own
    /// description of itself, so setting it cannot change where the call is
    /// credited from. It must still differ from [`CallOptions::target_vm`]: the
    /// chain refuses a call whose source and target VM are the same, and the
    /// SDK refuses it locally before signing.
    pub source_vm: String,
    /// Target VM type (e.g. [`VM_TYPE_COSMWASM`]).
    pub target_vm: String,
    /// The target contract address/identifier in the target VM's address space.
    pub target_contract: String,
    /// The call payload (raw bytes or a CosmWasm JSON value).
    pub payload: Payload,
    /// Funds to send with the call.
    pub funds: Vec<TxCoin>,
    /// Queue the call instead of executing it now (the proto's `async` field).
    ///
    /// `false` (the default) executes the call within this transaction and returns
    /// the callee's answer in [`CrossVmCallResponse::data`]. `true` only enqueues
    /// the message for a later `MsgProcessQueue` dispatch, so the response carries
    /// `executed == false` and no data - read the outcome later with
    /// [`CrossVm::get_message`].
    pub queue: bool,
    /// For a queued call into CosmWasm (chain v3.2.8): the contract execution
    /// it may use, in base gas. `0` = the chain default (500,000); a set value
    /// is 250,000..=10,000,000. Refused on a synchronous call or another VM.
    pub async_gas_limit: u64,
    /// For a queued call into CosmWasm (chain v3.2.8): the highest wasm
    /// congestion factor accepted, in millionths (1,000,000 = 1x). `0` = four
    /// times the factor at submission. Refused on a synchronous call or
    /// another VM.
    pub async_max_factor: u64,
}

impl CallOptions {
    /// Creates options with the given target VM, contract, and payload, defaulting
    /// `source_vm` to [`default_source_vm`] for the target ([`VM_TYPE_EVM`], or
    /// [`VM_TYPE_COSMWASM`] for an EVM target), no funds, and immediate
    /// (non-queued) execution.
    pub fn new(
        target_vm: impl Into<String>,
        target_contract: impl Into<String>,
        payload: impl Into<Payload>,
    ) -> Self {
        let target_vm = target_vm.into();
        Self {
            source_vm: default_source_vm(&target_vm).to_string(),
            target_vm,
            target_contract: target_contract.into(),
            payload: payload.into(),
            funds: Vec::new(),
            queue: false,
            async_gas_limit: 0,
            async_max_factor: 0,
        }
    }

    /// Sets the async CosmWasm gas terms (chain v3.2.8, see
    /// [`CallOptions::async_gas_limit`] and [`CallOptions::async_max_factor`])
    /// and queues the call. The call holds an escrow of
    /// `async_gas_limit x factor x gas price` (about 0.2 QOR with the defaults),
    /// refunded less what it used when it finishes, and pays a queue-slot fee;
    /// a sender may have at most 100 calls pending.
    pub fn async_gas(mut self, async_gas_limit: u64, async_max_factor: u64) -> Self {
        self.queue = true;
        self.async_gas_limit = async_gas_limit;
        self.async_max_factor = async_max_factor;
        self
    }

    /// Overrides the source VM.
    ///
    /// Not used for routing, but it must differ from the target VM (see
    /// [`CallOptions::source_vm`]).
    pub fn source_vm(mut self, vm: impl Into<String>) -> Self {
        self.source_vm = vm.into();
        self
    }

    /// Sets the funds carried with the call.
    pub fn funds(mut self, funds: Vec<TxCoin>) -> Self {
        self.funds = funds;
        self
    }

    /// Queues the call for later `MsgProcessQueue` dispatch instead of executing
    /// it now (the proto's `async` field).
    pub fn queue(mut self, queue: bool) -> Self {
        self.queue = queue;
        self
    }
}

/// A decoded `MsgCrossVMCallResponse` - what the chain answers for one
/// `MsgCrossVMCall` in the transaction.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct CrossVmCallResponse {
    /// The cross-VM message id assigned by the chain.
    pub message_id: String,
    /// Whether the call already ran. `false` for a queued
    /// ([`CallOptions::queue`]) call, whose result is not known yet.
    pub executed: bool,
    /// The callee's return value. Empty for a queued call.
    pub data: Vec<u8>,
    /// Gas consumed by the callee. `0` for a queued call.
    pub gas_used: u64,
}

impl CrossVmCallResponse {
    /// Decodes one `MsgCrossVMCallResponse` from its protobuf bytes.
    pub fn decode(bytes: &[u8]) -> Result<Self> {
        let pb = pb::MsgCrossVmCallResponse::decode(bytes)
            .map_err(|e| Error::InvalidResponse(format!("decode MsgCrossVMCallResponse: {e}")))?;
        Ok(Self {
            message_id: pb.message_id,
            executed: pb.executed,
            data: pb.data,
            gas_used: pb.gas_used,
        })
    }

    /// Extracts every `MsgCrossVMCallResponse` from a REST broadcast response
    /// (the JSON returned by [`crate::tx::broadcast`] / [`CrossVm::call`]).
    ///
    /// Reads `tx_response.msg_responses[]`, keeping the entries whose `type_url`
    /// is [`CROSS_VM_CALL_RESPONSE`] and base64-decoding their `value`. Returns an
    /// empty vector when the node did not include `msg_responses` - a `sync`
    /// broadcast answers before execution, so the results are only present once
    /// the tx is confirmed (see [`crate::tx::broadcast_and_wait`]).
    pub fn list_from_broadcast(resp: &Value) -> Result<Vec<Self>> {
        let responses = resp
            .get("tx_response")
            .and_then(|r| r.get("msg_responses"))
            .or_else(|| resp.get("msg_responses"))
            .and_then(|m| m.as_array());
        let Some(responses) = responses else {
            return Ok(Vec::new());
        };
        let mut out = Vec::new();
        for entry in responses {
            let type_url = entry
                .get("type_url")
                .or_else(|| entry.get("@type"))
                .and_then(|t| t.as_str())
                .unwrap_or_default();
            if type_url != CROSS_VM_CALL_RESPONSE {
                continue;
            }
            let value = entry.get("value").and_then(|v| v.as_str()).unwrap_or("");
            let bytes = BASE64.decode(value).map_err(|e| {
                Error::InvalidResponse(format!("decode MsgCrossVMCallResponse base64: {e}"))
            })?;
            out.push(Self::decode(&bytes)?);
        }
        Ok(out)
    }
}

/// The signer/account context plus broadcast target for cross-VM calls.
///
/// Mirrors [`SendMessagesParams`] minus the messages: it carries the secp256k1
/// key pair, the chain id, the on-chain account number / sequence, the fee, and
/// the REST URL used to broadcast. An optional [`QorClient`] enables
/// [`CrossVm::get_message`].
#[derive(Debug, Clone)]
pub struct CrossVm {
    /// The signer's bech32 sender address.
    pub sender: String,
    /// The signer's 32-byte secp256k1 private key.
    pub private_key: Vec<u8>,
    /// The signer's 33-byte compressed secp256k1 public key.
    pub public_key: Vec<u8>,
    /// The chain id (e.g. `"qorechain-diana"`).
    pub chain_id: String,
    /// The signer's on-chain account number.
    pub account_number: u64,
    /// The signer's current account sequence (nonce).
    pub sequence: u64,
    /// The fee to pay. `fee.gas` must be an explicit gas limit or
    /// [`GAS_AUTO`]: a cross-VM call has no safe fixed
    /// gas (the first call of a CosmWasm code in a block costs several times a
    /// repeat), so an empty or zero gas is refused. With `"auto"` the async
    /// `call*` methods simulate the transaction, take at least 1.3x the
    /// simulated gas, and price it at
    /// [`DEFAULT_GAS_PRICE`].
    pub fee: Fee,
    /// The REST (LCD) URL used to broadcast (`/cosmos/tx/v1beta1/txs`).
    pub rest_url: String,
    /// Broadcast mode. Defaults to [`BroadcastMode::Sync`].
    pub mode: BroadcastMode,
    /// Optional `qor_*` client for [`CrossVm::get_message`].
    pub qor: Option<QorClient>,
}

impl CrossVm {
    /// Builds + signs a single `MsgCrossVMCall` into a broadcast-ready [`BuiltTx`]
    /// (does not broadcast).
    ///
    /// Network-free, so it refuses async gas terms (chain v3.2.8, see the
    /// module docs): use [`CrossVm::build_atomic_auto`] to check the network
    /// first, or [`CrossVm::build_call_unchecked`] to opt out.
    pub fn build_call(&self, opts: &CallOptions) -> Result<BuiltTx> {
        self.build_atomic(std::slice::from_ref(opts))
    }

    /// [`CrossVm::build_call`] without the network check on the async gas
    /// terms: the explicit opt-out for a caller who knows the network runs
    /// chain v3.2.8. A node below it refuses a call that sets them.
    pub fn build_call_unchecked(&self, opts: &CallOptions) -> Result<BuiltTx> {
        self.build_atomic_unchecked(std::slice::from_ref(opts))
    }

    /// Builds + signs a single `MsgCrossVMCall` and broadcasts it, returning the
    /// REST broadcast response JSON.
    pub async fn call(&self, opts: &CallOptions) -> Result<Value> {
        self.call_atomic(std::slice::from_ref(opts)).await
    }

    /// Builds + signs **one** tx containing N `MsgCrossVMCall` messages (atomic)
    /// and broadcasts it, returning the REST broadcast response JSON.
    pub async fn call_atomic(&self, opts: &[CallOptions]) -> Result<Value> {
        let built = self.build_atomic_auto(opts).await?;
        broadcast(&self.rest_url, &built.tx_raw_bytes, self.mode).await
    }

    /// Builds + signs like [`CrossVm::build_atomic`], resolving a
    /// [`GAS_AUTO`] gas by simulating against
    /// [`CrossVm::rest_url`] (at least 1.3x the simulated gas, priced at
    /// [`DEFAULT_GAS_PRICE`]).
    ///
    /// A call that sets async gas terms is first checked against the network
    /// ([`require_async_gas_supported`] on [`CrossVm::rest_url`]).
    ///
    /// # Errors
    ///
    /// As [`CrossVm::build_atomic_unchecked`], plus
    /// [`require_async_gas_supported`] and simulation errors.
    pub async fn build_atomic_auto(&self, opts: &[CallOptions]) -> Result<BuiltTx> {
        // Local checks first, then the network, then signing.
        self.messages(opts)?;
        require_async_gas_supported(&self.rest_url, opts).await?;
        if self.fee.gas.trim() != GAS_AUTO {
            return self.build_atomic_unchecked(opts);
        }
        let messages = self.messages(opts)?;
        let probe = self.sign(messages.clone(), Fee::default())?;
        let estimate =
            crate::tx::estimate_gas_wanted(&self.rest_url, &probe.tx_raw_bytes, 0.0).await?;
        let price = GasPrice::parse(DEFAULT_GAS_PRICE)?;
        let mut fee = calculate_fee(estimate.gas_wanted, 1.0, &price);
        fee.granter = self.fee.granter.clone();
        fee.payer = self.fee.payer.clone();
        self.sign(messages, fee)
    }

    /// Like [`CrossVm::call`], but also decodes the chain's
    /// `MsgCrossVMCallResponse`s - the message id plus, for a call that executed
    /// inline, the callee's `data`, the `executed` flag, and `gas_used`.
    ///
    /// The decoded vector is empty when the node's answer carried no
    /// `msg_responses` (a [`BroadcastMode::Sync`] broadcast returns before
    /// execution); the raw JSON is always returned so the caller can still read
    /// the tx hash and poll. A CheckTx refusal is [`crate::Error::Tx`] with the
    /// decoded refusal.
    pub async fn call_with_responses(
        &self,
        opts: &CallOptions,
    ) -> Result<(Value, Vec<CrossVmCallResponse>)> {
        let raw = self.call(opts).await?;
        crate::tx::check_broadcast_response(&raw)?;
        let decoded = CrossVmCallResponse::list_from_broadcast(&raw)?;
        Ok((raw, decoded))
    }

    /// Like [`CrossVm::call_atomic`], but also decodes one
    /// [`CrossVmCallResponse`] per packed `MsgCrossVMCall`, in message order.
    pub async fn call_atomic_with_responses(
        &self,
        opts: &[CallOptions],
    ) -> Result<(Value, Vec<CrossVmCallResponse>)> {
        let raw = self.call_atomic(opts).await?;
        crate::tx::check_broadcast_response(&raw)?;
        let decoded = CrossVmCallResponse::list_from_broadcast(&raw)?;
        Ok((raw, decoded))
    }

    /// Builds + signs one tx containing N `MsgCrossVMCall` messages (does not
    /// broadcast). Returns an error if `opts` is empty, if a call's async gas
    /// terms are invalid ([`crate::msg::crossvm::validate_async_gas`]), or if
    /// `fee.gas` is empty, zero or `"auto"` (use [`CrossVm::build_atomic_auto`]
    /// or the async `call*` methods for `"auto"`).
    ///
    /// Network-free, so a call that sets `async_gas_limit` or
    /// `async_max_factor` (chain v3.2.8) is refused: it cannot ask whether the
    /// network accepts them. Use [`CrossVm::build_atomic_auto`] (checks the
    /// network) or [`CrossVm::build_atomic_unchecked`] (explicit opt-out).
    pub fn build_atomic(&self, opts: &[CallOptions]) -> Result<BuiltTx> {
        // Local checks first; refuse before anything is signed.
        self.messages(opts)?;
        if opts
            .iter()
            .any(|o| o.async_gas_limit != 0 || o.async_max_factor != 0)
        {
            return Err(Error::InvalidInput(
                "MsgCrossVMCall async_gas_limit (field 8) / async_max_factor (field 9) require \
                 chain v3.2.8, and this network-free builder cannot ask whether the network \
                 runs it: use build_atomic_auto or call() (they check the network), \
                 build_atomic_unchecked if you know it runs v3.2.8, or leave both 0"
                    .into(),
            ));
        }
        self.build_atomic_unchecked(opts)
    }

    /// [`CrossVm::build_atomic`] without the network check on the async gas
    /// terms: the explicit opt-out for a caller who knows the network runs
    /// chain v3.2.8. A node below it refuses a call that sets them.
    pub fn build_atomic_unchecked(&self, opts: &[CallOptions]) -> Result<BuiltTx> {
        let gas = self.fee.gas.trim();
        if gas == GAS_AUTO {
            return Err(Error::InvalidInput(
                "cross_vm: fee.gas \"auto\" needs simulation; use build_atomic_auto or call()"
                    .into(),
            ));
        }
        if gas.is_empty() || gas.trim_start_matches('0').is_empty() {
            return Err(Error::InvalidInput(
                "cross_vm: set fee.gas to \"auto\" (simulation) or an explicit gas limit; a \
                 cross-VM call has no safe fixed gas (the first CosmWasm call of a code in a \
                 block costs several times a repeat)"
                    .into(),
            ));
        }
        let messages = self.messages(opts)?;
        self.sign(messages, self.fee.clone())
    }

    fn messages(&self, opts: &[CallOptions]) -> Result<Vec<cosmrs::Any>> {
        if opts.is_empty() {
            return Err(Error::InvalidResponse(
                "cross_vm: at least one call is required".into(),
            ));
        }
        let mut messages = Vec::with_capacity(opts.len());
        for o in opts {
            let source_vm = if o.source_vm.is_empty() {
                default_source_vm(&o.target_vm)
            } else {
                o.source_vm.as_str()
            };
            if source_vm == o.target_vm {
                return Err(Error::InvalidInput(format!(
                    "crossvm: source_vm and target_vm must be different (both are {source_vm}); \
                     the chain refuses such a call"
                )));
            }
            validate_async_gas(&o.target_vm, o.queue, o.async_gas_limit, o.async_max_factor)?;
            let payload = o.payload.to_bytes()?;
            let mut m = cross_vm_call(
                self.sender.clone(),
                source_vm,
                o.target_vm.clone(),
                o.target_contract.clone(),
                payload,
                to_proto_coins(&o.funds),
                o.queue,
            );
            m.async_gas_limit = o.async_gas_limit;
            m.async_max_factor = o.async_max_factor;
            messages.push(to_any(&m, CROSS_VM_CALL));
        }
        Ok(messages)
    }

    fn sign(&self, messages: Vec<cosmrs::Any>, fee: Fee) -> Result<BuiltTx> {
        send_messages(SendMessagesParams {
            private_key: self.private_key.clone(),
            public_key: self.public_key.clone(),
            messages,
            chain_id: self.chain_id.clone(),
            account_number: self.account_number,
            sequence: self.sequence,
            fee,
            memo: String::new(),
            timeout_height: 0,
        })
    }

    /// Reads a routed cross-VM message's status by id via `qor_getCrossVMMessage`.
    ///
    /// Returns an error if no [`QorClient`] was configured.
    pub async fn get_message(&self, id: &str) -> Result<Value> {
        let qor = self.qor.as_ref().ok_or_else(|| {
            Error::MissingEndpoint("qor (cross_vm.get_message requires a QorClient)".into())
        })?;
        qor.get_cross_vm_message(id).await
    }
}

fn to_proto_coins(coins: &[TxCoin]) -> Vec<ProtoCoin> {
    coins
        .iter()
        .map(|c| ProtoCoin {
            denom: c.denom.clone(),
            amount: c.amount.clone(),
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn payload_raw_passthrough() {
        let p = Payload::Raw(vec![1, 2, 3]);
        assert_eq!(p.to_bytes().unwrap(), vec![1, 2, 3]);
    }

    #[test]
    fn payload_cosmwasm_is_compact_json() {
        let p = Payload::CosmWasm(json!({ "increment": {} }));
        assert_eq!(p.to_bytes().unwrap(), br#"{"increment":{}}"#.to_vec());
    }

    #[test]
    fn call_options_defaults_source_to_evm() {
        let o = CallOptions::new(VM_TYPE_COSMWASM, "qor1contract", vec![0u8]);
        assert_eq!(o.source_vm, VM_TYPE_EVM);
        assert_eq!(o.target_vm, "cosmwasm");
    }

    #[test]
    fn call_options_default_source_differs_from_an_evm_target() {
        let o = CallOptions::new(VM_TYPE_EVM, "0x1", vec![0u8]);
        assert_eq!(o.source_vm, VM_TYPE_COSMWASM);
        assert_eq!(default_source_vm(VM_TYPE_SVM), VM_TYPE_EVM);
    }

    #[test]
    fn vm_type_constants() {
        assert_eq!(VM_TYPES, &["evm", "cosmwasm", "svm"]);
    }
}
