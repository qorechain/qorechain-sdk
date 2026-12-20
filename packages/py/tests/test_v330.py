"""Chain v3.3.0 client support."""

from __future__ import annotations

from qorsdk import CHAIN_UPGRADE_V3_3_0, decode_tx_error, error_from_text
from qorsdk.errors import (
    PQC_SINGLE_HYBRID_EXTENSION_KIND,
    PQC_SINGLE_HYBRID_EXTENSION_MESSAGE,
    QoreTxError,
    tx_error_from,
)


def test_plan_name() -> None:
    assert CHAIN_UPGRADE_V3_3_0 == "v3.3.0"


# --------------------------------------------------------------------------- #
# One post-quantum hybrid signature extension per transaction
# --------------------------------------------------------------------------- #

CHAIN_LOG = (
    "malformed PQC extension payload: 2 PQC hybrid signature extensions; "
    "a transaction carries at most one"
)


def test_message_text() -> None:
    assert PQC_SINGLE_HYBRID_EXTENSION_MESSAGE == (
        "a transaction carries at most one post-quantum signature; send one transaction "
        "per post-quantum signer or use a post-quantum multisig account"
    )


def test_decode_chain_refusal() -> None:
    d = decode_tx_error(24, "pqc", CHAIN_LOG)
    assert d.kind == PQC_SINGLE_HYBRID_EXTENSION_KIND == "pqc_single_hybrid_extension"
    assert d.code == 24 and d.codespace == "pqc"
    assert d.message.startswith(PQC_SINGLE_HYBRID_EXTENSION_MESSAGE)
    assert CHAIN_LOG in d.message


def test_decode_text_only() -> None:
    d = decode_tx_error(0, None, f"rpc error: code = Unknown desc = {CHAIN_LOG}")
    assert d.kind == "pqc_single_hybrid_extension"
    assert (d.codespace, d.code) == ("pqc", 24)
    assert error_from_text(CHAIN_LOG) == ("pqc", 24)
    err = tx_error_from(24, "pqc", CHAIN_LOG, tx_hash="AB")
    assert isinstance(err, QoreTxError) and err.kind == "pqc_single_hybrid_extension"


def test_multisig_variant_is_not_this_kind() -> None:
    log = "malformed PQC multisig signature extension: a transaction carries at most one PQC multisig extension"
    assert decode_tx_error(322, "pqc", log).kind != "pqc_single_hybrid_extension"


# --------------------------------------------------------------------------- #
# Cross-VM from the EVM: executeCrossVMCallWithCallback
# --------------------------------------------------------------------------- #

import pytest  # noqa: E402

from qorsdk import (  # noqa: E402
    CROSSVM_BRIDGE_CALL_SELECTOR,
    CROSSVM_BRIDGE_CALLBACK_SELECTOR,
    CROSSVM_BRIDGE_CALLBACK_SIGNATURE,
    CROSSVM_BRIDGE_PRECOMPILE,
    CrossVmTargetVmError,
    bridge_svm_call_data,
    bridge_svm_call_request,
    crossvm_call_data,
    crossvm_call_with_callback_data,
    keccak256,
)


def _w(n: int) -> str:
    return f"{n:064x}"


# executeCrossVMCall(1, "qor1xyz", b'{"ping":{}}'), built word by word.
ARGS_HEX = (
    _w(1)
    + _w(0x60)
    + _w(0xA0)
    + _w(7)
    + b"qor1xyz".hex().ljust(64, "0")
    + _w(11)
    + b'{"ping":{}}'.hex().ljust(64, "0")
)

SVM_ARGS_HEX = (
    "0000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000"
)


def test_selectors_are_keccak() -> None:
    assert CROSSVM_BRIDGE_CALLBACK_SIGNATURE == "executeCrossVMCallWithCallback(uint8,string,bytes)"
    assert "0x" + keccak256(CROSSVM_BRIDGE_CALLBACK_SIGNATURE)[:4].hex() == "0xe152b7a0"
    assert CROSSVM_BRIDGE_CALLBACK_SELECTOR == "0xe152b7a0"
    assert "0x" + keccak256("executeCrossVMCall(uint8,string,bytes)")[:4].hex() == "0x3c11078c"
    assert CROSSVM_BRIDGE_CALL_SELECTOR == "0x3c11078c"


def test_plain_call_calldata() -> None:
    got = crossvm_call_data(1, "qor1xyz", b'{"ping":{}}')
    assert got == "0x3c11078c" + ARGS_HEX
    assert crossvm_call_data(1, "qor1xyz", "0x" + b'{"ping":{}}'.hex()) == got


def test_callback_calldata() -> None:
    assert crossvm_call_with_callback_data(1, "qor1xyz", b'{"ping":{}}') == "0xe152b7a0" + ARGS_HEX


@pytest.mark.parametrize("vm", [0x80, 0x81, 0x82, 0xFF])
def test_plain_call_refuses_callback_bit(vm: int) -> None:
    with pytest.raises(CrossVmTargetVmError) as e:
        crossvm_call_data(vm, "qor1xyz", b"")
    assert e.value.kind == "crossvm_callback_bit"
    assert e.value.target_vm == vm
    assert "executeCrossVMCallWithCallback" in str(e.value)
    assert isinstance(e.value, ValueError)


@pytest.mark.parametrize("vm", [0, 3, 0x81, 0x82])
def test_callback_takes_only_cosmwasm_or_svm(vm: int) -> None:
    with pytest.raises(CrossVmTargetVmError) as e:
        crossvm_call_with_callback_data(vm, "qor1xyz", b"")
    assert e.value.kind == "crossvm_callback_target_vm"


@pytest.mark.parametrize("vm", [-1, 256])
def test_target_vm_is_a_uint8(vm: int) -> None:
    with pytest.raises(ValueError):
        crossvm_call_data(vm, "qor1xyz", b"")


def test_svm_bridge_call_with_callback() -> None:
    kw = dict(
        program="11111111111111111111111111111111",
        accounts=[{"address": bytes(range(1, 33)), "is_signer": True, "is_writable": True}],
        data=bytes.fromhex("0200000040420f0000000000"),
    )
    assert bridge_svm_call_data(**kw) == "0x3c11078c" + SVM_ARGS_HEX
    assert bridge_svm_call_data(**kw, callback=True) == "0xe152b7a0" + SVM_ARGS_HEX
    req = bridge_svm_call_request(**kw, callback=True)
    assert req == {"to": CROSSVM_BRIDGE_PRECOMPILE, "data": "0xe152b7a0" + SVM_ARGS_HEX, "value": 0}
