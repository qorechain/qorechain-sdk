"""Chain v3.2.10 client changes: the EVM bridge to SVM programs (payload codec,
allowlist entries and pins, bridge calldata), the SVM window's bridge budget and
the crossvm governance rules for ``svm:`` entries and strict CPI mode."""

from __future__ import annotations

import base64
from typing import Any

import base58
import pytest

from qorsdk import (
    CHAIN_UPGRADE_V3_2_10,
    CROSSVM_BRIDGE_PRECOMPILE,
    CROSSVM_BRIDGE_TARGET_VM_SVM,
    ProtocolFeatureQueryError,
    SvmAccountMeta,
    bridge_svm_allowlist_entry,
    bridge_svm_call_data,
    bridge_svm_call_request,
    bridge_svm_target,
    clear_upgrade_cache,
    crossvm_update_params_from_current,
    crossvm_update_params_from_current_async,
    decode_bridge_answer,
    decode_crossvm_svm_instruction,
    encode_crossvm_svm_instruction,
    encode_crossvm_svm_instruction_hex,
    fetch_bridge_svm_program,
    fetch_crossvm_strict_delisted,
    is_canonical_svm_program,
    is_crossvm_bridge_svm_enabled,
    is_crossvm_bridge_svm_enabled_async,
    msg,
    open_svm_window_msg,
    parse_bridge_svm_program,
    parse_svm_window,
    validate_crossvm_update_params,
)
from qorsdk.precompiles import selector
from qorsdk.proto.qorechain.pqc.v1 import tx_pb2 as pqc_tx
from qorsdk.rest import QoreHttpError

SYSTEM = "11111111111111111111111111111111"
PROG = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj"
A = bytes(range(1, 33))
B = bytes(0xFF - i for i in range(32))
DATA = bytes([2, 0, 0, 0, 0x40, 0x42, 0x0F, 0, 0, 0, 0, 0])
# Produced by the chain's EncodeCrossVMInstruction (x/svm/types/crossvm_payload.go).
VECTOR = (
    "0000000000000002"
    "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
    "03"
    "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0"
    "02"
    "000000000000000c"
    "0200000040420f0000000000"
)
GOV = "qor10d07y265gmmuvt4z0w9aw880jnsr700jx6rch9"


class FakeRest:
    def __init__(self, answers: dict[str, Any]) -> None:
        self.answers = answers
        self.paths: list[str] = []

    def get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        self.paths.append(path)
        answer = self.answers[path]
        if isinstance(answer, Exception):
            raise answer
        return answer


class AsyncFakeRest(FakeRest):
    async def get(self, path: str, params: dict[str, Any] | None = None) -> Any:  # type: ignore[override]
        return FakeRest.get(self, path, params)


@pytest.fixture(autouse=True)
def _fresh_upgrade_cache() -> None:
    clear_upgrade_cache()


# --------------------------------------------------------------------------- #
# payload codec
# --------------------------------------------------------------------------- #


def test_payload_matches_the_chain_encoding() -> None:
    p = encode_crossvm_svm_instruction(
        [
            {"address": A, "is_signer": True, "is_writable": True},
            SvmAccountMeta(address=base58.b58encode(B).decode(), is_writable=True),
        ],
        DATA,
    )
    assert p.hex() == VECTOR
    assert encode_crossvm_svm_instruction_hex([], b"") == "0x" + "00" * 16
    assert encode_crossvm_svm_instruction_hex([], "0x") == "0x" + "00" * 16


def test_payload_decodes_and_refuses_what_the_chain_refuses() -> None:
    d = decode_crossvm_svm_instruction("0x" + VECTOR)
    assert len(d.accounts) == 2
    assert d.accounts[0].is_signer and d.accounts[0].is_writable
    assert not d.accounts[1].is_signer and d.accounts[1].is_writable
    assert d.data == DATA
    with pytest.raises(ValueError, match="declares 12 data bytes but carries 13"):
        decode_crossvm_svm_instruction(bytes.fromhex(VECTOR + "00"))
    bad_flag = VECTOR[: 16 + 64] + "04" + VECTOR[16 + 66 :]
    with pytest.raises(ValueError, match="unknown flag bits"):
        decode_crossvm_svm_instruction(bytes.fromhex(bad_flag))
    with pytest.raises(ValueError, match="declares 255 accounts"):
        decode_crossvm_svm_instruction(bytes.fromhex("00000000000000ff"))
    with pytest.raises(ValueError, match="too short for the account count"):
        decode_crossvm_svm_instruction(b"\x00" * 7)
    with pytest.raises(ValueError, match="too short for the data length"):
        decode_crossvm_svm_instruction(bytes.fromhex("0000000000000000" + "00"))
    with pytest.raises(ValueError, match="32 bytes"):
        encode_crossvm_svm_instruction([{"address": bytes(31)}], DATA)
    with pytest.raises(ValueError, match="0x-prefixed hex"):
        encode_crossvm_svm_instruction([], "zz")


# --------------------------------------------------------------------------- #
# allowlist entries
# --------------------------------------------------------------------------- #

ANSWER: dict[str, Any] = {
    "found": True,
    "builtin": False,
    "upgrade_authority": "8NfyW2mBxZ8UMmspqXgX2Fs6fYxkZ3a3t7z5DkJ2s4ab",
    "code_hash": "AB" * 32,
    "deploy_slot": "12345",
    "unpinned_allowed": False,
    "target": f"svm:{PROG}",
    "abi": "solana",
}


def test_target_is_spelled_canonically() -> None:
    assert bridge_svm_target(SYSTEM) == f"svm:{SYSTEM}"
    assert not is_canonical_svm_program("abc")
    assert not is_canonical_svm_program("0OIl")
    with pytest.raises(ValueError, match="canonical"):
        bridge_svm_target("1" + SYSTEM)


def test_program_query_builds_a_pinned_entry() -> None:
    rest = FakeRest({f"/qorechain/crossvm/v1/bridge_svm_program/{PROG}": ANSWER})
    info = fetch_bridge_svm_program(rest, PROG)
    assert info.deploy_slot == 12345
    e = bridge_svm_allowlist_entry(info)
    assert e.target == f"svm:{PROG}"
    assert e.pin is not None
    assert e.pin["svm_deploy_slot"] == 12345
    assert e.pin["svm_code_hash"].hex() == "ab" * 32
    assert e.pin["code_id"] == 0 and e.pin["history_len"] == 0
    assert parse_bridge_svm_program({**ANSWER, "deploy_slot": 7}).deploy_slot == 7
    with pytest.raises(ValueError, match="canonical"):
        fetch_bridge_svm_program(rest, "1" + SYSTEM)


def test_allowlist_entry_refuses_what_the_chain_refuses() -> None:
    info = parse_bridge_svm_program(ANSWER)
    with pytest.raises(ValueError, match="unpinned"):
        bridge_svm_allowlist_entry(info, pin="unpinned")
    with pytest.raises(ValueError, match="legacy-ABI"):
        bridge_svm_allowlist_entry(parse_bridge_svm_program({**ANSWER, "abi": "legacy"}))
    with pytest.raises(ValueError, match="no deployed"):
        bridge_svm_allowlist_entry(parse_bridge_svm_program({**ANSWER, "found": False}))
    with pytest.raises(ValueError, match="32-byte code hash"):
        bridge_svm_allowlist_entry(parse_bridge_svm_program({**ANSWER, "code_hash": "ab"}))
    builtin = parse_bridge_svm_program(
        {
            **ANSWER,
            "builtin": True,
            "unpinned_allowed": True,
            "abi": "builtin",
            "target": f"svm:{SYSTEM}",
        }
    )
    e = bridge_svm_allowlist_entry(builtin)
    assert e.target == f"svm:{SYSTEM}" and e.pin is None
    with pytest.raises(ValueError, match="built-in"):
        bridge_svm_allowlist_entry(builtin, pin="pinned")


# --------------------------------------------------------------------------- #
# EVM bridge calldata
# --------------------------------------------------------------------------- #


def _abi_dynamic(raw: bytes, offset: int) -> bytes:
    length = int.from_bytes(raw[offset : offset + 32], "big")
    return raw[offset + 32 : offset + 32 + length]


def test_bridge_calldata_executes_cross_vm_call_with_target_vm_2() -> None:
    accounts = [{"address": A, "is_signer": True, "is_writable": True}]
    req = bridge_svm_call_request(program=SYSTEM, accounts=accounts, data=DATA)
    assert req["to"] == CROSSVM_BRIDGE_PRECOMPILE and req["value"] == 0
    raw = bytes.fromhex(req["data"][2:])
    assert raw[:4] == selector("executeCrossVMCall(uint8,string,bytes)")
    args = raw[4:]
    assert int.from_bytes(args[0:32], "big") == CROSSVM_BRIDGE_TARGET_VM_SVM
    assert _abi_dynamic(args, int.from_bytes(args[32:64], "big")).decode() == SYSTEM
    assert _abi_dynamic(args, int.from_bytes(args[64:96], "big")) == (
        encode_crossvm_svm_instruction(accounts, DATA)
    )
    assert len(args) % 32 == 0
    with pytest.raises(ValueError, match="canonical"):
        bridge_svm_call_data(program="1" + SYSTEM, accounts=[], data="0x")


def test_base58_addresses_keep_leading_zero_bytes() -> None:
    p = encode_crossvm_svm_instruction_hex([{"address": SYSTEM, "is_writable": True}], "0x01")
    assert p == "0x0000000000000001" + "00" * 32 + "02" + "0000000000000001" + "01"


def test_decode_bridge_answer() -> None:
    encoded = (32).to_bytes(32, "big") + (3).to_bytes(32, "big") + b"\x01\x02\x03" + b"\x00" * 29
    assert decode_bridge_answer("0x" + encoded.hex()) == "0x010203"
    with pytest.raises(ValueError):
        decode_bridge_answer(b"\x00" * 10)


# --------------------------------------------------------------------------- #
# crossvm MsgUpdateParams with svm: entries
# --------------------------------------------------------------------------- #

BASE: dict[str, Any] = {
    "authority": GOV,
    "max_message_size": 1024,
    "max_queue_size": 100,
    "queue_timeout_blocks": 100,
    "enabled": True,
    "bridge_allowed_targets": [f"svm:{PROG}"],
}
TARGET = f"svm:{PROG}"


def _msg_fields(**over: Any) -> dict[str, Any]:
    out: dict[str, Any] = {
        **BASE,
        "bridge_target_pins": [],
        "max_pending_per_sender": 0,
        "max_cosmos_tx_gas": 0,
        "record_retention_blocks": 0,
        "max_block_wasm_gas": 0,
        "max_tx_wasm_share_bps": 0,
        "max_block_level_wasm_gas": 0,
        "queue_wasm_reserve_bps": 0,
        "wasm_congestion_max_factor": 0,
        "wasm_congestion_target_bps": 0,
        "max_block_upload_bps": 0,
        "max_queue_timeouts_per_block": 0,
    }
    out.update(over)
    return out


def test_svm_entries_need_v3210() -> None:
    with pytest.raises(ValueError, match="need chain v3.2.10"):
        validate_crossvm_update_params(**BASE)
    validate_crossvm_update_params(**BASE, svm_bridge=True)
    with pytest.raises(ValueError, match="invalid program address"):
        validate_crossvm_update_params(
            **{**BASE, "bridge_allowed_targets": ["svm:abc"]}, svm_bridge=True
        )
    with pytest.raises(ValueError, match="need chain v3.2.10"):
        msg.crossvm.update_params(**_msg_fields())


def test_svm_pins_hold_their_shape() -> None:
    pin = {
        "target": TARGET,
        "code_id": 0,
        "history_len": 0,
        "svm_code_hash": bytes(32),
        "svm_deploy_slot": 7,
    }
    validate_crossvm_update_params(**BASE, bridge_target_pins=[pin], svm_bridge=True)
    with pytest.raises(ValueError, match="cannot carry a CosmWasm code"):
        validate_crossvm_update_params(
            **BASE, bridge_target_pins=[{**pin, "code_id": 3}], svm_bridge=True
        )
    with pytest.raises(ValueError, match="32-byte SVM code hash"):
        validate_crossvm_update_params(
            **BASE, bridge_target_pins=[{**pin, "svm_code_hash": bytes(31)}], svm_bridge=True
        )
    contract = "qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x"
    cw = {"target": f"cosmwasm:{contract}", "code_id": 5, "history_len": 1}
    with pytest.raises(ValueError, match="cannot carry an SVM code hash"):
        validate_crossvm_update_params(
            **{**BASE, "bridge_allowed_targets": [f"cosmwasm:{contract}"]},
            bridge_target_pins=[{**cw, "svm_deploy_slot": 1}],
        )
    # The composer encodes the SVM pin fields.
    m = msg.crossvm.update_params(**_msg_fields(bridge_target_pins=[pin]), svm_bridge=True)
    [p] = m.value.bridge_target_pins
    assert p.svm_code_hash == bytes(32) and p.svm_deploy_slot == 7 and p.code_id == 0


def test_strict_cpi_entries_and_silent_drop() -> None:
    with pytest.raises(ValueError, match="names no listed svm: entry"):
        validate_crossvm_update_params(**BASE, bridge_svm_strict_cpi=["svm:other"], svm_bridge=True)
    with pytest.raises(ValueError, match="v3.2.10"):
        validate_crossvm_update_params(
            **{**BASE, "bridge_allowed_targets": []}, bridge_svm_strict_cpi=[TARGET]
        )
    with pytest.raises(ValueError, match="clear_bridge_svm_strict_cpi needs chain v3.2.10"):
        validate_crossvm_update_params(
            **{**BASE, "bridge_allowed_targets": []}, clear_bridge_svm_strict_cpi=True
        )
    with pytest.raises(ValueError, match="listed twice"):
        validate_crossvm_update_params(
            **BASE, bridge_svm_strict_cpi=[TARGET, TARGET], svm_bridge=True
        )
    with pytest.raises(ValueError, match="out of strict CPI mode"):
        validate_crossvm_update_params(
            **BASE, bridge_svm_strict_cpi=[], svm_bridge=True, current_strict_cpi=[TARGET]
        )
    validate_crossvm_update_params(
        **BASE,
        bridge_svm_strict_cpi=[],
        clear_bridge_svm_strict_cpi=True,
        svm_bridge=True,
        current_strict_cpi=[TARGET],
    )
    # Delisting needs no flag.
    validate_crossvm_update_params(
        **{**BASE, "bridge_allowed_targets": []}, svm_bridge=True, current_strict_cpi=[TARGET]
    )
    m = msg.crossvm.update_params(**_msg_fields(bridge_svm_strict_cpi=[TARGET]), svm_bridge=True)
    assert list(m.value.bridge_svm_strict_cpi) == [TARGET]
    assert m.value.clear_bridge_svm_strict_cpi is False


def test_strict_mode_is_refused_for_a_builtin_program() -> None:
    sys = f"svm:{SYSTEM}"
    with pytest.raises(ValueError, match="built-in"):
        validate_crossvm_update_params(
            **{**BASE, "bridge_allowed_targets": [sys]},
            bridge_svm_strict_cpi=[sys],
            svm_bridge=True,
        )


def test_relisting_a_strict_delisted_entry_needs_strict_mode() -> None:
    with pytest.raises(ValueError, match="taken off the allowlist while in strict CPI mode"):
        validate_crossvm_update_params(**BASE, svm_bridge=True, current_strict_delisted=[TARGET])
    validate_crossvm_update_params(
        **BASE, bridge_svm_strict_cpi=[TARGET], svm_bridge=True, current_strict_delisted=[TARGET]
    )
    validate_crossvm_update_params(
        **BASE,
        clear_bridge_svm_strict_cpi=True,
        svm_bridge=True,
        current_strict_delisted=[TARGET],
    )


PARAMS_ANSWER: dict[str, Any] = {
    "params": {
        "max_message_size": "1024",
        "max_queue_size": 100,
        "queue_timeout_blocks": "100",
        "enabled": True,
        "bridge_allowed_targets": [TARGET],
        "bridge_target_pins": [
            {
                "target": TARGET,
                "code_id": "0",
                "history_len": "0",
                "svm_code_hash": base64.b64encode(bytes([7]) * 32).decode(),
                "svm_deploy_slot": "9",
            }
        ],
        "bridge_svm_strict_cpi": [TARGET],
        "bridge_svm_strict_delisted": [],
    }
}


def test_from_current_copies_svm_pins_and_strict_entries() -> None:
    rest = FakeRest({"/qorechain/crossvm/v1/params": PARAMS_ANSWER})
    m = crossvm_update_params_from_current(rest, authority=GOV, svm_bridge=True)
    [pin] = m.value.bridge_target_pins
    assert pin.svm_deploy_slot == 9
    assert pin.svm_code_hash.hex() == "07" * 32
    assert list(m.value.bridge_svm_strict_cpi) == [TARGET]
    with pytest.raises(ValueError, match="out of strict CPI mode"):
        crossvm_update_params_from_current(
            rest, authority=GOV, svm_bridge=True, changes={"bridge_svm_strict_cpi": []}
        )
    m = crossvm_update_params_from_current(
        rest,
        authority=GOV,
        svm_bridge=True,
        changes={"bridge_svm_strict_cpi": [], "clear_bridge_svm_strict_cpi": True},
    )
    assert m.value.clear_bridge_svm_strict_cpi is True


def test_from_current_reads_strict_delisted_and_asks_the_switch() -> None:
    answer = {
        "params": {
            **PARAMS_ANSWER["params"],
            "bridge_svm_strict_cpi": [],
            "bridge_svm_strict_delisted": [TARGET],
        }
    }
    rest = FakeRest(
        {
            "/qorechain/crossvm/v1/params": answer,
            "/qorechain/pqc/v1/protocol_features": {
                "features": [{"name": "crossvm-bridge-svm", "enabled": True}]
            },
        }
    )
    assert fetch_crossvm_strict_delisted(rest) == [TARGET]
    with pytest.raises(ValueError, match="taken off the allowlist while in strict CPI mode"):
        crossvm_update_params_from_current(rest, authority=GOV)
    assert "/qorechain/pqc/v1/protocol_features" in rest.paths


async def test_from_current_async() -> None:
    rest = AsyncFakeRest(
        {
            "/qorechain/crossvm/v1/params": PARAMS_ANSWER,
            "/qorechain/pqc/v1/protocol_features": {
                "features": [{"name": "crossvm-bridge-svm", "enabled": True}]
            },
        }
    )
    m = await crossvm_update_params_from_current_async(rest, authority=GOV)
    assert m.value.bridge_target_pins[0].svm_deploy_slot == 9


# --------------------------------------------------------------------------- #
# detecting the SVM bridge
# --------------------------------------------------------------------------- #

FEATURES = "/qorechain/pqc/v1/protocol_features"
PLAN = f"/cosmos/upgrade/v1beta1/applied_plan/{CHAIN_UPGRADE_V3_2_10}"


def test_switch_decides_first() -> None:
    on = FakeRest({FEATURES: {"features": [{"name": "crossvm-bridge-svm", "enabled": True}]}})
    assert is_crossvm_bridge_svm_enabled(on) is True
    off = FakeRest({FEATURES: {"features": [{"name": "crossvm-bridge-svm", "enabled": False}]}})
    assert is_crossvm_bridge_svm_enabled(off) is False
    assert PLAN not in on.paths and PLAN not in off.paths


def test_falls_back_to_the_exact_plan_only_when_not_listed() -> None:
    rest = FakeRest(
        {
            FEATURES: {"features": [{"name": "other", "enabled": True}]},
            PLAN: {"height": "123"},
        }
    )
    assert is_crossvm_bridge_svm_enabled(rest) is True
    assert PLAN in rest.paths
    not_served = FakeRest({FEATURES: QoreHttpError(501, "x"), PLAN: {"height": "0"}})
    assert is_crossvm_bridge_svm_enabled(not_served) is False


def test_does_not_guess_when_the_network_cannot_be_asked() -> None:
    rest = FakeRest({FEATURES: QoreHttpError(500, "x"), PLAN: {"height": "123"}})
    with pytest.raises(ProtocolFeatureQueryError):
        is_crossvm_bridge_svm_enabled(rest)
    assert PLAN not in rest.paths
    with pytest.raises(ProtocolFeatureQueryError):
        crossvm_update_params_from_current(
            FakeRest({"/qorechain/crossvm/v1/params": PARAMS_ANSWER, FEATURES: OSError("down")}),
            authority=GOV,
        )


async def test_detection_async() -> None:
    rest = AsyncFakeRest({FEATURES: {"features": []}, PLAN: {"height": "5"}})
    assert await is_crossvm_bridge_svm_enabled_async(rest) is True
    bad = AsyncFakeRest({FEATURES: QoreHttpError(503, "x")})
    with pytest.raises(ProtocolFeatureQueryError):
        await is_crossvm_bridge_svm_enabled_async(bad)


# --------------------------------------------------------------------------- #
# SVM window bridge budget
# --------------------------------------------------------------------------- #

WINDOW: dict[str, Any] = {
    "sender": "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d",
    "svm_pubkey": PROG,
    "blocks": 100,
    "max_txs": 5,
    "max_value": 1_000_000,
    "svm_key_proof": b"\x01" * 64,
}


def test_window_encodes_fields_10_and_11_and_leaves_them_out_when_unset() -> None:
    m = open_svm_window_msg(**WINDOW, bridge_max_txs=3, bridge_max_value=50_000)
    back = pqc_tx.MsgOpenSVMWindow.FromString(m.value.SerializeToString())
    assert back.bridge_max_txs == 3 and back.bridge_max_value == "50000"
    plain = open_svm_window_msg(**WINDOW).value.SerializeToString()
    assert plain[-66] == 0x3A  # ends with field 7, the proof


def test_window_bridge_budget_covers_the_flat_fee() -> None:
    with pytest.raises(ValueError, match="4200 uqor"):
        open_svm_window_msg(**WINDOW, bridge_max_txs=3, bridge_max_value=4000, svm_flat_fee=1400)
    open_svm_window_msg(**WINDOW, bridge_max_txs=3, bridge_max_value=4200, svm_flat_fee=1400)
    with pytest.raises(ValueError, match="must not be negative"):
        open_svm_window_msg(**WINDOW, bridge_max_txs=-1)


def test_window_query_reads_the_bridge_budget() -> None:
    w = parse_svm_window(
        {
            "found": True,
            "bridge_max_txs": "3",
            "bridge_used_txs": "1",
            "bridge_max_value": "5000",
            "bridge_used_value": "1400",
        }
    )
    assert w.bridge_remaining_txs == 2 and w.bridge_remaining_value == 3600
    assert w.bridge_max_txs == 3 and w.bridge_used_value == 1400
    over = parse_svm_window({"found": True, "bridge_max_value": "1", "bridge_used_value": "5"})
    assert over.bridge_remaining_value == 0
    assert parse_svm_window({"found": True}).bridge_max_txs == 0


def test_bridge_svm_call_data_matches_typescript() -> None:
    """Golden calldata produced by @qorechain/evm bridgeSvmCallData for the same input."""
    from qorsdk.crossvm_svm import bridge_svm_call_data

    got = bridge_svm_call_data(
        program="11111111111111111111111111111111",
        accounts=[{"address": bytes(range(1, 33)), "is_signer": True, "is_writable": True}],
        data=bytes.fromhex("0200000040420f0000000000"),
    )
    assert got == (
        "0x3c11078c0000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000"
    )
