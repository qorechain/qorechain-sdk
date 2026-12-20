"""Refusals at simulate and at CheckTx are raised as typed, decoded errors."""

from __future__ import annotations

import httpx
import pytest
import respx

from qorsdk import (
    BroadcastRefusedError,
    QoreTxError,
    SimulationRefusedError,
    broadcast,
    decode_refusal_text,
    raise_if_check_tx_refused,
    simulate_gas_used,
)
from qorsdk.tx import BuiltTx

REST = "http://rest.test"


def _built() -> BuiltTx:
    from cosmpy.protos.cosmos.tx.v1beta1.tx_pb2 import TxRaw

    raw = TxRaw(body_bytes=b"\x0a\x00", auth_info_bytes=b"", signatures=[b"s"])
    return BuiltTx(tx_raw=raw, tx_raw_bytes=raw.SerializeToString(), auth_info_bytes=b"")


@pytest.mark.parametrize(
    "text, codespace, code, kind",
    [
        (
            "failed to execute message; message index: 0: proof missing: codespace: pqc code: 231",
            "pqc",
            231,
            "pqc_proof_of_possession_invalid",
        ),
        (
            '... "codespace":"stakingtier","code":12 ...',
            "stakingtier",
            12,
            "stakingtier_nothing_to_claim",
        ),
        (
            "Query failed with (6): rpc error: code = Unknown desc = insufficient funds: "
            "spendable balance 0uqor is smaller than 5000uqor",
            "sdk",
            5,
            "insufficient_funds",
        ),
        ("Query failed with (6): something new", "sdk", 6, "unknown_request"),
        (
            "codespace=pqc code=7 PQC account already registered",
            "pqc",
            7,
            "pqc_key_already_registered",
        ),
        ("the key of qor1x is already proven", "pqc", 231, "pqc_possession_already_proven"),
        (
            "Query failed with (6): rpc error: code = Unknown desc = dilithium pubkey required "
            "for hybrid or pqc_only key type: invalid PQC key length [cosmos/x/pqc] With gas "
            "wanted: '0' and gas used: '1159': unknown request",
            "pqc",
            3,
            "pqc_key_invalid_length",
        ),
    ],
)
def test_decode_refusal_text(text: str, codespace: str, code: int, kind: str) -> None:
    d = decode_refusal_text(text)
    assert d is not None
    assert (d.codespace, d.code, d.kind) == (codespace, code, kind)


def test_unknown_text_is_none() -> None:
    assert decode_refusal_text("connection reset by peer") is None
    assert decode_refusal_text("") is None


@respx.mock
def test_simulate_codespace_code_text_is_typed() -> None:
    respx.post(f"{REST}/cosmos/tx/v1beta1/simulate").mock(
        return_value=httpx.Response(
            400,
            json={
                "code": 2,
                "message": "failed to execute message; message index: 0: "
                "PQC proof of possession is required: codespace: pqc code: 231",
                "details": [],
            },
        )
    )
    with pytest.raises(SimulationRefusedError) as e:
        simulate_gas_used(REST, _built())
    assert (e.value.codespace, e.value.code) == ("pqc", 231)
    assert e.value.kind == "pqc_proof_of_possession_invalid"
    assert isinstance(e.value, QoreTxError) and isinstance(e.value, httpx.HTTPStatusError)


@respx.mock
def test_simulate_query_failed_text_is_typed() -> None:
    respx.post(f"{REST}/cosmos/tx/v1beta1/simulate").mock(
        return_value=httpx.Response(
            500,
            text="Query failed with (6): failed to execute message; message index: 0: "
            "the key of qor1x is already proven",
        )
    )
    with pytest.raises(SimulationRefusedError) as e:
        simulate_gas_used(REST, _built())
    assert e.value.kind == "pqc_possession_already_proven"


@respx.mock
def test_broadcast_http_refusal_is_typed() -> None:
    respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(
            400, json={"code": 3, "message": "tx parse error: codespace: sdk code: 2"}
        )
    )
    with pytest.raises(BroadcastRefusedError) as e:
        broadcast(REST, b"\x0a\x00", skip_feature_check=True)
    assert (e.value.codespace, e.value.code, e.value.kind) == ("sdk", 2, "tx_decode_error")
    assert isinstance(e.value, httpx.HTTPStatusError)


@respx.mock
def test_broadcast_plain_http_error_stays_plain() -> None:
    respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(502, text="bad gateway")
    )
    with pytest.raises(httpx.HTTPStatusError) as e:
        broadcast(REST, b"\x0a\x00", skip_feature_check=True)
    assert not isinstance(e.value, BroadcastRefusedError)


REFUSED = {
    "tx_response": {
        "code": 231,
        "codespace": "pqc",
        "raw_log": "PQC proof of possession does not verify",
        "txhash": "AB",
    }
}


@respx.mock
def test_broadcast_check_tx_refusal_on_request() -> None:
    respx.post(f"{REST}/cosmos/tx/v1beta1/txs").mock(return_value=httpx.Response(200, json=REFUSED))
    # Default: the answer is returned, as before.
    assert broadcast(REST, b"\x0a\x00", skip_feature_check=True) == REFUSED
    with pytest.raises(QoreTxError) as e:
        broadcast(REST, b"\x0a\x00", skip_feature_check=True, raise_on_refusal=True)
    assert (e.value.codespace, e.value.code, e.value.tx_hash) == ("pqc", 231, "AB")
    assert e.value.kind == "pqc_proof_of_possession_invalid"


def test_raise_if_check_tx_refused() -> None:
    raise_if_check_tx_refused({"tx_response": {"code": 0, "txhash": "AB"}})
    raise_if_check_tx_refused({"tx_response": {"code": 19, "txhash": "AB"}})  # in the mempool
    with pytest.raises(QoreTxError) as e:
        raise_if_check_tx_refused(REFUSED)
    assert e.value.kind == "pqc_proof_of_possession_invalid"
    with pytest.raises(QoreTxError) as e:
        raise_if_check_tx_refused({"tx_response": {"code": "x", "txhash": "AB"}})
    assert e.value.kind == "unreadable_code"
