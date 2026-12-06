"""derive_unified_account puts the phrase in its canonical form first."""

from __future__ import annotations

import pytest

from qorsdk.authenticator import derive_pqc_canonical
from qorsdk.unified import derive_unified_account

PHRASE = (
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
)
VARIANTS = [
    f"  {PHRASE}\n",
    PHRASE.replace(" ", "  ", 1),
    PHRASE.upper(),
    PHRASE.replace(" ", "\t"),
]


def test_same_account_and_pqc_key_for_any_spacing_or_case() -> None:
    base = derive_unified_account(PHRASE, 0)
    assert base.pqc.public_key == derive_pqc_canonical(base.cosmos, PHRASE).public_key
    for v in VARIANTS:
        acc = derive_unified_account(v, 0)
        assert acc.cosmos == base.cosmos
        assert acc.private_key == base.private_key
        assert acc.pqc.public_key == base.pqc.public_key
        assert acc.pqc.public_key == derive_pqc_canonical(acc.cosmos, v).public_key


def test_invalid_phrase_still_refused() -> None:
    with pytest.raises(ValueError, match="invalid mnemonic"):
        derive_unified_account(PHRASE.replace("about", "abandon"), 0)
