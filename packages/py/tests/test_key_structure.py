"""Key structure rule version 2: the SDK's verdicts equal the shared vectors."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

import pytest

from qorsdk.authenticator import rotate_pqc_key_msg
from qorsdk.kem import validate_kem_public_key
from qorsdk.key_integrity import validate_registered_pqc_key, verify_proof_of_possession
from qorsdk.key_structure import (
    KEY_STRUCTURE_PROBE_MESSAGE,
    WEAK_KEY_STRUCTURE_MESSAGE,
    has_weak_key_structure,
    has_weak_key_structure_v1,
    structure_probe_signature_ml_dsa_87,
    structure_probe_verifies_ml_dsa_87,
)
from qorsdk.pqc import generate_pqc_keypair, pqc_verify

_DATA = json.loads(
    (Path(__file__).parent / "fixtures" / "key-structure-v2-vectors.json").read_text()
)
VECTORS = _DATA["vectors"]


def _by_name(name: str) -> bytes:
    return bytes.fromhex(next(v for v in VECTORS if v["Name"] == name)["PublicKey"])


def test_probe_message_matches_fixture() -> None:
    assert KEY_STRUCTURE_PROBE_MESSAGE == _DATA["probeMessage"].encode()


@pytest.mark.parametrize("vec", VECTORS, ids=[v["Name"] for v in VECTORS])
def test_vector(vec: dict) -> None:  # type: ignore[type-arg]
    pk = bytes.fromhex(vec["PublicKey"])
    alg = vec["AlgorithmID"]
    assert has_weak_key_structure(alg, pk) is vec["WeakV2"]
    assert has_weak_key_structure_v1(alg, pk) is vec["WeakV1"]
    if vec["Algorithm"] == "ML-DSA-87":
        sig = structure_probe_signature_ml_dsa_87(pk, KEY_STRUCTURE_PROBE_MESSAGE)
        assert len(sig) == 4627
        assert hashlib.sha256(sig).hexdigest() == vec["ProbeSignatureSha256"]
        assert structure_probe_verifies_ml_dsa_87(pk) is vec["ProbeVerifies"]


def test_other_sizes_and_algorithms_are_not_judged() -> None:
    assert not has_weak_key_structure(1, bytes(100))
    assert not has_weak_key_structure(9, bytes(2592))
    assert not structure_probe_verifies_ml_dsa_87(bytes(100))


def test_registration_builders_refuse_a_weak_shape() -> None:
    weak = _by_name("mldsa87 all 512")
    with pytest.raises(ValueError, match="honest key generation"):
        validate_registered_pqc_key(None, weak)
    with pytest.raises(ValueError, match="honest key generation"):
        rotate_pqc_key_msg("qor1x", b"\x01" * 2592, weak, b"\xaa", b"\xbb")
    validate_registered_pqc_key(None, generate_pqc_keypair().public_key)


def test_verifiers_refuse_a_key_the_probe_verifies_for() -> None:
    weak = _by_name("mldsa87 all 512")
    sig = structure_probe_signature_ml_dsa_87(weak, KEY_STRUCTURE_PROBE_MESSAGE)
    assert pqc_verify(weak, KEY_STRUCTURE_PROBE_MESSAGE, sig) is False
    msg = b"any message"
    assert pqc_verify(weak, msg, structure_probe_signature_ml_dsa_87(weak, msg)) is False
    assert not verify_proof_of_possession(
        chain_id="c", account="qor1x", public_key=weak, proof=sig
    )


def test_kem_registration_refuses_a_weak_shape() -> None:
    with pytest.raises(ValueError, match=WEAK_KEY_STRUCTURE_MESSAGE):
        validate_kem_public_key(_by_name("mlkem1024 monomials X^5 X^77 X^130 X^200"))
    validate_kem_public_key(_by_name("mlkem1024 honest 0"))


def test_all_31_vectors_for_the_standalone_probe_and_its_aliases() -> None:
    from qorsdk import (
        key_structure_probe_mldsa87,
        key_structure_probe_signature,
        key_structure_probe_verifies,
        key_structure_probe_verifies_mldsa87,
    )

    assert len(VECTORS) == 31
    for vec in VECTORS:
        pk = bytes.fromhex(vec["PublicKey"])
        want = vec.get("ProbeVerifies", False)
        assert structure_probe_verifies_ml_dsa_87(pk) is want, vec["Name"]
        assert key_structure_probe_verifies(pk) is want, vec["Name"]
        assert key_structure_probe_verifies_mldsa87(pk) is want, vec["Name"]
        sig = structure_probe_signature_ml_dsa_87(pk, KEY_STRUCTURE_PROBE_MESSAGE)
        assert key_structure_probe_signature(pk, KEY_STRUCTURE_PROBE_MESSAGE) == sig
        assert key_structure_probe_mldsa87(pk, KEY_STRUCTURE_PROBE_MESSAGE) == sig
    assert key_structure_probe_verifies is structure_probe_verifies_ml_dsa_87


def test_probe_verifies_for_the_all_zero_key_though_pqc_verify_refuses_it() -> None:
    zero = bytes(2592)
    assert structure_probe_verifies_ml_dsa_87(zero) is True
    sig = structure_probe_signature_ml_dsa_87(zero, KEY_STRUCTURE_PROBE_MESSAGE)
    assert pqc_verify(zero, KEY_STRUCTURE_PROBE_MESSAGE, sig) is False
