"""Strict bech32 address helpers: prefix and payload length checks."""

from __future__ import annotations

import hashlib

import pytest

import qorsdk
from qorsdk import (
    ACCOUNT_PREFIX,
    CONSENSUS_PREFIX,
    VALIDATOR_PREFIX,
    bech32_to_hex,
    bytes_to_bech32,
    evm_to_qor,
    hex_to_bech32,
    is_valid_account_address,
    is_valid_bech32,
    is_valid_consensus_address,
    is_valid_validator_address,
    qor_to_evm,
    validate_account_address,
    validate_classical_key_for_sender,
    validate_consensus_address,
    validate_crossvm_update_params,
    validate_evm_window_staking_validators,
    validate_validator_address,
)

ACC20 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
ACC32 = "qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x"
ACC21 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5wh9dcc"
ACC19 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yych96wtu"
ACC33 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5tpwxqergd3c8g7ruszzpuh7xn"
VAL20 = "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws"
VAL32 = "qorvaloper1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0sqge8sq"
CONS20 = "qorvalcons1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5rlztz3"
COSMOS20 = "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu"
ACC20_M = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc574t3ku"  # bech32m checksum
ACC20_BAD_CK = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman8"
ACC20_MIXED = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
EVM20 = "0x0102030405060708090a0b0c0d0e0f1011121314"
SEQ20 = bytes(range(1, 21))
SEQ32 = bytes(range(32))


def test_prefix_constants() -> None:
    assert (ACCOUNT_PREFIX, VALIDATOR_PREFIX, CONSENSUS_PREFIX) == (
        "qor",
        "qorvaloper",
        "qorvalcons",
    )
    for name in (
        "validate_account_address",
        "validate_validator_address",
        "validate_consensus_address",
        "is_valid_account_address",
        "is_valid_validator_address",
        "is_valid_consensus_address",
        "qor_to_evm",
        "evm_to_qor",
        "ACCOUNT_PREFIX",
        "VALIDATOR_PREFIX",
        "CONSENSUS_PREFIX",
    ):
        assert name in qorsdk.__all__


def test_validate_account_address() -> None:
    assert validate_account_address(ACC20) == SEQ20
    assert validate_account_address(ACC32) == SEQ32
    assert validate_account_address(ACC20.upper()) == SEQ20
    assert is_valid_account_address(ACC20) and is_valid_account_address(ACC32)


@pytest.mark.parametrize(
    "bad",
    [
        ACC19, ACC21, ACC33, VAL20, CONS20, COSMOS20,
        ACC20_M, ACC20_BAD_CK, ACC20_MIXED, "", "qor1", EVM20,
    ],
)
def test_validate_account_address_refuses(bad: str) -> None:
    with pytest.raises(ValueError):
        validate_account_address(bad)
    assert is_valid_account_address(bad) is False


def test_is_valid_never_raises_on_non_strings() -> None:
    for fn in (is_valid_account_address, is_valid_validator_address, is_valid_consensus_address):
        assert fn(None) is False  # type: ignore[arg-type]
        assert fn(123) is False  # type: ignore[arg-type]


def test_errors_name_address_prefix_and_length() -> None:
    with pytest.raises(ValueError) as e:
        validate_account_address(ACC21)
    msg = str(e.value)
    assert ACC21 in msg and "'qor'" in msg and "21" in msg
    with pytest.raises(ValueError) as e:
        validate_validator_address(ACC20)
    msg = str(e.value)
    assert ACC20 in msg and "'qorvaloper'" in msg and "20" in msg


def test_validate_validator_address() -> None:
    assert validate_validator_address(VAL20) == SEQ20
    assert validate_validator_address(VAL20.upper()) == SEQ20
    assert is_valid_validator_address(VAL20)
    for bad in (VAL32, ACC20, CONS20, ACC32, ""):
        with pytest.raises(ValueError):
            validate_validator_address(bad)
        assert not is_valid_validator_address(bad)


def test_validate_consensus_address() -> None:
    assert validate_consensus_address(CONS20) == SEQ20
    assert is_valid_consensus_address(CONS20)
    for bad in (VAL20, ACC20, ""):
        with pytest.raises(ValueError):
            validate_consensus_address(bad)
        assert not is_valid_consensus_address(bad)


def test_qor_to_evm() -> None:
    assert qor_to_evm(ACC20) == EVM20
    assert qor_to_evm(ACC20.upper()) == EVM20
    for bad in (ACC32, ACC21, VAL20, COSMOS20, ACC20_M, ACC20_BAD_CK, ACC20_MIXED, EVM20, ""):
        with pytest.raises(ValueError):
            qor_to_evm(bad)


def test_evm_to_qor() -> None:
    for good in (EVM20, EVM20[2:], "0X" + EVM20[2:].upper()):
        assert evm_to_qor(good) == ACC20
    for bad in (
        "0x0102",
        EVM20 + "15",
        "0x" + "00" * 32,
        "0xzz02030405060708090a0b0c0d0e0f1011121314",
        "",
        "0x",
        ACC20,
    ):
        with pytest.raises(ValueError):
            evm_to_qor(bad)


def test_generic_primitives_unchanged() -> None:
    assert is_valid_bech32(ACC21)
    assert is_valid_bech32(COSMOS20, "cosmos")
    assert is_valid_bech32(VAL32, "qorvaloper")
    assert len(bech32_to_hex(ACC33)) == 2 + 66
    assert hex_to_bech32("0x0102", "cosmos").startswith("cosmos1")
    assert bytes_to_bech32(SEQ32, "qor") == ACC32


def test_evm_window_staking_validators_need_20_bytes() -> None:
    assert validate_evm_window_staking_validators([VAL20]) == [VAL20]
    with pytest.raises(ValueError):
        validate_evm_window_staking_validators([VAL32])


def test_crossvm_bridge_target_contract_strict() -> None:
    base = {
        "authority": ACC20,
        "max_message_size": 1024,
        "max_queue_size": 100,
        "queue_timeout_blocks": 100,
        "enabled": True,
    }
    validate_crossvm_update_params(**base, bridge_allowed_targets=[f"cosmwasm:{ACC32}"])
    for bad in (ACC21, VAL32, COSMOS20):
        with pytest.raises(ValueError):
            validate_crossvm_update_params(**base, bridge_allowed_targets=[f"cosmwasm:{bad}"])


def test_classical_key_sender_must_be_account() -> None:
    pub = bytes.fromhex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
    h160 = hashlib.new("ripemd160", hashlib.sha256(pub).digest()).digest()
    assert validate_classical_key_for_sender(bytes_to_bech32(h160, "qor"), pub) == "cosmos"
    with pytest.raises(ValueError):
        validate_classical_key_for_sender(bytes_to_bech32(h160, "qorvaloper"), pub)


def test_pqc_status_address_needs_20_byte_evm() -> None:
    from qorsdk.qor import pqc_status_address

    assert pqc_status_address(EVM20) == ACC20
    assert pqc_status_address(ACC32) == ACC32  # bech32 passes through
    with pytest.raises(ValueError):
        pqc_status_address("0x0102")
