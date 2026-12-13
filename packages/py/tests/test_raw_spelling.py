"""Raw-spelling PQC recovery, the account index bound, and the key mismatch hint."""

from __future__ import annotations

import hashlib
import json

import pytest
from dilithium_py.ml_dsa import ML_DSA_87

import qorsdk
from qorsdk.accounts import (
    MAX_ACCOUNT_INDEX,
    derive_evm_account,
    derive_native_account,
    derive_svm_account,
)
from qorsdk.authenticator import (
    ROTATE_PQC_KEY_TYPE_URL,
    derive_pqc_canonical,
    derive_pqc_legacy,
    derive_pqc_raw_spelling,
    detect_pqc_derivation,
    rotate_pqc_key_msg_from_mnemonic,
    rotate_pqc_key_msg_from_raw_spelling,
    rotation_sign_bytes,
)
from qorsdk.pqc import ALGORITHM_DILITHIUM5
from qorsdk.pqc_dx import PqcKeyMismatchError
from qorsdk.unified import derive_unified_account, qore_addresses

CANONICAL = "test test test test test test test test test test test junk"
ADDRESS = "qor17w0adeg64ky0daxwd2ugyuneellmjgnxhkv37z"
RAW = json.loads('"  TEST test  test\\ttest test test test test test test test Junk "')
RAW_SHA256 = "aabacea995b776b40bf515c3680669c93d6a3517f964baf3681227de63aa70af"
CANONICAL_SHA256 = "496d22a541ab5e694f7d44b3b4bff765efdad1df463b11ffedab29aa453284cd"
CHAIN_ID = "qorechain-diana"


def _sha(key: bytes) -> str:
    return hashlib.sha256(key).hexdigest()


# --- derivation ------------------------------------------------------------- #


def test_shared_vector_both_hashes() -> None:
    assert derive_unified_account(RAW).cosmos == ADDRESS
    assert _sha(derive_pqc_raw_spelling(ADDRESS, RAW).public_key) == RAW_SHA256
    assert _sha(derive_pqc_canonical(ADDRESS, RAW).public_key) == CANONICAL_SHA256
    assert _sha(derive_pqc_canonical(ADDRESS, CANONICAL).public_key) == CANONICAL_SHA256


def test_raw_spelling_of_a_canonical_phrase_is_the_canonical_key() -> None:
    assert (
        derive_pqc_raw_spelling(ADDRESS, CANONICAL).public_key
        == derive_pqc_canonical(ADDRESS, CANONICAL).public_key
    )


def test_raw_spelling_accepts_a_0x_address() -> None:
    evm = qore_addresses(cosmos=ADDRESS)["evm"]
    assert _sha(derive_pqc_raw_spelling(evm, RAW).public_key) == RAW_SHA256
    assert _sha(derive_pqc_raw_spelling(evm.lower(), RAW).public_key) == RAW_SHA256


def test_raw_spelling_refuses_an_invalid_phrase() -> None:
    with pytest.raises(ValueError, match="invalid mnemonic"):
        derive_pqc_raw_spelling(ADDRESS, RAW.replace("Junk", "test"))
    with pytest.raises(ValueError, match="invalid mnemonic"):
        derive_pqc_raw_spelling(ADDRESS, "not a phrase at all")


def test_raw_spelling_refuses_an_invalid_address() -> None:
    with pytest.raises(ValueError):
        derive_pqc_raw_spelling("qor1notanaddress", RAW)


def test_legacy_derivation_still_hashes_the_raw_phrase() -> None:
    assert derive_pqc_legacy(RAW).public_key != derive_pqc_legacy(CANONICAL).public_key


# --- detector --------------------------------------------------------------- #


def test_detect_canonical() -> None:
    key = derive_pqc_canonical(ADDRESS, CANONICAL).public_key
    assert detect_pqc_derivation(key, ADDRESS, RAW) == "canonical"
    # Canonical is checked first: with a canonical phrase both derivations agree.
    assert detect_pqc_derivation(key, ADDRESS, CANONICAL) == "canonical"


def test_detect_raw_spelling() -> None:
    key = derive_pqc_raw_spelling(ADDRESS, RAW).public_key
    assert detect_pqc_derivation(key, ADDRESS, RAW) == "raw-spelling"


def test_detect_legacy() -> None:
    key = derive_pqc_legacy(RAW).public_key
    assert detect_pqc_derivation(key, ADDRESS, RAW) == "legacy"


def test_detect_unknown() -> None:
    other = derive_pqc_canonical(
        ADDRESS,
        "abandon abandon abandon abandon abandon abandon abandon abandon "
        "abandon abandon abandon about",
    ).public_key
    assert detect_pqc_derivation(other, ADDRESS, RAW) == "unknown"
    # The raw-spelling key is unknown when the phrase is given in another spelling.
    raw_key = derive_pqc_raw_spelling(ADDRESS, RAW).public_key
    assert detect_pqc_derivation(raw_key, ADDRESS, CANONICAL) == "unknown"


# --- rotation --------------------------------------------------------------- #


def test_rotation_from_raw_spelling_to_canonical() -> None:
    build = rotate_pqc_key_msg_from_raw_spelling(ADDRESS, RAW, CHAIN_ID)
    msg = build.msg
    assert msg.type_url == ROTATE_PQC_KEY_TYPE_URL
    value = msg.value
    assert value.sender == ADDRESS
    assert _sha(value.old_public_key) == RAW_SHA256
    assert _sha(value.new_public_key) == CANONICAL_SHA256
    assert build.old_keypair.public_key == bytes(value.old_public_key)
    assert build.new_keypair.public_key == bytes(value.new_public_key)
    sign_bytes = rotation_sign_bytes(
        CHAIN_ID, ALGORITHM_DILITHIUM5, ADDRESS, value.old_public_key, value.new_public_key
    ).encode("utf-8")
    assert ML_DSA_87.verify(value.old_public_key, sign_bytes, value.old_signature)
    assert ML_DSA_87.verify(value.new_public_key, sign_bytes, value.new_signature)


def test_rotation_matches_the_existing_builder() -> None:
    build = rotate_pqc_key_msg_from_raw_spelling(ADDRESS, RAW, CHAIN_ID)
    direct = rotate_pqc_key_msg_from_mnemonic(
        ADDRESS, RAW, CHAIN_ID, old_derivation="raw-spelling", new_derivation="adapter"
    )
    assert build.msg.value.SerializeToString() == direct.msg.value.SerializeToString()


def test_rotation_accepts_a_0x_address() -> None:
    evm = qore_addresses(cosmos=ADDRESS)["evm"]
    build = rotate_pqc_key_msg_from_raw_spelling(evm, RAW, CHAIN_ID)
    assert build.msg.value.sender == ADDRESS


def test_rotation_refused_when_nothing_to_rotate() -> None:
    with pytest.raises(ValueError, match="nothing to rotate"):
        rotate_pqc_key_msg_from_raw_spelling(ADDRESS, CANONICAL, CHAIN_ID)


def test_rotation_refused_for_an_invalid_phrase() -> None:
    with pytest.raises(ValueError, match="invalid mnemonic"):
        rotate_pqc_key_msg_from_raw_spelling(ADDRESS, RAW.replace("Junk", "test"), CHAIN_ID)


def test_rotation_to_the_raw_spelling_key_is_refused() -> None:
    with pytest.raises(ValueError, match="only for recovering"):
        rotate_pqc_key_msg_from_mnemonic(
            ADDRESS, RAW, CHAIN_ID, old_derivation="bridge", new_derivation="raw-spelling"
        )


def test_new_names_are_exported() -> None:
    for name in (
        "derive_pqc_raw_spelling",
        "detect_pqc_derivation",
        "rotate_pqc_key_msg_from_raw_spelling",
        "RAW_SPELLING_DERIVATION",
        "PqcDerivationKind",
    ):
        assert name in qorsdk.__all__
        assert hasattr(qorsdk, name)


def test_key_mismatch_message_points_to_the_detector() -> None:
    err = PqcKeyMismatchError(ADDRESS, b"\x01" * 2592, b"\x02" * 2592)
    text = str(err)
    assert "Nothing was sent" in text
    assert "different case or spacing" in text
    assert "detect_pqc_derivation" in text
    assert "rotate_pqc_key_msg_from_raw_spelling" in text


# --- account index ---------------------------------------------------------- #


_DERIVATIONS = [
    derive_native_account,
    derive_evm_account,
    derive_svm_account,
    derive_unified_account,
]


@pytest.mark.parametrize("derive", _DERIVATIONS)
def test_index_2_pow_31_refused(derive: object) -> None:
    with pytest.raises(ValueError, match="below 2\\*\\*31"):
        derive(CANONICAL, 2**31)  # type: ignore[operator]
    with pytest.raises(ValueError, match="below 2\\*\\*31"):
        derive(CANONICAL, 2**32 + 5)  # type: ignore[operator]


@pytest.mark.parametrize("derive", _DERIVATIONS)
def test_index_2_pow_31_minus_1_accepted(derive: object) -> None:
    assert MAX_ACCOUNT_INDEX == 2**31 - 1
    a = derive(CANONICAL, MAX_ACCOUNT_INDEX)  # type: ignore[operator]
    b = derive(CANONICAL, 0)  # type: ignore[operator]
    assert a != b
