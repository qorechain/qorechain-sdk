//! Native + hybrid (classical + post-quantum) transaction building, signing, and
//! broadcast for QoreChain.
//!
//! A native transaction carries a classical secp256k1 signature in
//! `TxRaw.signatures`. A hybrid transaction additionally attaches an ML-DSA-87
//! (Dilithium-5) signature to the `TxBody` as a `PQCHybridSignature` extension.
//! The chain's ante handler verifies BOTH, so a hybrid account stays
//! interoperable with classical verification while also carrying an ML-DSA-87 signature.
//!
//! ─────────────────────────────────────────────────────────────────────────────
//!  The wallet ↔ chain hybrid contract (enforced by the chain; matches the other SDKs)
//! ─────────────────────────────────────────────────────────────────────────────
//! The chain verifies the ML-DSA-87 signature over the tx body WITH the PQC
//! extension REMOVED:
//!
//!   - `B0` = protobuf bytes of the `TxBody` containing the messages/memo/timeout
//!     but NOT the `PQCHybridSignature` extension.
//!   - `A`  = the `AuthInfo` bytes (signer secp256k1 pubkey, `SIGN_MODE_DIRECT`,
//!     sequence, fee) - the exact bytes that are broadcast.
//!   - PQC signed message = the per-network hybrid sign-bytes (see
//!     [`crate::signbytes`]):
//!       - v1 (legacy): `BE32(len(B0)) || B0 || BE32(len(A)) || A`
//!       - v2 (chain `v3.2.0`+): `"qorechain-pqc-hybrid-v2" || BE64(len(chainId))
//!         || chainId || BE32(len(B0)) || B0 || BE32(len(A)) || A`
//!
//!     No hashing. A network verifies exactly one form: `qorechain-vladi` and
//!     `qorechain-diana` verify v1 until the v2 upgrade (`v3.2.0` on mainnet,
//!     `v3.1.98` on the testnet) is applied on them
//!     and v2 after it; every other chain verifies v2. [`build_hybrid_tx`] is pure,
//!     so for those two chains it needs an explicit
//!     [`BuildHybridTxParams::sign_bytes_version`]; [`broadcast_hybrid_tx`]
//!     resolves it from the node and retries once on a `pqc` code-21 refusal.
//!   - PQC signature = `pqc_sign(pqc_secret, message)` - pure ML-DSA-87 (4627
//!     bytes for Dilithium-5).
//!   - The `PQCHybridSignature` extension is then added to
//!     `TxBody.extension_options` (the CRITICAL extension-options slot) as an
//!     `Any` whose `type_url` is `"/qorechain.pqc.v1.PQCHybridSignature"` and
//!     whose `value` is the PROTOBUF encoding of the `PQCHybridSignature` message
//!     (fields `algorithm_id` = 1, `pqc_signature` = 2, `pqc_public_key` = 3;
//!     `pqc_public_key` omitted when not supplied) → the final body bytes. The
//!     chain protobuf-decodes this extension, so the value always begins with
//!     `0x08` (the field-1 varint tag), NOT `0x7b` (`{`) - a JSON value was
//!     rejected by the chain's tx decoder at CheckTx (verified on testnet
//!     2026-07-05).
//!   - The CLASSICAL secp256k1 `SIGN_MODE_DIRECT` signature is computed over
//!     `SignDoc(finalBody, A, chainId, accountNumber)` and goes in
//!     `TxRaw.signatures` (outside the body). The classical signature never signs
//!     itself.
//!
//! The signer's PQC key must be registered on-chain (`MsgRegisterPQCKeyV2` with
//! its possession proof; `ensure_pqc_registered` does this once) before hybrid
//! txs PQC-verify. The chain does not register a key from the extension, so
//! `include_pqc_public_key` only copies the key there. Registering the key is
//! the caller's responsibility.
//!
//! Determinism note (same caveat as the other SDKs): the sign-bytes framing is
//! byte-for-byte deterministic on the wallet side. Cross-implementation
//! determinism (this `prost` encoding vs. the chain's re-marshal of the same
//! `TxBody`) is confirmed for the default bank message types; callers using
//! custom message types with non-canonical field ordering must ensure their
//! encoding is canonical.

pub mod errors;
pub mod gas;
pub mod multi_signer;
pub mod search;
pub mod track;

pub use errors::{
    decode_refusal_text, decode_tx_error, error_from_text, QoreTxError,
    PQC_POSSESSION_ALREADY_PROVEN_KIND, PQC_POSSESSION_ALREADY_PROVEN_REASON,
    PQC_SINGLE_HYBRID_EXTENSION_KIND, PQC_SINGLE_HYBRID_EXTENSION_REASON, REGISTERED_ERRORS,
};
pub use gas::{
    calculate_fee, classify_evm_estimate_error, estimate_fee, estimate_gas, estimate_gas_wanted,
    exact_gas_applies, exact_hybrid_gas, fetch_evm_limits, fetch_min_gas_price_uqor,
    hybrid_gas_wanted, is_evm_gas_cap_exceeded, is_hybrid_tx, min_gas_price_uqor_from_params,
    needs_simulated_gas, parse_evm_limits, recommended_gas_price_from_min,
    recommended_gas_price_uqor, refuse_fixed_gas_for, tx_needs_simulated_gas,
    validate_cosmos_gas_limit, validate_evm_gas_limit, EvmLimits, GasEstimate, GasPrice,
    DEFAULT_EVM_TX_MAX_GAS, DEFAULT_GAS_MULTIPLIER, DEFAULT_GAS_PRICE, EVM_GAS_CAP_EXCEEDED_TEXT,
    EVM_LIMITS_PATH, EXACT_GAS_HEADROOM, EXACT_GAS_MULTIPLIER, FEEMARKET_PARAMS_PATH, GAS_AUTO,
    MAX_COSMOS_TX_GAS, MIN_GAS_PRICE_FLOOR_UQOR, RECOMMENDED_GAS_PRICE_FLOOR_UQOR,
    SIMULATION_REQUIRED_TYPE_URLS, WASM_MIN_GAS_MULTIPLIER,
};
pub use multi_signer::{
    attach_multi_signer_hybrid_signatures, build_multi_signer_auth_info,
    build_multi_signer_hybrid_tx, build_multi_signer_hybrid_tx_checked,
    check_multi_signer_registered_keys, multi_signer_hybrid_sign_bytes, sign_direct_signature,
    BuildMultiSignerHybridTxParams, HybridSigner, MultiSignerBuiltTx, MultiSignerHybridSignRequest,
    MultiSignerRegisteredKey, PQC_HYBRID_MULTI_SIGNER_FEATURE,
};
pub use search::{
    build_event_query, get_block, get_latest_block, get_tx, height_range_query,
    is_search_too_many_matches, search_txs, search_txs_by_height_range,
    search_txs_in_height_windows, search_txs_with_query, TxSearchResult,
    DEFAULT_SEARCH_WINDOW_BLOCKS, MAX_SEARCH_MATCHES, SEARCH_TOO_MANY_MATCHES_TEXT,
};
pub use track::{
    broadcast_and_wait, broadcast_checked, check_broadcast_response, is_transient_error,
    tx_hash_of, wait_for_tx, with_retry, TxResult, WaitOptions,
};

use crate::error::{Error, Result};
use crate::pqc::{
    build_hybrid_signature_extension, pqc_sign, ALGORITHM_DILITHIUM5, HYBRID_SIG_TYPE_URL,
};
use crate::signbytes::{
    broadcast_with_sign_bytes_retry, default_sign_bytes_resolver, hybrid_sign_bytes,
    require_sign_bytes_version, HybridBroadcast, SignBytesMode, SignBytesVersion,
};

use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use cosmrs::crypto::secp256k1::SigningKey;
use cosmrs::proto::cosmos::bank::v1beta1::MsgSend;
use cosmrs::proto::cosmos::base::v1beta1::Coin as ProtoCoin;
use cosmrs::proto::cosmos::tx::signing::v1beta1::SignMode;
use cosmrs::proto::cosmos::tx::v1beta1::{
    mode_info::{Single, Sum},
    AuthInfo, Fee as ProtoFee, ModeInfo, SignDoc, SignerInfo, TxBody, TxRaw,
};
use cosmrs::proto::traits::Message as ProstMessage;
use cosmrs::Any;
use serde_json::Value;

/// The `/cosmos.bank.v1beta1.MsgSend` type URL.
pub const MSG_SEND_TYPE_URL: &str = "/cosmos.bank.v1beta1.MsgSend";

/// A Native coin amount: a denom plus an integer base amount (as a string).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Coin {
    /// The coin denomination (e.g. `"uqor"`).
    pub denom: String,
    /// The integer base amount, as a decimal string (e.g. `"1000"`).
    pub amount: String,
}

/// The transaction fee: a coin amount plus a gas limit (as a string).
#[derive(Debug, Clone, Default)]
pub struct Fee {
    /// The coins paid as a fee (e.g. uqor).
    pub amount: Vec<Coin>,
    /// The gas limit, as a decimal string (e.g. `"200000"`).
    pub gas: String,
    /// Optionally pays the fee via a fee grant.
    pub granter: String,
    /// Optionally identifies the fee payer.
    pub payer: String,
}

/// A transaction message: a type URL plus its protobuf-encoded value bytes.
#[derive(Debug, Clone)]
pub struct Message {
    /// The message type URL (e.g. `"/cosmos.bank.v1beta1.MsgSend"`).
    pub type_url: String,
    /// The protobuf-encoded message value.
    pub value: Vec<u8>,
}

/// A built, signed transaction plus the intermediate artifacts.
///
/// For a plain [`bank_send`] the PQC fields are empty; for [`build_hybrid_tx`]
/// they expose the exact bytes signed by ML-DSA-87 so the contract can be
/// asserted/audited.
#[derive(Debug, Clone)]
pub struct BuiltTx {
    /// Encoded `TxRaw`, ready to broadcast.
    pub tx_raw_bytes: Vec<u8>,
    /// `A` - the `AuthInfo` bytes (identical in the PQC framing and the SignDoc).
    pub auth_info_bytes: Vec<u8>,
    /// The final `TxBody` bytes (WITH the PQC extension, for a hybrid tx).
    pub body_bytes: Vec<u8>,
    /// The exact bytes the ML-DSA-87 signature covered (empty for a non-hybrid tx).
    pub pqc_signed_message: Vec<u8>,
    /// The raw ML-DSA-87 signature (Dilithium-5: 4627 bytes; empty for non-hybrid).
    pub pqc_signature: Vec<u8>,
    /// The hybrid sign-bytes version `pqc_signed_message` was framed with
    /// (`None` for a non-hybrid tx).
    pub sign_bytes_version: Option<SignBytesVersion>,
}

/// The REST `/cosmos/tx/v1beta1/txs` broadcast behavior.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BroadcastMode {
    /// Submit and return after `CheckTx`.
    Sync,
    /// Submit and return immediately.
    Async,
    /// Submit and wait until the tx is committed in a block.
    Block,
}

impl BroadcastMode {
    /// The proto3 enum string the REST endpoint expects.
    fn wire(self) -> &'static str {
        match self {
            BroadcastMode::Sync => "BROADCAST_MODE_SYNC",
            BroadcastMode::Async => "BROADCAST_MODE_ASYNC",
            BroadcastMode::Block => "BROADCAST_MODE_BLOCK",
        }
    }
}

/// The highest gas price, in uqor per unit of gas, that [`fee_from_estimate`]
/// accepts: ten times the static 0.15uqor the SDK pays by default.
pub const FEE_ESTIMATE_MAX_GAS_PRICE: &str = "1.5";

/// Whether `s` is `[1-9][0-9]*`.
fn is_positive_decimal(s: &str) -> bool {
    let b = s.as_bytes();
    !b.is_empty() && (b'1'..=b'9').contains(&b[0]) && b.iter().all(u8::is_ascii_digit)
}

/// Builds a [`Fee`] from a RestClient fee-estimate JSON body.
///
/// The estimate provides only the suggested fee amount (in uqor); the gas limit
/// is chosen by the caller. `suggested_fee_uqor` must be a positive decimal
/// integer with no sign, leading zero or other characters (a JSON string such
/// as `"1234"` or an integer JSON number such as `1234`), and at most
/// `ceil(gas * FEE_ESTIMATE_MAX_GAS_PRICE)`. `gas` must be a positive decimal
/// integer no larger than [`MAX_COSMOS_TX_GAS`]. Anything else returns an error
/// so callers can fall back to a static fee.
pub fn fee_from_estimate(estimate: &Value, gas: &str) -> Result<Fee> {
    if !is_positive_decimal(gas) {
        return Err(Error::InvalidInput(format!(
            "fee estimate: gas {gas:?} is not a positive integer"
        )));
    }
    let gas_units: u64 = match gas.parse() {
        Ok(g) if g <= MAX_COSMOS_TX_GAS => g,
        _ => {
            return Err(Error::InvalidInput(format!(
                "fee estimate: gas {gas} is above the {MAX_COSMOS_TX_GAS} limit"
            )))
        }
    };
    let raw = &estimate["suggested_fee_uqor"];
    let amount = match raw {
        Value::String(s) => s.clone(),
        Value::Number(n) => n.to_string(),
        Value::Null => {
            return Err(Error::InvalidResponse(
                "fee estimate has no suggested_fee_uqor".into(),
            ))
        }
        other => {
            return Err(Error::InvalidResponse(format!(
                "fee estimate suggested_fee_uqor has unexpected type: {other}"
            )))
        }
    };
    if !is_positive_decimal(&amount) {
        return Err(Error::InvalidResponse(format!(
            "fee estimate suggested_fee_uqor is not a positive integer: {amount}"
        )));
    }
    // cap = ceil(gas * 15 / 10); gas <= 50,000,000 so this fits in u128 easily.
    let limit = (u128::from(gas_units) * 15).div_ceil(10);
    let within = amount.len() <= 39 && amount.parse::<u128>().is_ok_and(|v| v <= limit);
    if !within {
        return Err(Error::InvalidResponse(format!(
            "fee estimate suggested_fee_uqor {amount} is above {limit} uqor (gas {gas} at \
             {FEE_ESTIMATE_MAX_GAS_PRICE}uqor)"
        )));
    }
    Ok(Fee {
        amount: vec![Coin {
            denom: "uqor".into(),
            amount,
        }],
        gas: gas.into(),
        granter: String::new(),
        payer: String::new(),
    })
}

/// The inputs to [`bank_send`].
#[derive(Debug, Clone)]
pub struct BankSendParams {
    /// The signer's 32-byte secp256k1 private key (from `derive_native_account`).
    pub private_key: Vec<u8>,
    /// The signer's 33-byte compressed secp256k1 public key.
    pub public_key: Vec<u8>,
    /// The bech32 sender address.
    pub from_address: String,
    /// The bech32 recipient address.
    pub to_address: String,
    /// The coins to send.
    pub amount: Vec<Coin>,
    /// The chain id (e.g. `"qorechain-diana"`).
    pub chain_id: String,
    /// The signer's on-chain account number.
    pub account_number: u64,
    /// The signer's current account sequence (nonce).
    pub sequence: u64,
    /// The fee to pay.
    pub fee: Fee,
    /// An optional tx memo.
    pub memo: String,
    /// An optional tx timeout height (`0` = none).
    pub timeout_height: u64,
}

/// Builds and signs a bank `MsgSend` into a broadcast-ready `TxRaw`.
///
/// Constructs `/cosmos.bank.v1beta1.MsgSend` from `from_address` to `to_address`,
/// builds the `SIGN_MODE_DIRECT` `AuthInfo` from the compressed secp256k1 pubkey,
/// signs the `SignDoc`, and assembles the `TxRaw`. This does not broadcast - pass
/// [`BuiltTx::tx_raw_bytes`] to [`broadcast`].
pub fn bank_send(params: BankSendParams) -> Result<BuiltTx> {
    let msg = MsgSend {
        from_address: params.from_address,
        to_address: params.to_address,
        amount: to_proto_coins(&params.amount)?,
    };
    let messages = vec![Any {
        type_url: MSG_SEND_TYPE_URL.to_string(),
        value: msg.encode_to_vec(),
    }];

    let body = TxBody {
        messages,
        memo: params.memo,
        timeout_height: params.timeout_height,
        extension_options: vec![],
        non_critical_extension_options: vec![],
    };
    let body_bytes = body.encode_to_vec();

    let auth_info_bytes = build_auth_info_bytes(&params.public_key, params.sequence, &params.fee)?;
    let sig = sign_direct(
        &params.private_key,
        &body_bytes,
        &auth_info_bytes,
        &params.chain_id,
        params.account_number,
    )?;

    let tx_raw = TxRaw {
        body_bytes: body_bytes.clone(),
        auth_info_bytes: auth_info_bytes.clone(),
        signatures: vec![sig],
    };
    Ok(BuiltTx {
        tx_raw_bytes: tx_raw.encode_to_vec(),
        auth_info_bytes,
        body_bytes,
        pqc_signed_message: vec![],
        pqc_signature: vec![],
        sign_bytes_version: None,
    })
}

/// The inputs to [`send_messages`].
#[derive(Debug, Clone)]
pub struct SendMessagesParams {
    /// The signer's 32-byte secp256k1 private key.
    pub private_key: Vec<u8>,
    /// The signer's 33-byte compressed secp256k1 public key.
    pub public_key: Vec<u8>,
    /// The tx messages, already packed as `cosmrs::Any` (e.g. from the `msg`
    /// composers).
    pub messages: Vec<Any>,
    /// The chain id (e.g. `"qorechain-diana"`).
    pub chain_id: String,
    /// The signer's on-chain account number.
    pub account_number: u64,
    /// The signer's current account sequence (nonce).
    pub sequence: u64,
    /// The fee to pay.
    pub fee: Fee,
    /// An optional tx memo.
    pub memo: String,
    /// An optional tx timeout height (`0` = none).
    pub timeout_height: u64,
}

/// Builds and signs an arbitrary set of messages into a broadcast-ready `TxRaw`,
/// carrying a single classical secp256k1 `SIGN_MODE_DIRECT` signature.
///
/// This is the generic counterpart of [`bank_send`]: pass any messages produced
/// by the [`crate::msg`] composers (custom QoreChain modules or standard Native
/// modules). Use [`build_hybrid_tx`] when a post-quantum signature is also
/// required. This does not broadcast - pass [`BuiltTx::tx_raw_bytes`] to
/// [`broadcast`].
///
/// SVM writes (see [`crate::svm_window::SVM_WRITE_TYPE_URLS`]) are refused
/// before signing on a network whose SVM lane is off (`qorechain-vladi`).
pub fn send_messages(params: SendMessagesParams) -> Result<BuiltTx> {
    // Refuse SVM writes where the SVM lane is off, before anything is signed.
    crate::svm_window::refuse_svm_writes(
        &params.chain_id,
        params.messages.iter().map(|m| m.type_url.as_str()),
    )?;
    let body = TxBody {
        messages: params.messages,
        memo: params.memo,
        timeout_height: params.timeout_height,
        extension_options: vec![],
        non_critical_extension_options: vec![],
    };
    let body_bytes = body.encode_to_vec();

    let auth_info_bytes = build_auth_info_bytes(&params.public_key, params.sequence, &params.fee)?;
    let sig = sign_direct(
        &params.private_key,
        &body_bytes,
        &auth_info_bytes,
        &params.chain_id,
        params.account_number,
    )?;

    let tx_raw = TxRaw {
        body_bytes: body_bytes.clone(),
        auth_info_bytes: auth_info_bytes.clone(),
        signatures: vec![sig],
    };
    Ok(BuiltTx {
        tx_raw_bytes: tx_raw.encode_to_vec(),
        auth_info_bytes,
        body_bytes,
        pqc_signed_message: vec![],
        pqc_signature: vec![],
        sign_bytes_version: None,
    })
}

/// The inputs to [`build_hybrid_tx`].
#[derive(Debug, Clone)]
pub struct BuildHybridTxParams {
    /// The signer's 32-byte secp256k1 private key (the classical half).
    pub private_key: Vec<u8>,
    /// The signer's 33-byte compressed secp256k1 public key.
    pub public_key: Vec<u8>,
    /// The ML-DSA-87 (Dilithium-5) secret key (the post-quantum half).
    pub pqc_secret_key: Vec<u8>,
    /// The ML-DSA-87 public key (embedded only when `include_pqc_public_key`).
    pub pqc_public_key: Vec<u8>,
    /// The tx messages as `{type_url, value}` pairs (value = encoded proto bytes).
    pub messages: Vec<Message>,
    /// The fee to pay.
    pub fee: Fee,
    /// The chain id.
    pub chain_id: String,
    /// The signer's on-chain account number.
    pub account_number: u64,
    /// The signer's current account sequence.
    pub sequence: u64,
    /// An optional tx memo.
    pub memo: String,
    /// An optional tx timeout height (`0` = none).
    pub timeout_height: u64,
    /// Copies the 2592-byte ML-DSA-87 public key into the extension. The chain
    /// does not register a key from there; register it first
    /// (`ensure_pqc_registered`). Defaults to `false`.
    pub include_pqc_public_key: bool,
    /// The hybrid sign-bytes version to frame (see [`crate::signbytes`]).
    ///
    /// `None` means v2 on a chain born with v2, and an ERROR on
    /// `qorechain-vladi` / `qorechain-diana`, whose form depends on whether the
    /// v2 upgrade (`v3.2.0` / `v3.1.98`) is applied there (resolve it with
    /// [`crate::signbytes::SignBytesResolver`], or use [`broadcast_hybrid_tx`]).
    /// The builder never falls back to v1 silently.
    pub sign_bytes_version: Option<SignBytesVersion>,
}

/// Builds a fully signed hybrid (classical + PQC) transaction following the chain
/// contract documented in the module header.
///
/// The build sequence:
///  1. Encode `B0` - the `TxBody` WITHOUT the PQC extension.
///  2. Encode `A` - the single-signer `SIGN_MODE_DIRECT` `AuthInfo`.
///  3. `message = hybrid_sign_bytes(version, chainId, B0, A)` (v1 or v2, see
///     [`crate::signbytes`]); ML-DSA-87 sign it.
///  4. Build the `PQCHybridSignature` extension `Any` and attach it to a new body
///     identical to step 1 but with `extension_options = [ext]` → final body bytes.
///  5. Classical `SIGN_MODE_DIRECT` signature over `SignDoc(finalBody, A, chainId,
///     accountNumber)`.
///  6. Assemble `TxRaw(finalBody, A, [classicalSig])`.
///
/// The returned [`BuiltTx`] exposes `pqc_signed_message`, `pqc_signature` and
/// `sign_bytes_version` so the contract can be asserted/audited.
///
/// Fails when `sign_bytes_version` is `None` on a legacy chain (see
/// [`BuildHybridTxParams::sign_bytes_version`]).
///
/// On-chain prerequisite: the signer's PQC key must already be registered
/// (`MsgRegisterPQCKeyV2` with its possession proof) for the chain to PQC-verify
/// the tx; `include_pqc_public_key` does not register it.
///
/// SVM writes (see [`crate::svm_window::SVM_WRITE_TYPE_URLS`]) are refused
/// before signing on a network whose SVM lane is off (`qorechain-vladi`).
pub fn build_hybrid_tx(params: BuildHybridTxParams) -> Result<BuiltTx> {
    crate::svm_window::refuse_svm_writes(
        &params.chain_id,
        params.messages.iter().map(|m| m.type_url.as_str()),
    )?;
    let version = require_sign_bytes_version(&params.chain_id, params.sign_bytes_version)?;
    let messages = encode_messages(&params.messages);

    // 1. B0 - body WITHOUT the PQC extension.
    let base_body = TxBody {
        messages: messages.clone(),
        memo: params.memo.clone(),
        timeout_height: params.timeout_height,
        extension_options: vec![],
        non_critical_extension_options: vec![],
    };
    let b0 = base_body.encode_to_vec();

    // 2. A - single-signer AuthInfo (SIGN_MODE_DIRECT).
    let auth_info_bytes = build_auth_info_bytes(&params.public_key, params.sequence, &params.fee)?;

    // 3. PQC sign-bytes (per-network v1/v2) + ML-DSA-87 signature over B0 + A
    //    (NOT the final body).
    let pqc_signed_message = hybrid_sign_bytes(version, &params.chain_id, &b0, &auth_info_bytes);
    let pqc_signature = pqc_sign(&params.pqc_secret_key, &pqc_signed_message)?;

    // 4. Build the PQC extension Any (PROTOBUF value) and attach it to the FINAL
    //    body as a CRITICAL extension option. The chain's ante handler
    //    protobuf-decodes the extension, so the Any.value is the encoded
    //    PQCHybridSignature message (first byte 0x08), NOT JSON.
    let public_key: Option<&[u8]> = if params.include_pqc_public_key {
        Some(params.pqc_public_key.as_slice())
    } else {
        None
    };
    let ext = build_hybrid_signature_extension(ALGORITHM_DILITHIUM5, &pqc_signature, public_key)?;
    let ext_value = ext.encode_to_vec();
    let ext_any = Any {
        type_url: HYBRID_SIG_TYPE_URL.to_string(),
        value: ext_value,
    };
    let final_body = TxBody {
        messages,
        memo: params.memo,
        timeout_height: params.timeout_height,
        extension_options: vec![ext_any],
        non_critical_extension_options: vec![],
    };
    let body_bytes = final_body.encode_to_vec();

    // 5. Classical SIGN_MODE_DIRECT signature over the FINAL body + A.
    let classical_sig = sign_direct(
        &params.private_key,
        &body_bytes,
        &auth_info_bytes,
        &params.chain_id,
        params.account_number,
    )?;

    // 6. Assemble TxRaw.
    let tx_raw = TxRaw {
        body_bytes: body_bytes.clone(),
        auth_info_bytes: auth_info_bytes.clone(),
        signatures: vec![classical_sig],
    };
    Ok(BuiltTx {
        tx_raw_bytes: tx_raw.encode_to_vec(),
        auth_info_bytes,
        body_bytes,
        pqc_signed_message,
        pqc_signature,
        sign_bytes_version: Some(version),
    })
}

/// Builds, signs and broadcasts a hybrid tx, choosing the sign-bytes version per
/// network.
///
/// `sign_bytes` overrides `params.sign_bytes_version`: `V1` / `V2` are used
/// as-is; `Auto` asks `rest_url` (via the process-wide
/// [`crate::signbytes::default_sign_bytes_resolver`], cached ~60 s) whether the
/// v2 upgrade (`v3.2.0` / `v3.1.98`) is applied. When `Auto` and the broadcast is
/// refused with
/// `pqc` code 21 ("hybrid PQC signature verification failed"), the version is
/// re-resolved, the tx re-signed and broadcast exactly once more; the second
/// outcome is returned as-is. An explicit version is never retried.
pub async fn broadcast_hybrid_tx(
    params: BuildHybridTxParams,
    sign_bytes: SignBytesMode,
    rest_url: &str,
    mode: BroadcastMode,
) -> Result<HybridBroadcast> {
    let chain_id = params.chain_id.clone();
    broadcast_with_sign_bytes_retry(
        default_sign_bytes_resolver(),
        sign_bytes,
        &chain_id,
        Some(rest_url),
        |version| {
            let mut p = params.clone();
            p.sign_bytes_version = Some(version);
            build_hybrid_tx(p).map(|b| b.tx_raw_bytes)
        },
        |tx| async move { broadcast(rest_url, &tx, mode).await },
    )
    .await
}

/// POSTs signed `TxRaw` bytes to the REST `/cosmos/tx/v1beta1/txs` endpoint.
///
/// Sends `{"tx_bytes": <base64>, "mode": "BROADCAST_MODE_*"}` and returns the
/// parsed JSON response. Broadcasting requires a live node; unit tests mock this
/// POST against a local server.
pub async fn broadcast(rest_url: &str, tx_bytes: &[u8], mode: BroadcastMode) -> Result<Value> {
    let url = format!("{}/cosmos/tx/v1beta1/txs", rest_url.trim_end_matches('/'));
    let payload = serde_json::json!({
        "tx_bytes": BASE64.encode(tx_bytes),
        "mode": mode.wire(),
    });
    let resp = crate::query::default_http_client()
        .post(&url)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .json(&payload)
        .send()
        .await?;
    let status = resp.status();
    let body = resp.text().await?;
    if !status.is_success() {
        return Err(Error::Http {
            status: status.as_u16(),
            url,
            body,
        });
    }
    serde_json::from_str(&body).map_err(|e| Error::InvalidResponse(e.to_string()))
}

// --- internal helpers ---

fn to_proto_coins(coins: &[Coin]) -> Result<Vec<ProtoCoin>> {
    for c in coins {
        validate_amount(&c.amount)?;
    }
    Ok(coins
        .iter()
        .map(|c| ProtoCoin {
            denom: c.denom.clone(),
            amount: c.amount.clone(),
        })
        .collect())
}

fn validate_amount(amount: &str) -> Result<()> {
    if amount.is_empty() || !amount.bytes().all(|b| b.is_ascii_digit()) {
        return Err(Error::Denom(format!("invalid coin amount: {amount:?}")));
    }
    Ok(())
}

fn encode_messages(messages: &[Message]) -> Vec<Any> {
    messages
        .iter()
        .map(|m| Any {
            type_url: m.type_url.clone(),
            value: m.value.clone(),
        })
        .collect()
}

fn fee_to_proto(fee: &Fee) -> Result<ProtoFee> {
    let amount = to_proto_coins(&fee.amount)?;
    let gas_limit = if fee.gas.is_empty() {
        0
    } else {
        fee.gas
            .parse::<u64>()
            .map_err(|_| Error::Denom(format!("invalid gas: {:?}", fee.gas)))?
    };
    gas::validate_cosmos_gas_limit(gas_limit)?;
    Ok(ProtoFee {
        amount,
        gas_limit,
        payer: fee.payer.clone(),
        granter: fee.granter.clone(),
    })
}

fn build_auth_info_bytes(public_key: &[u8], sequence: u64, fee: &Fee) -> Result<Vec<u8>> {
    let pubkey_any = secp256k1_pubkey_any(public_key)?;
    let auth_info = AuthInfo {
        signer_infos: vec![SignerInfo {
            public_key: Some(pubkey_any),
            mode_info: Some(ModeInfo {
                sum: Some(Sum::Single(Single {
                    mode: SignMode::Direct as i32,
                })),
            }),
            sequence,
        }],
        fee: Some(fee_to_proto(fee)?),
        // `tip` is deprecated upstream; default (None) keeps it off the wire.
        ..Default::default()
    };
    Ok(auth_info.encode_to_vec())
}

/// Builds the `/cosmos.crypto.secp256k1.PubKey` `Any` from a 33-byte compressed
/// public key.
fn secp256k1_pubkey_any(compressed: &[u8]) -> Result<Any> {
    let pubkey = cosmrs::proto::cosmos::crypto::secp256k1::PubKey {
        key: compressed.to_vec(),
    };
    Ok(Any {
        type_url: "/cosmos.crypto.secp256k1.PubKey".to_string(),
        value: pubkey.encode_to_vec(),
    })
}

/// Produces a canonical 64-byte secp256k1 `SIGN_MODE_DIRECT` signature over the
/// serialized `SignDoc`.
fn sign_direct(
    private_key: &[u8],
    body_bytes: &[u8],
    auth_info_bytes: &[u8],
    chain_id: &str,
    account_number: u64,
) -> Result<Vec<u8>> {
    let sign_doc = SignDoc {
        body_bytes: body_bytes.to_vec(),
        auth_info_bytes: auth_info_bytes.to_vec(),
        chain_id: chain_id.to_string(),
        account_number,
    };
    let sign_bytes = sign_doc.encode_to_vec();
    let signing = SigningKey::from_slice(private_key)
        .map_err(|e| Error::Derivation(format!("invalid signing key: {e}")))?;
    let sig = signing
        .sign(&sign_bytes)
        .map_err(|e| Error::Derivation(format!("secp256k1 sign: {e}")))?;
    // k256 normalizes to low-S; the compact 64-byte form is the Native wire form.
    Ok(sig.to_bytes().to_vec())
}
