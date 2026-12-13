//! The raw-spelling PQC key (the address-bound formula over the phrase exactly
//! as typed), the derivation detector, the rotation to the canonical key, and
//! the account index bound. Shared cross-language vector.

use qorechain::accounts::{derive_evm_account, derive_native_account, derive_svm_account};
use qorechain::authenticator::{
    derive_pqc_canonical, derive_pqc_legacy, derive_pqc_raw_spelling, detect_pqc_derivation,
    rotate_pqc_key_from_raw_spelling, rotate_pqc_key_msg_from_mnemonic, rotation_sign_bytes,
    PqcDerivationKind, RotateFromMnemonicOptions, DERIVATION_RAW_SPELLING,
};
use qorechain::pqc::pqc_verify;
use qorechain::unified::derive_unified_account;
use sha2::{Digest, Sha256};

const CANONICAL: &str = "test test test test test test test test test test test junk";
const ADDRESS: &str = "qor17w0adeg64ky0daxwd2ugyuneellmjgnxhkv37z";
const RAW: &str = "  TEST test  test\ttest test test test test test test test Junk ";
const RAW_SHA256: &str = "aabacea995b776b40bf515c3680669c93d6a3517f964baf3681227de63aa70af";
const CANONICAL_SHA256: &str = "496d22a541ab5e694f7d44b3b4bff765efdad1df463b11ffedab29aa453284cd";
const CHAIN_ID: &str = "qorechain-diana";

fn sha(b: &[u8]) -> String {
    hex::encode(Sha256::digest(b))
}

#[test]
fn shared_vector_holds() {
    let acc = derive_unified_account(RAW, 0).unwrap();
    assert_eq!(acc.cosmos, ADDRESS);
    let raw = derive_pqc_raw_spelling(ADDRESS, RAW).unwrap();
    assert_eq!(sha(&raw.public_key), RAW_SHA256);
    let canonical = derive_pqc_canonical(ADDRESS, RAW).unwrap();
    assert_eq!(sha(&canonical.public_key), CANONICAL_SHA256);
    assert_eq!(acc.pqc.public_key, canonical.public_key);
}

#[test]
fn raw_spelling_accepts_0x_address_and_matches_canonical_for_canonical_phrase() {
    let evm = derive_unified_account(CANONICAL, 0).unwrap().evm;
    let via_evm = derive_pqc_raw_spelling(&evm, RAW).unwrap();
    assert_eq!(sha(&via_evm.public_key), RAW_SHA256);
    let same = derive_pqc_raw_spelling(ADDRESS, CANONICAL).unwrap();
    assert_eq!(sha(&same.public_key), CANONICAL_SHA256);
}

#[test]
fn raw_spelling_refuses_invalid_phrase_and_account() {
    assert!(derive_pqc_raw_spelling(ADDRESS, "not a valid phrase at all").is_err());
    assert!(derive_pqc_raw_spelling(ADDRESS, &RAW.replace("Junk", "test")).is_err());
    assert!(derive_pqc_raw_spelling("qor1invalid", RAW).is_err());
}

#[test]
fn detector_answers_every_branch() {
    let canonical = derive_pqc_canonical(ADDRESS, CANONICAL).unwrap().public_key;
    let raw = derive_pqc_raw_spelling(ADDRESS, RAW).unwrap().public_key;
    let legacy = derive_pqc_legacy(RAW).public_key;
    let other = derive_pqc_canonical("qor1npvwllfr9dqr8erajqqr6s0vxnk2ak55am9g2c", CANONICAL)
        .unwrap()
        .public_key;

    let d = |key: &[u8], phrase: &str| detect_pqc_derivation(key, ADDRESS, phrase).unwrap();
    assert_eq!(d(&canonical, RAW), PqcDerivationKind::Canonical);
    assert_eq!(d(&canonical, CANONICAL), PqcDerivationKind::Canonical);
    assert_eq!(d(&raw, RAW), PqcDerivationKind::RawSpelling);
    assert_eq!(d(&legacy, RAW), PqcDerivationKind::Legacy);
    assert_eq!(
        d(&derive_pqc_legacy(CANONICAL).public_key, CANONICAL),
        PqcDerivationKind::Legacy
    );
    assert_eq!(d(&other, RAW), PqcDerivationKind::Unknown);
    // The raw-spelling key is not recognised from a different spelling.
    assert_eq!(d(&raw, CANONICAL), PqcDerivationKind::Unknown);
    assert!(detect_pqc_derivation(&raw, ADDRESS, "garbage words").is_err());

    assert_eq!(PqcDerivationKind::Canonical.as_str(), "canonical");
    assert_eq!(PqcDerivationKind::RawSpelling.to_string(), "raw-spelling");
    assert_eq!(PqcDerivationKind::Legacy.as_str(), "legacy");
    assert_eq!(PqcDerivationKind::Unknown.as_str(), "unknown");
}

#[test]
fn rotation_from_raw_spelling_to_canonical() {
    let rot = rotate_pqc_key_from_raw_spelling(ADDRESS, RAW, CHAIN_ID).unwrap();
    assert_eq!(rot.msg.sender, ADDRESS);
    assert_eq!(sha(&rot.msg.old_public_key), RAW_SHA256);
    assert_eq!(sha(&rot.msg.new_public_key), CANONICAL_SHA256);
    assert_eq!(rot.msg.old_public_key, rot.old_keypair.public_key);
    assert_eq!(rot.msg.new_public_key, rot.new_keypair.public_key);

    let sb = rotation_sign_bytes(
        CHAIN_ID,
        1,
        ADDRESS,
        &rot.msg.old_public_key,
        &rot.msg.new_public_key,
    );
    assert!(pqc_verify(
        &rot.msg.old_public_key,
        sb.as_bytes(),
        &rot.msg.old_signature
    ));
    assert!(pqc_verify(
        &rot.msg.new_public_key,
        sb.as_bytes(),
        &rot.msg.new_signature
    ));

    // A 0x address builds the same message.
    let evm = derive_unified_account(CANONICAL, 0).unwrap().evm;
    let via_evm = rotate_pqc_key_from_raw_spelling(&evm, RAW, CHAIN_ID).unwrap();
    assert_eq!(via_evm.msg, rot.msg);
}

#[test]
fn rotation_refused_when_nothing_to_rotate() {
    let err = rotate_pqc_key_from_raw_spelling(ADDRESS, CANONICAL, CHAIN_ID).unwrap_err();
    assert!(err.to_string().contains("nothing to rotate"), "{err}");
    assert!(rotate_pqc_key_from_raw_spelling(ADDRESS, "garbage", CHAIN_ID).is_err());
}

#[test]
fn raw_spelling_cannot_be_the_new_key() {
    let opts = RotateFromMnemonicOptions {
        old_derivation: "adapter",
        new_derivation: DERIVATION_RAW_SPELLING,
        ..RotateFromMnemonicOptions::new(ADDRESS, RAW, CHAIN_ID)
    };
    assert!(rotate_pqc_key_msg_from_mnemonic(&opts).is_err());
}

#[test]
fn account_index_must_be_below_2_pow_31() {
    const MAX: u32 = (1 << 31) - 1;
    const OVER: u32 = 1 << 31;
    for index in [OVER, u32::MAX] {
        let msg = derive_native_account(CANONICAL, index)
            .unwrap_err()
            .to_string();
        assert!(msg.contains("2147483648"), "{msg}");
        assert!(derive_evm_account(CANONICAL, index).is_err());
        assert!(derive_svm_account(CANONICAL, index).is_err());
        assert!(derive_unified_account(CANONICAL, index).is_err());
    }
    derive_native_account(CANONICAL, MAX).unwrap();
    derive_evm_account(CANONICAL, MAX).unwrap();
    derive_svm_account(CANONICAL, MAX).unwrap();
    derive_unified_account(CANONICAL, MAX).unwrap();
}
