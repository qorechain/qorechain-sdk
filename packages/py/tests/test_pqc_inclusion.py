"""The ensure helpers wait for the block, not only for CheckTx.

A registration or a proof can pass CheckTx and still be refused inside the
block (for example pqc 231, with the fee charged). The helpers poll the tx by
hash until it is found and raise the decoded refusal when its code is not 0.
"""

from __future__ import annotations

import base64

import httpx
import pytest
import respx

from qorsdk import (
    QoreTxError,
    clear_pqc_status_cache,
    clear_upgrade_cache,
    derive_native_account,
    ensure_pqc_possession_proven,
    ensure_pqc_registered,
    generate_pqc_keypair,
)

TEST_MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about"
)
CHAIN_ID = "qorechain-diana"
REST = "http://localhost:1317"
FEE = {"amount": [{"denom": "uqor", "amount": "5000"}], "gas": "300000"}
ACCOUNT = derive_native_account(TEST_MNEMONIC)
KEYPAIR = generate_pqc_keypair()
TX_URL = rf"{REST}/cosmos/tx/v1beta1/txs/[^/]+$"


def _node(*, found: bool, key: bytes | None = None, proven: bool | None = None) -> None:
    clear_pqc_status_cache()
    clear_upgrade_cache()
    body: dict = {"found": found}
    if found:
        acct: dict = {"public_key": base64.b64encode(key or b"").decode(), "algorithm_id": 1}
        if proven is not None:
            acct["possession_proven"] = proven
        body["account"] = acct
    respx.get(url__regex=rf"{REST}/qorechain/pqc/v1/account/.*").mock(
        return_value=httpx.Response(200, json=body)
    )
    respx.get(f"{REST}/qorechain/pqc/v1/protocol_features").mock(
        return_value=httpx.Response(
            200,
            json={
                "features": [
                    {"name": n, "enabled": True, "known": True, "staged": False}
                    for n in ("pqc-possession-flag", "pqc-possession-proof", "pqc-sign-bytes-v2")
                ],
                "height": "100",
            },
        )
    )


def _checktx_ok(tx_hash: str) -> respx.Route:
    return respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(200, json={"tx_response": {"code": 0, "txhash": tx_hash}})
    )


def _delivered(tx_hash: str, code: int, codespace: str = "", raw_log: str = "") -> respx.Route:
    return respx.get(url__regex=TX_URL).mock(
        return_value=httpx.Response(
            200,
            json={
                "tx_response": {
                    "txhash": tx_hash,
                    "height": "12",
                    "code": code,
                    "codespace": codespace,
                    "raw_log": raw_log,
                }
            },
        )
    )


def _register(**overrides):
    kwargs = dict(
        account=ACCOUNT,
        pqc_keypair=KEYPAIR,
        chain_id=CHAIN_ID,
        account_number=4,
        rest_url=REST,
        fee=FEE,
        sequence=2,
        wait_timeout=1.0,
        wait_poll_interval=0.01,
    )
    kwargs.update(overrides)
    return ensure_pqc_registered(**kwargs)


def _prove(**overrides):
    kwargs = dict(
        account=ACCOUNT,
        pqc_keypair=KEYPAIR,
        chain_id=CHAIN_ID,
        account_number=4,
        rest_url=REST,
        fee=FEE,
        sequence=2,
        sign_bytes_version="v2",
        wait_timeout=1.0,
        wait_poll_interval=0.01,
    )
    kwargs.update(overrides)
    return ensure_pqc_possession_proven(**kwargs)


@respx.mock
def test_registration_refused_in_the_block_raises_the_decoded_error():
    _node(found=False)
    _checktx_ok("REG231")
    tx = _delivered("REG231", 231, "pqc", "PQC proof of possession does not verify")
    with pytest.raises(QoreTxError) as info:
        _register()
    assert info.value.code == 231
    assert info.value.codespace == "pqc"
    assert info.value.kind == "pqc_proof_of_possession_invalid"
    assert info.value.tx_hash == "REG231"
    assert tx.call_count >= 1


@respx.mock
def test_registration_included_with_code_zero_returns_the_hash():
    _node(found=False)
    _checktx_ok("REG0")
    tx = _delivered("REG0", 0)
    assert _register() == {"already_registered": False, "tx_hash": "REG0"}
    assert tx.call_count == 1


@respx.mock
def test_registration_polls_until_the_tx_is_found():
    _node(found=False)
    _checktx_ok("LATE")
    answers = iter(
        [
            httpx.Response(404, json={"code": 5, "message": "tx not found"}),
            httpx.Response(404, json={"code": 5, "message": "tx not found"}),
            httpx.Response(200, json={"tx_response": {"txhash": "LATE", "height": "9", "code": 0}}),
        ]
    )
    tx = respx.get(url__regex=TX_URL).mock(side_effect=lambda _req: next(answers))
    assert _register()["tx_hash"] == "LATE"
    assert tx.call_count == 3


@respx.mock
def test_registration_never_included_times_out():
    _node(found=False)
    _checktx_ok("GONE")
    respx.get(url__regex=TX_URL).mock(
        return_value=httpx.Response(404, json={"code": 5, "message": "tx not found"})
    )
    with pytest.raises(TimeoutError):
        _register(wait_timeout=0.05)


@respx.mock
def test_already_registered_in_the_block_still_counts_as_registered():
    _node(found=False)
    _checktx_ok("SEVEN")
    _delivered("SEVEN", 7, "pqc", "PQC account already registered")
    # The re-read still says "not found" here: registered, not verified as ours.
    assert _register() == {"already_registered": True, "key_verified": False}


@respx.mock
def test_possession_proof_refused_in_the_block_raises_the_decoded_error():
    _node(found=True, key=KEYPAIR.public_key, proven=False)
    _checktx_ok("PROVE231")
    _delivered("PROVE231", 231, "pqc", "PQC proof of possession does not verify")
    with pytest.raises(QoreTxError) as info:
        _prove()
    assert info.value.code == 231
    assert info.value.tx_hash == "PROVE231"


@respx.mock
def test_possession_proof_included_returns_the_hash():
    _node(found=True, key=KEYPAIR.public_key, proven=False)
    _checktx_ok("PROVE0")
    _delivered("PROVE0", 0)
    res = _prove()
    assert res["already_proven"] is False
    assert res["tx_hash"] == "PROVE0"


@respx.mock
def test_prove_rides_through_a_lost_broadcast_answer() -> None:
    # The POST gets no answer (an upgrade pause): the proof is not sent again,
    # its hash is polled until the block has it.
    _node(found=True, key=KEYPAIR.public_key, proven=False)
    post = respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(return_value=httpx.Response(503))
    seen: list[str] = []

    def lookup(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url).rsplit("/", 1)[1])
        if len(seen) < 3:
            return httpx.Response(502)
        return httpx.Response(
            200, json={"tx_response": {"txhash": seen[-1], "height": "12", "code": 0}}
        )

    respx.get(url__regex=TX_URL).mock(side_effect=lookup)
    out = _prove()
    assert post.call_count == 1
    assert out["tx_hash"] == seen[0] and len(seen[0]) == 64


@respx.mock
def test_register_already_in_mempool_polls() -> None:
    _node(found=False)
    respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(
            200,
            json={
                "tx_response": {"code": 19, "txhash": "AB" * 32, "raw_log": "tx already in mempool"}
            },
        )
    )
    _delivered("AB" * 32, 0)
    assert _register()["tx_hash"] == "AB" * 32


ALREADY_PROVEN = (
    "PQC proof of possession does not verify: the key of qor1abc is already proven"
)


@respx.mock
def test_prove_refused_at_checktx_as_already_proven_is_done() -> None:
    _node(found=True, key=KEYPAIR.public_key, proven=False)
    respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(
            200,
            json={"tx_response": {"code": 231, "codespace": "pqc", "raw_log": ALREADY_PROVEN}},
        )
    )
    assert _prove()["already_proven"] is True


@respx.mock
def test_prove_refused_in_block_as_already_proven_is_done() -> None:
    _node(found=True, key=KEYPAIR.public_key, proven=False)
    _checktx_ok("CD" * 32)
    _delivered("CD" * 32, 231, "pqc", ALREADY_PROVEN)
    assert _prove()["already_proven"] is True


@respx.mock
def test_proven_key_sends_nothing() -> None:
    _node(found=True, key=KEYPAIR.public_key, proven=True)
    post = respx.post(f"{REST}/cosmos/tx/v1beta1/txs")
    assert _prove() == {"already_proven": True}
    assert post.call_count == 0
