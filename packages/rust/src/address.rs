//! Conversion and validation for QoreChain bech32 addresses (e.g. `qor1...`)
//! and their underlying byte payloads expressed as `0x`-prefixed hex.
//!
//! bech32 stores data as 5-bit groups, so encoding/decoding converts between
//! those groups and the 8-bit byte representation callers work with.

use crate::error::{Error, Result};
use bech32::primitives::decode::CheckedHrpstring;
use bech32::primitives::hrp::Hrp;
use bech32::Bech32;

/// The default bech32 human-readable prefix for QoreChain account addresses.
pub const DEFAULT_PREFIX: &str = "qor";

/// The bech32 prefix of account addresses (`qor1...`).
pub const ACCOUNT_PREFIX: &str = "qor";
/// The bech32 prefix of validator operator addresses (`qorvaloper1...`).
pub const VALIDATOR_PREFIX: &str = "qorvaloper";
/// The bech32 prefix of validator consensus addresses (`qorvalcons1...`).
pub const CONSENSUS_PREFIX: &str = "qorvalcons";

fn strip_hex_prefix(s: &str) -> &str {
    if let Some(rest) = s.strip_prefix("0x").or_else(|| s.strip_prefix("0X")) {
        rest
    } else {
        s
    }
}

fn hex_to_bytes(s: &str) -> Result<Vec<u8>> {
    let body = strip_hex_prefix(s);
    if body.is_empty() || body.len() % 2 != 0 {
        return Err(Error::Address(format!("invalid hex string: {s}")));
    }
    hex::decode(body).map_err(|_| Error::Address(format!("invalid hex string: {s}")))
}

/// Encodes raw bytes to a bech32 address with the given prefix.
///
/// This is the primitive encoder; callers holding a byte payload (e.g. the
/// 20-byte ripemd160(sha256(pubkey)) account hash) should use it directly
/// rather than round-tripping through hex.
pub fn bytes_to_bech32(data: &[u8], prefix: &str) -> Result<String> {
    let hrp =
        Hrp::parse(prefix).map_err(|e| Error::Address(format!("invalid bech32 prefix: {e}")))?;
    bech32::encode::<Bech32>(hrp, data)
        .map_err(|e| Error::Address(format!("failed to encode bech32 address: {e}")))
}

/// Encodes hex bytes to a bech32 address with the given prefix. Returns an
/// error if `hex_str` is not a valid hex string.
pub fn hex_to_bech32(hex_str: &str, prefix: &str) -> Result<String> {
    let bytes = hex_to_bytes(hex_str)?;
    bytes_to_bech32(&bytes, prefix)
}

/// The `qor1` form of an account address: a `0x` EVM address (20 bytes) is
/// re-encoded with the `qor` prefix (same 20 bytes); anything else is returned
/// unchanged. An invalid `0x` address is an error.
pub(crate) fn account_address_to_qor(addr: &str) -> Result<String> {
    if !(addr.starts_with("0x") || addr.starts_with("0X")) {
        return Ok(addr.to_string());
    }
    let bytes = hex_to_bytes(addr)?;
    if bytes.len() != 20 {
        return Err(Error::Address(format!(
            "invalid EVM address (expected 20 bytes): {addr}"
        )));
    }
    bytes_to_bech32(&bytes, DEFAULT_PREFIX)
}

/// Decodes a bech32 address to a `0x`-prefixed hex string of its payload.
/// Returns an error if `addr` is not a valid bech32 string.
pub fn bech32_to_hex(addr: &str) -> Result<String> {
    let (_hrp, data) = bech32::decode(addr)
        .map_err(|_| Error::Address(format!("invalid bech32 address: {addr}")))?;
    Ok(format!("0x{}", hex::encode(data)))
}

/// Validates a bech32 address, optionally requiring a specific prefix.
///
/// Returns `true` if `addr` is a structurally valid bech32 string (correct
/// checksum) and, when `prefix` is `Some`, its prefix matches (case-insensitive);
/// `false` otherwise.
pub fn is_valid_bech32(addr: &str, prefix: Option<&str>) -> bool {
    match bech32::decode(addr) {
        Ok((hrp, _data)) => match prefix {
            None => true,
            Some(p) => hrp.as_str().eq_ignore_ascii_case(p),
        },
        Err(_) => false,
    }
}

/// Whether `addr` is a canonical bech32 address: non-empty, all lower case and
/// structurally valid. The chain compares the signer and sender strings of the
/// v3.2.9 SVM window and QCB messages exactly, so an upper-case or mixed-case
/// spelling of a valid address is refused.
pub fn is_canonical_bech32(addr: &str) -> bool {
    !addr.is_empty() && addr == addr.to_lowercase() && is_valid_bech32(addr, None)
}

/// Requires a canonical bech32 address (see [`is_canonical_bech32`]).
///
/// # Errors
///
/// [`Error::InvalidInput`] naming `what` when it is not.
pub fn require_canonical_bech32(addr: &str, what: &str) -> Result<()> {
    if is_canonical_bech32(addr) {
        Ok(())
    } else {
        Err(Error::InvalidInput(format!(
            "{what} must be a canonical (lower-case) bech32 address"
        )))
    }
}

/// Decodes a BIP-173 bech32 string (bech32 checksum, not bech32m; all lower or
/// all upper case) and checks its prefix and payload length. `kind` names the
/// address kind in errors.
fn decode_strict(addr: &str, kind: &str, prefix: &str, lengths: &[usize]) -> Result<Vec<u8>> {
    let want = lengths
        .iter()
        .map(|n| n.to_string())
        .collect::<Vec<_>>()
        .join(" or ");
    let checked = CheckedHrpstring::new::<Bech32>(addr).map_err(|e| {
        Error::Address(format!(
            "invalid {kind} address {addr:?}: want bech32 with prefix {prefix:?}: {e}"
        ))
    })?;
    checked.validate_segwit_padding().map_err(|e| {
        Error::Address(format!(
            "invalid {kind} address {addr:?}: bad bech32 payload: {e}"
        ))
    })?;
    let data: Vec<u8> = checked.byte_iter().collect();
    let hrp = checked.hrp().to_lowercase();
    if hrp != prefix {
        return Err(Error::Address(format!(
            "invalid {kind} address {addr:?}: want prefix {prefix:?}, got prefix {hrp:?} ({} bytes)",
            data.len()
        )));
    }
    if !lengths.contains(&data.len()) {
        return Err(Error::Address(format!(
            "invalid {kind} address {addr:?}: want prefix {prefix:?} and {want} bytes, got {} bytes",
            data.len()
        )));
    }
    Ok(data)
}

/// Checks a `qor1...` account address and returns its payload: 20 bytes (a
/// key-derived account) or 32 bytes (a CosmWasm contract or other
/// module-derived account). The string must be valid bech32 (correct
/// checksum), all lower or all upper case.
///
/// # Errors
///
/// [`Error::Address`] naming the address, the expected prefix and the length
/// found.
pub fn validate_account_address(addr: &str) -> Result<Vec<u8>> {
    decode_strict(addr, "account", ACCOUNT_PREFIX, &[20, 32])
}

/// Checks a `qorvaloper1...` validator operator address (20-byte payload) and
/// returns its payload.
///
/// # Errors
///
/// [`Error::Address`] naming the address, the expected prefix and the length
/// found.
pub fn validate_validator_address(addr: &str) -> Result<Vec<u8>> {
    decode_strict(addr, "validator", VALIDATOR_PREFIX, &[20])
}

/// Checks a `qorvalcons1...` validator consensus address (20-byte payload) and
/// returns its payload.
///
/// # Errors
///
/// [`Error::Address`] naming the address, the expected prefix and the length
/// found.
pub fn validate_consensus_address(addr: &str) -> Result<Vec<u8>> {
    decode_strict(addr, "consensus", CONSENSUS_PREFIX, &[20])
}

/// Whether [`validate_account_address`] accepts `addr`.
pub fn is_valid_account_address(addr: &str) -> bool {
    validate_account_address(addr).is_ok()
}

/// Whether [`validate_validator_address`] accepts `addr`.
pub fn is_valid_validator_address(addr: &str) -> bool {
    validate_validator_address(addr).is_ok()
}

/// Whether [`validate_consensus_address`] accepts `addr`.
pub fn is_valid_consensus_address(addr: &str) -> bool {
    validate_consensus_address(addr).is_ok()
}

/// Converts a `qor1...` account address with a 20-byte payload to the matching
/// lower-case `0x` EVM address (the same 20 bytes). A 32-byte account (such as
/// a CosmWasm contract) has no EVM form and is refused.
///
/// # Errors
///
/// [`Error::Address`] unless `addr` is a `qor` address of exactly 20 bytes.
pub fn qor_to_evm(addr: &str) -> Result<String> {
    let data = decode_strict(addr, "account", ACCOUNT_PREFIX, &[20])?;
    Ok(format!("0x{}", hex::encode(data)))
}

/// Converts a 20-byte EVM address (40 hex digits, `0x` optional, any case) to
/// the matching `qor1...` account address.
///
/// # Errors
///
/// [`Error::Address`] unless `evm_address` is exactly 20 bytes of hex.
pub fn evm_to_qor(evm_address: &str) -> Result<String> {
    let body = strip_hex_prefix(evm_address);
    let bytes = match hex::decode(body) {
        Ok(b) if !body.is_empty() => b,
        _ => {
            return Err(Error::Address(format!(
                "invalid EVM address {evm_address:?}: not hex"
            )))
        }
    };
    if bytes.len() != 20 {
        return Err(Error::Address(format!(
            "invalid EVM address {evm_address:?}: want 20 bytes, got {}",
            bytes.len()
        )));
    }
    bytes_to_bech32(&bytes, ACCOUNT_PREFIX)
}
