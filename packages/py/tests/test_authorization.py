"""The readable authorization against the chain's vectors, and the network's choice."""

from __future__ import annotations

import json
from pathlib import Path

import httpx
import pytest
import respx

from qorsdk import (
    AuthorizationFormError,
    RestClient,
    authorization_is_readable,
    cosmos_authorization_text,
    evm_authorization_text,
    format_wei_as_qor,
)

VECTORS = json.loads((Path(__file__).parent / "fixtures/readable-authorization.json").read_text())
TO = "0x00000000000000000000000000000000000000aa"
REST = "http://localhost:1317"
URL = f"{REST}/qorechain/pqc/v1/protocol_features"


def test_texts_match_the_chain_vectors():
    checked = 0
    for v in VECTORS:
        c, a, d = v["chain"], v["account"], bytes.fromhex(v["digest"][2:])
        evm = {
            "evm call": (TO, "1500000000000000000", bytes.fromhex("a9059cbb0102"), 50000, 2),
            "evm call, no value or data": (TO, "", b"", 21000, 0),
            "evm deploy": ("", "0", b"\x60\x80", 3_000_000, 1),
        }
        if v["name"] == "cosmos send":
            got = cosmos_authorization_text(c, a, "qor1recipient", "1500000uqor", 4, d)
        elif v["name"] in evm:
            got = evm_authorization_text(c, a, *evm[v["name"]], d)
        else:
            continue
        assert got == v["text"], (c, v["name"])
        checked += 1
    assert checked == 8


def test_wei_amounts():
    assert format_wei_as_qor("1") == "0.000000000000000001 QOR (1 wei)"
    assert format_wei_as_qor("0010000000000000000000") == "10 QOR (10000000000000000000 wei)"
    for bad in ("-1", "0x1", "1_0", "1.5"):
        with pytest.raises(ValueError):
            format_wei_as_qor(bad)


@respx.mock
def test_the_network_decides():
    route = respx.get(URL).mock(
        return_value=httpx.Response(
            200,
            json={
                "features": [
                    {"name": "aa-eth-sign-typed", "enabled": True},
                    {"name": "aa-ed25519-sign-readable", "enabled": False},
                ],
                "height": "1",
            },
        )
    )
    rest = RestClient(REST)
    assert authorization_is_readable(rest, "secp256k1", bytes(20)) is True
    assert authorization_is_readable(rest, "ed25519", bytes(32)) is False
    assert authorization_is_readable(rest, "secp256k1", bytes(33)) is False
    with pytest.raises(ValueError):
        authorization_is_readable(rest, "secp256k1", bytes(5))
    route.mock(return_value=httpx.Response(200, json={"features": [], "height": "1"}))
    assert authorization_is_readable(rest, "secp256k1", bytes(20)) is False
    route.mock(return_value=httpx.Response(503))
    with pytest.raises(AuthorizationFormError):
        authorization_is_readable(rest, "secp256k1", bytes(20))
