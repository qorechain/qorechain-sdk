"""The EVM window and delegation consent composers send the sender lower-cased.

The chain compares the sender string exactly, so an all upper-case bech32
sender is lower-cased before the message is built, and a mixed-case one is
refused (bech32 does not allow mixed case, BIP-173).
"""

from __future__ import annotations

from collections.abc import Callable
from typing import Any

import pytest

from qorsdk import msg

LOWER = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
UPPER = LOWER.upper()
MIXED = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
DELEGATE = "0x00000000000000000000000000000000000000aa"

BUILDERS: dict[str, Callable[[str], Any]] = {
    "open_evm_window": lambda s: msg.pqc.open_evm_window(
        sender=s, blocks=300, max_txs=5, max_value="2000000", native_only=True
    ),
    "close_evm_window": lambda s: msg.pqc.close_evm_window(sender=s),
    "authorize_evm_delegation": lambda s: msg.pqc.authorize_evm_delegation(
        sender=s, delegate=DELEGATE, blocks=100
    ),
    "clear_evm_delegation": lambda s: msg.pqc.clear_evm_delegation(sender=s),
}


@pytest.mark.parametrize("name", sorted(BUILDERS))
def test_upper_case_sender_gives_the_same_bytes(name: str) -> None:
    build = BUILDERS[name]
    lower = build(LOWER)
    upper = build(UPPER)
    assert upper.type_url == lower.type_url
    assert upper.value.SerializeToString() == lower.value.SerializeToString()
    assert upper.value.sender == LOWER


@pytest.mark.parametrize("name", sorted(BUILDERS))
def test_mixed_case_sender_is_refused(name: str) -> None:
    with pytest.raises(ValueError, match="mixed case"):
        BUILDERS[name](MIXED)


@pytest.mark.parametrize("name", sorted(BUILDERS))
@pytest.mark.parametrize(
    "sender",
    [
        "",
        "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5ulgwxy",
        "QOR1QYPQXPQ9QCRSSZG2PVXQ6RS0ZQG3YYC5TFMAN8",
        "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu",
    ],
)
def test_sender_must_be_a_qor_account(name: str, sender: str) -> None:
    with pytest.raises(ValueError):
        BUILDERS[name](sender)
