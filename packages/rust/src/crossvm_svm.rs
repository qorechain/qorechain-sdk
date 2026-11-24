//! Cross-VM calls into SVM programs (chain v3.2.10).
//!
//! Three pieces:
//!
//! - The payload format of a call into an SVM program, used both by a native
//!   `MsgCrossVMCall` with target VM `"svm"` and, from chain v3.2.10, by an EVM
//!   contract or account calling the bridge precompile `0x0901` with target
//!   VM 2:
//!
//!   ```text
//!   BE64(n) || n x [ address(32) || flags(1) ] || BE64(len(data)) || data
//!   ```
//!
//!   with flags = 1 (signer) | 2 (writable). The chain refuses unknown flag
//!   bits, short or trailing bytes. Only the caller's own address may be a
//!   signer; the chain checks that, not this encoder.
//!
//! - The governance side of the EVM bridge to the SVM: the bridge calls only
//!   programs on the crossvm allowlist (`svm:<program>`), each pinned to its
//!   code hash and last deploy slot unless the program may be listed unpinned.
//!   [`fetch_bridge_svm_program`] reads what a proposal needs and
//!   [`bridge_svm_allowlist_entry`] turns it into the allowlist entry and pin.
//!   The `MsgUpdateParams` checks live in [`crate::msg::crossvm`].
//!
//! - The EVM calldata of `executeCrossVMCall(uint8,string,bytes)` with target
//!   VM 2 ([`bridge_svm_call_data`]) and the decoder of its `bytes` answer
//!   ([`decode_bridge_answer`]). The ABI is encoded by hand, as in
//!   [`crate::ai`].

use crate::error::{Error, Result};
use crate::proto::qorechain::crossvm::v1::BridgeTargetPin;
use crate::query::RestClient;
use crate::svm_window::SvmPubkeyInput;
use crate::utils::keccak256;
use serde_json::Value;

/// The bridge precompile's target VM number for the SVM
/// (`executeCrossVMCall(2, program, payload)`).
pub const CROSSVM_BRIDGE_TARGET_VM_SVM: u8 = 2;

/// The cross-VM bridge precompile address.
pub const CROSSVM_BRIDGE_PRECOMPILE: &str = "0x0000000000000000000000000000000000000901";

/// The Solidity signature of the bridge call.
pub const CROSSVM_BRIDGE_CALL_SIGNATURE: &str = "executeCrossVMCall(uint8,string,bytes)";

/// One account an SVM instruction may touch.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SvmAccountMetaInput {
    /// Base58 address or its 32 raw bytes.
    pub address: SvmPubkeyInput,
    /// The account signs (flag bit 1). Only the caller's own address may.
    pub is_signer: bool,
    /// The account is written (flag bit 2).
    pub is_writable: bool,
}

/// An account as decoded from a payload.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SvmAccountMeta {
    /// Base58 address.
    pub address: String,
    /// Flag bit 1.
    pub is_signer: bool,
    /// Flag bit 2.
    pub is_writable: bool,
}

/// A decoded cross-VM SVM instruction payload.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SvmInstruction {
    /// The accounts, in order.
    pub accounts: Vec<SvmAccountMeta>,
    /// The instruction data.
    pub data: Vec<u8>,
}

fn address32(a: &SvmPubkeyInput, what: &str) -> Result<[u8; 32]> {
    let bytes = match a {
        SvmPubkeyInput::Raw(b) => b.clone(),
        SvmPubkeyInput::Base58(s) => bs58::decode(s)
            .into_vec()
            .map_err(|e| Error::InvalidInput(format!("{what}: not base58: {e}")))?,
    };
    <[u8; 32]>::try_from(bytes.as_slice()).map_err(|_| {
        Error::InvalidInput(format!(
            "{what}: an SVM address is 32 bytes, got {}",
            bytes.len()
        ))
    })
}

/// Encodes the payload of a cross-VM call into an SVM program (the chain's
/// `EncodeCrossVMInstruction`).
///
/// # Errors
///
/// [`Error::InvalidInput`] when an address is not 32 bytes (or not base58).
pub fn encode_crossvm_svm_instruction(
    accounts: &[SvmAccountMetaInput],
    data: &[u8],
) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(8 + accounts.len() * 33 + 8 + data.len());
    out.extend_from_slice(&(accounts.len() as u64).to_be_bytes());
    for (i, m) in accounts.iter().enumerate() {
        out.extend_from_slice(&address32(&m.address, &format!("accounts[{i}]"))?);
        out.push(u8::from(m.is_signer) | (u8::from(m.is_writable) << 1));
    }
    out.extend_from_slice(&(data.len() as u64).to_be_bytes());
    out.extend_from_slice(data);
    Ok(out)
}

/// The same payload as `0x` hex, for an EVM call.
///
/// # Errors
///
/// As [`encode_crossvm_svm_instruction`].
pub fn encode_crossvm_svm_instruction_hex(
    accounts: &[SvmAccountMetaInput],
    data: &[u8],
) -> Result<String> {
    Ok(format!(
        "0x{}",
        hex::encode(encode_crossvm_svm_instruction(accounts, data)?)
    ))
}

/// Decodes a payload the way the chain does: every length checked against
/// what remains, unknown flag bits and trailing bytes refused.
///
/// # Errors
///
/// [`Error::InvalidInput`] naming what is wrong.
pub fn decode_crossvm_svm_instruction(payload: &[u8]) -> Result<SvmInstruction> {
    let bad = |m: String| Error::InvalidInput(format!("svm instruction payload: {m}"));
    let be64 = |b: &[u8]| u64::from_be_bytes(b.try_into().expect("8 bytes"));
    if payload.len() < 8 {
        return Err(bad("payload too short for the account count".into()));
    }
    let n = be64(&payload[..8]);
    let max = ((payload.len() - 8) / 33) as u64;
    if n > max {
        return Err(bad(format!(
            "payload declares {n} accounts but carries at most {max}"
        )));
    }
    let mut accounts = Vec::with_capacity(n as usize);
    let mut at = 8usize;
    for i in 0..n as usize {
        let flags = payload[at + 32];
        if flags & !3 != 0 {
            return Err(bad(format!(
                "account {i} has unknown flag bits set: {flags:08b}"
            )));
        }
        accounts.push(SvmAccountMeta {
            address: bs58::encode(&payload[at..at + 32]).into_string(),
            is_signer: flags & 1 != 0,
            is_writable: flags & 2 != 0,
        });
        at += 33;
    }
    if payload.len() - at < 8 {
        return Err(bad("payload too short for the data length".into()));
    }
    let len = be64(&payload[at..at + 8]);
    at += 8;
    let left = (payload.len() - at) as u64;
    if len != left {
        return Err(bad(format!(
            "payload declares {len} data bytes but carries {left}"
        )));
    }
    Ok(SvmInstruction {
        accounts,
        data: payload[at..].to_vec(),
    })
}

/// Whether `program` is the canonical base58 spelling of a 32-byte address.
pub fn is_canonical_svm_program(program: &str) -> bool {
    match bs58::decode(program).into_vec() {
        Ok(b) => b.len() == 32 && bs58::encode(&b).into_string() == program,
        Err(_) => false,
    }
}

/// The allowlist entry of an SVM program, `svm:<canonical base58>`.
///
/// # Errors
///
/// [`Error::InvalidInput`] when `program` is not canonical.
pub fn bridge_svm_target(program: &str) -> Result<String> {
    if !is_canonical_svm_program(program) {
        return Err(Error::InvalidInput(format!(
            "{program:?} is not the canonical base58 spelling of a 32-byte program address"
        )));
    }
    Ok(format!("svm:{program}"))
}

/// What `GET /qorechain/crossvm/v1/bridge_svm_program/{program}` answers
/// (chain v3.2.10).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct BridgeSvmProgram {
    /// Whether the address names a deployed or built-in program.
    pub found: bool,
    /// A built-in program (System, SPL Token, ATA, Memo, lookup tables):
    /// listed unpinned only.
    pub builtin: bool,
    /// Base58; empty when the program is immutable.
    pub upgrade_authority: String,
    /// SHA-256 of the program's runnable code, lower-case hex.
    pub code_hash: String,
    /// The program's last deploy slot.
    pub deploy_slot: u64,
    /// Whether the program may be listed without a pin.
    pub unpinned_allowed: bool,
    /// The allowlist entry, `svm:<program>`.
    pub target: String,
    /// `builtin`, `solana` or `legacy`. A legacy-ABI program cannot be listed.
    pub abi: String,
}

/// The REST path of the bridge program query.
pub fn bridge_svm_program_path(program: &str) -> String {
    format!("/qorechain/crossvm/v1/bridge_svm_program/{program}")
}

fn field<'a>(b: &'a Value, snake: &str) -> Option<&'a Value> {
    if let Some(v) = b.get(snake).filter(|v| !v.is_null()) {
        return Some(v);
    }
    let mut camel = String::with_capacity(snake.len());
    let mut up = false;
    for c in snake.chars() {
        if c == '_' {
            up = true;
        } else if up {
            camel.push(c.to_ascii_uppercase());
            up = false;
        } else {
            camel.push(c);
        }
    }
    b.get(&camel).filter(|v| !v.is_null())
}

/// Parses the REST answer of the bridge program query.
///
/// # Errors
///
/// [`Error::InvalidResponse`] when `deploy_slot` is not an unsigned integer.
pub fn parse_bridge_svm_program(b: &Value) -> Result<BridgeSvmProgram> {
    let flag = |k: &str| field(b, k).and_then(Value::as_bool).unwrap_or(false);
    let text = |k: &str| {
        field(b, k)
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string()
    };
    let bad = |x: &dyn std::fmt::Display| {
        Error::InvalidResponse(format!("deploy_slot is not an unsigned integer: {x}"))
    };
    let deploy_slot = match field(b, "deploy_slot") {
        None => 0,
        Some(Value::String(s)) if s.trim().is_empty() => 0,
        Some(Value::String(s)) => s.trim().parse::<u64>().map_err(|_| bad(s))?,
        Some(Value::Number(n)) => n.as_u64().ok_or_else(|| bad(n))?,
        Some(other) => return Err(bad(other)),
    };
    Ok(BridgeSvmProgram {
        found: flag("found"),
        builtin: flag("builtin"),
        upgrade_authority: text("upgrade_authority"),
        code_hash: text("code_hash").to_ascii_lowercase(),
        deploy_slot,
        unpinned_allowed: flag("unpinned_allowed"),
        target: text("target"),
        abi: text("abi"),
    })
}

/// Reads what a governance proposal needs to list `program` on the EVM
/// bridge (chain v3.2.10). A node answers an error for a large program whose
/// code hash no transaction has recorded yet; retry after one does.
///
/// # Errors
///
/// [`Error::InvalidInput`] for a non-canonical program, transport / HTTP
/// errors, or [`Error::InvalidResponse`].
pub async fn fetch_bridge_svm_program(
    rest: &RestClient,
    program: &str,
) -> Result<BridgeSvmProgram> {
    bridge_svm_target(program)?;
    parse_bridge_svm_program(&rest.get(&bridge_svm_program_path(program), &[]).await?)
}

/// How [`bridge_svm_allowlist_entry`] decides about the pin.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum BridgeSvmPinMode {
    /// Pin every program except a built-in.
    #[default]
    Auto,
    /// Always pin (refused for a built-in).
    Pinned,
    /// Never pin (refused unless the program may be listed unpinned).
    Unpinned,
}

/// An allowlist entry for an SVM program and, unless listed unpinned, its pin.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct BridgeSvmAllowlistEntry {
    /// `svm:<program>`, for `bridge_allowed_targets`.
    pub target: String,
    /// For `bridge_target_pins`: code id 0, history length 0, the 32-byte
    /// code hash and the deploy slot.
    pub pin: Option<BridgeTargetPin>,
}

/// Turns a [`fetch_bridge_svm_program`] answer into the allowlist entry and,
/// unless the program is listed unpinned, its pin. Refuses what the chain
/// would refuse: a program that does not exist, a legacy-ABI program, a pinned
/// built-in, an unpinned program that may not be listed unpinned.
///
/// # Errors
///
/// [`Error::InvalidInput`] naming the rule.
pub fn bridge_svm_allowlist_entry(
    info: &BridgeSvmProgram,
    mode: BridgeSvmPinMode,
) -> Result<BridgeSvmAllowlistEntry> {
    let bad = |m: String| Error::InvalidInput(m);
    if !info.found {
        return Err(bad(
            "the address names no deployed or built-in SVM program".into()
        ));
    }
    if info.abi == "legacy" {
        return Err(bad(format!(
            "{}: a legacy-ABI program cannot be listed on the bridge",
            info.target
        )));
    }
    let pinned = match mode {
        BridgeSvmPinMode::Pinned => true,
        BridgeSvmPinMode::Unpinned => false,
        BridgeSvmPinMode::Auto => !info.builtin,
    };
    if !pinned {
        if !info.unpinned_allowed {
            return Err(bad(format!(
                "{}: may not be listed unpinned (upgradable by a key other than governance)",
                info.target
            )));
        }
        return Ok(BridgeSvmAllowlistEntry {
            target: info.target.clone(),
            pin: None,
        });
    }
    if info.builtin {
        return Err(bad(format!(
            "{}: a built-in program is listed unpinned only",
            info.target
        )));
    }
    let hash = hex::decode(&info.code_hash)
        .ok()
        .filter(|h| h.len() == 32 && info.code_hash.len() == 64)
        .ok_or_else(|| {
            bad(format!(
                "{}: the query returned no 32-byte code hash",
                info.target
            ))
        })?;
    Ok(BridgeSvmAllowlistEntry {
        target: info.target.clone(),
        pin: Some(BridgeTargetPin {
            target: info.target.clone(),
            code_id: 0,
            history_len: 0,
            svm_code_hash: hash,
            svm_deploy_slot: info.deploy_slot,
        }),
    })
}

// --------------------------------------------------------------------------- //
// EVM calldata of the bridge call
// --------------------------------------------------------------------------- //

fn word(value: u64) -> [u8; 32] {
    let mut w = [0u8; 32];
    w[24..].copy_from_slice(&value.to_be_bytes());
    w
}

fn padded(out: &mut Vec<u8>, data: &[u8]) {
    out.extend_from_slice(&word(data.len() as u64));
    out.extend_from_slice(data);
    let rem = data.len() % 32;
    if rem != 0 {
        out.extend(std::iter::repeat(0u8).take(32 - rem));
    }
}

/// Calldata for `executeCrossVMCall(2, program, payload)` to
/// [`CROSSVM_BRIDGE_PRECOMPILE`] (chain v3.2.10). Send it with no value: the
/// bridge refuses one, and it may not be a STATICCALL or a DELEGATECALL. An
/// account caller also needs a live EVM window that lists `0x0901` and an SVM
/// window with a bridge budget.
///
/// # Errors
///
/// [`Error::InvalidInput`] for a non-canonical program or a bad account.
pub fn bridge_svm_call_data(
    program: &str,
    accounts: &[SvmAccountMetaInput],
    data: &[u8],
) -> Result<Vec<u8>> {
    bridge_svm_target(program)?;
    let payload = encode_crossvm_svm_instruction(accounts, data)?;
    let program = program.as_bytes();
    let program_tail = 32 + program.len().div_ceil(32) * 32;
    let mut out = Vec::with_capacity(4 + 96 + program_tail + 32 + payload.len() + 31);
    out.extend_from_slice(&keccak256(CROSSVM_BRIDGE_CALL_SIGNATURE.as_bytes())[..4]);
    out.extend_from_slice(&word(u64::from(CROSSVM_BRIDGE_TARGET_VM_SVM)));
    out.extend_from_slice(&word(0x60));
    out.extend_from_slice(&word((0x60 + program_tail) as u64));
    padded(&mut out, program);
    padded(&mut out, &payload);
    Ok(out)
}

/// Decodes the bridge's answer (ABI `bytes`) to the callee's raw return data.
///
/// # Errors
///
/// [`Error::InvalidResponse`] when the answer is not a well-formed ABI
/// `bytes`.
pub fn decode_bridge_answer(ret: &[u8]) -> Result<Vec<u8>> {
    let bad = |m: &str| Error::InvalidResponse(format!("bridge answer: {m}"));
    let read = |at: usize| -> Result<usize> {
        let w = at
            .checked_add(32)
            .and_then(|end| ret.get(at..end))
            .ok_or_else(|| bad("too short for an ABI word"))?;
        if w[..24].iter().any(|b| *b != 0) {
            return Err(bad("ABI word out of range"));
        }
        usize::try_from(u64::from_be_bytes(w[24..].try_into().expect("8 bytes")))
            .map_err(|_| bad("ABI word out of range"))
    };
    let offset = read(0)?;
    let len = read(offset)?;
    let start = offset
        .checked_add(32)
        .ok_or_else(|| bad("offset out of range"))?;
    let end = start
        .checked_add(len)
        .ok_or_else(|| bad("length out of range"))?;
    ret.get(start..end)
        .map(<[u8]>::to_vec)
        .ok_or_else(|| bad("length runs past the answer"))
}
