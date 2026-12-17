"""pqc 7 (the account already has a post-quantum key) decodes to a specific kind."""

from __future__ import annotations

from qorsdk import decode_tx_error, error_from_text

CHAIN_TEXT = "PQC account already registered"
HINT = "this account already has a post-quantum key registered; use rotation to change it"


def test_decode_already_registered() -> None:
    decoded = decode_tx_error(7, "pqc", f"failed to execute message; {CHAIN_TEXT}")
    assert decoded.kind == "pqc_key_already_registered"
    assert decoded.message.startswith(HINT)
    assert CHAIN_TEXT in decoded.message


def test_decode_bare_code() -> None:
    decoded = decode_tx_error(7, "pqc")
    assert decoded.kind == "pqc_key_already_registered"
    assert decoded.message == HINT


def test_named_from_text() -> None:
    named = error_from_text(f"rpc error: {CHAIN_TEXT} [abc]")
    assert named is not None
    assert (named[0], named[1]) == ("pqc", 7)
    decoded = decode_tx_error(0, None, f"rpc error: {CHAIN_TEXT} [abc]")
    assert decoded.code == 7
    assert decoded.kind == "pqc_key_already_registered"
