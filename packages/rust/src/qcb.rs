//! QCB bridge, user side (chain v3.2.9): start and cancel a withdrawal.
//!
//! Attestor, committee, relayer and governance messages are not offered here.
//! Every bridge message needs the signer's hybrid (post-quantum) signature and
//! a canonical (lower-case) bech32 address. On mainnet in v3.2.9 the outbound
//! path is closed (deposits only); read the route with
//! [`RestClient::get_qcb_routes`](crate::query::RestClient::get_qcb_routes)
//! and its assets with
//! [`RestClient::get_qcb_assets`](crate::query::RestClient::get_qcb_assets)
//! before withdrawing.
//!
//! The composers are [`crate::msg::bridge::qcb_withdraw`] and
//! [`crate::msg::bridge::qcb_cancel_withdrawal`].

use crate::error::{Error, Result};

/// A 32-byte value as QCB messages take it: hex text (with or without `0x`,
/// any case) or raw bytes. A 20-byte EVM address is accepted and left-padded.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum QcbHex32Input {
    /// Hex text.
    Hex(String),
    /// Raw bytes.
    Bytes(Vec<u8>),
}

impl Default for QcbHex32Input {
    fn default() -> Self {
        Self::Hex(String::new())
    }
}

impl From<&str> for QcbHex32Input {
    fn from(s: &str) -> Self {
        Self::Hex(s.to_string())
    }
}

impl From<String> for QcbHex32Input {
    fn from(s: String) -> Self {
        Self::Hex(s)
    }
}

impl From<Vec<u8>> for QcbHex32Input {
    fn from(b: Vec<u8>) -> Self {
        Self::Bytes(b)
    }
}

impl From<&[u8]> for QcbHex32Input {
    fn from(b: &[u8]) -> Self {
        Self::Bytes(b.to_vec())
    }
}

impl From<[u8; 32]> for QcbHex32Input {
    fn from(b: [u8; 32]) -> Self {
        Self::Bytes(b.to_vec())
    }
}

impl From<[u8; 20]> for QcbHex32Input {
    fn from(b: [u8; 20]) -> Self {
        Self::Bytes(b.to_vec())
    }
}

/// Normalises a 32-byte value to the form QoreChain messages carry: 64
/// lower-case hex characters, no `0x`. A 20-byte EVM address is left-padded
/// with 12 zero bytes (`bytes32(uint256(uint160(addr)))`).
///
/// # Errors
///
/// [`Error::InvalidInput`] when the text is not hex, or the value is neither
/// 32 bytes nor a 20-byte EVM address.
pub fn to_qcb_hex32(value: &QcbHex32Input) -> Result<String> {
    let mut hex = match value {
        QcbHex32Input::Hex(s) => {
            let t = s.trim();
            let t = t
                .strip_prefix("0x")
                .or_else(|| t.strip_prefix("0X"))
                .unwrap_or(t);
            t.to_ascii_lowercase()
        }
        QcbHex32Input::Bytes(b) => hex::encode(b),
    };
    if !hex.bytes().all(|c| c.is_ascii_hexdigit()) {
        return Err(Error::InvalidInput(format!("not hex: {value:?}")));
    }
    if hex.len() == 40 {
        hex = format!("{hex:0>64}");
    }
    if hex.len() != 64 {
        return Err(Error::InvalidInput(format!(
            "expected 32 bytes (or a 20-byte EVM address), got {} bytes",
            hex.len() as f64 / 2.0
        )));
    }
    Ok(hex)
}

/// `MsgQCBWithdraw` parameters.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct QcbWithdrawParams {
    /// The account (canonical bech32).
    pub sender: String,
    /// The route name, e.g. `ethereum`, `base`, `bsc`, `solana`.
    pub route: String,
    /// The asset's token id on the counterparty chain (hex32 or a 20-byte EVM
    /// address).
    pub token: QcbHex32Input,
    /// The receiving account on the counterparty chain (hex32, a 20-byte EVM
    /// address, or 32 raw bytes for Solana).
    pub recipient: QcbHex32Input,
    /// The released amount in the asset's base units, fee excluded.
    pub amount: u128,
}
