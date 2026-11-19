"""Chain v3.2.9 client changes: the SVM window and its key proof, the Solana
transaction message, the QCB user side, the new REST reads, the EVM window scope
lists and the local refusal of SVM writes on mainnet."""

from __future__ import annotations

from typing import Any

import httpx
import pytest
import respx
from nacl.signing import SigningKey

from qorsdk import (
    SPL_TOKEN_2022_PROGRAM_ID,
    SPL_TOKEN_PROGRAM_ID,
    SVM_WINDOW_GRANT_REFUSED_TEXT,
    SVM_WRITE_TYPE_URLS,
    AsyncRestClient,
    RestClient,
    SvmLaneDisabledError,
    SvmWindowKeyProofParams,
    assert_svm_writes_allowed_in,
    build_hybrid_tx,
    classify_svm_window_refusal,
    close_svm_window_msg,
    derive_native_account,
    fetch_svm_flat_fee,
    fetch_svm_flat_fee_async,
    fetch_svm_window,
    fetch_svm_window_async,
    fetch_svm_window_key_proof,
    generate_pqc_keypair,
    msg,
    open_svm_window_msg,
    parse_evm_window,
    parse_svm_window,
    prepare_svm_window_key_proof,
    prepare_svm_window_key_proof_async,
    qcb_cancel_withdrawal_msg,
    qcb_withdraw_msg,
    send_messages,
    sign_svm_window_key_proof,
    svm_pubkey_base58,
    svm_pubkey_bytes,
    svm_window_key_proof_sign_bytes,
    svm_window_limits_notice,
    to_qcb_hex32,
    verify_svm_window_key_proof,
)
from qorsdk.messages.registry import decode_any, qorechain_registry
from qorsdk.proto.qorechain.bridge.v1 import qcb_pb2
from qorsdk.proto.qorechain.pqc.v1 import tx_pb2 as pqc_tx
from qorsdk.rest import QoreHttpError

# The chain's published svm_key_proof vector (core TestSVMWindowKeyProofVector*).
CHAIN = "qorechain-diana"
SENDER = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d"
SEED = bytes.fromhex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20")
PUB_HEX = "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664"
PUB58 = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj"
MSG0_HEX = (
    "716f7265636861696e2d73766d2d77696e646f772d6b65792d76317c716f7265636861696e2d6469616e61"
    "7c716f72317a7967337a7967337a7967337a7967337a7967337a7967337a7967337a796733346b71703864"
    "7c3943366879626851364179636570396a61556e5036754c395a5976446a55703161536b46575055464a74"
    "706a"
)
SIGS = {
    0: (
        131,
        "786b449dcd4b85c2225819c9ac993fbe97a2cfdce7f9ffba07e6895fad0b9b8d"
        "3a0634aae5b21d28d366590b3858c7085c8c856a90770fd919ee1bff728b0801",
    ),
    1: (
        133,
        "73cbac750db584e0d58e112c79e176e2b74ce3bab4553ceb004585e8cdac2a0e"
        "ff59d609362be8dd12831cf697fd488085ff1f842196e4c274e72ea12e122403",
    ),
    18446744073709551615: (
        152,
        "2a57b1f03459ca3d57ee285df9bdde96869a5e15b330c6e3166895ab3a5164b1"
        "3d7d23faaeafc28bf7eb11e92dae99fb952bb24e0e88bf3d71358852ac3a480d",
    ),
}
REST = "https://rest.example"
TEST_MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about"
)
FEE = {"amount": [{"denom": "uqor", "amount": "5000"}], "gas": "200000"}


def _params(nonce: int = 0, **over: Any) -> SvmWindowKeyProofParams:
    base: dict[str, Any] = {
        "chain_id": CHAIN, "sender": SENDER, "svm_pubkey": PUB58, "nonce": nonce
    }
    base.update(over)
    return SvmWindowKeyProofParams(**base)


# --------------------------------------------------------------------------- #
# Key proof (chain vector)
# --------------------------------------------------------------------------- #


def test_vector_public_key() -> None:
    assert bytes(SigningKey(SEED).verify_key).hex() == PUB_HEX
    assert svm_pubkey_base58(bytes.fromhex(PUB_HEX)) == PUB58
    assert svm_pubkey_bytes(PUB58).hex() == PUB_HEX


def test_vector_n0_sign_bytes_exact() -> None:
    b = svm_window_key_proof_sign_bytes(chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58)
    assert len(b) == 131
    assert b.hex() == MSG0_HEX
    raw = svm_window_key_proof_sign_bytes(
        chain_id=CHAIN, sender=SENDER, svm_pubkey=bytes.fromhex(PUB_HEX), nonce=0
    )
    assert raw.hex() == MSG0_HEX


@pytest.mark.parametrize("nonce", sorted(SIGS))
def test_vector_signatures(nonce: int) -> None:
    length, sig_hex = SIGS[nonce]
    p = _params(nonce)
    sb = svm_window_key_proof_sign_bytes(
        chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58, nonce=nonce
    )
    assert len(sb) == length
    if nonce:
        assert sb.endswith(f"|{nonce}".encode())
    sig = sign_svm_window_key_proof(SEED, p)
    assert sig.hex() == sig_hex
    assert verify_svm_window_key_proof(sig, p)
    assert not verify_svm_window_key_proof(sig, _params(1 if nonce == 0 else 0))
    assert not verify_svm_window_key_proof(sig[:63], p)
    # A nonce passed as a decimal string gives the same bytes.
    assert (
        svm_window_key_proof_sign_bytes(
            chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58, nonce=str(nonce)
        )
        == sb
    )


def test_key_proof_refusals() -> None:
    with pytest.raises(ValueError, match="out of range"):
        svm_window_key_proof_sign_bytes(
            chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58, nonce=1 << 64
        )
    with pytest.raises(ValueError, match="out of range"):
        svm_window_key_proof_sign_bytes(chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58, nonce=-1)
    with pytest.raises(ValueError, match="canonical"):
        svm_window_key_proof_sign_bytes(
            chain_id=CHAIN, sender=SENDER.upper(), svm_pubkey=PUB58
        )
    with pytest.raises(ValueError, match="canonical"):
        svm_window_key_proof_sign_bytes(chain_id=CHAIN, sender="qor1notbech32", svm_pubkey=PUB58)
    with pytest.raises(ValueError, match="chain_id"):
        svm_window_key_proof_sign_bytes(chain_id="", sender=SENDER, svm_pubkey=PUB58)
    with pytest.raises(ValueError, match="32 bytes"):
        svm_window_key_proof_sign_bytes(chain_id=CHAIN, sender=SENDER, svm_pubkey=b"\x01" * 31)
    with pytest.raises(ValueError, match="does not match"):
        sign_svm_window_key_proof(b"\x09" * 32, _params())
    with pytest.raises(ValueError, match="32 bytes"):
        sign_svm_window_key_proof(b"\x09" * 31, _params())


# --------------------------------------------------------------------------- #
# Key proof nonce query + prepare
# --------------------------------------------------------------------------- #


@respx.mock
def test_prepare_reads_nonce_and_checks_node_bytes() -> None:
    text = svm_window_key_proof_sign_bytes(
        chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58, nonce=1
    ).decode()
    route = respx.get(f"{REST}/qorechain/pqc/v1/svm_window_key_proof/{PUB58}").mock(
        return_value=httpx.Response(
            200,
            json={
                "svm_pubkey": PUB58,
                "nonce": "1",
                "key_proof_required": True,
                "sign_bytes": text,
                "chain_id": CHAIN,
            },
        )
    )
    with RestClient(REST + "/") as rest:
        r = prepare_svm_window_key_proof(rest, chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58)
    assert route.called
    assert route.calls.last.request.url.params["sender"] == SENDER
    assert r.info.nonce == 1
    assert r.info.key_proof_required is True
    assert r.sign_bytes == text.encode()
    assert sign_svm_window_key_proof(SEED, r.params).hex() == SIGS[1][1]


@respx.mock
def test_prepare_without_node_bytes_builds_locally() -> None:
    respx.get(f"{REST}/qorechain/pqc/v1/svm_window_key_proof/{PUB58}").mock(
        return_value=httpx.Response(200, json={"nonce": "0", "chain_id": CHAIN})
    )
    with RestClient(REST) as rest:
        r = prepare_svm_window_key_proof(rest, chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58)
    assert r.sign_bytes.hex() == MSG0_HEX
    assert r.info.key_proof_required is False


@respx.mock
def test_prepare_refuses_other_bytes_or_chain() -> None:
    route = respx.get(f"{REST}/qorechain/pqc/v1/svm_window_key_proof/{PUB58}")
    with RestClient(REST) as rest:
        route.mock(
            return_value=httpx.Response(
                200, json={"nonce": "0", "sign_bytes": "other", "chain_id": CHAIN}
            )
        )
        with pytest.raises(ValueError, match="differ"):
            prepare_svm_window_key_proof(rest, chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58)
        route.mock(
            return_value=httpx.Response(200, json={"nonce": "0", "chain_id": "qorechain-vladi"})
        )
        with pytest.raises(ValueError, match="not qorechain-diana"):
            prepare_svm_window_key_proof(rest, chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58)
        route.mock(return_value=httpx.Response(500, text="boom"))
        with pytest.raises(QoreHttpError, match="HTTP 500"):
            fetch_svm_window_key_proof(rest, PUB58)


@respx.mock
def test_fetch_key_proof_without_sender_and_huge_nonce() -> None:
    route = respx.get(f"{REST}/qorechain/pqc/v1/svm_window_key_proof/{PUB58}").mock(
        return_value=httpx.Response(200, json={"nonce": "18446744073709551615"})
    )
    with RestClient(REST) as rest:
        info = fetch_svm_window_key_proof(rest, bytes.fromhex(PUB_HEX))
    assert "sender" not in route.calls.last.request.url.params
    assert info.nonce == (1 << 64) - 1
    assert info.svm_pubkey == PUB58
    assert info.sign_bytes == "" and info.chain_id == ""


@respx.mock
async def test_prepare_async() -> None:
    respx.get(f"{REST}/qorechain/pqc/v1/svm_window_key_proof/{PUB58}").mock(
        return_value=httpx.Response(200, json={"nonce": "18446744073709551615", "chain_id": CHAIN})
    )
    async with AsyncRestClient(REST) as rest:
        r = await prepare_svm_window_key_proof_async(
            rest, chain_id=CHAIN, sender=SENDER, svm_pubkey=PUB58
        )
    assert len(r.sign_bytes) == 152
    assert sign_svm_window_key_proof(SEED, r.params).hex() == SIGS[18446744073709551615][1]


# --------------------------------------------------------------------------- #
# MsgOpenSVMWindow / MsgCloseSVMWindow
# --------------------------------------------------------------------------- #

PROOF = bytes.fromhex(SIGS[0][1])
OK: dict[str, Any] = {
    "sender": SENDER,
    "svm_pubkey": PUB58,
    "blocks": 100,
    "max_txs": 5,
    "max_value": 1_000_000,
    "svm_key_proof": PROOF,
}


def test_open_svm_window_encodes_fields_and_round_trips() -> None:
    m = open_svm_window_msg(
        **OK,
        allowed_programs=[SPL_TOKEN_PROGRAM_ID],
        on_behalf_max_txs=2,
        on_behalf_max_value=2800,
    )
    assert m.type_url == "/qorechain.pqc.v1.MsgOpenSVMWindow"
    back = decode_any(m.type_url, m.value.SerializeToString())
    assert isinstance(back, pqc_tx.MsgOpenSVMWindow)
    assert back.sender == SENDER
    assert back.svm_pubkey.hex() == PUB_HEX
    assert back.blocks == 100
    assert back.max_txs == 5
    assert back.max_value == "1000000"
    assert back.svm_key_proof == PROOF
    assert back.on_behalf_max_txs == 2
    assert back.on_behalf_max_value == "2800"
    assert list(back.allowed_programs) == [SPL_TOKEN_PROGRAM_ID]


def test_open_svm_window_omits_fields_8_and_9_without_budget() -> None:
    raw = open_svm_window_msg(**OK).value.SerializeToString()
    # The encoding ends with field 7 (tag 0x3a, length 64, the proof).
    assert raw[-66] == 0x3A
    assert raw[-65] == 64
    assert raw[-64:] == PROOF
    # A raw-bytes key gives the same encoding.
    raw2 = open_svm_window_msg(**{**OK, "svm_pubkey": bytes.fromhex(PUB_HEX)}).value
    assert raw2.SerializeToString() == raw
    # Only the budget count, no value: field 9 stays unset.
    with_txs = open_svm_window_msg(**OK, on_behalf_max_txs=1).value.SerializeToString()
    assert with_txs == raw + bytes([0x40, 0x01])


def test_open_svm_window_checks_bounds() -> None:
    with pytest.raises(ValueError, match="64-byte"):
        open_svm_window_msg(**{**OK, "svm_key_proof": b"\x00" * 10})
    with pytest.raises(ValueError, match="blocks"):
        open_svm_window_msg(**{**OK, "blocks": 0})
    with pytest.raises(ValueError, match="max_txs"):
        open_svm_window_msg(**{**OK, "max_txs": 0})
    with pytest.raises(ValueError, match="negative"):
        open_svm_window_msg(**{**OK, "max_value": -1})
    with pytest.raises(ValueError, match="32 bytes"):
        open_svm_window_msg(**{**OK, "svm_pubkey": b"\x00" * 31})
    with pytest.raises(ValueError, match="allowed_programs"):
        open_svm_window_msg(**OK, allowed_programs=["abc"])
    with pytest.raises(ValueError, match="allowed_programs"):
        open_svm_window_msg(**OK, allowed_programs=["0OIl"])
    with pytest.raises(ValueError, match="4200 uqor"):
        open_svm_window_msg(
            **OK, on_behalf_max_txs=3, on_behalf_max_value=4000, svm_flat_fee=1400
        )
    with pytest.raises(ValueError, match="4200 uqor"):
        open_svm_window_msg(**OK, on_behalf_max_txs=3, svm_flat_fee=1400)
    open_svm_window_msg(**OK, on_behalf_max_txs=3, on_behalf_max_value=4200, svm_flat_fee=1400)
    # No flat fee given: the budget is not checked locally.
    open_svm_window_msg(**OK, on_behalf_max_txs=3, on_behalf_max_value=1)
    with pytest.raises(SvmLaneDisabledError, match="not open on qorechain-vladi"):
        open_svm_window_msg(**OK, chain_id="qorechain-vladi")
    open_svm_window_msg(**OK, chain_id=CHAIN)
    with pytest.raises(ValueError, match="canonical"):
        open_svm_window_msg(**{**OK, "sender": SENDER.upper()})


def test_close_svm_window() -> None:
    m = close_svm_window_msg(SENDER)
    assert m.type_url == "/qorechain.pqc.v1.MsgCloseSVMWindow"
    assert m.value.sender == SENDER
    with pytest.raises(ValueError, match="canonical"):
        close_svm_window_msg(SENDER.upper())


# --------------------------------------------------------------------------- #
# Limits notice and refusal classifier
# --------------------------------------------------------------------------- #


def test_limits_notice() -> None:
    default = svm_window_limits_notice()
    assert len(default) == 2
    assert default[0].startswith("Token amounts are not counted in the window's value limit")
    assert "refuses lasting grants" in default[1]
    for prog in (SPL_TOKEN_PROGRAM_ID, SPL_TOKEN_2022_PROGRAM_ID):
        notice = svm_window_limits_notice([prog])
        assert len(notice) == 1 and "outlive the window" in notice[0]
    assert svm_window_limits_notice(["11111111111111111111111111111111"]) == []


def test_classify_refusal() -> None:
    assert (
        classify_svm_window_refusal(
            ValueError("svm window: cannot approve a delegate: the grant would outlive the window")
        )
        == SVM_WINDOW_GRANT_REFUSED_TEXT
    )
    assert (
        classify_svm_window_refusal({"rawLog": "cannot leave extension authorities on new mint"})
        == SVM_WINDOW_GRANT_REFUSED_TEXT
    )
    assert (
        classify_svm_window_refusal({"raw_log": "Cannot Hand Over The Ownership of x"})
        == SVM_WINDOW_GRANT_REFUSED_TEXT
    )

    class Resp:
        raw_log = "cannot change the mint or freeze authority"

    assert classify_svm_window_refusal(Resp()) == SVM_WINDOW_GRANT_REFUSED_TEXT
    assert classify_svm_window_refusal("insufficient funds") is None
    assert classify_svm_window_refusal("") is None
    assert classify_svm_window_refusal(None) is None


# --------------------------------------------------------------------------- #
# SVM window reads + flat fee
# --------------------------------------------------------------------------- #

WINDOW = {
    "found": True,
    "address": SENDER,
    "svm_pubkey": PUB58,
    "live": True,
    "opened_height": "10",
    "expiry_height": "110",
    "max_txs": "5",
    "used_txs": "1",
    "max_value": "1000000",
    "used_value": "1400",
    "remaining_blocks": "50",
    "remaining_txs": "4",
    "remaining_value": "9007199254740993",
    "allowed_programs": [SPL_TOKEN_PROGRAM_ID, 7],
    "key_proven": True,
    "key_proof_required": True,
    "key_usable": True,
    "key_proof_nonce": "2",
}


def test_parse_svm_window() -> None:
    w = parse_svm_window(WINDOW)
    assert w.found and w.live and w.key_usable and w.key_proven and w.key_proof_required
    assert w.remaining_value == 9007199254740993
    assert w.key_proof_nonce == 2
    assert w.opened_height == 10 and w.expiry_height == 110
    assert w.allowed_programs == (SPL_TOKEN_PROGRAM_ID,)
    empty = parse_svm_window({"found": False})
    assert not empty.found and empty.max_txs == 0 and empty.allowed_programs == ()
    camel = parse_svm_window({"found": True, "keyUsable": True, "remainingTxs": "3"})
    assert camel.key_usable and camel.remaining_txs == 3


@respx.mock
def test_fetch_svm_window_by_key_and_address() -> None:
    by_key = respx.get(f"{REST}/qorechain/pqc/v1/svm_window_by_key/{PUB58}").mock(
        return_value=httpx.Response(200, json=WINDOW)
    )
    by_addr = respx.get(f"{REST}/qorechain/pqc/v1/svm_window/{SENDER}").mock(
        return_value=httpx.Response(200, json={"found": False})
    )
    with RestClient(REST) as rest:
        w = fetch_svm_window(rest, svm_pubkey=bytes.fromhex(PUB_HEX))
        assert w.found and w.remaining_value == 9007199254740993
        assert not fetch_svm_window(rest, address=SENDER).found
        assert rest.get_pqc_svm_window(SENDER) == {"found": False}
        assert rest.get_pqc_svm_window_by_key(PUB58)["found"] is True
        with pytest.raises(ValueError, match="address or svm_pubkey"):
            fetch_svm_window(rest)
    assert by_key.call_count == 2 and by_addr.call_count == 2


@respx.mock
async def test_fetch_svm_window_async() -> None:
    respx.get(f"{REST}/qorechain/pqc/v1/svm_window/{SENDER}").mock(
        return_value=httpx.Response(200, json=WINDOW)
    )
    async with AsyncRestClient(REST) as rest:
        w = await fetch_svm_window_async(rest, address=SENDER)
    assert w.key_proof_nonce == 2


@respx.mock
def test_flat_fee() -> None:
    route = respx.get(f"{REST}/qorechain/svm/v1/params")
    with RestClient(REST) as rest:
        route.mock(
            return_value=httpx.Response(200, json={"params": {"compute_budget_max": "1400000"}})
        )
        assert fetch_svm_flat_fee(rest) == 1400
        route.mock(return_value=httpx.Response(200, json={"params": {"compute_budget_max": "10"}}))
        assert fetch_svm_flat_fee(rest) == 1
        route.mock(return_value=httpx.Response(200, json={"params": {}}))
        assert fetch_svm_flat_fee(rest) == 1
        route.mock(return_value=httpx.Response(200, json={"computeBudgetMax": "2999"}))
        assert fetch_svm_flat_fee(rest) == 2


@respx.mock
async def test_flat_fee_async() -> None:
    respx.get(f"{REST}/qorechain/svm/v1/params").mock(
        return_value=httpx.Response(200, json={"params": {"compute_budget_max": "1400000"}})
    )
    async with AsyncRestClient(REST) as rest:
        assert await fetch_svm_flat_fee_async(rest) == 1400


# --------------------------------------------------------------------------- #
# MsgSolanaTransaction + QCB
# --------------------------------------------------------------------------- #


def test_solana_transaction_and_registry() -> None:
    m = msg.svm.solana_transaction(relayer=SENDER, transaction=b"\x01\x02\x03")
    assert m.type_url == "/qorechain.svm.v1.MsgSolanaTransaction"
    back = decode_any(m.type_url, m.value.SerializeToString())
    assert back.relayer == SENDER and back.transaction == b"\x01\x02\x03"
    reg = qorechain_registry()
    for tu in (
        "/qorechain.pqc.v1.MsgOpenSVMWindow",
        "/qorechain.pqc.v1.MsgCloseSVMWindow",
        "/qorechain.svm.v1.MsgSolanaTransaction",
        "/qorechain.bridge.v1.MsgQCBWithdraw",
        "/qorechain.bridge.v1.MsgQCBCancelWithdrawal",
    ):
        assert tu in reg
    # Only the user-side QCB composers are offered (no attestor, committee or
    # governance ones).
    assert sorted(k for k in vars(msg.bridge) if k.startswith("qcb_")) == [
        "qcb_cancel_withdrawal",
        "qcb_withdraw",
    ]


def test_to_qcb_hex32() -> None:
    assert to_qcb_hex32("0x" + "AB" * 32) == "ab" * 32
    assert to_qcb_hex32("0X" + "ab" * 32) == "ab" * 32
    assert to_qcb_hex32("cd" * 32) == "cd" * 32
    assert to_qcb_hex32("0x" + "11" * 20) == "0" * 24 + "11" * 20
    assert to_qcb_hex32(b"\x22" * 32) == "22" * 32
    assert to_qcb_hex32(b"\x33" * 20) == "0" * 24 + "33" * 20
    with pytest.raises(ValueError, match="32 bytes"):
        to_qcb_hex32("0x1234")
    with pytest.raises(ValueError, match="not hex"):
        to_qcb_hex32("0x" + "zz" * 32)


def test_qcb_withdraw_and_cancel() -> None:
    w = qcb_withdraw_msg(
        sender=SENDER,
        route="ethereum",
        token="0x" + "22" * 20,
        recipient="0x" + "33" * 20,
        amount=5,
    )
    assert w.type_url == "/qorechain.bridge.v1.MsgQCBWithdraw"
    back = decode_any(w.type_url, w.value.SerializeToString())
    assert isinstance(back, qcb_pb2.MsgQCBWithdraw)
    assert back.route == "ethereum"
    assert back.amount == "5"
    assert back.token == "0" * 24 + "22" * 20
    assert back.recipient == "0" * 24 + "33" * 20
    args: dict[str, Any] = {
        "sender": SENDER, "route": "ethereum", "token": "22" * 32, "recipient": "33" * 32
    }
    with pytest.raises(ValueError, match="positive"):
        qcb_withdraw_msg(**args, amount=0)
    with pytest.raises(ValueError, match="positive"):
        qcb_withdraw_msg(**args, amount="-3")
    with pytest.raises(ValueError, match="route"):
        qcb_withdraw_msg(**{**args, "route": ""}, amount=1)
    with pytest.raises(ValueError, match="canonical"):
        qcb_withdraw_msg(**{**args, "sender": SENDER.upper()}, amount=1)
    assert qcb_withdraw_msg(**args, amount="12345678901234567890").value.amount == (
        "12345678901234567890"
    )

    c = qcb_cancel_withdrawal_msg(SENDER, "FF" * 32)
    assert c.type_url == "/qorechain.bridge.v1.MsgQCBCancelWithdrawal"
    assert c.value.signer == SENDER and c.value.subject == "ff" * 32
    with pytest.raises(ValueError, match="signer must be a canonical"):
        qcb_cancel_withdrawal_msg(SENDER.upper(), "ff" * 32)


# --------------------------------------------------------------------------- #
# REST reads (chain v3.2.9)
# --------------------------------------------------------------------------- #

READS = [
    ("get_xqore_totals", (), {}, "/qorechain/xqore/v1/totals"),
    ("get_xqore_params", (), {}, "/qorechain/xqore/v1/params"),
    ("get_qca_pool", ("qorvaloper1x",), {}, "/qorechain/qca/v1/pool/qorvaloper1x"),
    (
        "get_suggested_rollup_profile",
        ("defi trading",),
        {},
        "/qorechain/rdk/v1/suggest_profile/defi%20trading",
    ),
    ("get_babylon_positions", (SENDER,), {}, f"/qorechain/babylon/v1/positions/{SENDER}"),
    ("get_fairblock_config", (), {}, "/qorechain/fairblock/v1/config"),
    ("get_qcb_params", (), {}, "/qorechain/bridge/v1/qcb/params"),
    ("get_qcb_routes", (), {}, "/qorechain/bridge/v1/qcb/routes"),
    ("get_qcb_assets", ("ethereum",), {}, "/qorechain/bridge/v1/qcb/assets/ethereum"),
    ("get_qcb_deposit", ("7",), {}, "/qorechain/bridge/v1/qcb/deposit/7"),
    ("get_qcb_withdrawal", ("ab",), {}, "/qorechain/bridge/v1/qcb/withdrawal/ab"),
    ("get_qcb_withdrawals", ("base",), {}, "/qorechain/bridge/v1/qcb/withdrawals/base"),
    ("get_svm_params", (), {}, "/qorechain/svm/v1/params"),
    (
        "get_pqc_svm_window_key_proof",
        (PUB58,),
        {},
        f"/qorechain/pqc/v1/svm_window_key_proof/{PUB58}",
    ),
]


@pytest.mark.parametrize("name,args,kwargs,path", READS)
@respx.mock
def test_rest_reads(name: str, args: tuple[Any, ...], kwargs: dict[str, Any], path: str) -> None:
    route = respx.get(f"{REST}{path}").mock(return_value=httpx.Response(200, json={"ok": name}))
    with RestClient(REST) as rest:
        assert getattr(rest, name)(*args, **kwargs) == {"ok": name}
    assert route.called
    assert route.calls.last.request.url.raw_path.decode().split("?")[0] == path
    assert route.calls.last.request.url.query == b""


@pytest.mark.parametrize("name,args,kwargs,path", READS)
@respx.mock
async def test_rest_reads_async(
    name: str, args: tuple[Any, ...], kwargs: dict[str, Any], path: str
) -> None:
    route = respx.get(f"{REST}{path}").mock(return_value=httpx.Response(200, json={"ok": name}))
    async with AsyncRestClient(REST) as rest:
        assert await getattr(rest, name)(*args, **kwargs) == {"ok": name}
    assert route.called


@respx.mock
def test_paginated_reads_pass_pagination() -> None:
    pos = respx.get(f"{REST}/qorechain/babylon/v1/positions/{SENDER}").mock(
        return_value=httpx.Response(200, json={})
    )
    wd = respx.get(f"{REST}/qorechain/bridge/v1/qcb/withdrawals/base").mock(
        return_value=httpx.Response(200, json={})
    )
    kp = respx.get(f"{REST}/qorechain/pqc/v1/svm_window_key_proof/{PUB58}").mock(
        return_value=httpx.Response(200, json={})
    )
    with RestClient(REST) as rest:
        rest.get_babylon_positions(SENDER, key="abc=", limit=100)
        rest.get_qcb_withdrawals("base", key="k", limit=5)
        rest.get_pqc_svm_window_key_proof(PUB58, SENDER)
    p = pos.calls.last.request.url.params
    assert p["pagination.key"] == "abc=" and p["pagination.limit"] == "100"
    q = wd.calls.last.request.url.params
    assert q["pagination.key"] == "k" and q["pagination.limit"] == "5"
    assert kp.calls.last.request.url.params["sender"] == SENDER


# --------------------------------------------------------------------------- #
# EVM window scope lists
# --------------------------------------------------------------------------- #


def test_evm_window_scope_lists() -> None:
    w = parse_evm_window(
        {
            "found": True,
            "live": True,
            "validators": ["0x" + "11" * 20],
            "staking_validators": ["qorvaloper1abc"],
            "ibc_receivers": ["channel-0/cosmos1xyz", 3],
        }
    )
    assert w.validators == ("0x" + "11" * 20,)
    assert w.staking_validators == ("qorvaloper1abc",)
    assert w.ibc_receivers == ("channel-0/cosmos1xyz",)
    empty = parse_evm_window({"found": True})
    assert empty.validators == () and empty.staking_validators == () and empty.ibc_receivers == ()


# --------------------------------------------------------------------------- #
# SVM writes refused on mainnet in the signing path
# --------------------------------------------------------------------------- #


def test_svm_write_type_urls() -> None:
    assert SVM_WRITE_TYPE_URLS == {
        "/qorechain.svm.v1.MsgSolanaTransaction",
        "/qorechain.svm.v1.MsgExecuteProgram",
        "/qorechain.svm.v1.MsgDeployProgram",
        "/qorechain.svm.v1.MsgCreateAccount",
        "/qorechain.pqc.v1.MsgOpenSVMWindow",
    }


@pytest.mark.parametrize(
    "build",
    [
        lambda: msg.svm.solana_transaction(relayer=SENDER, transaction=b"\x01"),
        lambda: msg.svm.execute_program(sender=SENDER),
        lambda: msg.svm.deploy_program(sender=SENDER),
        lambda: msg.svm.create_account(sender=SENDER),
        lambda: open_svm_window_msg(**OK),
        lambda: {"type_url": "/qorechain.svm.v1.MsgSolanaTransaction", "value": b""},
    ],
)
def test_svm_writes_refused_on_mainnet(build: Any) -> None:
    m = build()
    account = derive_native_account(TEST_MNEMONIC)
    expected = (
        "the SVM lane is not open on qorechain-vladi; SVM windows, programs and Solana "
        "transactions are refused there"
    )
    with pytest.raises(SvmLaneDisabledError) as err:
        send_messages(
            account=account, messages=[m], chain_id="qorechain-vladi",
            account_number=1, sequence=0, fee=FEE,
        )
    assert str(err.value) == expected
    with pytest.raises(SvmLaneDisabledError, match="not open on qorechain-vladi"):
        build_hybrid_tx(
            account=account, pqc_keypair=generate_pqc_keypair(), messages=[m], fee=FEE,
            chain_id="qorechain-vladi", sign_bytes_version="v2", account_number=1, sequence=0,
        )
    # Allowed on the testnet.
    send_messages(
        account=account, messages=[m], chain_id=CHAIN, account_number=1, sequence=0, fee=FEE
    )


def test_non_svm_writes_pass_on_mainnet() -> None:
    assert_svm_writes_allowed_in([close_svm_window_msg(SENDER)], "qorechain-vladi")
    assert_svm_writes_allowed_in(
        [msg.svm.register_svm_pqc_key(sender=SENDER)], "qorechain-vladi"
    )
    account = derive_native_account(TEST_MNEMONIC)
    send_messages(
        account=account, messages=[close_svm_window_msg(SENDER)], chain_id="qorechain-vladi",
        account_number=1, sequence=0, fee=FEE,
    )
