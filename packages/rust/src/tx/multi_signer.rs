//! Several hybrid signers with different post-quantum keys in one transaction.
//!
//! A network with the multi-signer support switched on (protocol feature
//! [`PQC_HYBRID_MULTI_SIGNER_FEATURE`]) accepts a transaction whose signers
//! hold DIFFERENT registered ML-DSA-87 keys. Such a transaction carries one
//! `PQCHybridSignature` extension per distinct key:
//!
//! - the extensions follow the order in which each key is first seen among the
//!   signers (the transaction's signer order: the messages' signers,
//!   deduplicated);
//! - every extension signs the SAME bytes, the hybrid sign-bytes of the single
//!   signer path ([`crate::signbytes::hybrid_sign_bytes`], in the form the
//!   network verifies) over the body with every hybrid extension removed and
//!   the full `AuthInfo` (all signer infos and the fee);
//! - with two or more extensions, no extension carries a public key;
//! - signers that share a key share one extension;
//! - each classical `SIGN_MODE_DIRECT` signature (one per signer, with its own
//!   account number and sequence) covers the final body WITH all extensions.
//!
//! With one distinct key the result is exactly today's single-signer hybrid
//! transaction ([`super::build_hybrid_tx`]). A signer with no post-quantum key
//! takes no extension; a network in the required hybrid mode refuses it, so the
//! builders refuse such a signer unless `allow_keyless_signers` is set for a
//! network in the optional mode.
//!
//! All keys local: [`build_multi_signer_hybrid_tx`]. Distributed signing:
//! [`multi_signer_hybrid_sign_bytes`] gives the bytes to sign and the ordered
//! distinct keys, each holder signs with [`crate::pqc::pqc_sign`],
//! [`attach_multi_signer_hybrid_signatures`] checks the signatures and returns
//! the final body, then every signer signs it with [`sign_direct_signature`].

use cosmrs::proto::cosmos::tx::signing::v1beta1::SignMode;
use cosmrs::proto::cosmos::tx::v1beta1::{
    mode_info::{Single, Sum},
    AuthInfo, ModeInfo, SignerInfo, TxBody, TxRaw,
};
use cosmrs::proto::traits::Message as ProstMessage;
use cosmrs::Any;

use super::{encode_messages, fee_to_proto, secp256k1_pubkey_any, sign_direct, Fee, Message};
use crate::error::{Error, Result};
use crate::pqc::{
    build_hybrid_signature_extension, is_degenerate_pqc_public_key, pqc_sign, pqc_verify,
    PqcKeypair, ALGORITHM_DILITHIUM5, HYBRID_SIG_TYPE_URL, MLDSA87_PUBLIC_KEY_LEN,
};
use crate::signbytes::{hybrid_sign_bytes, require_sign_bytes_version, SignBytesVersion};

/// The protocol feature switch a network needs for several post-quantum keys.
pub const PQC_HYBRID_MULTI_SIGNER_FEATURE: &str = "pqc-hybrid-multi-signer";

/// One signer of a multi-signer hybrid transaction, with local keys.
#[derive(Debug, Clone)]
pub struct HybridSigner {
    /// The 32-byte secp256k1 private key.
    pub private_key: Vec<u8>,
    /// The 33-byte compressed secp256k1 public key.
    pub public_key: Vec<u8>,
    /// The signer's on-chain account number.
    pub account_number: u64,
    /// The signer's current account sequence.
    pub sequence: u64,
    /// The signer's ML-DSA-87 keypair, `None` for a keyless signer.
    pub pqc_keypair: Option<PqcKeypair>,
}

/// The inputs to [`build_multi_signer_hybrid_tx`].
#[derive(Debug, Clone)]
pub struct BuildMultiSignerHybridTxParams {
    /// The signers, in the transaction's signer order.
    pub signers: Vec<HybridSigner>,
    /// The tx messages.
    pub messages: Vec<Message>,
    /// The fee to pay.
    pub fee: Fee,
    /// The chain id.
    pub chain_id: String,
    /// An optional tx memo.
    pub memo: String,
    /// An optional tx timeout height (`0` = none).
    pub timeout_height: u64,
    /// The hybrid sign-bytes version (see [`super::BuildHybridTxParams::sign_bytes_version`]).
    pub sign_bytes_version: Option<SignBytesVersion>,
    /// Accept a signer with no post-quantum key (a network in the optional
    /// hybrid mode only).
    pub allow_keyless_signers: bool,
}

/// What every key holder signs, from [`multi_signer_hybrid_sign_bytes`].
#[derive(Debug, Clone)]
pub struct MultiSignerHybridSignRequest {
    /// The hybrid sign-bytes every post-quantum key signs (the same for all).
    pub sign_bytes: Vec<u8>,
    /// The form of `sign_bytes`.
    pub sign_bytes_version: SignBytesVersion,
    /// The body with every hybrid extension removed (`B0`).
    pub body_without_pqc_ext: Vec<u8>,
    /// The full `AuthInfo` bytes.
    pub auth_info_bytes: Vec<u8>,
    /// The distinct post-quantum public keys in first-seen signer order: one
    /// signature is expected per key, in this order.
    pub pqc_public_keys: Vec<Vec<u8>>,
    /// For each signer, the index of its key in `pqc_public_keys` (`None` for a
    /// keyless signer).
    pub signer_key_index: Vec<Option<usize>>,
}

/// A signed multi-signer hybrid transaction and the bytes behind it.
#[derive(Debug, Clone)]
pub struct MultiSignerBuiltTx {
    /// Encoded `TxRaw`, ready to broadcast.
    pub tx_raw_bytes: Vec<u8>,
    /// The final body bytes (with every hybrid extension).
    pub body_bytes: Vec<u8>,
    /// The `AuthInfo` bytes.
    pub auth_info_bytes: Vec<u8>,
    /// The bytes every post-quantum signature covers.
    pub pqc_signed_message: Vec<u8>,
    /// One ML-DSA-87 signature per distinct key, in extension order.
    pub pqc_signatures: Vec<Vec<u8>>,
    /// The distinct post-quantum public keys, in extension order.
    pub pqc_public_keys: Vec<Vec<u8>>,
    /// The hybrid sign-bytes form used.
    pub sign_bytes_version: SignBytesVersion,
}

fn refuse(msg: impl Into<String>) -> Error {
    Error::InvalidInput(msg.into())
}

/// The `AuthInfo` bytes for several `SIGN_MODE_DIRECT` signers, given
/// `(compressed secp256k1 public key, sequence)` per signer in signer order.
pub fn build_multi_signer_auth_info(signers: &[(Vec<u8>, u64)], fee: &Fee) -> Result<Vec<u8>> {
    if signers.is_empty() {
        return Err(refuse("a transaction needs at least one signer"));
    }
    let mut infos = Vec::with_capacity(signers.len());
    for (i, (pubkey, sequence)) in signers.iter().enumerate() {
        if signers[..i].iter().any(|(p, _)| p == pubkey) {
            return Err(refuse(
                "the same classical key appears twice; list each signer once, in signer order",
            ));
        }
        infos.push(SignerInfo {
            public_key: Some(secp256k1_pubkey_any(pubkey)?),
            mode_info: Some(ModeInfo {
                sum: Some(Sum::Single(Single {
                    mode: SignMode::Direct as i32,
                })),
            }),
            sequence: *sequence,
        });
    }
    let auth = AuthInfo {
        signer_infos: infos,
        fee: Some(fee_to_proto(fee)?),
        ..Default::default()
    };
    Ok(auth.encode_to_vec())
}

fn strip_hybrid_extensions(body_bytes: &[u8]) -> Result<TxBody> {
    let mut body = TxBody::decode(body_bytes)
        .map_err(|e| refuse(format!("cannot decode the transaction body: {e}")))?;
    body.extension_options
        .retain(|o| o.type_url != HYBRID_SIG_TYPE_URL);
    Ok(body)
}

fn check_pqc_public_key(key: &[u8], signer: usize) -> Result<()> {
    if key.len() != MLDSA87_PUBLIC_KEY_LEN {
        return Err(refuse(format!(
            "signer {signer}: an ML-DSA-87 public key is {MLDSA87_PUBLIC_KEY_LEN} bytes, got {}",
            key.len()
        )));
    }
    if is_degenerate_pqc_public_key(key) {
        return Err(refuse(format!(
            "signer {signer}: the key's t1 part is all zero, so anyone can forge its signatures"
        )));
    }
    Ok(())
}

/// Step one of distributed signing: the bytes every post-quantum key signs and
/// the ordered distinct keys.
///
/// `signer_pqc_public_keys` holds each signer's registered ML-DSA-87 key, in
/// the transaction's signer order (`None` for a keyless signer, refused unless
/// `allow_keyless_signers`). Any hybrid extension already in `body_bytes` is
/// ignored, as the network does.
pub fn multi_signer_hybrid_sign_bytes(
    body_bytes: &[u8],
    auth_info_bytes: &[u8],
    chain_id: &str,
    signer_pqc_public_keys: &[Option<Vec<u8>>],
    sign_bytes_version: Option<SignBytesVersion>,
    allow_keyless_signers: bool,
) -> Result<MultiSignerHybridSignRequest> {
    if signer_pqc_public_keys.is_empty() {
        return Err(refuse("a transaction needs at least one signer"));
    }
    let version = require_sign_bytes_version(chain_id, sign_bytes_version)?;
    let mut keys: Vec<Vec<u8>> = Vec::new();
    let mut index = Vec::with_capacity(signer_pqc_public_keys.len());
    for (i, key) in signer_pqc_public_keys.iter().enumerate() {
        let Some(key) = key else {
            if !allow_keyless_signers {
                return Err(refuse(format!(
                    "signer {i} has no post-quantum key; a network in the required hybrid mode \
                     refuses the transaction. Register its key first, or set \
                     allow_keyless_signers for a network in the optional mode"
                )));
            }
            index.push(None);
            continue;
        };
        match keys.iter().position(|k| k == key) {
            Some(j) => index.push(Some(j)),
            None => {
                check_pqc_public_key(key, i)?;
                keys.push(key.clone());
                index.push(Some(keys.len() - 1));
            }
        }
    }
    if keys.is_empty() {
        return Err(refuse(
            "no signer holds a post-quantum key; build a classical transaction instead",
        ));
    }
    let b0 = strip_hybrid_extensions(body_bytes)?.encode_to_vec();
    Ok(MultiSignerHybridSignRequest {
        sign_bytes: hybrid_sign_bytes(version, chain_id, &b0, auth_info_bytes),
        sign_bytes_version: version,
        body_without_pqc_ext: b0,
        auth_info_bytes: auth_info_bytes.to_vec(),
        pqc_public_keys: keys,
        signer_key_index: index,
    })
}

/// Step two of distributed signing: checks one signature per key of
/// `request.pqc_public_keys`, in that order (each must verify against its key
/// over `request.sign_bytes`), and returns the final body with one extension
/// per key and no public key in any. Every signer then signs that body
/// classically ([`sign_direct_signature`]).
pub fn attach_multi_signer_hybrid_signatures(
    request: &MultiSignerHybridSignRequest,
    signatures: &[Vec<u8>],
) -> Result<Vec<u8>> {
    let keys = &request.pqc_public_keys;
    if signatures.len() != keys.len() {
        return Err(refuse(format!(
            "expected {} post-quantum signature(s), one per distinct key in first-seen signer \
             order, got {}",
            keys.len(),
            signatures.len()
        )));
    }
    let mut exts = Vec::with_capacity(keys.len());
    for (i, (key, sig)) in keys.iter().zip(signatures).enumerate() {
        if !pqc_verify(key, &request.sign_bytes, sig) {
            return Err(refuse(format!(
                "post-quantum signature {i} does not verify against key {i} over the \
                 transaction's hybrid sign-bytes (wrong key, wrong order, or other bytes)"
            )));
        }
        let ext = build_hybrid_signature_extension(ALGORITHM_DILITHIUM5, sig, None)?;
        exts.push(Any {
            type_url: HYBRID_SIG_TYPE_URL.to_string(),
            value: ext.encode_to_vec(),
        });
    }
    let mut body = TxBody::decode(request.body_without_pqc_ext.as_slice())
        .map_err(|e| refuse(format!("cannot decode the transaction body: {e}")))?;
    body.extension_options.extend(exts);
    Ok(body.encode_to_vec())
}

/// One signer's classical `SIGN_MODE_DIRECT` signature (64 bytes) over the
/// final body.
pub fn sign_direct_signature(
    private_key: &[u8],
    body_bytes: &[u8],
    auth_info_bytes: &[u8],
    chain_id: &str,
    account_number: u64,
) -> Result<Vec<u8>> {
    sign_direct(
        private_key,
        body_bytes,
        auth_info_bytes,
        chain_id,
        account_number,
    )
}

/// Builds and signs a hybrid transaction for several local signers.
///
/// `signers` must be in the transaction's signer order. With one distinct
/// post-quantum key the result is byte for byte what
/// [`super::build_hybrid_tx`] builds. Two or more distinct keys need a network
/// with [`PQC_HYBRID_MULTI_SIGNER_FEATURE`] switched on.
pub fn build_multi_signer_hybrid_tx(
    params: BuildMultiSignerHybridTxParams,
) -> Result<MultiSignerBuiltTx> {
    if params.messages.is_empty() {
        return Err(refuse("a transaction needs at least one message"));
    }
    if params.signers.is_empty() {
        return Err(refuse("a transaction needs at least one signer"));
    }
    crate::svm_window::refuse_svm_writes(
        &params.chain_id,
        params.messages.iter().map(|m| m.type_url.as_str()),
    )?;
    let body_bytes = TxBody {
        messages: encode_messages(&params.messages),
        memo: params.memo.clone(),
        timeout_height: params.timeout_height,
        extension_options: vec![],
        non_critical_extension_options: vec![],
    }
    .encode_to_vec();
    let auth_info_bytes = build_multi_signer_auth_info(
        &params
            .signers
            .iter()
            .map(|s| (s.public_key.clone(), s.sequence))
            .collect::<Vec<_>>(),
        &params.fee,
    )?;
    let request = multi_signer_hybrid_sign_bytes(
        &body_bytes,
        &auth_info_bytes,
        &params.chain_id,
        &params
            .signers
            .iter()
            .map(|s| s.pqc_keypair.as_ref().map(|k| k.public_key.clone()))
            .collect::<Vec<_>>(),
        params.sign_bytes_version,
        params.allow_keyless_signers,
    )?;
    let mut pqc_signatures = Vec::with_capacity(request.pqc_public_keys.len());
    for key in &request.pqc_public_keys {
        let kp = params
            .signers
            .iter()
            .filter_map(|s| s.pqc_keypair.as_ref())
            .find(|k| &k.public_key == key)
            .ok_or_else(|| refuse("a post-quantum key without its keypair"))?;
        pqc_signatures.push(pqc_sign(&kp.secret_key, &request.sign_bytes)?);
    }
    let final_body = attach_multi_signer_hybrid_signatures(&request, &pqc_signatures)?;
    let signatures = params
        .signers
        .iter()
        .map(|s| {
            sign_direct(
                &s.private_key,
                &final_body,
                &auth_info_bytes,
                &params.chain_id,
                s.account_number,
            )
        })
        .collect::<Result<Vec<_>>>()?;
    let tx_raw = TxRaw {
        body_bytes: final_body.clone(),
        auth_info_bytes: auth_info_bytes.clone(),
        signatures,
    };
    Ok(MultiSignerBuiltTx {
        tx_raw_bytes: tx_raw.encode_to_vec(),
        body_bytes: final_body,
        auth_info_bytes,
        pqc_signed_message: request.sign_bytes,
        pqc_signatures,
        pqc_public_keys: request.pqc_public_keys,
        sign_bytes_version: request.sign_bytes_version,
    })
}
