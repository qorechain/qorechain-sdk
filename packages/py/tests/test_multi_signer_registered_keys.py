"""The multi-signer builders compare each signer's key with its registered key."""

from __future__ import annotations

import base64

import httpx
import pytest
import respx
from cosmpy.protos.cosmos.bank.v1beta1.tx_pb2 import MsgSend

from qorsdk import derive_native_account, generate_pqc_keypair
from qorsdk.multi_signer import (
    HybridSigner,
    MultiSignerHybridError,
    MultiSignerRegisteredKey,
    build_multi_signer_hybrid_tx,
    check_multi_signer_registered_keys,
)
from qorsdk.tx import MSG_SEND_TYPE_URL

# Public test mnemonic only - never a real one.
TEST_MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about"
)
CHAIN_ID = "qorechain-diana"
FEE = {"amount": [{"denom": "uqor", "amount": "5000"}], "gas": "400000"}
REST = "https://lcd.test"
ROUTE = rf"{REST}/qorechain/pqc/v1/account/(?P<address>[^/?]+)$"


@pytest.fixture(scope="module")
def accounts():
    return [derive_native_account(TEST_MNEMONIC, i) for i in range(3)]


@pytest.fixture(scope="module")
def keys():
    return [generate_pqc_keypair(), generate_pqc_keypair()]


def _mock_registered(registered: dict[str, bytes | None]) -> respx.Route:
    def side_effect(request: httpx.Request, address: str) -> httpx.Response:
        key = registered.get(address)
        if key is None:
            return httpx.Response(200, json={"found": False, "account": None})
        return httpx.Response(
            200, json={"found": True, "account": {"public_key": base64.b64encode(key).decode()}}
        )

    return respx.get(url__regex=ROUTE).mock(side_effect=side_effect)


def _msg(account):
    return {
        "type_url": MSG_SEND_TYPE_URL,
        "value": MsgSend(
            from_address=account.address,
            to_address=account.address,
            amount=[{"denom": "uqor", "amount": "1"}],
        ),
    }


def _signers(accounts, keypairs):
    return [
        HybridSigner(account=a, account_number=i, sequence=i, pqc_keypair=k)
        for i, (a, k) in enumerate(zip(accounts, keypairs, strict=True))
    ]


def _build(accounts, keypairs, registered, **kw):
    route = _mock_registered(
        {
            a.address: (r.public_key if r is not None else None)
            for a, r in zip(accounts, registered, strict=True)
        }
    )
    built = build_multi_signer_hybrid_tx(
        signers=_signers(accounts, keypairs),
        messages=[_msg(a) for a in accounts],
        fee=FEE,
        chain_id=CHAIN_ID,
        sign_bytes_version="v2",
        rest_url=REST + "/",
        **kw,
    )
    return built, route


@respx.mock
def test_matching_registered_keys_pass(accounts, keys):
    k0, k1 = keys
    built, route = _build(accounts, [k0, k1, k0], [k0, k1, k0])
    assert len(built.pqc_signatures) == 2
    assert route.call_count == 3


@respx.mock
def test_keyless_signer_with_nothing_registered_passes(accounts, keys):
    k0, _ = keys
    built, _ = _build(accounts[:2], [k0, None], [k0, None], allow_keyless_signers=True)
    assert len(built.pqc_signatures) == 1


@respx.mock
def test_supplied_key_differs_from_registered(accounts, keys):
    k0, k1 = keys
    with pytest.raises(MultiSignerHybridError, match="differs from the key registered") as e:
        _build(accounts[:2], [k0, k1], [k0, k0])
    assert accounts[1].address in str(e.value)


@respx.mock
def test_supplied_key_with_nothing_registered(accounts, keys):
    k0, k1 = keys
    with pytest.raises(MultiSignerHybridError, match="has no registered post-quantum key") as e:
        _build(accounts[:2], [k0, k1], [k0, None])
    assert accounts[1].address in str(e.value)


@respx.mock
def test_no_supplied_key_but_one_registered(accounts, keys):
    k0, k1 = keys
    with pytest.raises(MultiSignerHybridError, match="has a registered post-quantum key") as e:
        _build(accounts[:2], [k0, None], [k0, k1], allow_keyless_signers=True)
    assert accounts[1].address in str(e.value)


@respx.mock
def test_check_can_be_skipped(accounts, keys):
    k0, k1 = keys
    built, route = _build(accounts[:2], [k0, k1], [k0, k0], check_registered_keys=False)
    assert len(built.pqc_signatures) == 2
    assert route.call_count == 0


@respx.mock
def test_distributed_check(accounts, keys):
    k0, k1 = keys
    _mock_registered({accounts[0].address: k0.public_key, accounts[1].address: k1.public_key})
    ok = [
        MultiSignerRegisteredKey(accounts[0].address, k0.public_key),
        MultiSignerRegisteredKey(accounts[1].address, k1.public_key),
    ]
    check_multi_signer_registered_keys(REST, ok)
    with pytest.raises(MultiSignerHybridError, match="differs"):
        check_multi_signer_registered_keys(
            REST, [ok[0], MultiSignerRegisteredKey(accounts[1].address, k0.public_key)]
        )


@respx.mock
def test_unreadable_registration_is_an_error(accounts, keys):
    respx.get(url__regex=ROUTE).mock(return_value=httpx.Response(500, json={}))
    expected = f"cannot read the registered post-quantum key of {accounts[0].address}"
    with pytest.raises(RuntimeError, match=expected):
        check_multi_signer_registered_keys(
            REST, [MultiSignerRegisteredKey(accounts[0].address, keys[0].public_key)]
        )
