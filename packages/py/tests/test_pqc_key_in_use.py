"""A post-quantum key binds to one account: pqc 417 and per-account derivation."""

from __future__ import annotations

import pytest
import respx

from qorsdk import (
    QoreTxError,
    clear_pqc_status_cache,
    decode_tx_error,
    derive_pqc_canonical,
    derive_unified_account,
    error_from_text,
)
from tests.test_pqc_key_mismatch import _ensure, _mock_node, _mock_status

MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
)
IN_USE_TEXT = "post-quantum public key already registered for another account"
IN_USE_MESSAGE = "this post-quantum key is already used by another account; generate a new key"


def test_decode_key_in_use() -> None:
    decoded = decode_tx_error(417, "pqc")
    assert decoded.kind == "pqc_key_in_use"
    assert decoded.message.startswith(IN_USE_MESSAGE)
    assert "derive_pqc_canonical" in decoded.message


def test_key_in_use_named_from_text() -> None:
    assert error_from_text(f"failed to execute message; message index: 0: {IN_USE_TEXT}") == (
        "pqc",
        417,
    )
    # The account's own key registered again stays pqc 7.
    assert error_from_text("PQC account already registered") == ("pqc", 7)


def test_pqc_key_is_per_account() -> None:
    a0 = derive_unified_account(MNEMONIC, 0)
    a1 = derive_unified_account(MNEMONIC, 1)
    assert a0.cosmos != a1.cosmos
    assert a0.pqc.public_key != a1.pqc.public_key

    k0 = derive_pqc_canonical(a0.cosmos, MNEMONIC)
    k1 = derive_pqc_canonical(a1.cosmos, MNEMONIC)
    assert k0.public_key != k1.public_key
    assert k0.public_key == a0.pqc.public_key
    assert k1.public_key == a1.pqc.public_key


@respx.mock
def test_ensure_surfaces_key_in_use() -> None:
    clear_pqc_status_cache()
    _mock_status(None)
    broadcast = _mock_node(
        {"code": 417, "codespace": "pqc", "raw_log": IN_USE_TEXT, "txhash": "AB"}
    )
    with pytest.raises(QoreTxError) as caught:
        _ensure()
    assert caught.value.kind == "pqc_key_in_use"
    assert caught.value.code == 417
    assert str(caught.value).startswith(IN_USE_MESSAGE)
    assert broadcast.call_count == 1
