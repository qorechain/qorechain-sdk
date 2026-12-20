"""EIP-712 form of the readable linked-key authorization, against the chain's vectors."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from qorsdk import (
    AUTHORIZATION_TYPED_PRIMARY_TYPE,
    authorization_text,
    authorization_typed_data,
    authorization_typed_data_hash,
    cosmos_authorization_typed_data,
    eip191_hash,
    evm_authorization_typed_data,
    typed_data_hash,
)

VECTORS = json.loads(
    (Path(__file__).parent / "fixtures/readable-authorization-typed.json").read_text()
)
TO = "0x00000000000000000000000000000000000000aa"
EVM = {
    "evm call": (TO, "1500000000000000000", bytes.fromhex("a9059cbb0102"), 50000, 2),
    "evm call, no value or data": (TO, "", b"", 21000, 0),
    "evm deploy": ("", "0", b"\x60\x80", 3_000_000, 1),
}


@pytest.mark.parametrize("v", VECTORS, ids=lambda v: f"{v['chain']}:{v['name']}")
def test_generic_against_vectors(v: dict) -> None:
    digest = bytes.fromhex(v["digest"][2:])
    args = (v["action"], v["chain"], v["account"], v["details"], digest)
    assert authorization_text(*args) == v["text"]
    assert authorization_text(*args).encode().hex() == v["text_hex"]
    assert "0x" + eip191_hash(v["text"].encode()).hex() == v["personal_sign_hash"]
    assert "0x" + authorization_typed_data_hash(*args).hex() == v["typed_data_hash"]
    typed = authorization_typed_data(*args)
    assert "0x" + typed_data_hash(typed).hex() == v["typed_data_hash"]


@pytest.mark.parametrize("v", VECTORS, ids=lambda v: f"{v['chain']}:{v['name']}")
def test_per_lane_builders(v: dict) -> None:
    c, a, d = v["chain"], v["account"], bytes.fromhex(v["digest"][2:])
    if v["name"] == "cosmos send":
        typed = cosmos_authorization_typed_data(c, a, "qor1recipient", "1500000uqor", 4, d)
    elif v["name"] in EVM:
        typed = evm_authorization_typed_data(c, a, *EVM[v["name"]], d)
    else:
        pytest.skip("no per-lane builder for the SVM lane")
    assert typed["message"]["details"] == v["details"]
    assert "0x" + typed_data_hash(typed).hex() == v["typed_data_hash"]


def test_typed_data_shape_for_eth_sign_typed_data_v4() -> None:
    d = bytes(range(32))
    typed = cosmos_authorization_typed_data("qorechain-vladi", "qor1a", "qor1b", "1uqor", 0, d)
    assert typed == {
        "types": {
            "EIP712Domain": [
                {"name": "name", "type": "string"},
                {"name": "version", "type": "string"},
            ],
            "QoreChainAuthorization": [
                {"name": "action", "type": "string"},
                {"name": "chain", "type": "string"},
                {"name": "account", "type": "string"},
                {"name": "details", "type": "string"},
                {"name": "digest", "type": "bytes32"},
            ],
        },
        "primaryType": AUTHORIZATION_TYPED_PRIMARY_TYPE,
        "domain": {"name": "QoreChain", "version": "1"},
        "message": {
            "action": "send",
            "chain": "qorechain-vladi",
            "account": "qor1a",
            "details": "to: qor1b\namount: 1uqor\nnonce: 0",
            "digest": "0x" + d.hex(),
        },
    }
    json.dumps(typed)  # JSON-ready


def test_digest_must_be_32_bytes() -> None:
    with pytest.raises(ValueError):
        authorization_typed_data_hash("send", "c", "a", "", b"\x00" * 31)
    with pytest.raises(ValueError):
        typed_data_hash({"domain": {}, "message": {"digest": "0x00"}})
