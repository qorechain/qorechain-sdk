//! The readable authorization a linked browser-wallet key signs.
//!
//! Networks differ in what a linked key signs to authorise a `MsgExecuteCosmos`
//! or a `MsgExecuteEVM`: the 32-byte digest, or a text that names the action, the
//! chain, the account and the details and ends with that digest. Where the text
//! is required the bare digest is refused. A 33-byte secp256k1 key always signs
//! the digest.

use crate::authenticator::{SCHEME_ED25519, SCHEME_SECP256K1};
use crate::error::{Error, Result};
use crate::protocol_features::{read_protocol_feature, ProtocolFeatureState};

/// The first line of every readable authorization.
pub const AUTHORIZATION_TEXT_HEADER: &str = "QoreChain authorization v1";

/// The switch under which a 20-byte address key (MetaMask) signs the text.
pub const AA_ETH_SIGN_READABLE_FEATURE: &str = "aa-eth-sign-typed";

/// The switch under which an ed25519 key (Phantom) signs the text.
pub const AA_ED25519_SIGN_READABLE_FEATURE: &str = "aa-ed25519-sign-readable";

/// A decimal wei string (empty is 0) as `<QOR> QOR (<wei> wei)`, for example
/// `1.5 QOR (1500000000000000000 wei)`.
///
/// # Errors
///
/// [`Error::Pqc`] when `value` is not a decimal amount.
pub fn format_wei_as_qor(value: &str) -> Result<String> {
    if !value.bytes().all(|b| b.is_ascii_digit()) {
        return Err(Error::Pqc(format!(
            "value {value:?} is not a decimal wei amount"
        )));
    }
    let wei = match value.trim_start_matches('0') {
        "" => "0",
        v => v,
    };
    let padded = format!("{wei:0>19}");
    let (whole, frac) = padded.split_at(padded.len() - 18);
    let frac = frac.trim_end_matches('0');
    let dot = if frac.is_empty() { "" } else { "." };
    Ok(format!("{whole}{dot}{frac} QOR ({wei} wei)"))
}

fn text(
    action: &str,
    chain_id: &str,
    account: &str,
    details: &[(&str, String)],
    digest: &[u8; 32],
) -> String {
    let mut out = format!(
        "{AUTHORIZATION_TEXT_HEADER}\naction: {action}\nchain: {chain_id}\naccount: {account}\n"
    );
    for (name, value) in details {
        out.push_str(&format!("{name}: {value}\n"));
    }
    out.push_str(&format!("digest: 0x{}", hex::encode(digest)));
    out
}

/// The text for a `MsgExecuteCosmos`, byte for byte as the chain rebuilds it.
///
/// `account` is the account the key is linked to, `amount` the canonical coins
/// string, and `digest` the [`crate::cosmos_auth_sign_bytes`] of the same fields.
pub fn cosmos_authorization_text(
    chain_id: &str,
    account: &str,
    to: &str,
    amount: &str,
    nonce: u64,
    digest: &[u8; 32],
) -> String {
    let details = [
        ("to", to.to_string()),
        ("amount", amount.to_string()),
        ("nonce", nonce.to_string()),
    ];
    text("send", chain_id, account, &details, digest)
}

/// The text for a `MsgExecuteEVM`, byte for byte as the chain rebuilds it.
///
/// `to` is the message's string (empty for a contract creation), `value` decimal
/// wei, and `digest` the EVM digest of the same fields in the version the network
/// verifies.
///
/// # Errors
///
/// [`Error::Pqc`] when `value` is not a decimal amount.
#[allow(clippy::too_many_arguments)]
pub fn evm_authorization_text(
    chain_id: &str,
    account: &str,
    to: &str,
    value: &str,
    data: &[u8],
    gas_limit: u64,
    nonce: u64,
    digest: &[u8; 32],
) -> Result<String> {
    let (action, to_line) = match to {
        "" => ("evm deploy", "none (contract creation)"),
        _ => ("evm call", to),
    };
    let data_line = match data.len() {
        0 => "none".to_string(),
        n => format!("{n} bytes, starts 0x{}", hex::encode(&data[..n.min(4)])),
    };
    let details = [
        ("to", to_line.to_string()),
        ("value", format_wei_as_qor(value)?),
        ("data", data_line),
        ("gas limit", gas_limit.to_string()),
        ("nonce", nonce.to_string()),
    ];
    Ok(text(action, chain_id, account, &details, digest))
}

/// Whether the network asks this linked key to sign the text; `false` means the
/// bare 32-byte digest.
///
/// # Errors
///
/// When the key is of no known kind, or the network could not be asked. Nothing
/// is guessed, because the chain refuses the other form.
pub async fn authorization_is_readable(
    rest: &crate::query::RestClient,
    scheme: &str,
    pubkey: &[u8],
) -> Result<bool> {
    let name = match (scheme, pubkey.len()) {
        (SCHEME_SECP256K1, 33) => return Ok(false),
        (SCHEME_SECP256K1, 20) => AA_ETH_SIGN_READABLE_FEATURE,
        (SCHEME_ED25519, 32) => AA_ED25519_SIGN_READABLE_FEATURE,
        (_, n) => {
            return Err(Error::Pqc(format!(
                "unknown linked key: scheme {scheme:?}, {n} bytes"
            )))
        }
    };
    Ok(read_protocol_feature(rest, name).await? == ProtocolFeatureState::Enabled)
}
