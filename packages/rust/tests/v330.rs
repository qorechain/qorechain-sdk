//! Chain v3.3.0 client support: plan constant, cross-VM callback calldata.

use qorechain::crossvm_svm::{
    bridge_svm_call_data, bridge_svm_call_with_callback_data, crossvm_call_data,
    crossvm_call_with_callback_data, decode_bridge_answer, SvmAccountMetaInput,
    CROSSVM_BRIDGE_CALL_SELECTOR, CROSSVM_BRIDGE_CALL_WITH_CALLBACK_SELECTOR,
};
use qorechain::svm_window::SvmPubkeyInput;
use qorechain::{
    keccak256, CHAIN_UPGRADE_V3_3_0, KIND_CROSSVM_CALLBACK_BIT, KIND_CROSSVM_CALLBACK_TARGET_VM,
};

#[test]
fn plan_name() {
    assert_eq!(CHAIN_UPGRADE_V3_3_0, "v3.3.0");
}

#[test]
fn selectors_are_the_keccak_of_the_signatures() {
    assert_eq!(
        keccak256(b"executeCrossVMCall(uint8,string,bytes)")[..4],
        CROSSVM_BRIDGE_CALL_SELECTOR
    );
    assert_eq!(
        keccak256(b"executeCrossVMCallWithCallback(uint8,string,bytes)")[..4],
        CROSSVM_BRIDGE_CALL_WITH_CALLBACK_SELECTOR
    );
    assert_eq!(
        hex::encode(CROSSVM_BRIDGE_CALL_WITH_CALLBACK_SELECTOR),
        "e152b7a0"
    );
}

const CONTRACT: &str = "qor1contract";
const COSMWASM_TAIL: &str = concat!(
    "0000000000000000000000000000000000000000000000000000000000000060",
    "00000000000000000000000000000000000000000000000000000000000000a0",
    "000000000000000000000000000000000000000000000000000000000000000c",
    "716f7231636f6e74726163740000000000000000000000000000000000000000",
    "0000000000000000000000000000000000000000000000000000000000000002",
    "7b7d000000000000000000000000000000000000000000000000000000000000",
);

#[test]
fn cosmwasm_call_and_callback_calldata() {
    let plain = crossvm_call_data(1, CONTRACT, b"{}").unwrap();
    assert_eq!(
        hex::encode(plain),
        format!(
            "3c11078c{}{}",
            "0000000000000000000000000000000000000000000000000000000000000001", COSMWASM_TAIL
        )
    );
    let cb = crossvm_call_with_callback_data(1, CONTRACT, b"{}").unwrap();
    assert_eq!(
        hex::encode(cb),
        format!(
            "e152b7a0{}{}",
            "0000000000000000000000000000000000000000000000000000000000000001", COSMWASM_TAIL
        )
    );
}

#[test]
fn callback_bit_on_the_old_selector_is_refused() {
    for vm in [0x80u8, 0x81, 0x82, 0xff] {
        let err = crossvm_call_data(vm, CONTRACT, b"{}").unwrap_err();
        assert_eq!(err.kind(), Some(KIND_CROSSVM_CALLBACK_BIT), "{vm}");
        assert!(
            err.to_string().contains("executeCrossVMCallWithCallback"),
            "{err}"
        );
    }
}

#[test]
fn callback_takes_cosmwasm_or_svm_only() {
    for vm in [0u8, 3, 0x81, 0x82] {
        let err = crossvm_call_with_callback_data(vm, CONTRACT, b"{}").unwrap_err();
        assert_eq!(err.kind(), Some(KIND_CROSSVM_CALLBACK_TARGET_VM), "{vm}");
    }
    assert!(crossvm_call_with_callback_data(2, CONTRACT, b"").is_ok());
}

#[test]
fn svm_callback_calldata_differs_only_in_the_selector() {
    let a: Vec<u8> = (1..=32).collect();
    let accounts = [SvmAccountMetaInput {
        address: SvmPubkeyInput::Raw(a),
        is_signer: true,
        is_writable: true,
    }];
    let data = hex::decode("0200000040420f0000000000").unwrap();
    let program = "11111111111111111111111111111111";
    let plain = bridge_svm_call_data(program, &accounts, &data).unwrap();
    let cb = bridge_svm_call_with_callback_data(program, &accounts, &data).unwrap();
    assert_eq!(hex::encode(&cb), "e152b7a00000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000");
    assert_eq!(plain[4..], cb[4..]);
    assert_eq!(plain[..4], [0x3c, 0x11, 0x07, 0x8c]);
}

#[test]
fn the_callback_answer_decodes_like_the_plain_one() {
    let mut ret = vec![0u8; 64];
    ret[31] = 0x20;
    ret[63] = 2;
    ret.extend_from_slice(&[0xab, 0xcd]);
    ret.extend(std::iter::repeat(0).take(30));
    assert_eq!(decode_bridge_answer(&ret).unwrap(), vec![0xab, 0xcd]);
}
