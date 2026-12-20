"""Several hybrid signers with different post-quantum keys in one transaction."""

from __future__ import annotations

import hashlib

import pytest
from cosmpy.protos.cosmos.bank.v1beta1.tx_pb2 import MsgSend
from cosmpy.protos.cosmos.tx.v1beta1.tx_pb2 import AuthInfo, SignDoc, TxBody
from ecdsa import VerifyingKey
from ecdsa.curves import SECP256k1
from ecdsa.util import sigdecode_string

from qorsdk import (
    HYBRID_SIG_TYPE_URL,
    PqcKeypair,
    build_hybrid_tx,
    derive_native_account,
    generate_pqc_keypair,
    pqc_sign,
    pqc_verify,
)
from qorsdk.multi_signer import (
    HybridSigner,
    MultiSignerHybridError,
    PqcSingleHybridExtensionError,
    attach_multi_signer_hybrid_signatures,
    build_multi_signer_auth_info,
    build_multi_signer_hybrid_tx,
    multi_signer_hybrid_sign_bytes,
    sign_direct,
)
from qorsdk.proto.qorechain.pqc.v1.hybrid_pb2 import PQCHybridSignature
from qorsdk.signbytes import hybrid_sign_bytes
from qorsdk.tx import MSG_SEND_TYPE_URL

# Public test mnemonic only - never a real one.
TEST_MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about"
)
CHAIN_ID = "qorechain-diana"
FEE = {"amount": [{"denom": "uqor", "amount": "5000"}], "gas": "400000"}


@pytest.fixture(scope="module")
def accounts():
    return [derive_native_account(TEST_MNEMONIC, i) for i in range(3)]


@pytest.fixture(scope="module")
def keys():
    return [generate_pqc_keypair(), generate_pqc_keypair(), generate_pqc_keypair()]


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
        HybridSigner(account=a, account_number=10 + i, sequence=i, pqc_keypair=k)
        for i, (a, k) in enumerate(zip(accounts, keypairs, strict=True))
    ]


def _build(accounts, keypairs, **kw):
    return build_multi_signer_hybrid_tx(
        signers=_signers(accounts, keypairs),
        messages=[_msg(a) for a in accounts],
        fee=FEE,
        chain_id=CHAIN_ID,
        sign_bytes_version="v2",
        **kw,
    )


def _extensions(body_bytes):
    body = TxBody()
    body.ParseFromString(body_bytes)
    out = []
    for opt in body.extension_options:
        assert opt.type_url == HYBRID_SIG_TYPE_URL
        sig = PQCHybridSignature()
        sig.ParseFromString(opt.value)
        out.append(sig)
    return out


def _b0(body_bytes):
    body = TxBody()
    body.ParseFromString(body_bytes)
    del body.extension_options[:]
    return body.SerializeToString()


def _classical_ok(account, signature, body, auth, account_number):
    doc = SignDoc(
        body_bytes=body, auth_info_bytes=auth, chain_id=CHAIN_ID, account_number=account_number
    )
    vk = VerifyingKey.from_string(account.public_key, curve=SECP256k1, hashfunc=hashlib.sha256)
    return vk.verify(
        signature, doc.SerializeToString(), hashfunc=hashlib.sha256, sigdecode=sigdecode_string
    )


SINGLE = (
    "a transaction carries at most one post-quantum signature; send one transaction "
    "per post-quantum signer or use a post-quantum multisig account"
)


def test_two_signers_two_keys_refused(accounts, keys):
    # Chain v3.3.0: one hybrid signature extension per transaction.
    with pytest.raises(PqcSingleHybridExtensionError) as e:
        _build(accounts[:2], keys[:2])
    assert e.value.kind == "pqc_single_hybrid_extension"
    assert str(e.value) == SINGLE
    assert e.value.distinct_keys == 2
    assert isinstance(e.value, MultiSignerHybridError)
    with pytest.raises(PqcSingleHybridExtensionError):
        _build(accounts, [keys[1], keys[0], keys[1]])


def test_shared_key_takes_one_extension(accounts, keys):
    built = _build(accounts, [keys[1], keys[1], keys[1]])
    exts = _extensions(built.body_bytes)
    assert len(exts) == 1
    assert built.pqc_public_keys == (keys[1].public_key,)
    expected = hybrid_sign_bytes("v2", CHAIN_ID, _b0(built.body_bytes), built.auth_info_bytes)
    assert built.pqc_signed_message == expected
    assert pqc_verify(keys[1].public_key, expected, exts[0].pqc_signature)
    auth = AuthInfo()
    auth.ParseFromString(built.auth_info_bytes)
    assert [s.sequence for s in auth.signer_infos] == [0, 1, 2]
    assert len(built.tx_raw.signatures) == 3
    for i, a in enumerate(accounts):
        assert _classical_ok(
            a, built.tx_raw.signatures[i], built.body_bytes, built.auth_info_bytes, 10 + i
        )


def test_single_key_is_todays_single_signer_tx(accounts, keys):
    built = _build(accounts[:1], keys[:1])
    single = build_hybrid_tx(
        account=accounts[0],
        pqc_keypair=keys[0],
        messages=[_msg(accounts[0])],
        fee=FEE,
        chain_id=CHAIN_ID,
        account_number=10,
        sequence=0,
        sign_bytes_version="v2",
    )
    assert built.tx_raw_bytes == single.tx_raw_bytes


def test_keyless_signer_refused_by_default(accounts, keys):
    with pytest.raises(MultiSignerHybridError, match="no post-quantum key"):
        _build(accounts[:2], [keys[0], None])


def test_keyless_signer_allowed_for_optional_mode(accounts, keys):
    built = _build(accounts[:2], [keys[0], None], allow_keyless_signers=True)
    assert len(_extensions(built.body_bytes)) == 1
    assert len(built.tx_raw.signatures) == 2
    with pytest.raises(MultiSignerHybridError, match="no signer holds"):
        _build(accounts[:2], [None, None], allow_keyless_signers=True)


def test_keypair_mismatch_refused(accounts, keys):
    bad = PqcKeypair(public_key=keys[0].public_key, secret_key=keys[1].secret_key)
    with pytest.raises(MultiSignerHybridError, match="does not verify"):
        _build(accounts[:1], [bad])


def test_duplicate_classical_signer_refused(accounts, keys):
    with pytest.raises(MultiSignerHybridError, match="twice"):
        build_multi_signer_auth_info([(accounts[0].public_key, 0)] * 2, FEE)


def _request(accounts, pubkeys):
    body_msgs = TxBody()
    for a in accounts:
        m = _msg(a)
        body_msgs.messages.add(type_url=m["type_url"], value=m["value"].SerializeToString())
    body = body_msgs.SerializeToString()
    auth = build_multi_signer_auth_info(
        [(a.public_key, i) for i, a in enumerate(accounts)], FEE
    )
    return multi_signer_hybrid_sign_bytes(
        body_bytes=body,
        auth_info_bytes=auth,
        chain_id=CHAIN_ID,
        signer_pqc_public_keys=pubkeys,
        sign_bytes_version="v2",
    )


def test_distributed_flow_matches_one_shot(accounts, keys):
    k0 = keys[0].public_key
    req = _request(accounts, [k0, k0, k0])
    assert req.pqc_public_keys == (k0,)
    assert req.signer_key_index == (0, 0, 0)
    sig = pqc_sign(keys[0].secret_key, req.sign_bytes)
    body = attach_multi_signer_hybrid_signatures(req, [sig])
    classical = [
        sign_direct(
            a.private_key,
            body_bytes=body,
            auth_info_bytes=req.auth_info_bytes,
            chain_id=CHAIN_ID,
            account_number=10 + i,
        )
        for i, a in enumerate(accounts)
    ]
    built = _build(accounts, [keys[0], keys[0], keys[0]])
    assert body == built.body_bytes
    assert classical == list(built.tx_raw.signatures)
    # The bytes to sign ignore any hybrid extension already in the body.
    again = multi_signer_hybrid_sign_bytes(
        body_bytes=body,
        auth_info_bytes=req.auth_info_bytes,
        chain_id=CHAIN_ID,
        signer_pqc_public_keys=[k0, k0, k0],
        sign_bytes_version="v2",
    )
    assert again.sign_bytes == req.sign_bytes


def test_distributed_two_keys_refused(accounts, keys):
    with pytest.raises(PqcSingleHybridExtensionError, match="at most one post-quantum signature"):
        _request(accounts, [keys[0].public_key, keys[1].public_key, keys[0].public_key])
    # A request assembled by hand with two keys is refused at attach time too.
    req = _request(accounts[:1], [keys[0].public_key])
    by_hand = type(req)(
        sign_bytes=req.sign_bytes,
        sign_bytes_version=req.sign_bytes_version,
        body_without_pqc_ext=req.body_without_pqc_ext,
        auth_info_bytes=req.auth_info_bytes,
        pqc_public_keys=(keys[0].public_key, keys[1].public_key),
        signer_key_index=(0, 1),
    )
    sigs = [pqc_sign(k.secret_key, req.sign_bytes) for k in keys[:2]]
    with pytest.raises(PqcSingleHybridExtensionError):
        attach_multi_signer_hybrid_signatures(by_hand, sigs)


@pytest.mark.parametrize("case", ["missing", "extra", "duplicate", "foreign"])
def test_attach_refuses_wrong_signatures(accounts, keys, case):
    k0 = keys[0].public_key
    req = _request(accounts[:2], [k0, k0])
    s0, s1, s2 = (pqc_sign(k.secret_key, req.sign_bytes) for k in keys)
    sigs = {
        "missing": [],
        "extra": [s0, s1],
        "duplicate": [s0, s0],
        "foreign": [s2],
    }[case]
    with pytest.raises(MultiSignerHybridError):
        attach_multi_signer_hybrid_signatures(req, sigs)


def test_attach_refuses_signature_over_other_bytes(accounts, keys):
    req = _request(accounts[:1], [keys[0].public_key])
    sigs = [pqc_sign(keys[0].secret_key, req.sign_bytes + b"x")]
    with pytest.raises(MultiSignerHybridError, match="does not verify"):
        attach_multi_signer_hybrid_signatures(req, sigs)


def test_weak_or_malformed_key_refused(accounts, keys):
    weak = keys[1].public_key[:32] + bytes(len(keys[1].public_key) - 32)
    with pytest.raises(MultiSignerHybridError, match="all zero"):
        _request(accounts[:2], [keys[0].public_key, weak])
    with pytest.raises(MultiSignerHybridError, match="2592"):
        _request(accounts[:2], [keys[0].public_key, b"\x01" * 10])
