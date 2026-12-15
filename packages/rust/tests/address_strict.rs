//! Strict bech32 address helpers: prefix and payload length checks.

use qorechain::address::{
    bech32_to_hex, bytes_to_bech32, evm_to_qor, hex_to_bech32, is_valid_account_address,
    is_valid_bech32, is_valid_consensus_address, is_valid_validator_address, qor_to_evm,
    validate_account_address, validate_consensus_address, validate_validator_address,
    ACCOUNT_PREFIX, CONSENSUS_PREFIX, VALIDATOR_PREFIX,
};

const ACC20: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const ACC32: &str = "qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x";
const ACC21: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5wh9dcc";
const ACC19: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yych96wtu";
const ACC33: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5tpwxqergd3c8g7ruszzpuh7xn";
const VAL20: &str = "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws";
const VAL32: &str = "qorvaloper1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0sqge8sq";
const CONS20: &str = "qorvalcons1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5rlztz3";
const COSMOS20: &str = "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu";
const ACC20_M: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc574t3ku"; // bech32m checksum
const ACC20_BAD_CK: &str = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman8";
const ACC20_MIXED: &str = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const EVM20: &str = "0x0102030405060708090a0b0c0d0e0f1011121314";

fn seq(n: u8, start: u8) -> Vec<u8> {
    (0..n).map(|i| start + i).collect()
}

#[test]
fn prefix_constants() {
    assert_eq!(ACCOUNT_PREFIX, "qor");
    assert_eq!(VALIDATOR_PREFIX, "qorvaloper");
    assert_eq!(CONSENSUS_PREFIX, "qorvalcons");
    // Re-exported at the crate root as well.
    assert!(qorechain::is_valid_account_address(ACC20));
    assert_eq!(qorechain::qor_to_evm(ACC20).unwrap(), EVM20);
}

#[test]
fn account_address() {
    assert_eq!(validate_account_address(ACC20).unwrap(), seq(20, 1));
    assert_eq!(validate_account_address(ACC32).unwrap(), seq(32, 0));
    assert_eq!(
        validate_account_address(&ACC20.to_uppercase()).unwrap(),
        seq(20, 1)
    );
    assert!(is_valid_account_address(ACC20) && is_valid_account_address(ACC32));
    let upper_evm = EVM20.to_string();
    for bad in [
        ACC19,
        ACC21,
        ACC33,
        VAL20,
        CONS20,
        COSMOS20,
        ACC20_M,
        ACC20_BAD_CK,
        ACC20_MIXED,
        "",
        "qor1",
        upper_evm.as_str(),
    ] {
        assert!(validate_account_address(bad).is_err(), "accepted {bad}");
        assert!(!is_valid_account_address(bad), "valid {bad}");
    }
}

#[test]
fn errors_name_address_prefix_and_length() {
    let msg = validate_account_address(ACC21).unwrap_err().to_string();
    assert!(
        msg.contains(ACC21) && msg.contains("\"qor\"") && msg.contains("21"),
        "{msg}"
    );
    let msg = validate_validator_address(ACC20).unwrap_err().to_string();
    assert!(
        msg.contains(ACC20) && msg.contains("\"qorvaloper\"") && msg.contains("20"),
        "{msg}"
    );
}

#[test]
fn validator_address() {
    assert_eq!(validate_validator_address(VAL20).unwrap(), seq(20, 1));
    assert_eq!(
        validate_validator_address(&VAL20.to_uppercase()).unwrap(),
        seq(20, 1)
    );
    assert!(is_valid_validator_address(VAL20));
    for bad in [VAL32, ACC20, CONS20, ACC32, ""] {
        assert!(validate_validator_address(bad).is_err(), "accepted {bad}");
        assert!(!is_valid_validator_address(bad));
    }
}

#[test]
fn consensus_address() {
    assert_eq!(validate_consensus_address(CONS20).unwrap(), seq(20, 1));
    assert!(is_valid_consensus_address(CONS20));
    for bad in [VAL20, ACC20, ""] {
        assert!(validate_consensus_address(bad).is_err(), "accepted {bad}");
        assert!(!is_valid_consensus_address(bad));
    }
}

#[test]
fn qor_to_evm_strict() {
    assert_eq!(qor_to_evm(ACC20).unwrap(), EVM20);
    assert_eq!(qor_to_evm(&ACC20.to_uppercase()).unwrap(), EVM20);
    for bad in [
        ACC32,
        ACC21,
        VAL20,
        COSMOS20,
        ACC20_M,
        ACC20_BAD_CK,
        ACC20_MIXED,
        EVM20,
        "",
    ] {
        assert!(qor_to_evm(bad).is_err(), "accepted {bad}");
    }
}

#[test]
fn evm_to_qor_strict() {
    let upper = format!("0X{}", EVM20[2..].to_uppercase());
    for good in [EVM20, &EVM20[2..], upper.as_str()] {
        assert_eq!(evm_to_qor(good).unwrap(), ACC20);
    }
    let long = format!("{EVM20}15");
    let b32 = format!("0x{}", "00".repeat(32));
    for bad in [
        "0x0102",
        long.as_str(),
        b32.as_str(),
        "0xzz02030405060708090a0b0c0d0e0f1011121314",
        "",
        "0x",
        ACC20,
    ] {
        assert!(evm_to_qor(bad).is_err(), "accepted {bad}");
    }
}

#[test]
fn generic_primitives_unchanged() {
    assert!(is_valid_bech32(ACC21, None));
    assert!(is_valid_bech32(COSMOS20, Some("cosmos")));
    assert!(is_valid_bech32(VAL32, Some("qorvaloper")));
    assert_eq!(bech32_to_hex(ACC33).unwrap().len(), 2 + 66);
    assert!(hex_to_bech32("0x0102", "cosmos")
        .unwrap()
        .starts_with("cosmos1"));
    assert_eq!(bytes_to_bech32(&seq(32, 0), "qor").unwrap(), ACC32);
}

#[test]
fn evm_window_staking_validators_need_20_bytes() {
    use qorechain::{validate_evm_window_scope, EvmWindowScope};
    let ok = EvmWindowScope {
        native_only: true,
        staking_validators: vec![VAL20.into()],
        ..Default::default()
    };
    assert!(validate_evm_window_scope(&ok).is_ok());
    let bad = EvmWindowScope {
        native_only: true,
        staking_validators: vec![VAL32.into()],
        ..Default::default()
    };
    assert!(validate_evm_window_scope(&bad).is_err());
}

#[test]
fn classical_key_sender_must_be_account() {
    use qorechain::{validate_classical_key_for_sender, ClassicalKeyMatch};
    let pubkey =
        hex::decode("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798").unwrap();
    let h = qorechain::utils::hash160(&pubkey);
    let acc = bytes_to_bech32(&h, "qor").unwrap();
    assert_eq!(
        validate_classical_key_for_sender(&acc, &pubkey).unwrap(),
        ClassicalKeyMatch::Cosmos
    );
    let val = bytes_to_bech32(&h, "qorvaloper").unwrap();
    assert!(validate_classical_key_for_sender(&val, &pubkey).is_err());
}
