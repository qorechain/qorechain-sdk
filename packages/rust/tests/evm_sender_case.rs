//! The EVM window and delegation consent builders send the sender lower-cased.
//!
//! The chain compares the sender string exactly, so an all upper-case bech32
//! sender is lower-cased before the message is built, and a mixed-case one is
//! refused (bech32 does not allow mixed case, BIP-173).

use prost::Message as _;

use qorechain::evm_window::EvmWindowScope;
use qorechain::msg::pqc;

const LOWER: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const UPPER: &str = "QOR1QYPQXPQ9QCRSSZG2PVXQ6RS0ZQG3YYC5TFMAN7";
const MIXED: &str = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const DELEGATE: &str = "0x00000000000000000000000000000000000000aa";

type Build = fn(&str) -> qorechain::Result<Vec<u8>>;
type Encode = fn(&str) -> Vec<u8>;

fn builders() -> Vec<(&'static str, Build)> {
    vec![
        ("open_evm_window", |s| {
            pqc::open_evm_window(s, 300, 5, "2000000", &EvmWindowScope::native_only())
                .map(|m| m.encode_to_vec())
        }),
        ("open_evm_window_any", |s| {
            pqc::open_evm_window_any(s, 300, 5, "2000000", &EvmWindowScope::native_only())
                .map(|a| a.encode_to_vec())
        }),
        ("open_evm_window_scoped", |s| {
            pqc::open_evm_window_scoped(s, 300, 5, "2000000", true, vec![])
                .map(|m| m.encode_to_vec())
        }),
        ("open_evm_window_with_scope", |s| {
            pqc::open_evm_window_with_scope(s, 300, 5, "2000000", &EvmWindowScope::native_only())
                .map(|m| m.encode_to_vec())
        }),
        ("open_evm_window_with_scope_any", |s| {
            pqc::open_evm_window_with_scope_any(
                s,
                300,
                5,
                "2000000",
                &EvmWindowScope::native_only(),
            )
            .map(|a| a.encode_to_vec())
        }),
        ("try_close_evm_window", |s| {
            pqc::try_close_evm_window(s).map(|m| m.encode_to_vec())
        }),
        ("try_close_evm_window_any", |s| {
            pqc::try_close_evm_window_any(s).map(|a| a.encode_to_vec())
        }),
        ("authorize_evm_delegation", |s| {
            pqc::authorize_evm_delegation(s, DELEGATE, 100).map(|m| m.encode_to_vec())
        }),
        ("authorize_evm_delegation_any", |s| {
            pqc::authorize_evm_delegation_any(s, DELEGATE, 100).map(|a| a.encode_to_vec())
        }),
        ("try_clear_evm_delegation", |s| {
            pqc::try_clear_evm_delegation(s).map(|m| m.encode_to_vec())
        }),
        ("try_clear_evm_delegation_any", |s| {
            pqc::try_clear_evm_delegation_any(s).map(|a| a.encode_to_vec())
        }),
    ]
}

#[test]
fn upper_case_sender_gives_the_same_bytes() {
    for (name, build) in builders() {
        let lower = build(LOWER).unwrap_or_else(|e| panic!("{name} lower: {e}"));
        let upper = build(UPPER).unwrap_or_else(|e| panic!("{name} upper: {e}"));
        assert_eq!(
            lower, upper,
            "{name}: upper-case sender gives different bytes"
        );
    }
}

#[test]
fn mixed_case_sender_is_refused() {
    for (name, build) in builders() {
        let err = build(MIXED).expect_err(name).to_string();
        assert!(err.contains("mixed case"), "{name}: {err}");
    }
}

#[test]
fn sender_must_be_a_qor_account() {
    for (name, build) in builders() {
        for s in [
            "",
            "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5ulgwxy",
            "QOR1QYPQXPQ9QCRSSZG2PVXQ6RS0ZQG3YYC5TFMAN8",
            "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu",
        ] {
            assert!(build(s).is_err(), "{name}: sender {s:?} accepted");
        }
    }
}

/// The infallible close and clear builders lower-case an all upper-case sender
/// too, and pass any other sender through unchanged.
#[test]
fn infallible_close_and_clear_lower_case_an_upper_sender() {
    let infallible: Vec<(&str, Encode)> = vec![
        ("close_evm_window", |s| {
            pqc::close_evm_window(s).encode_to_vec()
        }),
        ("close_evm_window_any", |s| {
            pqc::close_evm_window_any(s).encode_to_vec()
        }),
        ("clear_evm_delegation", |s| {
            pqc::clear_evm_delegation(s).encode_to_vec()
        }),
        ("clear_evm_delegation_any", |s| {
            pqc::clear_evm_delegation_any(s).encode_to_vec()
        }),
    ];
    for (name, build) in infallible {
        assert_eq!(build(LOWER), build(UPPER), "{name}");
    }
    assert_eq!(pqc::close_evm_window(MIXED).sender, MIXED);
    assert_eq!(pqc::clear_evm_delegation(MIXED).sender, MIXED);
    assert_eq!(pqc::close_evm_window(UPPER).sender, LOWER);
    assert_eq!(pqc::clear_evm_delegation(UPPER).sender, LOWER);
}
