//! The SVM authorisation window (chain v3.2.9, `x/pqc`).
//!
//! The SVM counterpart of the EVM window ([`crate::evm_window`]): a Cosmos-lane
//! message, signed with the account's hybrid (post-quantum) signature, lets ONE
//! ed25519 (Solana) key sign Solana-format transactions for the account,
//! bounded by blocks, transaction count and total native outflow, and
//! optionally narrowed to listed programs.
//!
//! Opening a window needs a proof that the account holds the Solana key
//! (`svm_key_proof`): the key's own ed25519 signature over
//! [`svm_window_key_proof_sign_bytes`]. The bytes name a per-key nonce, so read
//! it first with [`fetch_svm_window_key_proof`] (or let
//! [`prepare_svm_window_key_proof`] do it). The SDK always builds the bytes
//! itself and only compares them with the node's copy; it never signs bytes a
//! node handed it.
//!
//! Show [`svm_window_limits_notice`] wherever a window is opened: token
//! amounts are not counted in `max_value`.
//!
//! The message composers are [`crate::msg::pqc::open_svm_window`] and
//! [`crate::msg::pqc::close_svm_window`]; they run the checks of this module
//! ([`validate_open_svm_window`]) before encoding.

use crate::address::require_canonical_bech32;
use crate::error::{Error, Result};
use crate::proto::qorechain::pqc::v1 as pb;
use crate::query::RestClient;
use ed25519_dalek::{Signature, Signer, SigningKey, VerifyingKey};
use serde_json::Value;

/// The fixed prefix of the key-proof sign bytes.
pub const SVM_WINDOW_KEY_PROOF_PREFIX: &str = "qorechain-svm-window-key-v1";

/// The SPL Token program. Naming it in `allowed_programs` lets the window make
/// lasting token grants.
pub const SPL_TOKEN_PROGRAM_ID: &str = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA";

/// The Token-2022 program.
pub const SPL_TOKEN_2022_PROGRAM_ID: &str = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb";

/// Chain ids whose SVM lane is off (mainnet), so SVM writes are refused
/// locally.
pub const SVM_DISABLED_CHAIN_IDS: &[&str] = &["qorechain-vladi"];

/// Messages that write to the SVM lane. On a network whose SVM lane is off
/// ([`SVM_DISABLED_CHAIN_IDS`]) the tx builders refuse them before signing
/// ([`refuse_svm_writes`]).
pub const SVM_WRITE_TYPE_URLS: &[&str] = &[
    "/qorechain.svm.v1.MsgSolanaTransaction",
    "/qorechain.svm.v1.MsgExecuteProgram",
    "/qorechain.svm.v1.MsgDeployProgram",
    "/qorechain.svm.v1.MsgCreateAccount",
    "/qorechain.pqc.v1.MsgOpenSVMWindow",
];

/// The text to show for a lasting grant refused by a default-scope window.
pub const SVM_WINDOW_GRANT_REFUSED_TEXT: &str =
    "This action needs your own signature (or a window that allows the token program).";

/// The REST path of the SVM parameters (read by [`fetch_svm_flat_fee`]).
pub const SVM_PARAMS_PATH: &str = "/qorechain/svm/v1/params";

// --------------------------------------------------------------------------- //
// Solana public keys
// --------------------------------------------------------------------------- //

/// A Solana public key: 32 raw bytes or its base58 form.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SvmPubkeyInput {
    /// The raw key bytes (must be 32).
    Raw(Vec<u8>),
    /// The base58 (Bitcoin alphabet) form Solana prints.
    Base58(String),
}

impl Default for SvmPubkeyInput {
    fn default() -> Self {
        Self::Raw(Vec::new())
    }
}

impl From<&str> for SvmPubkeyInput {
    fn from(s: &str) -> Self {
        Self::Base58(s.to_string())
    }
}

impl From<String> for SvmPubkeyInput {
    fn from(s: String) -> Self {
        Self::Base58(s)
    }
}

impl From<Vec<u8>> for SvmPubkeyInput {
    fn from(b: Vec<u8>) -> Self {
        Self::Raw(b)
    }
}

impl From<&[u8]> for SvmPubkeyInput {
    fn from(b: &[u8]) -> Self {
        Self::Raw(b.to_vec())
    }
}

impl From<[u8; 32]> for SvmPubkeyInput {
    fn from(b: [u8; 32]) -> Self {
        Self::Raw(b.to_vec())
    }
}

impl From<&[u8; 32]> for SvmPubkeyInput {
    fn from(b: &[u8; 32]) -> Self {
        Self::Raw(b.to_vec())
    }
}

/// Normalises a Solana public key to its 32 raw bytes.
///
/// # Errors
///
/// [`Error::InvalidInput`] when it is not base58 or not 32 bytes.
pub fn svm_pubkey_bytes(key: &SvmPubkeyInput) -> Result<[u8; 32]> {
    let bytes = match key {
        SvmPubkeyInput::Raw(b) => b.clone(),
        SvmPubkeyInput::Base58(s) => bs58::decode(s.trim())
            .into_vec()
            .map_err(|e| Error::InvalidInput(format!("svm pubkey is not base58: {e}")))?,
    };
    <[u8; 32]>::try_from(bytes.as_slice()).map_err(|_| {
        Error::InvalidInput(format!("svm pubkey must be 32 bytes, got {}", bytes.len()))
    })
}

/// The base58 (Bitcoin alphabet) form Solana prints.
///
/// # Errors
///
/// As [`svm_pubkey_bytes`].
pub fn svm_pubkey_base58(key: &SvmPubkeyInput) -> Result<String> {
    Ok(bs58::encode(svm_pubkey_bytes(key)?).into_string())
}

// --------------------------------------------------------------------------- //
// Key proof
// --------------------------------------------------------------------------- //

/// What the key proof binds.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SvmWindowKeyProofParams {
    /// The chain id exactly as in the transaction, e.g. `qorechain-diana`.
    pub chain_id: String,
    /// The sender (bech32, lower case) exactly as in `MsgOpenSVMWindow.sender`.
    pub sender: String,
    /// The Solana key the window binds.
    pub svm_pubkey: SvmPubkeyInput,
    /// The key's window-proof nonce N (0 for its first window).
    pub nonce: u64,
}

/// The exact UTF-8 bytes the Solana key signs:
/// `qorechain-svm-window-key-v1|<chain id>|<sender>|<base58 pubkey>` and, for
/// N > 0, `|<N>` in decimal.
///
/// # Errors
///
/// [`Error::InvalidInput`] when the chain id is empty, the sender is not a
/// canonical (lower-case) bech32 address, or the key is not 32 bytes.
pub fn svm_window_key_proof_sign_bytes(p: &SvmWindowKeyProofParams) -> Result<Vec<u8>> {
    if p.chain_id.is_empty() {
        return Err(Error::InvalidInput("chain_id is required".into()));
    }
    require_canonical_bech32(&p.sender, "sender")?;
    let key = svm_pubkey_base58(&p.svm_pubkey)?;
    let mut text = format!(
        "{SVM_WINDOW_KEY_PROOF_PREFIX}|{}|{}|{key}",
        p.chain_id, p.sender
    );
    if p.nonce > 0 {
        text.push('|');
        text.push_str(&p.nonce.to_string());
    }
    Ok(text.into_bytes())
}

/// Signs the key proof with the Solana key's 32-byte ed25519 seed (pure
/// Ed25519, RFC 8032). A wallet (Phantom and the like) produces the same thing
/// with `signMessage(svm_window_key_proof_sign_bytes(...))`; pass that result
/// as the proof instead.
///
/// # Errors
///
/// [`Error::InvalidInput`] when the seed is not 32 bytes or does not belong to
/// `p.svm_pubkey`, or as [`svm_window_key_proof_sign_bytes`].
pub fn sign_svm_window_key_proof(seed: &[u8], p: &SvmWindowKeyProofParams) -> Result<[u8; 64]> {
    let seed: [u8; 32] = seed.try_into().map_err(|_| {
        Error::InvalidInput(format!("ed25519 seed must be 32 bytes, got {}", seed.len()))
    })?;
    let signing = SigningKey::from_bytes(&seed);
    let want = svm_pubkey_bytes(&p.svm_pubkey)?;
    if signing.verifying_key().to_bytes() != want {
        return Err(Error::InvalidInput(
            "the ed25519 seed does not match svm_pubkey".into(),
        ));
    }
    let bytes = svm_window_key_proof_sign_bytes(p)?;
    Ok(signing.sign(&bytes).to_bytes())
}

/// Checks a key proof locally before broadcasting (strict Ed25519
/// verification). Any malformed input answers `false`.
pub fn verify_svm_window_key_proof(proof: &[u8], p: &SvmWindowKeyProofParams) -> bool {
    let Ok(sig) = <[u8; 64]>::try_from(proof) else {
        return false;
    };
    let Ok(bytes) = svm_window_key_proof_sign_bytes(p) else {
        return false;
    };
    let Ok(key) = svm_pubkey_bytes(&p.svm_pubkey) else {
        return false;
    };
    let Ok(vk) = VerifyingKey::from_bytes(&key) else {
        return false;
    };
    vk.verify_strict(&bytes, &Signature::from_bytes(&sig))
        .is_ok()
}

/// The node's answer to the key-proof nonce query.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SvmWindowKeyProofInfo {
    /// The key, base58.
    pub svm_pubkey: String,
    /// The next nonce N the proof must sign.
    pub nonce: u64,
    /// Whether the chain requires the proof.
    pub key_proof_required: bool,
    /// The node's copy of the sign bytes (only with a sender); a cross-check
    /// only, never signed.
    pub sign_bytes: String,
    /// The chain id the node reports.
    pub chain_id: String,
}

/// The REST path of the key-proof nonce query for a base58 key.
pub fn svm_window_key_proof_path(svm_pubkey_base58: &str) -> String {
    format!("/qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey_base58}")
}

/// Reads an exact unsigned integer from a JSON field that may be a string or a
/// number; absent, null or empty is 0. A float is refused.
fn json_u128(v: &Value, field: &str) -> Result<u128> {
    let bad = |x: &dyn std::fmt::Display| {
        Error::InvalidResponse(format!("field {field:?} is not an unsigned integer: {x}"))
    };
    match v.get(field) {
        None | Some(Value::Null) => Ok(0),
        Some(Value::String(s)) if s.trim().is_empty() => Ok(0),
        Some(Value::String(s)) => s.trim().parse::<u128>().map_err(|_| bad(s)),
        Some(Value::Number(n)) => n.as_u64().map(u128::from).ok_or_else(|| bad(n)),
        Some(other) => Err(bad(other)),
    }
}

fn json_u64(v: &Value, field: &str) -> Result<u64> {
    let n = json_u128(v, field)?;
    u64::try_from(n)
        .map_err(|_| Error::InvalidResponse(format!("field {field:?} does not fit a uint64: {n}")))
}

fn json_bool(v: &Value, field: &str) -> bool {
    v.get(field).and_then(Value::as_bool).unwrap_or(false)
}

fn json_str(v: &Value, field: &str) -> Option<String> {
    v.get(field).and_then(Value::as_str).map(str::to_string)
}

fn json_strings(v: &Value, field: &str) -> Vec<String> {
    v.get(field)
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(|t| t.as_str().map(str::to_string))
                .collect()
        })
        .unwrap_or_default()
}

/// Parses the REST answer of the key-proof nonce query. `default_key` fills
/// `svm_pubkey` when the node leaves it out.
///
/// # Errors
///
/// [`Error::InvalidResponse`] when the nonce is not an integer in the u64
/// range.
pub fn parse_svm_window_key_proof(
    body: &Value,
    default_key: &str,
) -> Result<SvmWindowKeyProofInfo> {
    let nonce = json_u128(body, "nonce")?;
    let nonce = u64::try_from(nonce)
        .map_err(|_| Error::InvalidResponse(format!("key proof nonce out of range: {nonce}")))?;
    Ok(SvmWindowKeyProofInfo {
        svm_pubkey: json_str(body, "svm_pubkey").unwrap_or_else(|| default_key.to_string()),
        nonce,
        key_proof_required: json_bool(body, "key_proof_required"),
        sign_bytes: json_str(body, "sign_bytes").unwrap_or_default(),
        chain_id: json_str(body, "chain_id").unwrap_or_default(),
    })
}

/// Reads a key's next proof nonce
/// (`GET /qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey}?sender=`).
///
/// # Errors
///
/// [`Error::InvalidInput`] for a malformed key, transport / HTTP errors, or
/// [`Error::InvalidResponse`] for an unparsable answer.
pub async fn fetch_svm_window_key_proof(
    rest: &RestClient,
    svm_pubkey: &SvmPubkeyInput,
    sender: Option<&str>,
) -> Result<SvmWindowKeyProofInfo> {
    let key = svm_pubkey_base58(svm_pubkey)?;
    let query: Vec<(&str, &str)> = match sender {
        Some(s) if !s.is_empty() => vec![("sender", s)],
        _ => Vec::new(),
    };
    let body = rest.get(&svm_window_key_proof_path(&key), &query).await?;
    parse_svm_window_key_proof(&body, &key)
}

/// The result of [`prepare_svm_window_key_proof`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PreparedSvmWindowKeyProof {
    /// The params to sign (with the node's nonce).
    pub params: SvmWindowKeyProofParams,
    /// The sign bytes, built locally.
    pub sign_bytes: Vec<u8>,
    /// The node's answer.
    pub info: SvmWindowKeyProofInfo,
}

/// Reads the nonce, builds the sign bytes locally and checks them against the
/// node's copy (and the node's chain id against `chain_id`). Returns the
/// params to sign; pair with [`sign_svm_window_key_proof`] or a wallet's
/// `signMessage`. The node's bytes are never signed.
///
/// # Errors
///
/// As [`fetch_svm_window_key_proof`], plus [`Error::InvalidResponse`] when the
/// node reports another chain id or other sign bytes.
pub async fn prepare_svm_window_key_proof(
    rest: &RestClient,
    chain_id: &str,
    sender: &str,
    svm_pubkey: &SvmPubkeyInput,
) -> Result<PreparedSvmWindowKeyProof> {
    // Local checks first: a bad sender or key never reaches the network.
    require_canonical_bech32(sender, "sender")?;
    let info = fetch_svm_window_key_proof(rest, svm_pubkey, Some(sender)).await?;
    if !info.chain_id.is_empty() && info.chain_id != chain_id {
        return Err(Error::InvalidResponse(format!(
            "the node at {} is on {}, not {chain_id}",
            rest.base_url(),
            info.chain_id
        )));
    }
    let params = SvmWindowKeyProofParams {
        chain_id: chain_id.to_string(),
        sender: sender.to_string(),
        svm_pubkey: svm_pubkey.clone(),
        nonce: info.nonce,
    };
    let sign_bytes = svm_window_key_proof_sign_bytes(&params)?;
    if !info.sign_bytes.is_empty() && info.sign_bytes.as_bytes() != sign_bytes.as_slice() {
        return Err(Error::InvalidResponse(
            "the node's key-proof sign bytes differ from the ones built locally; not signing"
                .into(),
        ));
    }
    Ok(PreparedSvmWindowKeyProof {
        params,
        sign_bytes,
        info,
    })
}

// --------------------------------------------------------------------------- //
// Opening and closing
// --------------------------------------------------------------------------- //

/// `MsgOpenSVMWindow` parameters, checked by [`validate_open_svm_window`].
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct OpenSvmWindowParams {
    /// The account (canonical bech32).
    pub sender: String,
    /// The Solana key the window binds.
    pub svm_pubkey: SvmPubkeyInput,
    /// How many blocks the window stays open (at least 1).
    pub blocks: u64,
    /// How many Solana transactions it admits (at least 1).
    pub max_txs: u64,
    /// Total native outflow, fees included, in uqor. Token amounts are NOT
    /// counted.
    pub max_value: u128,
    /// Base58 program ids; empty admits any program (see
    /// [`svm_window_limits_notice`]).
    pub allowed_programs: Vec<String>,
    /// The 64-byte ed25519 key proof (required from v3.2.9).
    pub svm_key_proof: Vec<u8>,
    /// Executions sent in the account's name under an authz grant (0 = none).
    pub on_behalf_max_txs: u64,
    /// Their total outflow in uqor; must cover `on_behalf_max_txs` x the SVM
    /// flat fee. `None` leaves field 9 off the wire, so the encoding equals a
    /// window without an on-behalf budget.
    pub on_behalf_max_value: Option<u128>,
    /// The SVM flat fee in uqor (`max(1, compute_budget_max / 1000)`, see
    /// [`fetch_svm_flat_fee`]); when given, the on-behalf and bridge budgets
    /// are checked.
    pub svm_flat_fee: Option<u64>,
    /// Calls into the SVM through the EVM bridge precompile `0x0901` for this
    /// account (its own EVM-lane key, or code it delegated to with EIP-7702)
    /// that the window admits (field 10, chain v3.2.10). 0 (the default)
    /// admits none and stays off the wire. A separate budget from `max_txs`
    /// and the on-behalf budget. A network below v3.2.10 refuses the field.
    pub bridge_max_txs: u64,
    /// Total outflow in uqor those bridge calls may cause, the SVM flat fee
    /// each one pays included (field 11, chain v3.2.10; checked against
    /// `bridge_max_txs` x the flat fee when `svm_flat_fee` is given). `None`
    /// leaves field 11 off the wire. Token changes need `allowed_programs`
    /// to name the token program.
    pub bridge_max_value: Option<u128>,
    /// When given, refused locally on networks where the SVM lane is off.
    pub chain_id: Option<String>,
}

/// Refuses SVM writes on a network whose SVM lane is off (mainnet).
///
/// # Errors
///
/// [`Error::InvalidInput`] when `chain_id` is in [`SVM_DISABLED_CHAIN_IDS`].
pub fn assert_svm_writes_allowed(chain_id: &str) -> Result<()> {
    if SVM_DISABLED_CHAIN_IDS.contains(&chain_id) {
        return Err(Error::InvalidInput(format!(
            "the SVM lane is not open on {chain_id}; SVM windows and Solana transactions are refused there"
        )));
    }
    Ok(())
}

/// The tx-path guard: refuses, before signing, a set of messages that writes
/// to the SVM lane ([`SVM_WRITE_TYPE_URLS`]) on a network whose SVM lane is off
/// ([`SVM_DISABLED_CHAIN_IDS`]). Called by [`crate::tx::send_messages`],
/// [`crate::tx::build_hybrid_tx`] and the `eth_secp256k1` signers.
///
/// # Errors
///
/// [`Error::InvalidInput`] when such a message is present on such a network.
pub fn refuse_svm_writes<'a>(
    chain_id: &str,
    type_urls: impl IntoIterator<Item = &'a str>,
) -> Result<()> {
    if !SVM_DISABLED_CHAIN_IDS.contains(&chain_id) {
        return Ok(());
    }
    if type_urls
        .into_iter()
        .any(|t| SVM_WRITE_TYPE_URLS.contains(&t))
    {
        return Err(Error::InvalidInput(format!(
            "the SVM lane is not open on {chain_id}; SVM windows, programs and Solana transactions are refused there"
        )));
    }
    Ok(())
}

/// Checks `MsgOpenSVMWindow` parameters the way the chain enforces them and
/// returns the message to encode.
///
/// # Errors
///
/// [`Error::InvalidInput`] naming the violated rule.
pub fn validate_open_svm_window(p: &OpenSvmWindowParams) -> Result<pb::MsgOpenSvmWindow> {
    if let Some(chain_id) = p.chain_id.as_deref() {
        if !chain_id.is_empty() {
            assert_svm_writes_allowed(chain_id)?;
        }
    }
    require_canonical_bech32(&p.sender, "sender")?;
    let svm_pubkey = svm_pubkey_bytes(&p.svm_pubkey)?;
    if p.blocks == 0 {
        return Err(Error::InvalidInput("blocks must be at least 1".into()));
    }
    if p.max_txs == 0 {
        return Err(Error::InvalidInput("max_txs must be at least 1".into()));
    }
    if p.svm_key_proof.len() != 64 {
        return Err(Error::InvalidInput(
            "svm_key_proof must be the 64-byte ed25519 signature (see sign_svm_window_key_proof)"
                .into(),
        ));
    }
    for id in &p.allowed_programs {
        let ok = matches!(bs58::decode(id).into_vec(), Ok(b) if b.len() == 32);
        if !ok {
            return Err(Error::InvalidInput(format!(
                "allowed_programs: {id} is not a 32-byte base58 id"
            )));
        }
    }
    if p.on_behalf_max_txs > 0 {
        if let Some(fee) = p.svm_flat_fee {
            let min = u128::from(p.on_behalf_max_txs) * u128::from(fee);
            if p.on_behalf_max_value.unwrap_or(0) < min {
                return Err(Error::InvalidInput(format!(
                    "on_behalf_max_value must be at least on_behalf_max_txs x the SVM flat fee ({min} uqor), plus what the grantee is meant to move"
                )));
            }
        }
    }
    if p.bridge_max_txs > 0 {
        if let Some(fee) = p.svm_flat_fee {
            let min = u128::from(p.bridge_max_txs) * u128::from(fee);
            if p.bridge_max_value.unwrap_or(0) < min {
                return Err(Error::InvalidInput(format!(
                    "bridge_max_value must be at least bridge_max_txs x the SVM flat fee ({min} uqor), plus what the bridge calls are meant to move"
                )));
            }
        }
    }
    Ok(pb::MsgOpenSvmWindow {
        sender: p.sender.clone(),
        svm_pubkey: svm_pubkey.to_vec(),
        blocks: p.blocks,
        max_txs: p.max_txs,
        max_value: p.max_value.to_string(),
        allowed_programs: p.allowed_programs.clone(),
        svm_key_proof: p.svm_key_proof.clone(),
        on_behalf_max_txs: p.on_behalf_max_txs,
        // Nullable on chain: empty stays off the wire and keeps the encoding of
        // a window without an on-behalf budget.
        on_behalf_max_value: p
            .on_behalf_max_value
            .map(|v| v.to_string())
            .unwrap_or_default(),
        // Chain v3.2.10. Zero / empty stay off the wire, so a window without a
        // bridge budget is the same message an older network accepts.
        bridge_max_txs: p.bridge_max_txs,
        bridge_max_value: p
            .bridge_max_value
            .map(|v| v.to_string())
            .unwrap_or_default(),
    })
}

// --------------------------------------------------------------------------- //
// Limits notice and refusal classifier
// --------------------------------------------------------------------------- //

/// The user-facing limits to show when opening a window (from the chain's SDK
/// note).
pub fn svm_window_limits_notice(allowed_programs: &[String]) -> Vec<&'static str> {
    if allowed_programs
        .iter()
        .any(|p| p == SPL_TOKEN_PROGRAM_ID || p == SPL_TOKEN_2022_PROGRAM_ID)
    {
        return vec![
            "Grants made under an explicit token scope outlive the window. Delegates and authority changes made through the window stay in place after it closes, expires, or the post-quantum key is rotated. Revoke them with the account's own signature.",
        ];
    }
    if !allowed_programs.is_empty() {
        return Vec::new();
    }
    vec![
        "Token amounts are not counted in the window's value limit, which counts native QOR only. With the default scope the authorised Solana key can transfer and burn this account's SPL tokens, and mint with a mint authority the account holds, for the transaction fee alone.",
        "The default scope refuses lasting grants: approving a delegate, changing a token account's owner or close authority, or changing a mint or freeze authority. These need the account's own post-quantum signature, or a window whose allowed programs name the token program.",
    ]
}

const GRANT_REFUSALS: &[&str] = &[
    "cannot approve a delegate",
    "cannot hand over the ownership",
    "cannot hand over the close authority",
    "cannot change the mint or freeze authority",
    "cannot change the extension authorities",
    "cannot leave a delegate on new token account",
    "cannot leave a close authority other than its owner on new token account",
    "cannot leave a mint or freeze authority it does not hold on new mint",
    "cannot leave extension authorities on new mint",
];

/// Maps a refused window-signed Solana transaction (its error text or raw log)
/// to user text. Returns [`SVM_WINDOW_GRANT_REFUSED_TEXT`] for a lasting token
/// grant the window may not make, otherwise `None`.
pub fn classify_svm_window_refusal(text: &str) -> Option<&'static str> {
    let text = text.to_lowercase();
    if text.is_empty() {
        return None;
    }
    if text.contains("the grant would outlive the window")
        || GRANT_REFUSALS.iter().any(|r| text.contains(r))
    {
        return Some(SVM_WINDOW_GRANT_REFUSED_TEXT);
    }
    None
}

/// [`classify_svm_window_refusal`] over a [`crate::tx::QoreTxError`]'s raw log.
pub fn classify_svm_window_tx_error(err: &crate::tx::QoreTxError) -> Option<&'static str> {
    classify_svm_window_refusal(&err.raw_log)
}

// --------------------------------------------------------------------------- //
// Status reads
// --------------------------------------------------------------------------- //

/// An account's SVM window as the chain reports it. Values are exact integers.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SvmWindowStatus {
    /// Whether a window is stored at all.
    pub found: bool,
    /// The account.
    pub address: String,
    /// The bound key, base58.
    pub svm_pubkey: String,
    /// Whether the window still admits a transaction now.
    pub live: bool,
    /// The height the window was opened at.
    pub opened_height: u64,
    /// The height the window expires at.
    pub expiry_height: u64,
    /// How many transactions the window admits.
    pub max_txs: u64,
    /// How many it has admitted.
    pub used_txs: u64,
    /// The total uqor it admits.
    pub max_value: u128,
    /// The uqor consumed so far.
    pub used_value: u128,
    /// Blocks left.
    pub remaining_blocks: u64,
    /// Transactions left.
    pub remaining_txs: u64,
    /// uqor left.
    pub remaining_value: u128,
    /// The programs the window is narrowed to; empty = any.
    pub allowed_programs: Vec<String>,
    /// Whether the bound key was proven.
    pub key_proven: bool,
    /// Whether the chain requires the proof.
    pub key_proof_required: bool,
    /// Whether the bound key can sign through the window right now.
    pub key_usable: bool,
    /// The next proof nonce for the bound key.
    pub key_proof_nonce: u64,
    /// The EVM bridge budget (chain v3.2.10): calls through `0x0901` the
    /// window admits. Zero when the window has none.
    pub bridge_max_txs: u64,
    /// Bridge calls admitted so far.
    pub bridge_used_txs: u64,
    /// The total uqor bridge calls may cause.
    pub bridge_max_value: u128,
    /// The uqor bridge calls caused so far.
    pub bridge_used_value: u128,
    /// Bridge calls left (floored at 0).
    pub bridge_remaining_txs: u64,
    /// Bridge uqor left (floored at 0).
    pub bridge_remaining_value: u128,
}

/// The REST path of an account's SVM window.
pub fn svm_window_path(address: &str) -> String {
    format!("/qorechain/pqc/v1/svm_window/{address}")
}

/// The REST path of the SVM window bound to a base58 key.
pub fn svm_window_by_key_path(svm_pubkey_base58: &str) -> String {
    format!("/qorechain/pqc/v1/svm_window_by_key/{svm_pubkey_base58}")
}

/// Parses the REST answer of `/qorechain/pqc/v1/svm_window/{address}` (or
/// `svm_window_by_key`).
///
/// # Errors
///
/// [`Error::InvalidResponse`] when a numeric field is not an exact integer.
pub fn parse_svm_window(b: &Value) -> Result<SvmWindowStatus> {
    let bridge_max_txs = json_u64(b, "bridge_max_txs")?;
    let bridge_used_txs = json_u64(b, "bridge_used_txs")?;
    let bridge_max_value = json_u128(b, "bridge_max_value")?;
    let bridge_used_value = json_u128(b, "bridge_used_value")?;
    Ok(SvmWindowStatus {
        found: json_bool(b, "found"),
        address: json_str(b, "address").unwrap_or_default(),
        svm_pubkey: json_str(b, "svm_pubkey").unwrap_or_default(),
        live: json_bool(b, "live"),
        opened_height: json_u64(b, "opened_height")?,
        expiry_height: json_u64(b, "expiry_height")?,
        max_txs: json_u64(b, "max_txs")?,
        used_txs: json_u64(b, "used_txs")?,
        max_value: json_u128(b, "max_value")?,
        used_value: json_u128(b, "used_value")?,
        remaining_blocks: json_u64(b, "remaining_blocks")?,
        remaining_txs: json_u64(b, "remaining_txs")?,
        remaining_value: json_u128(b, "remaining_value")?,
        allowed_programs: json_strings(b, "allowed_programs"),
        key_proven: json_bool(b, "key_proven"),
        key_proof_required: json_bool(b, "key_proof_required"),
        key_usable: json_bool(b, "key_usable"),
        key_proof_nonce: json_u64(b, "key_proof_nonce")?,
        bridge_max_txs,
        bridge_used_txs,
        bridge_max_value,
        bridge_used_value,
        bridge_remaining_txs: bridge_max_txs.saturating_sub(bridge_used_txs),
        bridge_remaining_value: bridge_max_value.saturating_sub(bridge_used_value),
    })
}

/// Reads an account's SVM window over REST. Answers `found: false` when there
/// is none.
///
/// # Errors
///
/// Transport / HTTP errors, or [`Error::InvalidResponse`].
pub async fn fetch_svm_window(rest: &RestClient, address: &str) -> Result<SvmWindowStatus> {
    if address.is_empty() {
        return Err(Error::InvalidInput(
            "fetch_svm_window: address is required".into(),
        ));
    }
    parse_svm_window(&rest.get(&svm_window_path(address), &[]).await?)
}

/// Reads the SVM window bound to a Solana key over REST.
///
/// # Errors
///
/// [`Error::InvalidInput`] for a malformed key, transport / HTTP errors, or
/// [`Error::InvalidResponse`].
pub async fn fetch_svm_window_by_key(
    rest: &RestClient,
    svm_pubkey: &SvmPubkeyInput,
) -> Result<SvmWindowStatus> {
    let key = svm_pubkey_base58(svm_pubkey)?;
    parse_svm_window(&rest.get(&svm_window_by_key_path(&key), &[]).await?)
}

/// The SVM flat fee in uqor for a `compute_budget_max`:
/// `max(1, compute_budget_max / 1000)`.
pub fn svm_flat_fee_from_compute_budget_max(compute_budget_max: u64) -> u64 {
    (compute_budget_max / 1000).max(1)
}

/// Parses the SVM params answer into the flat fee (see
/// [`svm_flat_fee_from_compute_budget_max`]).
///
/// # Errors
///
/// [`Error::InvalidResponse`] when `compute_budget_max` is not an integer.
pub fn parse_svm_flat_fee(body: &Value) -> Result<u64> {
    let params = body.get("params").unwrap_or(body);
    Ok(svm_flat_fee_from_compute_budget_max(json_u64(
        params,
        "compute_budget_max",
    )?))
}

/// The SVM flat fee in uqor, `max(1, compute_budget_max / 1000)`, read from
/// `/qorechain/svm/v1/params`. Size `on_behalf_max_value` with it.
///
/// # Errors
///
/// Transport / HTTP errors, or [`Error::InvalidResponse`].
pub async fn fetch_svm_flat_fee(rest: &RestClient) -> Result<u64> {
    parse_svm_flat_fee(&rest.get(SVM_PARAMS_PATH, &[]).await?)
}
