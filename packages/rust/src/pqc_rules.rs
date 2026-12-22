//! The two official rules that derive an account's ML-DSA-87 key from a
//! recovery phrase, and the resolver that finds which one an account uses.
//!
//! **Rule 1, the phrase rule** (`qorechain:pqc:v1`), for wallets that hold the
//! phrase words:
//!
//! ```text
//! generation 0:      seed = SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)
//! generation 1..32:  seed = SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)
//! ```
//!
//! **Rule 2, the path rule** (`qorechain:pqc:path:v1`), for wallets that get
//! BIP-32 nodes but never the phrase:
//!
//! ```text
//! node = BIP-32 (secp256k1) from the BIP-39 seed (empty passphrase), path m/44'/118'/0'/20561'/i'
//! seed = SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || privkey(node), 32)
//!        generation 0..32
//! ```
//!
//! In both, `address` is the account's `qor1` address as lower-case bech32 text
//! (a `0x` or upper-case address is read as its lower-case `qor1` form, see
//! [`canonical_account`]), `phrase` is the canonical BIP-39 spelling
//! ([`canonical_mnemonic`]: NFKD, single spaces, lower case) and `n` is written
//! in decimal. The 32-byte seed feeds the deterministic ML-DSA-87 keygen
//! ([`pqc_keypair_from_seed`]).
//!
//! Rule 2 is defined only for the address of the classical key
//! m/44'/118'/0'/0/i, in Cosmos form (RIPEMD160(SHA256(compressed key))) or
//! eth-style form (last 20 bytes of Keccak-256 of the uncompressed key).
//!
//! Two older kinds of key are recognised by the resolver but never created: the
//! legacy key, SHAKE-256(phrase as stored, 32), and the raw-spelling keys, rule
//! 1 generations 0..32 over the phrase exactly as stored (before canonical
//! form; generation 0 is [`derive_pqc_raw_spelling`]).
//!
//! Generation 32 is the last one of either rule: [`next_pqc_key_rotation`]
//! refuses to go past it (kind [`KIND_PQC_GENERATION_EXHAUSTED`]); move the funds
//! to a new account with a new recovery phrase instead.
//!
//! Every wallet that holds the phrase accepts both rules: [`resolve_pqc_key`]
//! derives the candidates in the official order (rule 1 generation 0, rule 1
//! generations 1..32, rule 2 generations 0..32, the legacy key, the raw-spelling
//! keys, generations 0..32) and returns the
//! first whose public key equals the key registered on chain. If none matches it
//! returns an [`Error::Kind`] with kind [`KIND_PQC_KEY_NOT_FOUND`] (read the
//! details with [`PqcKeyNotFoundError::from_error`]): never sign with a key that
//! is not the registered one.

use std::collections::HashMap;
use std::fmt;
use std::str::FromStr;

use base64::Engine as _;
use serde_json::Value;
use sha3::digest::{ExtendableOutput, Update, XofReader};
use sha3::Shake256;

use crate::authenticator::{
    canonical_account, canonical_mnemonic, derive_pqc_legacy, derive_pqc_raw_spelling,
    try_derive_pqc_canonical,
};
use crate::error::{
    Error, KindError, Result, KIND_PQC_ACCOUNT_INDEX_MISMATCH, KIND_PQC_GENERATION_EXHAUSTED,
    KIND_PQC_KEY_NOT_FOUND,
};
use crate::pqc::{pqc_keypair_from_seed, PqcKeypair};
use crate::query::RestClient;
use crate::recovery::{wipe, wipe_string};

/// Rule 1, the phrase rule (`qorechain:pqc:v1`): `"phrase"`.
pub const PQC_RULE_PHRASE: &str = "phrase";
/// Rule 2, the path rule (`qorechain:pqc:path:v1`): `"path"`.
pub const PQC_RULE_PATH: &str = "path";
/// The legacy key, SHAKE-256(phrase as stored): recognised, never created.
pub const PQC_RULE_LEGACY: &str = "legacy";
/// The raw-spelling keys: rule 1 generations 0..32 over the phrase exactly as
/// stored (not put in canonical form). Recognised, never created.
pub const PQC_RULE_RAW_SPELLING: &str = "raw-spelling";

/// The highest generation of either rule and of the raw-spelling keys
/// (generations are 0..32).
pub const PQC_MAX_GENERATION: u32 = 32;

/// The hardened BIP-32 branch of the path rule: 20561 = 0x5051.
pub const PQC_PATH_RULE_BRANCH: u32 = 20561;

const HARDENED: u32 = 0x8000_0000;

/// The rule that produced a PQC key.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum PqcKeyRule {
    /// Rule 1, the phrase rule ([`PQC_RULE_PHRASE`]).
    Phrase,
    /// Rule 2, the path rule ([`PQC_RULE_PATH`]).
    Path,
    /// The legacy key ([`PQC_RULE_LEGACY`]).
    Legacy,
    /// The raw-spelling keys ([`PQC_RULE_RAW_SPELLING`]).
    RawSpelling,
}

impl PqcKeyRule {
    /// `"phrase"`, `"path"`, `"legacy"` or `"raw-spelling"` (the names every
    /// SDK uses).
    pub fn as_str(&self) -> &'static str {
        match self {
            PqcKeyRule::Phrase => PQC_RULE_PHRASE,
            PqcKeyRule::Path => PQC_RULE_PATH,
            PqcKeyRule::Legacy => PQC_RULE_LEGACY,
            PqcKeyRule::RawSpelling => PQC_RULE_RAW_SPELLING,
        }
    }
}

impl fmt::Display for PqcKeyRule {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for PqcKeyRule {
    type Err = Error;
    fn from_str(s: &str) -> Result<Self> {
        match s {
            PQC_RULE_PHRASE => Ok(PqcKeyRule::Phrase),
            PQC_RULE_PATH => Ok(PqcKeyRule::Path),
            PQC_RULE_LEGACY => Ok(PqcKeyRule::Legacy),
            PQC_RULE_RAW_SPELLING => Ok(PqcKeyRule::RawSpelling),
            other => Err(Error::InvalidInput(format!(
                "unknown PQC key rule \"{other}\" (use phrase|path|legacy|raw-spelling)"
            ))),
        }
    }
}

/// A rule and generation: what [`resolve_pqc_key`] matched, and what a cache
/// keeps.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct PqcKeyRuleMatch {
    /// The rule.
    pub rule: PqcKeyRule,
    /// 0..32 for the phrase rule, the path rule and the raw-spelling keys;
    /// always 0 for the legacy key.
    pub generation: u32,
}

impl PqcKeyRuleMatch {
    /// A rule and generation.
    pub fn new(rule: PqcKeyRule, generation: u32) -> Self {
        Self { rule, generation }
    }
}

/// The key [`resolve_pqc_key`] found: the rule, the generation and the keypair.
#[derive(Debug, Clone)]
pub struct ResolvedPqcKey {
    /// The rule that produced the registered key.
    pub rule: PqcKeyRule,
    /// The generation (always 0 for the legacy key).
    pub generation: u32,
    /// The keypair whose public key is the registered key.
    pub keypair: PqcKeypair,
}

impl ResolvedPqcKey {
    /// The rule and generation, without the keypair.
    pub fn rule_match(&self) -> PqcKeyRuleMatch {
        PqcKeyRuleMatch::new(self.rule, self.generation)
    }
}

/// A cache of the matched rule and generation per address (the lower-case
/// `qor1` form). A `HashMap<String, PqcKeyRuleMatch>` implements it. It only
/// holds the rule and generation, never key material.
///
/// A cached entry is tried first. When the key registered on chain for the
/// address differs from the key of the cached rule and generation (the key was
/// rotated, or replaced), or the entry cannot be derived (a generation above
/// 32, a legacy entry with a generation other than 0), the
/// entry is removed before the full search runs; a new match is stored again.
/// The entry is also removed when the account no longer has a registered key,
/// or when nothing matches.
pub trait PqcKeyRuleCache {
    /// The cached match for `address`, if any.
    fn get(&self, address: &str) -> Option<PqcKeyRuleMatch>;
    /// Stores the match for `address`.
    fn set(&mut self, address: &str, m: PqcKeyRuleMatch);
    /// Removes the entry for `address`, if any.
    fn remove(&mut self, address: &str);
}

impl PqcKeyRuleCache for HashMap<String, PqcKeyRuleMatch> {
    fn get(&self, address: &str) -> Option<PqcKeyRuleMatch> {
        HashMap::get(self, address).copied()
    }
    fn set(&mut self, address: &str, m: PqcKeyRuleMatch) {
        self.insert(address.to_string(), m);
    }
    fn remove(&mut self, address: &str) {
        HashMap::remove(self, address);
    }
}

/// Why no key was found, in a [`PqcKeyNotFoundError`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum PqcKeyNotFoundReason {
    /// A key is registered but no candidate equals it (`"no-match"`).
    NoMatch,
    /// The account has no registered key (`"not-registered"`).
    NotRegistered,
}

impl PqcKeyNotFoundReason {
    /// `"no-match"` or `"not-registered"` (the names every SDK uses).
    pub fn as_str(&self) -> &'static str {
        match self {
            PqcKeyNotFoundReason::NoMatch => "no-match",
            PqcKeyNotFoundReason::NotRegistered => "not-registered",
        }
    }
}

/// No candidate of either rule (nor the legacy or raw-spelling keys) is the registered key, or
/// the account has no registered key. Do not sign: the network refuses a hybrid
/// signature from any other key.
///
/// The resolvers return it as [`Error::Kind`] with kind
/// [`KIND_PQC_KEY_NOT_FOUND`] (`Error::kind()`); read the address and reason
/// back with [`PqcKeyNotFoundError::from_error`]. The message never contains the
/// phrase.
///
/// When, in addition, the address is not derived from the phrase at the given
/// account index, the resolvers return kind [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`]
/// instead (see [`PqcAccountIndexMismatchError`]); `from_error` reads that one
/// too, as [`PqcKeyNotFoundReason::NoMatch`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PqcKeyNotFoundError {
    /// The account (lower-case `qor1` form).
    pub address: String,
    /// Why nothing was found.
    pub reason: PqcKeyNotFoundReason,
}

const NOT_REGISTERED_TAIL: &str = " has no registered PQC key: there is nothing to match";
const NO_MATCH_HEAD: &str = "no PQC key derived from this phrase is the key registered for ";
const NO_MATCH_TAIL: &str = " (tried the phrase rule, generations 0..32, the path rule, \
                             generations 0..32, the legacy key and the raw-spelling keys). Do not sign with it.";

impl PqcKeyNotFoundError {
    /// A not-found error for `address` (already in lower-case `qor1` form).
    pub fn new(address: impl Into<String>, reason: PqcKeyNotFoundReason) -> Self {
        Self {
            address: address.into(),
            reason,
        }
    }

    /// The stable kind, [`KIND_PQC_KEY_NOT_FOUND`].
    pub fn kind(&self) -> &'static str {
        KIND_PQC_KEY_NOT_FOUND
    }

    /// The address and reason of an [`Error`] returned by [`resolve_pqc_key`] or
    /// [`resolve_pqc_key_offline`] when no key was found (kind
    /// [`KIND_PQC_KEY_NOT_FOUND`], or [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`] read
    /// as [`PqcKeyNotFoundReason::NoMatch`]); `None` for any other error.
    pub fn from_error(err: &Error) -> Option<Self> {
        if let Some(m) = PqcAccountIndexMismatchError::from_error(err) {
            return Some(Self::new(m.address, PqcKeyNotFoundReason::NoMatch));
        }
        let Error::Kind(k) = err else { return None };
        if k.kind != KIND_PQC_KEY_NOT_FOUND {
            return None;
        }
        if let Some(addr) = k.message.strip_suffix(NOT_REGISTERED_TAIL) {
            return Some(Self::new(addr, PqcKeyNotFoundReason::NotRegistered));
        }
        let addr = k
            .message
            .strip_prefix(NO_MATCH_HEAD)?
            .strip_suffix(NO_MATCH_TAIL)?;
        Some(Self::new(addr, PqcKeyNotFoundReason::NoMatch))
    }
}

impl fmt::Display for PqcKeyNotFoundError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.reason {
            PqcKeyNotFoundReason::NotRegistered => {
                write!(f, "{}{NOT_REGISTERED_TAIL}", self.address)
            }
            PqcKeyNotFoundReason::NoMatch => {
                write!(f, "{NO_MATCH_HEAD}{}{NO_MATCH_TAIL}", self.address)
            }
        }
    }
}

impl std::error::Error for PqcKeyNotFoundError {}

impl From<PqcKeyNotFoundError> for Error {
    fn from(e: PqcKeyNotFoundError) -> Self {
        Error::Kind(KindError::new(KIND_PQC_KEY_NOT_FOUND, e.to_string()))
    }
}

/// No candidate is the registered key, and the address is not derived from the
/// phrase at the account index given (default 0): it is neither the
/// m/44'/118'/0'/0/i address (Cosmos or eth-style form) nor the eth-native
/// m/44'/60'/0'/0/i address. Usually the account index is wrong (pass the index
/// of this address), or the phrase is not the one of this account. Do not sign.
///
/// The resolvers return it as [`Error::Kind`] with kind
/// [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`]; read the address and index back with
/// [`PqcAccountIndexMismatchError::from_error`].
/// [`PqcKeyNotFoundError::from_error`] also reads it, as a no-match. The
/// message never contains the phrase.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PqcAccountIndexMismatchError {
    /// The account (lower-case `qor1` form).
    pub address: String,
    /// The account index that was tried.
    pub account_index: u32,
}

const MISMATCH_HEAD: &str = "no PQC key derived from this phrase is the key registered for ";
const MISMATCH_AT: &str = " is not derived from this phrase at account index ";
const MISMATCH_TAIL: &str = " (m/44'/118'/0'/0/i in Cosmos or eth-style form, or m/44'/60'/0'/0/i): \
                             pass the account index of this address, or check that the phrase is the one \
                             of this account. Do not sign with it.";

impl PqcAccountIndexMismatchError {
    /// An account-index mismatch for `address` (already in lower-case `qor1`
    /// form) at `account_index`.
    pub fn new(address: impl Into<String>, account_index: u32) -> Self {
        Self {
            address: address.into(),
            account_index,
        }
    }

    /// The stable kind, [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`].
    pub fn kind(&self) -> &'static str {
        KIND_PQC_ACCOUNT_INDEX_MISMATCH
    }

    /// The address and account index of an [`Error`] with kind
    /// [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`]; `None` for any other error.
    pub fn from_error(err: &Error) -> Option<Self> {
        let Error::Kind(k) = err else { return None };
        if k.kind != KIND_PQC_ACCOUNT_INDEX_MISMATCH {
            return None;
        }
        let rest = k
            .message
            .strip_prefix(MISMATCH_HEAD)?
            .strip_suffix(MISMATCH_TAIL)?;
        let (address, rest) = rest.split_once(", and ")?;
        let index = rest.strip_prefix(address)?.strip_prefix(MISMATCH_AT)?;
        Some(Self::new(address, index.parse().ok()?))
    }
}

impl fmt::Display for PqcAccountIndexMismatchError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{MISMATCH_HEAD}{a}, and {a}{MISMATCH_AT}{}{MISMATCH_TAIL}",
            self.account_index,
            a = self.address
        )
    }
}

impl std::error::Error for PqcAccountIndexMismatchError {}

impl From<PqcAccountIndexMismatchError> for Error {
    fn from(e: PqcAccountIndexMismatchError) -> Self {
        Error::Kind(KindError::new(
            KIND_PQC_ACCOUNT_INDEX_MISMATCH,
            e.to_string(),
        ))
    }
}

/// A phrase or path key at generation 32, the last one of either rule, cannot
/// be rotated again: there is no generation 33 and no wrap-around. Move the
/// funds to a new account with a new recovery phrase.
///
/// [`next_pqc_key_rotation`] and [`derive_pqc_next_rotation`] return it as
/// [`Error::Kind`] with kind [`KIND_PQC_GENERATION_EXHAUSTED`]; read the rule
/// and generation back with [`PqcGenerationExhaustedError::from_error`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PqcGenerationExhaustedError {
    /// The rule of the current key.
    pub rule: PqcKeyRule,
    /// The current generation (32).
    pub generation: u32,
}

const EXHAUSTED_HEAD: &str = "the ";
const EXHAUSTED_MID: &str = " rule key is at generation ";
const EXHAUSTED_TAIL: &str = ": it cannot be rotated again. \
                              Move the funds to a new account with a new recovery phrase.";

impl PqcGenerationExhaustedError {
    /// An exhausted-generation error for `rule` at `generation`.
    pub fn new(rule: PqcKeyRule, generation: u32) -> Self {
        Self { rule, generation }
    }

    /// The stable kind, [`KIND_PQC_GENERATION_EXHAUSTED`].
    pub fn kind(&self) -> &'static str {
        KIND_PQC_GENERATION_EXHAUSTED
    }

    /// The rule and generation of an [`Error`] returned by
    /// [`next_pqc_key_rotation`] or [`derive_pqc_next_rotation`] past the last
    /// generation; `None` for any other error.
    pub fn from_error(err: &Error) -> Option<Self> {
        let Error::Kind(k) = err else { return None };
        if k.kind != KIND_PQC_GENERATION_EXHAUSTED {
            return None;
        }
        let rest = k
            .message
            .strip_prefix(EXHAUSTED_HEAD)?
            .strip_suffix(EXHAUSTED_TAIL)?;
        let (rule, rest) = rest.split_once(EXHAUSTED_MID)?;
        let (generation, _) = rest.split_once(", the last one")?;
        Some(Self::new(rule.parse().ok()?, generation.parse().ok()?))
    }
}

impl fmt::Display for PqcGenerationExhaustedError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{EXHAUSTED_HEAD}{}{EXHAUSTED_MID}{}, the last one ({PQC_MAX_GENERATION}){EXHAUSTED_TAIL}",
            self.rule, self.generation
        )
    }
}

impl std::error::Error for PqcGenerationExhaustedError {}

impl From<PqcGenerationExhaustedError> for Error {
    fn from(e: PqcGenerationExhaustedError) -> Self {
        Error::Kind(KindError::new(KIND_PQC_GENERATION_EXHAUSTED, e.to_string()))
    }
}

fn check_generation(generation: u32) -> Result<u32> {
    if generation > PQC_MAX_GENERATION {
        return Err(Error::InvalidInput(format!(
            "generation must be an integer in 0..{PQC_MAX_GENERATION}, got {generation}"
        )));
    }
    Ok(generation)
}

fn check_account_index(index: u32) -> Result<u32> {
    if index >= HARDENED {
        return Err(Error::Derivation(format!(
            "account index {index} is out of range: it must be below 2^31 (2147483648)"
        )));
    }
    Ok(index)
}

fn shake256_32(parts: &[&[u8]]) -> [u8; 32] {
    let mut h = Shake256::default();
    for p in parts {
        h.update(p);
    }
    let mut out = [0u8; 32];
    h.finalize_xof().read(&mut out);
    out
}

fn keypair_from_seed(mut seed: [u8; 32]) -> PqcKeypair {
    let kp = pqc_keypair_from_seed(&seed);
    wipe(&mut seed);
    kp
}

/// The BIP-32 path of the path rule's node: `m/44'/118'/0'/20561'/i'`.
///
/// # Errors
///
/// [`Error::Derivation`] if `account_index` is not below 2^31.
pub fn pqc_path_rule_hd_path(account_index: u32) -> Result<String> {
    check_account_index(account_index)?;
    Ok(format!(
        "m/44'/118'/0'/{PQC_PATH_RULE_BRANCH}'/{account_index}'"
    ))
}

/// Rule 1, the phrase rule, at any generation. Generation 0 is
/// [`crate::authenticator::derive_pqc_canonical`]; generation `n` (1..32) is
/// `keygen(SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32))`.
///
/// # Errors
///
/// [`Error::InvalidMnemonic`] if the phrase is not a valid BIP-39 phrase once
/// put in canonical form, [`Error::Address`] if `account` is not a valid
/// account address, [`Error::InvalidInput`] if `generation` is above 32.
pub fn derive_pqc_phrase_rule(
    account: &str,
    mnemonic: &str,
    generation: u32,
) -> Result<PqcKeypair> {
    check_generation(generation)?;
    if generation == 0 {
        return try_derive_pqc_canonical(account, mnemonic);
    }
    let address = canonical_account(account)?;
    let mut phrase = canonical_mnemonic(mnemonic)?;
    let mut input = format!("qorechain:pqc:rotate:v1|{address}|{generation}|{phrase}");
    let seed = shake256_32(&[input.as_bytes()]);
    wipe_string(&mut input);
    wipe_string(&mut phrase);
    Ok(keypair_from_seed(seed))
}

/// The 32-byte private key of the path rule's node, `m/44'/118'/0'/20561'/i'`,
/// from the BIP-39 seed of the canonical phrase (empty passphrase). A wallet
/// that gets BIP-32 nodes but never the phrase asks its host for this node and
/// passes the key to [`derive_pqc_path_rule_from_node_key`]. Treat it as a
/// secret.
///
/// # Errors
///
/// [`Error::InvalidMnemonic`] for an invalid phrase, [`Error::Derivation`] for
/// an account index not below 2^31 (or the astronomically rare invalid child).
pub fn pqc_path_rule_node_key(mnemonic: &str, account_index: u32) -> Result<[u8; 32]> {
    check_account_index(account_index)?;
    let mut phrase = canonical_mnemonic(mnemonic)?;
    let key = crate::accounts::derive_secp256k1_node_key(
        &phrase,
        &[
            44 + HARDENED,
            118 + HARDENED,
            HARDENED,
            PQC_PATH_RULE_BRANCH + HARDENED,
            account_index + HARDENED,
        ],
    );
    wipe_string(&mut phrase);
    key
}

/// Rule 2, the path rule, from the node's private key:
/// `keygen(SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || node_key, 32))`.
///
/// # Errors
///
/// [`Error::InvalidInput`] if `node_key` is not 32 bytes or `generation` is
/// above 32, [`Error::Address`] if `account` is not a valid account address.
pub fn derive_pqc_path_rule_from_node_key(
    account: &str,
    node_key: &[u8],
    generation: u32,
) -> Result<PqcKeypair> {
    check_generation(generation)?;
    if node_key.len() != 32 {
        return Err(Error::InvalidInput(format!(
            "the path rule node key must be 32 bytes, got {}",
            node_key.len()
        )));
    }
    let address = canonical_account(account)?;
    let prefix = format!("qorechain:pqc:path:v1|{address}|{generation}|");
    Ok(keypair_from_seed(shake256_32(&[
        prefix.as_bytes(),
        node_key,
    ])))
}

/// Rule 2, the path rule, from the phrase: the node `m/44'/118'/0'/20561'/i'`
/// ([`pqc_path_rule_node_key`], `i` = `account_index`) fed to
/// [`derive_pqc_path_rule_from_node_key`].
///
/// # Errors
///
/// [`Error::InvalidMnemonic`] for an invalid phrase, [`Error::Address`] for an
/// invalid account, [`Error::Derivation`] for an account index not below 2^31,
/// [`Error::InvalidInput`] for a generation above 32.
pub fn derive_pqc_path_rule(
    account: &str,
    mnemonic: &str,
    account_index: u32,
    generation: u32,
) -> Result<PqcKeypair> {
    check_generation(generation)?;
    let mut node_key = pqc_path_rule_node_key(mnemonic, account_index)?;
    let kp = derive_pqc_path_rule_from_node_key(account, &node_key, generation);
    wipe(&mut node_key);
    kp
}

/// A raw-spelling key: rule 1 at `generation` (0..32) over the phrase exactly
/// as given, not its canonical form. Recognised, never created.
fn derive_pqc_raw_spelling_rule(
    account: &str,
    mnemonic: &str,
    generation: u32,
) -> Result<PqcKeypair> {
    check_generation(generation)?;
    if generation == 0 {
        return derive_pqc_raw_spelling(account, mnemonic);
    }
    let address = canonical_account(account)?;
    let mut phrase = canonical_mnemonic(mnemonic)?;
    wipe_string(&mut phrase);
    let mut input = format!("qorechain:pqc:rotate:v1|{address}|{generation}|{mnemonic}");
    let seed = shake256_32(&[input.as_bytes()]);
    wipe_string(&mut input);
    Ok(keypair_from_seed(seed))
}

/// The key of one rule and generation. `account_index` is used by the path rule
/// only. For the legacy and raw-spelling keys the phrase is used as given (it
/// is never put in canonical form, but it must be a valid phrase once it is).
/// The legacy key has generation 0 only; the raw-spelling keys have generations
/// 0..32 (generation `n` >= 1 is rule 1's rotate seed over the phrase as given).
///
/// # Errors
///
/// As [`derive_pqc_phrase_rule`] / [`derive_pqc_path_rule`];
/// [`Error::InvalidInput`] for a legacy match with a generation other than 0,
/// or a raw-spelling match above generation 32.
pub fn derive_pqc_key_by_rule(
    account: &str,
    mnemonic: &str,
    m: PqcKeyRuleMatch,
    account_index: u32,
) -> Result<PqcKeypair> {
    match m.rule {
        PqcKeyRule::Phrase => derive_pqc_phrase_rule(account, mnemonic, m.generation),
        PqcKeyRule::Path => derive_pqc_path_rule(account, mnemonic, account_index, m.generation),
        PqcKeyRule::Legacy => {
            if m.generation != 0 {
                return Err(Error::InvalidInput(format!(
                    "the legacy key has generation 0 only, got {}",
                    m.generation
                )));
            }
            let mut phrase = canonical_mnemonic(mnemonic)?;
            wipe_string(&mut phrase);
            Ok(derive_pqc_legacy(mnemonic))
        }
        PqcKeyRule::RawSpelling => derive_pqc_raw_spelling_rule(account, mnemonic, m.generation),
    }
}

/// The official search order: rule 1 generation 0, rule 1 generations 1..32,
/// rule 2 generations 0..32, the legacy key, the raw-spelling keys, generations
/// 0..32 (100 candidates). The resolvers skip the rule 2 entries when the
/// address is not the m/44'/118'/0'/0/i address, and the raw-spelling entries
/// when the phrase is already in canonical form.
pub fn pqc_key_search_order() -> Vec<PqcKeyRuleMatch> {
    let mut order = Vec::with_capacity(3 * (PQC_MAX_GENERATION as usize + 1) + 1);
    for n in 0..=PQC_MAX_GENERATION {
        order.push(PqcKeyRuleMatch::new(PqcKeyRule::Phrase, n));
    }
    for n in 0..=PQC_MAX_GENERATION {
        order.push(PqcKeyRuleMatch::new(PqcKeyRule::Path, n));
    }
    order.push(PqcKeyRuleMatch::new(PqcKeyRule::Legacy, 0));
    for n in 0..=PQC_MAX_GENERATION {
        order.push(PqcKeyRuleMatch::new(PqcKeyRule::RawSpelling, n));
    }
    order
}

/// The rule and generation the next rotation moves to. Rotation continues
/// within the rule of the current key: phrase `n` to phrase `n + 1`, path `n` to
/// path `n + 1`. A legacy or raw-spelling key (neither is ever created) rotates
/// to the canonical rule 1 key of the same generation: legacy to phrase 0,
/// raw-spelling `n` to phrase `n`. There is no wrap-around.
///
/// # Errors
///
/// [`Error::Kind`] with kind [`KIND_PQC_GENERATION_EXHAUSTED`] for a phrase or
/// path key at generation 32, the last one (read it back with
/// [`PqcGenerationExhaustedError::from_error`]): move the funds to a new
/// account. [`Error::InvalidInput`] for a generation above 32.
pub fn next_pqc_key_rotation(current: PqcKeyRuleMatch) -> Result<PqcKeyRuleMatch> {
    match current.rule {
        PqcKeyRule::Legacy => Ok(PqcKeyRuleMatch::new(PqcKeyRule::Phrase, 0)),
        PqcKeyRule::RawSpelling => Ok(PqcKeyRuleMatch::new(
            PqcKeyRule::Phrase,
            check_generation(current.generation)?,
        )),
        PqcKeyRule::Phrase | PqcKeyRule::Path => {
            check_generation(current.generation)?;
            if current.generation >= PQC_MAX_GENERATION {
                return Err(
                    PqcGenerationExhaustedError::new(current.rule, current.generation).into(),
                );
            }
            Ok(PqcKeyRuleMatch::new(current.rule, current.generation + 1))
        }
    }
}

/// The keypair of the next rotation of the key `current`
/// ([`next_pqc_key_rotation`]), with its rule and generation. `account_index`
/// is used by the path rule only.
///
/// # Errors
///
/// As [`next_pqc_key_rotation`] (kind [`KIND_PQC_GENERATION_EXHAUSTED`] past
/// generation 32) and [`derive_pqc_key_by_rule`].
pub fn derive_pqc_next_rotation(
    account: &str,
    mnemonic: &str,
    current: PqcKeyRuleMatch,
    account_index: u32,
) -> Result<ResolvedPqcKey> {
    let next = next_pqc_key_rotation(current)?;
    let keypair = derive_pqc_key_by_rule(account, mnemonic, next, account_index)?;
    Ok(ResolvedPqcKey {
        rule: next.rule,
        generation: next.generation,
        keypair,
    })
}

/// Options for [`resolve_pqc_key`] and [`resolve_pqc_key_offline`].
#[derive(Default)]
pub struct ResolvePqcKeyOptions<'a> {
    /// The account index `i` of the address, 0 by default. It is not searched:
    /// pass the index of the address. The path rule is tried only when the
    /// address is the m/44'/118'/0'/0/i address (Cosmos or eth-style form) at
    /// this index; when nothing matches and the address is not derived from
    /// the phrase at this index, the resolvers return kind
    /// [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`].
    pub account_index: u32,
    /// Optional cache of the matched rule and generation per address.
    pub cache: Option<&'a mut (dyn PqcKeyRuleCache + Send)>,
}

impl fmt::Debug for ResolvePqcKeyOptions<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ResolvePqcKeyOptions")
            .field("account_index", &self.account_index)
            .field("cache", &self.cache.is_some())
            .finish()
    }
}

/// The m/44'/118'/0'/0/i address in Cosmos and eth-style form, then the
/// eth-native m/44'/60'/0'/0/i address.
type PhraseAddresses = (String, String, String);

fn same_key(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |d, (x, y)| d | (x ^ y)) == 0
}

/// Finds which rule and generation produced `registered_public_key`, without
/// the network. Search order: the cached match (if any), then rule 1
/// generation 0, rule 1 generations 1..32, rule 2 generations 0..32, the legacy
/// key, the raw-spelling keys (rule 1 generations 0..32 over the phrase exactly
/// as stored). Rule 2 is tried only when `address` is the m/44'/118'/0'/0/i
/// address, in Cosmos or eth-style form, for the account index given; the
/// raw-spelling keys only when the phrase as given is not already in canonical
/// form. The match is stored in the cache, if one is given; a cached entry
/// whose key is not `registered_public_key` is removed before the search.
///
/// This derives up to 100 ML-DSA-87 keys; in async code consider running it on
/// a blocking thread.
///
/// # Errors
///
/// [`Error::Kind`] with kind [`KIND_PQC_ACCOUNT_INDEX_MISMATCH`] when nothing
/// matches and the address is not derived from the phrase at the account index
/// given; kind [`KIND_PQC_KEY_NOT_FOUND`] (reason
/// [`PqcKeyNotFoundReason::NoMatch`]) when nothing else matches;
/// [`Error::InvalidMnemonic`] for a phrase that is not valid BIP-39 in canonical
/// form; [`Error::Address`] / [`Error::Derivation`] for an invalid address or
/// account index.
pub fn resolve_pqc_key_offline(
    address: &str,
    phrase: &str,
    registered_public_key: &[u8],
    opts: ResolvePqcKeyOptions<'_>,
) -> Result<ResolvedPqcKey> {
    let account = canonical_account(address)?;
    let mut canonical = canonical_mnemonic(phrase)?;
    let raw_differs = phrase != canonical;
    let account_index = check_account_index(opts.account_index)?;
    let mut cache = opts.cache;

    // The m/44'/118'/0'/0/i address in both forms and the eth-native
    // m/44'/60'/0'/0/i address, computed when first needed.
    let mut addresses: Option<PhraseAddresses> = None;
    let mut phrase_addresses = |canonical: &str| -> Result<PhraseAddresses> {
        if addresses.is_none() {
            addresses = Some(crate::accounts::phrase_account_addresses(
                canonical,
                account_index,
            )?);
        }
        Ok(addresses.clone().expect("set above"))
    };

    let mut node_key: Option<[u8; 32]> = None;
    // Ok(None) for a candidate the spec does not define here: rule 2 for an
    // address that is not m/44'/118'/0'/0/i, or a raw-spelling key of a phrase
    // already in canonical form.
    let mut candidate = |m: PqcKeyRuleMatch,
                         addrs: &mut dyn FnMut(&str) -> Result<PhraseAddresses>|
     -> Result<Option<PqcKeypair>> {
        match m.rule {
            PqcKeyRule::Path => {
                check_generation(m.generation)?;
                let (cosmos, eth_style, _) = addrs(&canonical)?;
                if account != cosmos && account != eth_style {
                    return Ok(None);
                }
                if node_key.is_none() {
                    node_key = Some(pqc_path_rule_node_key(phrase, account_index)?);
                }
                let key = node_key.as_ref().expect("set above");
                derive_pqc_path_rule_from_node_key(&account, key, m.generation).map(Some)
            }
            PqcKeyRule::RawSpelling if !raw_differs => Ok(None),
            _ => derive_pqc_key_by_rule(&account, phrase, m, account_index).map(Some),
        }
    };

    let mut result: Option<(PqcKeyRuleMatch, PqcKeypair)> = None;
    let mut failure: Option<Error> = None;

    if let Some(cached) = cache.as_ref().and_then(|c| c.get(&account)) {
        if let Ok(Some(kp)) = candidate(cached, &mut phrase_addresses) {
            if same_key(&kp.public_key, registered_public_key) {
                result = Some((cached, kp));
            }
        }
        if result.is_none() {
            // The registered key is not the cached one (or the entry is
            // malformed): remove the entry, then search.
            if let Some(c) = cache.as_mut() {
                c.remove(&account);
            }
        }
    }
    if result.is_none() {
        for m in pqc_key_search_order() {
            match candidate(m, &mut phrase_addresses) {
                Ok(Some(kp)) if same_key(&kp.public_key, registered_public_key) => {
                    result = Some((m, kp));
                    break;
                }
                Ok(_) => {}
                Err(e) => {
                    failure = Some(e);
                    break;
                }
            }
        }
    }
    if let Some(k) = node_key.as_mut() {
        wipe(k);
    }
    if let Some(e) = failure {
        wipe_string(&mut canonical);
        return Err(e);
    }
    let mismatch = if result.is_none() {
        match phrase_addresses(&canonical) {
            Ok((cosmos, eth_style, eth_native)) => {
                account != cosmos && account != eth_style && account != eth_native
            }
            Err(e) => {
                wipe_string(&mut canonical);
                return Err(e);
            }
        }
    } else {
        false
    };
    wipe_string(&mut canonical);
    match result {
        Some((m, keypair)) => {
            if let Some(c) = cache.as_mut() {
                c.set(&account, m);
            }
            Ok(ResolvedPqcKey {
                rule: m.rule,
                generation: m.generation,
                keypair,
            })
        }
        None if mismatch => Err(PqcAccountIndexMismatchError::new(account, account_index).into()),
        None => Err(PqcKeyNotFoundError::new(account, PqcKeyNotFoundReason::NoMatch).into()),
    }
}

/// Reads the key registered for `address`
/// (`GET {rest}/qorechain/pqc/v1/account/{address}`) and finds which rule and
/// generation of `phrase` produced it ([`resolve_pqc_key_offline`]).
///
/// The REST answer is `{"found": false}` for an account without a key, which is
/// a not-found error with reason [`PqcKeyNotFoundReason::NotRegistered`].
/// Anything else that is not readable (a transport or HTTP error, no `found`,
/// no key) is retried once, then returned as an error: it is never read as
/// "not registered".
///
/// # Errors
///
/// [`Error::Kind`] with kind [`KIND_PQC_KEY_NOT_FOUND`] when nothing matches or
/// no key is registered; [`Error::InvalidResponse`] when the answer cannot be
/// read after one retry; the input errors of [`resolve_pqc_key_offline`].
pub async fn resolve_pqc_key(
    rest: &RestClient,
    address: &str,
    phrase: &str,
    opts: ResolvePqcKeyOptions<'_>,
) -> Result<ResolvedPqcKey> {
    let account = canonical_account(address)?;
    let mut canonical = canonical_mnemonic(phrase)?;
    wipe_string(&mut canonical);
    let registered = fetch_registered_pqc_public_key(rest, &account).await?;
    let Some(registered) = registered else {
        let mut opts = opts;
        if let Some(c) = opts.cache.as_mut() {
            c.remove(&account);
        }
        return Err(PqcKeyNotFoundError::new(account, PqcKeyNotFoundReason::NotRegistered).into());
    };
    resolve_pqc_key_offline(&account, phrase, &registered, opts)
}

/// The ML-DSA public key registered for `address` (a `qor1` or `0x` address),
/// or `None` when the account has none (`{"found": false}`). Unreadable answers
/// are retried once, then returned as [`Error::InvalidResponse`].
///
/// # Errors
///
/// [`Error::Address`] for an invalid address; [`Error::InvalidResponse`] when
/// the answer cannot be read after one retry.
pub async fn fetch_registered_pqc_public_key(
    rest: &RestClient,
    address: &str,
) -> Result<Option<Vec<u8>>> {
    let account = canonical_account(address)?;
    let mut last = String::new();
    for _ in 0..2 {
        match rest.get_pqc_account(&account).await {
            Ok(body) => match read_registered_key(&body) {
                Ok(key) => return Ok(key),
                Err(e) => last = e,
            },
            Err(e) => last = e.to_string(),
        }
    }
    Err(Error::InvalidResponse(format!(
        "cannot read the registered PQC key of {account}: {last}"
    )))
}

fn read_registered_key(body: &Value) -> std::result::Result<Option<Vec<u8>>, String> {
    let found = body
        .get("found")
        .and_then(Value::as_bool)
        .ok_or_else(|| "no \"found\" field in the answer".to_string())?;
    if !found {
        return Ok(None);
    }
    let account = body.get("account");
    let pk = account
        .and_then(|a| a.get("public_key").or_else(|| a.get("publicKey")))
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "the answer carries no public key".to_string())?;
    let normalised: String = pk
        .chars()
        .map(|c| match c {
            '-' => '+',
            '_' => '/',
            c => c,
        })
        .collect();
    let engine = base64::engine::GeneralPurpose::new(
        &base64::alphabet::STANDARD,
        base64::engine::GeneralPurposeConfig::new()
            .with_decode_padding_mode(base64::engine::DecodePaddingMode::Indifferent),
    );
    engine
        .decode(normalised)
        .map(Some)
        .map_err(|e| format!("the public key in the answer is not base64: {e}"))
}
