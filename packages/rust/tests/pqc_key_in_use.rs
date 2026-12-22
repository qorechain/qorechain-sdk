//! A post-quantum key binds to one account: pqc 417 and per-account derivation.

use qorechain::authenticator::derive_pqc_canonical;
use qorechain::tx::errors::{PQC_KEY_IN_USE_KIND, PQC_KEY_IN_USE_REASON};
use qorechain::tx::{decode_refusal_text, decode_tx_error, error_from_text};
use qorechain::unified::derive_unified_account;

const MNEMONIC: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const IN_USE_TEXT: &str = "post-quantum public key already registered for another account";

#[test]
fn key_in_use_is_decoded() {
    let e = decode_tx_error(417, "pqc", "").expect("refusal");
    assert_eq!(e.reason, PQC_KEY_IN_USE_REASON);
    assert!(e.reason.starts_with(
        "this post-quantum key is already used by another account; generate a new key"
    ));
    assert!(e.reason.contains("derive_pqc_canonical"));
    assert_eq!(PQC_KEY_IN_USE_KIND, "pqc_key_in_use");
}

#[test]
fn key_in_use_is_named_from_text() {
    let text = format!("failed to execute message; message index: 0: {IN_USE_TEXT}");
    assert_eq!(error_from_text(&text), Some(("pqc", 417)));
    let e = decode_refusal_text(&text).expect("named");
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 417));
    assert_eq!(e.reason, PQC_KEY_IN_USE_REASON);
    // The account's own key registered again stays pqc 7.
    assert_eq!(
        error_from_text("PQC account already registered"),
        Some(("pqc", 7))
    );
}

#[test]
fn pqc_key_is_per_account() {
    let a0 = derive_unified_account(MNEMONIC, 0).unwrap();
    let a1 = derive_unified_account(MNEMONIC, 1).unwrap();
    assert_ne!(a0.cosmos, a1.cosmos);
    assert_ne!(a0.pqc.public_key, a1.pqc.public_key);

    let k0 = derive_pqc_canonical(&a0.cosmos, MNEMONIC).unwrap();
    let k1 = derive_pqc_canonical(&a1.cosmos, MNEMONIC).unwrap();
    assert_ne!(k0.public_key, k1.public_key);
    assert_eq!(k0.public_key, a0.pqc.public_key);
    assert_eq!(k1.public_key, a1.pqc.public_key);
}
