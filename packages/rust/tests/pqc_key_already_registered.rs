//! pqc 7 (the account already has a post-quantum key) decodes to a specific reason.

use qorechain::tx::errors::{PQC_KEY_ALREADY_REGISTERED_KIND, PQC_KEY_ALREADY_REGISTERED_REASON};
use qorechain::tx::{decode_refusal_text, decode_tx_error};

const CHAIN_TEXT: &str = "PQC account already registered";

#[test]
fn already_registered_is_decoded() {
    let e = decode_tx_error(
        7,
        "pqc",
        &format!("failed to execute message; {CHAIN_TEXT}"),
    )
    .expect("refusal");
    assert_eq!(e.reason, PQC_KEY_ALREADY_REGISTERED_REASON);
    assert_eq!(
        e.reason,
        "this account already has a post-quantum key registered; use rotation to change it"
    );
    assert_eq!(
        PQC_KEY_ALREADY_REGISTERED_KIND,
        "pqc_key_already_registered"
    );
    assert!(e.to_string().contains(CHAIN_TEXT), "{e}");
}

#[test]
fn already_registered_is_named_from_text() {
    let e = decode_refusal_text(&format!("rpc error: {CHAIN_TEXT} [abc]")).expect("named");
    assert_eq!((e.codespace.as_str(), e.code), ("pqc", 7));
    assert_eq!(e.reason, PQC_KEY_ALREADY_REGISTERED_REASON);
}
