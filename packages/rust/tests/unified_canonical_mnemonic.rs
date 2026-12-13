//! `derive_unified_account` puts the phrase in its canonical form first.

use qorechain::authenticator::{canonical_mnemonic, derive_pqc_canonical};
use qorechain::unified::derive_unified_account;

const PHRASE: &str =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

#[test]
fn same_account_and_pqc_key_for_any_spacing_or_case() {
    let base = derive_unified_account(PHRASE, 0).unwrap();
    assert_eq!(
        base.pqc.public_key,
        derive_pqc_canonical(&base.cosmos, PHRASE)
            .unwrap()
            .public_key
    );
    let variants = [
        format!("  {PHRASE}\n"),
        PHRASE.replacen(' ', "  ", 1),
        PHRASE.to_uppercase(),
        PHRASE.replace(' ', "\t"),
    ];
    for v in &variants {
        let acc = derive_unified_account(v, 0).expect("variant accepted");
        assert_eq!(acc.cosmos, base.cosmos);
        assert_eq!(acc.private_key, base.private_key);
        assert_eq!(acc.pqc.public_key, base.pqc.public_key);
        assert_eq!(
            acc.pqc.public_key,
            derive_pqc_canonical(&acc.cosmos, v).unwrap().public_key
        );
    }
    assert!(derive_unified_account(&PHRASE.replace("about", "abandon"), 0).is_err());
}

#[test]
fn canonical_mnemonic_applies_nfkd() {
    // U+3000 (ideographic space) and a full-width "ａ" decompose under NFKD
    // to an ASCII space and "a".
    let wide = PHRASE
        .replacen(' ', "\u{3000}", 1)
        .replacen('a', "\u{FF41}", 1);
    assert_eq!(canonical_mnemonic(&wide).unwrap(), PHRASE);
}
