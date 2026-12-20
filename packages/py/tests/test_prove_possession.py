"""Tests for proving possession of an already registered PQC key.

``MsgProvePQCKeyPossession`` marks an existing registered key as
``possession_proven`` without registering it again. The message carries the
same proof-of-possession bytes as ``MsgRegisterPQCKeyV2``; it travels in a
normal hybrid transaction signed by the account.
"""

from __future__ import annotations

import base64
import json

import httpx
import pytest
import respx
from cosmpy.protos.cosmos.tx.v1beta1.tx_pb2 import TxBody, TxRaw

from qorsdk import (
    PqcKeyMismatchError,
    QoreTxError,
    build_prove_pqc_key_possession_msg,
    clear_pqc_status_cache,
    decode_any,
    derive_native_account,
    ensure_pqc_possession_proven,
    fetch_pqc_status,
    generate_pqc_keypair,
    msg,
    qorechain_registry,
    verify_proof_of_possession,
)
from qorsdk.errors import tx_error_from
from qorsdk.proto.qorechain.pqc.v1 import tx_pb2 as pqc_tx

TEST_MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about"
)
CHAIN_ID = "qorechain-diana"
REST = "http://localhost:1317"
FEE = {"amount": [{"denom": "uqor", "amount": "5000"}], "gas": "300000"}
PROVE_TYPE_URL = "/qorechain.pqc.v1.MsgProvePQCKeyPossession"

KEYPAIR = generate_pqc_keypair()


# --- message encoding -------------------------------------------------------


def _mock_included() -> respx.Route:
    """The tx-by-hash route the ensure helpers poll after CheckTx: included, code 0."""
    return respx.get(url__regex=rf"{REST}/cosmos/tx/v1beta1/txs/[^/]+$").mock(
        side_effect=lambda req: httpx.Response(
            200,
            json={
                "tx_response": {
                    "txhash": req.url.path.rsplit("/", 1)[-1],
                    "height": "7",
                    "code": 0,
                }
            },
        )
    )


def test_composer_golden_bytes_and_round_trip():
    sender = "qor1abc"
    proof = b"\x01\x02\x03"
    m = msg.pqc.prove_pqc_key_possession(sender=sender, proof_of_possession=proof)
    assert m.type_url == PROVE_TYPE_URL
    raw = m.value.SerializeToString()
    assert raw == b"\x0a\x07qor1abc\x12\x03\x01\x02\x03"
    back = decode_any(m.type_url, raw)
    assert isinstance(back, pqc_tx.MsgProvePQCKeyPossession)
    assert back.sender == sender and back.proof_of_possession == proof


def test_registered_in_the_registry():
    assert qorechain_registry()[PROVE_TYPE_URL] is pqc_tx.MsgProvePQCKeyPossession


def test_builder_proof_verifies_against_the_key():
    account = derive_native_account(TEST_MNEMONIC)
    m = build_prove_pqc_key_possession_msg(
        account.address, pqc_keypair=KEYPAIR, chain_id=CHAIN_ID
    )
    assert m.type_url == PROVE_TYPE_URL
    assert m.value.sender == account.address
    proof = m.value.proof_of_possession
    assert verify_proof_of_possession(
        chain_id=CHAIN_ID, account=account.address, public_key=KEYPAIR.public_key, proof=proof
    )
    # Bound to the chain and the account.
    assert not verify_proof_of_possession(
        chain_id="qorechain-vladi",
        account=account.address,
        public_key=KEYPAIR.public_key,
        proof=proof,
    )


@pytest.mark.parametrize(
    "address,chain_id",
    [("", CHAIN_ID), ("qor1abc", "")],
)
def test_builder_refuses_missing_inputs(address, chain_id):
    with pytest.raises(ValueError):
        build_prove_pqc_key_possession_msg(address, pqc_keypair=KEYPAIR, chain_id=chain_id)


def test_builder_refuses_a_degenerate_key():
    class _Kp:
        public_key = bytes(32) + bytes(2592 - 32)
        secret_key = KEYPAIR.secret_key

    with pytest.raises(ValueError):
        build_prove_pqc_key_possession_msg(
            "qor1abc",
            pqc_keypair=_Kp(),  # type: ignore[arg-type]
            chain_id=CHAIN_ID,
        )


def test_231_hint_names_the_possession_helper():
    err = tx_error_from(231, codespace="pqc", raw_log="PQC proof of possession does not verify")
    assert "ensure_pqc_possession_proven" in str(err)
    # "already proven" has its own kind and hint (chain v3.3.0 text).
    proven = tx_error_from(231, codespace="pqc", raw_log="the key of qor1x is already proven")
    assert proven.kind == "pqc_possession_already_proven"


# --- ensure_pqc_possession_proven ---------------------------------------------


def _features(*enabled: tuple[str, bool]):
    respx.get(f"{REST}/qorechain/pqc/v1/protocol_features").mock(
        return_value=httpx.Response(
            200,
            json={
                "features": [
                    {"name": n, "enabled": e, "known": True, "staged": False}
                    for n, e in enabled
                ],
                "height": "100",
            },
        )
    )


def _account(found: bool, *, key: bytes | None = None, proven: bool | None = None):
    clear_pqc_status_cache()
    body: dict = {"found": found}
    if found:
        acct: dict = {"public_key": base64.b64encode(key or b"").decode(), "algorithm_id": 1}
        if proven is not None:
            acct["possession_proven"] = proven
        body["account"] = acct
    return respx.get(url__regex=rf"{REST}/qorechain/pqc/v1/account/.*").mock(
        return_value=httpx.Response(200, json=body)
    )


def _broadcast():
    _mock_included()
    return respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(200, json={"tx_response": {"code": 0, "txhash": "BEEF"}})
    )


def _kwargs(**overrides):
    account = derive_native_account(TEST_MNEMONIC)
    kwargs = dict(
        account=account,
        pqc_keypair=KEYPAIR,
        chain_id=CHAIN_ID,
        account_number=4,
        sequence=2,
        rest_url=REST,
        fee=FEE,
        sign_bytes_version="v2",
    )
    kwargs.update(overrides)
    return account, kwargs


@respx.mock
def test_proven_key_sends_nothing():
    _, kwargs = _kwargs()
    _account(True, key=KEYPAIR.public_key, proven=True)
    _features(("pqc-possession-proof", True))
    route = _broadcast()
    assert ensure_pqc_possession_proven(**kwargs) == {"already_proven": True}
    assert route.call_count == 0


@respx.mock
def test_unproven_key_sends_one_hybrid_proof():
    account, kwargs = _kwargs()
    _account(True, key=KEYPAIR.public_key, proven=False)
    _features(("pqc-possession-proof", True), ("pqc-sign-bytes-v2", True))
    route = _broadcast()
    result = ensure_pqc_possession_proven(**kwargs)
    assert result["already_proven"] is False
    assert result["tx_hash"] == "BEEF"
    assert route.call_count == 1
    body_json = json.loads(route.calls.last.request.read())
    raw = TxRaw()
    raw.ParseFromString(base64.b64decode(body_json["tx_bytes"]))
    body = TxBody()
    body.ParseFromString(raw.body_bytes)
    assert len(body.messages) == 1
    assert body.messages[0].type_url == PROVE_TYPE_URL
    sent = decode_any(body.messages[0].type_url, body.messages[0].value)
    assert sent.sender == account.address
    assert verify_proof_of_possession(
        chain_id=CHAIN_ID,
        account=account.address,
        public_key=KEYPAIR.public_key,
        proof=sent.proof_of_possession,
    )
    # Hybrid: the account's registered key signs the extension.
    assert len(body.extension_options) == 1


@respx.mock
def test_status_is_read_uncached():
    account, kwargs = _kwargs()
    # A cached "unproven" answer must not hide a proof that has landed since.
    _account(True, key=KEYPAIR.public_key, proven=False)
    assert fetch_pqc_status(REST, account.address)["possession_proven"] is False
    respx.get(url__regex=rf"{REST}/qorechain/pqc/v1/account/.*").mock(
        return_value=httpx.Response(
            200,
            json={
                "found": True,
                "account": {
                    "public_key": base64.b64encode(KEYPAIR.public_key).decode(),
                    "possession_proven": True,
                },
            },
        )
    )
    route = _broadcast()
    assert ensure_pqc_possession_proven(**kwargs) == {"already_proven": True}
    assert route.call_count == 0


@respx.mock
def test_other_key_is_a_mismatch_and_sends_nothing():
    _, kwargs = _kwargs()
    _account(True, key=generate_pqc_keypair().public_key, proven=False)
    _features(("pqc-possession-proof", True))
    route = _broadcast()
    with pytest.raises(PqcKeyMismatchError):
        ensure_pqc_possession_proven(**kwargs)
    assert route.call_count == 0


@respx.mock
def test_not_registered_points_to_registration():
    _, kwargs = _kwargs()
    _account(False)
    route = _broadcast()
    with pytest.raises(ValueError, match="ensure_pqc_registered"):
        ensure_pqc_possession_proven(**kwargs)
    assert route.call_count == 0


@pytest.mark.parametrize(
    "features",
    [
        [("pqc-possession-proof", False)],
        [("pqc-possession-flag", True)],
    ],
)
@respx.mock
def test_feature_off_or_unlisted_sends_nothing(features):
    _, kwargs = _kwargs()
    _account(True, key=KEYPAIR.public_key, proven=False)
    _features(*features)
    route = _broadcast()
    with pytest.raises(RuntimeError, match="does not take MsgProvePQCKeyPossession yet"):
        ensure_pqc_possession_proven(**kwargs)
    assert route.call_count == 0


@respx.mock
def test_feature_lookup_failure_sends_nothing():
    _, kwargs = _kwargs()
    _account(True, key=KEYPAIR.public_key, proven=False)
    respx.get(f"{REST}/qorechain/pqc/v1/protocol_features").mock(
        return_value=httpx.Response(503)
    )
    route = _broadcast()
    with pytest.raises(RuntimeError):
        ensure_pqc_possession_proven(**kwargs)
    assert route.call_count == 0


@respx.mock
def test_unreadable_status_is_an_error():
    _, kwargs = _kwargs()
    clear_pqc_status_cache()
    respx.get(url__regex=rf"{REST}/qorechain/pqc/v1/account/.*").mock(
        return_value=httpx.Response(500)
    )
    route = _broadcast()
    with pytest.raises(RuntimeError):
        ensure_pqc_possession_proven(**kwargs)
    assert route.call_count == 0


@respx.mock
def test_check_tx_refusal_raises():
    _, kwargs = _kwargs()
    _account(True, key=KEYPAIR.public_key, proven=False)
    _features(("pqc-possession-proof", True), ("pqc-sign-bytes-v2", True))
    respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(
            200,
            json={
                "tx_response": {
                    "code": 231,
                    "codespace": "pqc",
                    "raw_log": "PQC proof of possession does not verify",
                    "txhash": "AA",
                }
            },
        )
    )
    with pytest.raises(QoreTxError):
        ensure_pqc_possession_proven(**kwargs)
