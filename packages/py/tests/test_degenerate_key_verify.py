"""Verifiers and key-rotation builders refuse a degenerate ML-DSA-87 key."""

from __future__ import annotations

import hashlib

import pytest

from qorsdk.authenticator import rotate_pqc_key_msg
from qorsdk.key_integrity import (
    is_degenerate_pqc_public_key,
    proof_of_possession_sign_bytes,
    verify_proof_of_possession,
)
from qorsdk.pqc import generate_pqc_keypair, pqc_sign, pqc_verify
from qorsdk.pqc_dx import build_migrate_pqc_key


def _forge_for_zero_key(message: bytes) -> tuple[bytes, bytes]:
    """A signature that satisfies the ML-DSA-87 equations for the all-zero key
    without a secret: with t1 = 0 and z = 0, w'1 = 0."""
    pk = bytes(2592)
    tr = hashlib.shake_256(pk).digest(64)
    mu = hashlib.shake_256(tr + b"\x00\x00" + message).digest(64)
    ctilde = hashlib.shake_256(mu + bytes(1024)).digest(64)
    return pk, ctilde + bytes([0, 0, 8, 0, 0x80]) * 896 + bytes(83)


def test_pqc_verify_refuses_degenerate_key() -> None:
    msg = b"degenerate key forgery"
    pk, sig = _forge_for_zero_key(msg)
    assert is_degenerate_pqc_public_key(pk)
    assert pqc_verify(pk, msg, sig) is False
    kp = generate_pqc_keypair()
    assert pqc_verify(kp.public_key, msg, pqc_sign(kp.secret_key, msg)) is True


def test_verify_proof_of_possession_refuses_degenerate_key() -> None:
    pk = bytes(2592)
    bz = proof_of_possession_sign_bytes(
        chain_id="qorechain-diana", account="qor1test", public_key=pk
    )
    _, proof = _forge_for_zero_key(bz)
    assert not verify_proof_of_possession(
        chain_id="qorechain-diana", account="qor1test", public_key=pk, proof=proof
    )


DEGENERATE = bytes([7]) * 32 + bytes(2560)


def test_rotate_and_migrate_builders_refuse_degenerate_new_key() -> None:
    with pytest.raises(ValueError, match="t1"):
        rotate_pqc_key_msg("qor1x", b"\x01" * 2592, DEGENERATE, b"\xaa", b"\xbb")
    with pytest.raises(ValueError, match="required"):
        rotate_pqc_key_msg("qor1x", b"\x01" * 2592, b"", b"\xaa", b"\xbb")
    with pytest.raises(ValueError, match="t1"):
        build_migrate_pqc_key(
            sender="qor1x",
            old_public_key=b"\x01" * 2592,
            new_public_key=DEGENERATE,
            new_algorithm_id=1,
            old_signature=b"\xaa",
            new_signature=b"\xbb",
        )
