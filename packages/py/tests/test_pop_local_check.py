"""Proofs of possession are checked locally before anything is sent.

A proof that does not verify under the key being registered, over exactly the
proof-of-possession bytes for this chain and this account, would be refused in
the block after the fee is charged. The SDK refuses it first.
"""

from __future__ import annotations

import struct

import pytest
import respx
from test_pqc_inclusion import (
    ACCOUNT,
    CHAIN_ID,
    KEYPAIR,
    _checktx_ok,
    _delivered,
    _node,
    _register,
)

from qorsdk import (
    PqcKeypair,
    ProofOfPossessionMismatchError,
    assert_proof_of_possession,
    build_prove_pqc_key_possession_msg,
    build_register_pqc_key,
    pqc_sign,
    sign_proof_of_possession,
)

OTHER = "qor1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"


def _multisig_member_bytes(chain_id: str, account: str, public_key: bytes) -> bytes:
    """The bytes a multisig member key signs: another domain than the proof of possession."""
    return (
        f"qorechain-pqc-multisig-pop-v1|{chain_id}|".encode()
        + struct.pack(">I", 1)
        + f"|{account}|".encode()
        + public_key
    )


def _valid() -> bytes:
    return sign_proof_of_possession(chain_id=CHAIN_ID, account=ACCOUNT.address, keypair=KEYPAIR)


@respx.mock
def test_valid_proof_passes_and_is_sent():
    assert_proof_of_possession(
        chain_id=CHAIN_ID, account=ACCOUNT.address, public_key=KEYPAIR.public_key, proof=_valid()
    )
    _node(found=False)
    sent = _checktx_ok("AA")
    _delivered("AA", 0)
    assert _register(proof_of_possession=_valid())["tx_hash"] == "AA"
    assert sent.call_count == 1


def _refused(proof: bytes) -> None:
    _node(found=False)
    sent = _checktx_ok("AA")
    _delivered("AA", 0)
    with pytest.raises(ProofOfPossessionMismatchError) as info:
        _register(proof_of_possession=proof)
    assert info.value.kind == "pqc_proof_of_possession_mismatch"
    assert "not for this account, key and message" in str(info.value)
    assert sent.call_count == 0


@respx.mock
def test_proof_for_another_account_is_refused_and_nothing_is_sent():
    _refused(sign_proof_of_possession(chain_id=CHAIN_ID, account=OTHER, keypair=KEYPAIR))


@respx.mock
def test_proof_over_multisig_member_bytes_is_refused():
    _refused(
        pqc_sign(
            KEYPAIR.secret_key,
            _multisig_member_bytes(CHAIN_ID, ACCOUNT.address, KEYPAIR.public_key),
        )
    )


@respx.mock
def test_corrupted_proof_is_refused():
    proof = bytearray(_valid())
    proof[10] ^= 0xFF
    _refused(bytes(proof))


def test_register_builder_refuses_a_foreign_proof_when_the_chain_is_given():
    with pytest.raises(ProofOfPossessionMismatchError):
        build_register_pqc_key(
            sender=ACCOUNT.address,
            dilithium_pubkey=KEYPAIR.public_key,
            ecdsa_pubkey=ACCOUNT.public_key,
            proof_of_possession=sign_proof_of_possession(
                chain_id=CHAIN_ID, account=OTHER, keypair=KEYPAIR
            ),
            chain_id=CHAIN_ID,
        )


def test_prove_builder_refuses_a_mismatched_keypair():
    from qorsdk import generate_pqc_keypair

    other = generate_pqc_keypair()
    with pytest.raises(ProofOfPossessionMismatchError):
        build_prove_pqc_key_possession_msg(
            ACCOUNT.address,
            pqc_keypair=PqcKeypair(public_key=KEYPAIR.public_key, secret_key=other.secret_key),
            chain_id=CHAIN_ID,
        )


def test_register_builder_needs_the_chain_id_with_a_proof():
    proof = _valid()
    with pytest.raises(ValueError, match="chain_id"):
        build_register_pqc_key(
            sender=ACCOUNT.address,
            dilithium_pubkey=KEYPAIR.public_key,
            ecdsa_pubkey=ACCOUNT.public_key,
            proof_of_possession=proof,
        )
    # Without a proof no chain id is needed (a network below proofs).
    plain = build_register_pqc_key(
        sender=ACCOUNT.address, dilithium_pubkey=KEYPAIR.public_key, ecdsa_pubkey=ACCOUNT.public_key
    )
    assert plain.value.proof_of_possession == b""
