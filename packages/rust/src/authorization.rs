//! The readable authorization a linked browser-wallet key signs.
//!
//! Networks differ in what a linked key signs to authorise a `MsgExecuteCosmos`
//! or a `MsgExecuteEVM`: the 32-byte digest, or a text that names the action, the
//! chain, the account and the details and ends with that digest. Where the text
//! is required the bare digest is refused. A 33-byte secp256k1 key always signs
//! the digest.
//!
//! A 20-byte address key (MetaMask) signs the text with `personal_sign` or,
//! from chain v3.3.0, the same fields as EIP-712 typed data with
//! `eth_signTypedData_v4` ([`authorization_typed_data`],
//! [`authorization_typed_data_hash`]).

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
    authorization_text(
        action,
        chain_id,
        account,
        &authorization_details_text(details),
        digest,
    )
}

/// The detail lines `name: value` joined by `"\n"`, with no trailing newline
/// (the EIP-712 `details` field). Empty when there are none.
pub fn authorization_details_text(details: &[(&str, String)]) -> String {
    details
        .iter()
        .map(|(name, value)| format!("{name}: {value}"))
        .collect::<Vec<_>>()
        .join("\n")
}

/// The readable authorization text for any action, byte for byte as the chain
/// builds it: the header, `action`, `chain`, `account`, the `details` lines
/// (from [`authorization_details_text`]; left out when empty) and the digest.
pub fn authorization_text(
    action: &str,
    chain_id: &str,
    account: &str,
    details: &str,
    digest: &[u8; 32],
) -> String {
    let mut out = format!(
        "{AUTHORIZATION_TEXT_HEADER}\naction: {action}\nchain: {chain_id}\naccount: {account}\n"
    );
    if !details.is_empty() {
        out.push_str(details);
        out.push('\n');
    }
    out.push_str(&format!("digest: 0x{}", hex::encode(digest)));
    out
}

/// The EIP-712 domain name of the typed authorization.
pub const AUTHORIZATION_TYPED_DOMAIN_NAME: &str = "QoreChain";
/// The EIP-712 domain version of the typed authorization.
pub const AUTHORIZATION_TYPED_DOMAIN_VERSION: &str = "1";
/// The EIP-712 primary type of the typed authorization.
pub const AUTHORIZATION_TYPED_PRIMARY_TYPE: &str = "QoreChainAuthorization";
const AUTHORIZATION_TYPED_DOMAIN_TYPE: &str = "EIP712Domain(string name,string version)";
const AUTHORIZATION_TYPED_STRUCT_TYPE: &str = "QoreChainAuthorization(string action,string chain,string account,string details,bytes32 digest)";

/// The EIP-712 hash `keccak256(0x19 0x01 || domainSeparator ||
/// hashStruct(message))` that `eth_signTypedData_v4` signs for the readable
/// authorization (chain v3.3.0): the same fields as the text, as typed data.
///
/// Domain `EIP712Domain(string name,string version)` with name `"QoreChain"`
/// and version `"1"` (no chainId: the chain id is a field of the message);
/// primary type `QoreChainAuthorization(string action,string chain,string
/// account,string details,bytes32 digest)`, `details` from
/// [`authorization_details_text`].
pub fn authorization_typed_data_hash(
    action: &str,
    chain_id: &str,
    account: &str,
    details: &str,
    digest: &[u8; 32],
) -> [u8; 32] {
    use crate::utils::keccak256;
    let k = |s: &str| keccak256(s.as_bytes());
    let mut domain = Vec::with_capacity(96);
    domain.extend_from_slice(&k(AUTHORIZATION_TYPED_DOMAIN_TYPE));
    domain.extend_from_slice(&k(AUTHORIZATION_TYPED_DOMAIN_NAME));
    domain.extend_from_slice(&k(AUTHORIZATION_TYPED_DOMAIN_VERSION));
    let mut message = Vec::with_capacity(192);
    message.extend_from_slice(&k(AUTHORIZATION_TYPED_STRUCT_TYPE));
    message.extend_from_slice(&k(action));
    message.extend_from_slice(&k(chain_id));
    message.extend_from_slice(&k(account));
    message.extend_from_slice(&k(details));
    message.extend_from_slice(digest);
    let mut outer = vec![0x19, 0x01];
    outer.extend_from_slice(&keccak256(&domain));
    outer.extend_from_slice(&keccak256(&message));
    let out = keccak256(&outer);
    let mut h = [0u8; 32];
    h.copy_from_slice(&out[..32]);
    h
}

/// The typed data to pass to a wallet's `eth_signTypedData_v4` for the
/// readable authorization; the wallet signs [`authorization_typed_data_hash`].
pub fn authorization_typed_data(
    action: &str,
    chain_id: &str,
    account: &str,
    details: &str,
    digest: &[u8; 32],
) -> serde_json::Value {
    serde_json::json!({
        "types": {
            "EIP712Domain": [
                {"name": "name", "type": "string"},
                {"name": "version", "type": "string"},
            ],
            "QoreChainAuthorization": [
                {"name": "action", "type": "string"},
                {"name": "chain", "type": "string"},
                {"name": "account", "type": "string"},
                {"name": "details", "type": "string"},
                {"name": "digest", "type": "bytes32"},
            ],
        },
        "primaryType": AUTHORIZATION_TYPED_PRIMARY_TYPE,
        "domain": {
            "name": AUTHORIZATION_TYPED_DOMAIN_NAME,
            "version": AUTHORIZATION_TYPED_DOMAIN_VERSION,
        },
        "message": {
            "action": action,
            "chain": chain_id,
            "account": account,
            "details": details,
            "digest": format!("0x{}", hex::encode(digest)),
        },
    })
}

/// Signs an [`authorization_typed_data_hash`] with a local secp256k1 key, as
/// `eth_signTypedData_v4` would: 65 bytes `r || s || v` with `v` 27/28.
///
/// # Errors
///
/// [`Error::InvalidInput`] when the private key is not a valid secp256k1 scalar.
pub fn sign_authorization_typed_data(private_key: &[u8], hash: &[u8; 32]) -> Result<Vec<u8>> {
    let key = k256::ecdsa::SigningKey::from_slice(private_key).map_err(|e| {
        Error::InvalidInput(format!(
            "typed authorization: invalid secp256k1 private key: {e}"
        ))
    })?;
    let (sig, recid) = key
        .sign_prehash_recoverable(hash)
        .map_err(|e| Error::InvalidInput(format!("typed authorization: {e}")))?;
    let mut out = sig.to_bytes().to_vec();
    out.push(27 + recid.to_byte());
    Ok(out)
}

/// [`authorization_typed_data_hash`] for a `MsgExecuteCosmos`, with the same
/// fields as [`cosmos_authorization_text`].
pub fn cosmos_authorization_typed_data_hash(
    chain_id: &str,
    account: &str,
    to: &str,
    amount: &str,
    nonce: u64,
    digest: &[u8; 32],
) -> [u8; 32] {
    let details = cosmos_details(to, amount, nonce);
    authorization_typed_data_hash(
        "send",
        chain_id,
        account,
        &authorization_details_text(&details),
        digest,
    )
}

/// [`authorization_typed_data_hash`] for a `MsgExecuteEVM`, with the same
/// fields as [`evm_authorization_text`].
///
/// # Errors
///
/// [`Error::Pqc`] when `value` is not a decimal amount.
#[allow(clippy::too_many_arguments)]
pub fn evm_authorization_typed_data_hash(
    chain_id: &str,
    account: &str,
    to: &str,
    value: &str,
    data: &[u8],
    gas_limit: u64,
    nonce: u64,
    digest: &[u8; 32],
) -> Result<[u8; 32]> {
    let (action, details) = evm_details(to, value, data, gas_limit, nonce)?;
    Ok(authorization_typed_data_hash(
        action,
        chain_id,
        account,
        &authorization_details_text(&details),
        digest,
    ))
}

fn cosmos_details(to: &str, amount: &str, nonce: u64) -> [(&'static str, String); 3] {
    [
        ("to", to.to_string()),
        ("amount", amount.to_string()),
        ("nonce", nonce.to_string()),
    ]
}

fn evm_details(
    to: &str,
    value: &str,
    data: &[u8],
    gas_limit: u64,
    nonce: u64,
) -> Result<(&'static str, [(&'static str, String); 5])> {
    let (action, to_line) = match to {
        "" => ("evm deploy", "none (contract creation)"),
        _ => ("evm call", to),
    };
    let data_line = match data.len() {
        0 => "none".to_string(),
        n => format!("{n} bytes, starts 0x{}", hex::encode(&data[..n.min(4)])),
    };
    Ok((
        action,
        [
            ("to", to_line.to_string()),
            ("value", format_wei_as_qor(value)?),
            ("data", data_line),
            ("gas limit", gas_limit.to_string()),
            ("nonce", nonce.to_string()),
        ],
    ))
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
    text(
        "send",
        chain_id,
        account,
        &cosmos_details(to, amount, nonce),
        digest,
    )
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
    let (action, details) = evm_details(to, value, data, gas_limit, nonce)?;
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
