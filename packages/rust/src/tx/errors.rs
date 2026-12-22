//! Transaction error decoding: map an ABCI `(code, codespace, raw_log)` triple
//! to a typed [`QoreTxError`] with a human-readable reason, mirroring the
//! TS / Go SDKs.

use std::fmt;

/// A decoded transaction error: a non-zero ABCI result code from `CheckTx` or
/// `DeliverTx`, mapped (where possible) to a human-readable reason.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QoreTxError {
    /// The non-zero ABCI result code.
    pub code: u32,
    /// The module that produced the error (e.g. `"sdk"`, `"bank"`, `"amm"`). An
    /// empty codespace means the root SDK codespace.
    pub codespace: String,
    /// The mapped human-readable description, or a generic fallback when the
    /// `(codespace, code)` pair is not recognized.
    pub reason: String,
    /// The chain's `raw_log` string for the failed tx (may be empty).
    pub raw_log: String,
    /// The failed tx hash, when known.
    pub tx_hash: String,
}

impl fmt::Display for QoreTxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let cs = if self.codespace.is_empty() {
            "sdk"
        } else {
            &self.codespace
        };
        write!(f, "tx failed: code {} ({}/{})", self.code, cs, self.reason)?;
        if !self.tx_hash.is_empty() {
            write!(f, " tx {}", self.tx_hash)?;
        }
        if !self.raw_log.is_empty() {
            write!(f, ": {}", self.raw_log)?;
        }
        Ok(())
    }
}

impl std::error::Error for QoreTxError {}

impl QoreTxError {
    /// The stable kind string the other SDKs give this refusal, for the
    /// refusals this crate names (`None` for the rest; branch on `codespace`
    /// and `code` there).
    pub fn kind(&self) -> Option<&'static str> {
        if self.reason == PQC_SINGLE_HYBRID_EXTENSION_REASON {
            return Some(PQC_SINGLE_HYBRID_EXTENSION_KIND);
        }
        if self.reason == PQC_POSSESSION_ALREADY_PROVEN_REASON {
            return Some(PQC_POSSESSION_ALREADY_PROVEN_KIND);
        }
        if self.reason == PQC_KEY_INVALID_LENGTH_REASON {
            return Some(PQC_KEY_INVALID_LENGTH_KIND);
        }
        if self.reason == PQC_KEY_ALREADY_REGISTERED_REASON {
            return Some(PQC_KEY_ALREADY_REGISTERED_KIND);
        }
        None
    }
}

/// The `reason` (and client-side refusal message) when a transaction would
/// carry more than one post-quantum hybrid signature. From chain v3.3.0 a
/// transaction carries at most one.
pub const PQC_SINGLE_HYBRID_EXTENSION_REASON: &str = "a transaction carries at most one post-quantum signature; send one transaction per post-quantum signer or use a post-quantum multisig account";
/// The kind string of [`PQC_SINGLE_HYBRID_EXTENSION_REASON`].
pub const PQC_SINGLE_HYBRID_EXTENSION_KIND: &str = crate::error::KIND_PQC_SINGLE_HYBRID_EXTENSION;

/// The `reason` when a proof of possession is sent for a key whose possession
/// is already proven (the chain's text: "the key of <address> is already
/// proven", pqc 231). Nothing needs to be sent.
pub const PQC_POSSESSION_ALREADY_PROVEN_REASON: &str =
    "this key's possession is already proven; nothing to send";
/// The kind string of [`PQC_POSSESSION_ALREADY_PROVEN_REASON`].
pub const PQC_POSSESSION_ALREADY_PROVEN_KIND: &str = "pqc_possession_already_proven";

/// Whether a refusal is the "already proven" answer to a possession proof (not
/// a bridge deposit that is already proven).
fn is_possession_already_proven(codespace: &str, raw_log: &str) -> bool {
    let lower = raw_log.to_ascii_lowercase();
    lower.contains("already proven")
        && !lower.contains("deposit")
        && (codespace.is_empty() || codespace == "pqc" || codespace == "sdk")
}

/// Whether a chain log is the refusal of a second hybrid signature extension
/// ("... a transaction carries at most one"), not the PQC multisig variant.
fn is_single_hybrid_extension_log(raw_log: &str) -> bool {
    let lower = raw_log.to_ascii_lowercase();
    lower.contains("a transaction carries at most one")
        && !lower.contains("at most one pqc multisig extension")
}

/// The `reason` of a refusal from the per-sender transaction rate limit. Wait
/// and retry.
pub const RATE_LIMITED_REASON: &str = "rate limited";

/// The `reason` when the account has no registered PQC key (pqc 8, or pqc 20
/// from a keyless account): register the key first.
pub const PQC_KEY_REQUIRED_REASON: &str = "PQC key required: this account has no post-quantum key yet; register it first (ensure_pqc_registered)";
/// The `reason` when a keyed account sent no hybrid extension (pqc 20): sign
/// the transaction hybrid.
pub const HYBRID_SIGNATURE_REQUIRED_REASON: &str =
    "hybrid signature required: the account has a PQC key";

/// The `reason` of pqc 7 (the chain's text: "PQC account already
/// registered"): the account already has a post-quantum key. The `pqc_dx`
/// helpers treat it as "already registered".
pub const PQC_KEY_ALREADY_REGISTERED_REASON: &str =
    "this account already has a post-quantum key registered; use rotation to change it";
/// The `reason` of pqc 3 (the chain's text: "invalid PQC key length"): the
/// post-quantum public key is missing or not the length of its algorithm (an
/// ML-DSA-87 key is 2592 bytes), for example a hybrid key type without the key.
pub const PQC_KEY_INVALID_LENGTH_REASON: &str =
    "invalid PQC key length - the post-quantum public key is missing or not the length of its algorithm (ML-DSA-87: 2592 bytes)";
/// The kind string the other SDKs give pqc 3.
pub const PQC_KEY_INVALID_LENGTH_KIND: &str = "pqc_key_invalid_length";
/// The kind string the other SDKs give pqc 7.
pub const PQC_KEY_ALREADY_REGISTERED_KIND: &str = "pqc_key_already_registered";

/// The `reason` of pqc 417: the post-quantum public key is already registered
/// for another account (a key binds to one account only). Derive this
/// account's own key; an account registering its own key again gets pqc 7
/// instead.
pub const PQC_KEY_IN_USE_REASON: &str = "this post-quantum key is already used by another account; generate a new key - derive this account's own key with authenticator::derive_pqc_canonical (bound to the account address)";
/// The kind string the other SDKs give pqc 417.
pub const PQC_KEY_IN_USE_KIND: &str = "pqc_key_in_use";

/// Tells pqc 8 / pqc 20 apart. pqc 8 is always an account without a PQC key
/// (classical fallback disabled). pqc 20 is either a keyless account or a keyed
/// account that sent no hybrid extension; only the text tells them apart.
fn pqc_key_requirement(codespace: &str, code: u32, raw_log: &str) -> Option<&'static str> {
    if codespace != "pqc" || (code != 8 && code != 20) {
        return None;
    }
    let lower = raw_log.to_ascii_lowercase();
    if lower.contains("has a registered pqc key and must include") {
        return Some(HYBRID_SIGNATURE_REQUIRED_REASON);
    }
    if code == 8
        || lower.contains("has no registered pqc key")
        || lower.contains("has no pqc key")
        || lower.contains("must include a pqc hybrid signature extension")
    {
        return Some(PQC_KEY_REQUIRED_REASON);
    }
    None
}

/// Recognises the per-sender rate limit (both lanes' ante handler): codespace
/// `ai`, code 3, text "sender <addr> has sent <n> transactions in the last 30
/// blocks, at the configured limit of <limit> per minute". Code 3 also carries
/// other AI-engine rejections, so the text decides; a transport that drops the
/// codespace (EVM JSON-RPC) is matched on the text alone.
fn is_rate_limit_log(codespace: &str, code: u32, raw_log: &str) -> bool {
    let lower = raw_log.to_ascii_lowercase();
    if !lower.contains("transactions in the last") || !lower.contains("per minute") {
        return false;
    }
    codespace.is_empty() || (codespace == "ai" && code == 3)
}

/// The chain's registered error descriptions, `(codespace, code, description)`,
/// for refusals that arrive as text only: a failed simulation
/// ([`crate::tx::estimate_gas`]) reports the module's message but no code. Kept
/// to the codespaces this module decodes; the same table as the TypeScript SDK.
pub const REGISTERED_ERRORS: &[(&str, u32, &str)] = &[
    ("sdk", 4, "unauthorized"),
    ("sdk", 5, "insufficient funds"),
    ("sdk", 11, "out of gas"),
    ("sdk", 13, "insufficient fee"),
    ("sdk", 19, "tx already in mempool"),
    ("sdk", 32, "incorrect account sequence"),
    ("pqc", 2, "PQC signature verification failed"),
    ("pqc", 3, "invalid PQC key length"),
    ("pqc", 6, "PQC account not found"),
    ("pqc", 7, "PQC account already registered"),
    ("pqc", 8, "classical fallback not allowed"),
    ("pqc", 20, "hybrid PQC signature required"),
    ("pqc", 21, "hybrid PQC signature verification failed"),
    ("pqc", 26, "no open EVM authorisation window"),
    ("pqc", 27, "EVM authorisation window exhausted"),
    ("pqc", 28, "invalid EVM authorisation window"),
    (
        "pqc",
        45,
        "ecdsa_pubkey is not the signer's compressed secp256k1 key",
    ),
    (
        "pqc",
        60,
        "no post-quantum consent for this EIP-7702 delegation",
    ),
    ("pqc", 61, "invalid EIP-7702 delegation request"),
    ("pqc", 231, "PQC proof of possession does not verify"),
    (
        "pqc",
        250,
        "the KEM key registry is not enabled on this chain yet",
    ),
    ("pqc", 251, "invalid KEM public key"),
    ("pqc", 252, "no KEM key published for this account"),
    (
        "pqc",
        253,
        "this KEM key is already published for this account",
    ),
    (
        "pqc",
        254,
        "publishing a KEM key needs a registered post-quantum signature key",
    ),
    (
        "pqc",
        417,
        "post-quantum public key already registered for another account",
    ),
    ("abstractaccount", 2, "abstract account not found"),
    ("abstractaccount", 5, "spending limit exceeded"),
    ("abstractaccount", 6, "session key expired"),
    ("abstractaccount", 8, "invalid spending rule"),
    ("abstractaccount", 9, "abstract account module is disabled"),
    (
        "abstractaccount",
        10,
        "authenticator not permitted for this action",
    ),
    (
        "abstractaccount",
        11,
        "authenticator signature replay binding mismatch",
    ),
    (
        "stakingtier",
        3,
        "staking tiers are not active on this chain yet",
    ),
    ("stakingtier", 4, "staking tiers are disabled by governance"),
    ("stakingtier", 5, "lock term is not offered"),
    ("stakingtier", 6, "invalid lock amount"),
    ("stakingtier", 7, "not enough unlocked delegation"),
    ("stakingtier", 8, "lock not found"),
    ("stakingtier", 9, "lock belongs to another delegator"),
    ("stakingtier", 10, "lock has already expired"),
    ("stakingtier", 11, "too many open locks"),
    ("stakingtier", 12, "no bonus to claim"),
    ("stakingtier", 13, "stake is locked"),
];

/// The registered `(codespace, code)` a text-only refusal names: the longest
/// description in [`REGISTERED_ERRORS`] that `text` contains (so "hybrid PQC
/// signature verification failed" is pqc 21, not pqc 2). `None` when it names
/// none.
pub fn error_from_text(text: &str) -> Option<(&'static str, u32)> {
    REGISTERED_ERRORS
        .iter()
        .filter(|(_, _, d)| text.contains(d))
        .fold(None::<&(&str, u32, &str)>, |best, e| match best {
            Some(b) if b.2.len() >= e.2.len() => Some(b),
            _ => Some(e),
        })
        .map(|(cs, code, _)| (*cs, *code))
}

/// Maps an ABCI `(code, codespace, raw_log)` triple to a [`QoreTxError`].
///
/// A zero `code` returns `None` (success), unless `raw_log` names a registered
/// refusal: a refusal that arrives as text only, such as a failed simulation, is
/// named from [`REGISTERED_ERRORS`] (longest match wins) and decoded as that
/// codespace and code. The codespace selects the code table: the empty / `"sdk"`
/// codespace uses the root SDK table; a module codespace uses its per-module
/// table, with a generic fallback when the specific code is unmapped.
pub fn decode_tx_error(code: u32, codespace: &str, raw_log: &str) -> Option<QoreTxError> {
    if code == 0 {
        // Code 0 is success, whatever the log says. A refusal without a code
        // (a failed simulation) is named with `decode_refusal_text` instead.
        return None;
    }
    let reason = if is_single_hybrid_extension_log(raw_log) {
        PQC_SINGLE_HYBRID_EXTENSION_REASON.to_string()
    } else if is_possession_already_proven(codespace, raw_log) {
        PQC_POSSESSION_ALREADY_PROVEN_REASON.to_string()
    } else if let Some(r) = pqc_key_requirement(codespace, code, raw_log) {
        r.to_string()
    } else if is_rate_limit_log(codespace, code, raw_log) {
        RATE_LIMITED_REASON.to_string()
    } else {
        reason_for(code, codespace).to_string()
    };
    Some(QoreTxError {
        code,
        codespace: codespace.to_string(),
        reason,
        raw_log: raw_log.to_string(),
        tx_hash: String::new(),
    })
}

/// The canonical descriptions for the root (`"sdk"`) codespace ABCI codes.
fn sdk_reason(code: u32) -> Option<&'static str> {
    Some(match code {
        1 => "internal error",
        2 => "tx parse error",
        3 => "invalid sequence",
        4 => "unauthorized",
        5 => "insufficient funds",
        6 => "unknown request",
        7 => "invalid address",
        8 => "invalid pubkey",
        9 => "unknown address",
        10 => "invalid coins",
        11 => "out of gas",
        12 => "memo too large",
        13 => "insufficient fee",
        14 => "maximum number of signatures exceeded",
        15 => "no signatures supplied",
        16 => "failed to marshal JSON bytes",
        17 => "failed to unmarshal JSON bytes",
        18 => "invalid request",
        19 => "tx already in mempool",
        20 => "mempool is full",
        21 => "tx too large",
        22 => "key not found",
        23 => "invalid account password",
        24 => "invalid signature",
        25 => "no concrete type registered",
        26 => "unpacking protobuf message failed",
        27 => "invalid gas adjustment",
        28 => "invalid height",
        29 => "invalid version",
        30 => "invalid chain id",
        31 => "invalid type",
        32 => "tx timeout height",
        33 => "unknown extension options",
        35 => "invalid gas limit",
        _ => return None,
    })
}

/// The per-module codespace tables (Native + QoreChain). Only the commonly
/// surfaced codes are enumerated; unmapped codes fall back to a generic message.
fn module_reason(codespace: &str, code: u32) -> Option<&'static str> {
    let reason = match (codespace, code) {
        ("bank", 2) => "no inputs to send transaction",
        ("bank", 3) => "no outputs to send transaction",
        ("bank", 4) => "sum inputs != sum outputs",
        ("bank", 5) => "send transactions are disabled",
        ("staking", 2) => "validator does not exist",
        ("staking", 3) => "validator already exist for this operator address",
        ("staking", 13) => "too many shares to undelegate",
        ("staking", 15) => "insufficient delegation shares",
        ("distribution", 2) => "no delegation distribution info",
        ("distribution", 3) => "no validator distribution info",
        ("distribution", 6) => "set withdraw address disabled",
        ("gov", 2) => "unknown proposal",
        ("gov", 3) => "inactive proposal",
        ("gov", 4) => "already active proposal",
        ("gov", 5) => "invalid proposal content",
        ("authz", 2) => "authorization not found",
        ("authz", 3) => "invalid expiration time",
        ("feegrant", 2) => "fee limit exceeded",
        ("feegrant", 3) => "fee allowance already exists",
        ("feegrant", 4) => "fee allowance expired",
        // abstractaccount authenticator-lane errors (v3.1.84 / v3.1.85). The
        // relayer-authorized MsgExecuteEVM / MsgExecuteCosmos fail-closed on these.
        ("abstractaccount", 5) => "spending limit exceeded",
        ("abstractaccount", 6) => "session key expired",
        // v3.2.5 checks a rule's bounds and EVM denoms when it is saved.
        ("abstractaccount", 8) => "invalid spending rule",
        ("abstractaccount", 9) => "abstract account module is disabled",
        ("abstractaccount", 10) => "authenticator not permitted for this action",
        // The nonce is not the linked key's authenticator sequence (a per-key
        // counter, not the account's EVM nonce), or a bare digest where the network
        // asks for the readable authorization.
        ("abstractaccount", 11) => {
            "linked key authorization refused - the nonce is not the key's authenticator sequence, or the key signed the bare digest where the network asks for the readable authorization"
        }
        ("pqc", 3) => PQC_KEY_INVALID_LENGTH_REASON,
        // The chain's text: "PQC account already registered".
        ("pqc", 7) => PQC_KEY_ALREADY_REGISTERED_REASON,
        // pqc hybrid-signature verification (surfaced on a MsgRotatePQCKey whose
        // dual signatures or hybrid cosignature do not verify).
        ("pqc", 21) => "hybrid PQC signature verification failed",
        // v3.2.0 EVM authorisation window. Code 28 covers two states with
        // different remedies (invalid window vs. no registered post-quantum
        // key); crate::evm_window::classify_evm_window_error reads the message
        // text to tell them apart.
        ("pqc", 26) => {
            "no open EVM authorisation window - open one with MsgOpenEVMWindow on the \
             Cosmos lane, THEN read the nonce, THEN sign the EVM transaction"
        }
        ("pqc", 27) => {
            "EVM authorisation window exhausted - it ran out of blocks, transactions or \
             value; open a new one with MsgOpenEVMWindow"
        }
        ("pqc", 28) => {
            "invalid EVM authorisation window, or the account has no registered \
             post-quantum key - check the log text to tell the two apart"
        }
        // v3.2.2 EIP-7702 delegation consent (crate::evm_delegation).
        ("pqc", 60) => {
            "no post-quantum consent for this EIP-7702 delegation - broadcast \
             MsgAuthorizeEVMDelegation for exactly this delegate first"
        }
        // v3.2.3 registration integrity and key maintenance (crate::key_integrity).
        ("pqc", 230) => {
            "the registration carries no usable post-quantum key (classical_only, empty, \
             or a degenerate key) - register a real ML-DSA-87 key"
        }
        ("pqc", 231) => {
            "PQC proof of possession missing or invalid - sign it with the key being registered (an SDK version that sends no proof must be upgraded); a key registered before proofs were required is proven with PqcDx::ensure_pqc_possession_proven"
        }
        ("pqc", 232) => {
            "this account used that PQC key before - rotate or migrate to a key it has never had"
        }
        ("pqc", 233) => "no active PQC signature algorithm would remain",
        ("pqc", 234) => {
            "an account with a registered PQC key must send key registration or migration \
             with the hybrid signature (PqcDx::build_hybrid with the current key)"
        }
        // v3.2.5 KEM key registry (crate::kem).
        ("pqc", 250) => "the KEM key registry is not enabled on this network yet",
        ("pqc", 251) => {
            "invalid KEM public key (ML-KEM-1024 takes exactly 1568 bytes with every \
             coefficient below 3329)"
        }
        ("pqc", 252) => "no KEM key published for this account",
        ("pqc", 253) => "this KEM key is already published for this account",
        ("pqc", 254) => {
            "publishing a KEM key needs a registered post-quantum signature key; register \
             the account's ML-DSA-87 key first"
        }
        // A post-quantum key binds to one account. Refused before any fee.
        ("pqc", 417) => PQC_KEY_IN_USE_REASON,
        // v3.2.4 staking tiers (crate::stakingtier; the kinds are in
        // crate::stakingtier::stakingtier_error_kind).
        ("stakingtier", 2) => "invalid staking-tier parameters",
        ("stakingtier", 3) => "staking tiers are not active on this network yet",
        ("stakingtier", 4) => "staking tiers are switched off by governance",
        ("stakingtier", 5) => "this lock term is not offered (see the module parameters)",
        ("stakingtier", 6) => "invalid lock amount (below the minimum, or not positive)",
        ("stakingtier", 7) => {
            "not enough unlocked delegation to this validator to lock that amount"
        }
        ("stakingtier", 8) => "lock not found",
        ("stakingtier", 9) => "the lock belongs to another delegator",
        ("stakingtier", 10) => "the lock has already expired; nothing to unlock early",
        ("stakingtier", 11) => "too many open locks for this delegator",
        ("stakingtier", 12) => "no bonus to claim",
        ("stakingtier", 13) => {
            "this stake is locked; undelegating or redelegating it waits for the lock to end"
        }
        ("pqc", 61) => {
            "invalid EIP-7702 delegation request - check the delegate address and the \
             blocks bound, and that the account has a registered PQC key"
        }
        _ => return None,
    };
    Some(reason)
}

/// The QoreChain custom-module codespaces recognized by the decoder. A code that
/// is not specifically mapped still resolves to `"unknown <codespace> error"`
/// rather than the root `"unknown error"`.
const QORE_CODESPACES: &[&str] = &[
    "pqc",
    "amm",
    "bridge",
    "rdk",
    "multilayer",
    "svm",
    "lightnode",
    "license",
    "abstractaccount",
    "crossvm",
    "rlconsensus",
    "stakingtier",
];

const KNOWN_MODULE_CODESPACES: &[&str] = &[
    "bank",
    "staking",
    "distribution",
    "gov",
    "authz",
    "feegrant",
];

fn reason_for(code: u32, codespace: &str) -> String {
    if codespace.is_empty() || codespace == "sdk" {
        return sdk_reason(code).unwrap_or("unknown error").to_string();
    }
    if let Some(reason) = module_reason(codespace, code) {
        return reason.to_string();
    }
    if KNOWN_MODULE_CODESPACES.contains(&codespace) || QORE_CODESPACES.contains(&codespace) {
        return format!("unknown {codespace} error");
    }
    format!("unknown {codespace} error")
}

/// Names a refusal that arrives as text only, such as a failed simulation (the
/// chain reports the module's message but no code): matches
/// [`REGISTERED_ERRORS`] (longest match wins) and decodes that codespace and
/// code. `None` when the text names no registered error.
pub fn decode_refusal_text(text: &str) -> Option<QoreTxError> {
    if is_single_hybrid_extension_log(text) {
        // The chain's text: "malformed PQC extension payload: 2 PQC hybrid
        // signature extensions; a transaction carries at most one" (pqc 24).
        return decode_tx_error(24, "pqc", text);
    }
    // "the key of <address> is already proven" (pqc 231), with or without the
    // registered description around it.
    if is_possession_already_proven("pqc", text) && codespace_code_in(text).is_none() {
        return decode_tx_error(231, "pqc", text);
    }
    // An answer that names its codespace and code ("codespace: pqc code: 231").
    if let Some((cs, code)) = codespace_code_in(text) {
        return decode_tx_error(code, &cs, text);
    }
    if let Some((cs, code)) = error_from_text(text) {
        return decode_tx_error(code, cs, text);
    }
    // "Query failed with (N): ..." names only the code.
    let code = query_failed_code(text)?;
    decode_tx_error(code, "sdk", text)
}

/// The word after `key` and its separators (`:`, `=`, spaces), if it is made
/// of the characters `ok` accepts.
fn value_after(text: &str, at: usize, ok: fn(char) -> bool) -> Option<&str> {
    let rest = text[at..].trim_start_matches([':', '=', ' ']);
    let end = rest.find(|c: char| !ok(c)).unwrap_or(rest.len());
    (end > 0).then(|| &rest[..end])
}

/// `(codespace, code)` when the text names both (`codespace: pqc code: 231`,
/// `code: 12, codespace: stakingtier`, `=` also accepted).
fn codespace_code_in(text: &str) -> Option<(String, u32)> {
    let lower = text.to_ascii_lowercase();
    let cs_at = lower.find("codespace")?;
    let codespace = value_after(&lower, cs_at + "codespace".len(), |c| {
        c.is_ascii_alphanumeric() || c == '_'
    })?
    .to_string();
    let mut from = 0;
    while let Some(i) = lower[from..].find("code") {
        let at = from + i;
        from = at + 4;
        let before_ok = at == 0 || !lower.as_bytes()[at - 1].is_ascii_alphanumeric();
        if !before_ok || lower[at..].starts_with("codespace") {
            continue;
        }
        if let Some(n) = value_after(&lower, at + 4, |c| c.is_ascii_digit()) {
            if let Ok(code) = n.parse::<u32>() {
                if code > 0 {
                    return Some((codespace, code));
                }
            }
        }
    }
    None
}

/// The code of a "Query failed with (N): ..." answer.
fn query_failed_code(text: &str) -> Option<u32> {
    let at = text.find("Query failed with (")? + "Query failed with (".len();
    let end = text[at..].find(')')?;
    text[at..at + end].parse().ok().filter(|c| *c > 0)
}
