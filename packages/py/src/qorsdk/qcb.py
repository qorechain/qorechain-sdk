"""QCB bridge, user side (chain v3.2.9): start and cancel a withdrawal.

Attestor, committee, relayer and governance messages are not offered here.
Every bridge message needs the signer's hybrid (post-quantum) signature and a
canonical (lower-case) bech32 address. On mainnet in v3.2.9 the outbound path is
closed (deposits only); read the route with
:meth:`~qorsdk.rest.RestClient.get_qcb_routes` and its assets with
:meth:`~qorsdk.rest.RestClient.get_qcb_assets` before withdrawing.
"""

from __future__ import annotations

import re

from .address import is_valid_bech32
from .messages._composer import Msg
from .proto.qorechain.bridge.v1 import qcb_pb2 as qcb_tx

#: Type URL of ``MsgQCBWithdraw``.
QCB_WITHDRAW_TYPE_URL = "/qorechain.bridge.v1.MsgQCBWithdraw"

#: Type URL of ``MsgQCBCancelWithdrawal``.
QCB_CANCEL_WITHDRAWAL_TYPE_URL = "/qorechain.bridge.v1.MsgQCBCancelWithdrawal"

_HEX = re.compile(r"^[0-9a-f]*$")


def to_qcb_hex32(value: str | bytes | bytearray) -> str:
    """Normalise a 32-byte value to the form QoreChain messages carry: 64
    lower-case hex characters, no ``0x``. A 20-byte EVM address is left-padded
    with 12 zero bytes (``bytes32(uint256(uint160(addr)))``).

    :raises ValueError: If it is not hex, or not 32 bytes (or 20 bytes).
    """
    if isinstance(value, str):
        h = value.strip()
        if h[:2].lower() == "0x":
            h = h[2:]
        h = h.lower()
    else:
        h = bytes(value).hex()
    if not _HEX.match(h):
        raise ValueError(f"not hex: {value!r}")
    if len(h) == 40:
        h = h.rjust(64, "0")
    if len(h) != 64:
        raise ValueError(
            f"expected 32 bytes (or a 20-byte EVM address), got {len(h) / 2:g} bytes"
        )
    return h


def _canonical(addr: str, what: str) -> str:
    if not isinstance(addr, str) or not addr or addr != addr.lower() or not is_valid_bech32(addr):
        raise ValueError(f"{what} must be a canonical (lower-case) bech32 address")
    return addr


def _amount(v: int | str) -> int:
    if isinstance(v, bool):
        raise ValueError(f"amount must be an integer, got {v!r}")
    try:
        n = int(v.strip(), 10) if isinstance(v, str) else int(v)
    except (TypeError, ValueError):
        raise ValueError(f"amount must be an integer, got {v!r}") from None
    if n <= 0:
        raise ValueError("amount must be positive")
    return n


def qcb_withdraw_msg(
    *,
    sender: str,
    route: str,
    token: str | bytes | bytearray,
    recipient: str | bytes | bytearray,
    amount: int | str,
) -> Msg:
    """Build ``MsgQCBWithdraw``, checking the formats the chain enforces.

    Escrows ``amount`` plus the route fee and queues the release to
    ``recipient`` on the counterparty chain.

    :param sender: Canonical (lower-case) bech32 sender.
    :param route: The route name, e.g. ``ethereum``, ``base``, ``bsc``, ``solana``.
    :param token: The asset's token id on the counterparty chain (hex32 or a
        20-byte EVM address).
    :param recipient: The receiving account on the counterparty chain (hex32, a
        20-byte EVM address, or 32 raw bytes for Solana).
    :param amount: The released amount in the asset's base units, fee excluded.
    :raises ValueError: Naming the violated rule.
    """
    n = _amount(amount)
    if not route:
        raise ValueError("route is required")
    return Msg(
        type_url=QCB_WITHDRAW_TYPE_URL,
        value=qcb_tx.MsgQCBWithdraw(
            sender=_canonical(sender, "sender"),
            route=route,
            token=to_qcb_hex32(token),
            recipient=to_qcb_hex32(recipient),
            amount=str(n),
        ),
    )


def qcb_cancel_withdrawal_msg(signer: str, subject: str | bytes | bytearray) -> Msg:
    """Build ``MsgQCBCancelWithdrawal``. The withdrawal's sender may cancel only
    while it is ``pending``; the escrow is then refunded. ``subject`` is the
    withdrawal's hex32 digest.
    """
    return Msg(
        type_url=QCB_CANCEL_WITHDRAWAL_TYPE_URL,
        value=qcb_tx.MsgQCBCancelWithdrawal(
            signer=_canonical(signer, "signer"), subject=to_qcb_hex32(subject)
        ),
    )


__all__ = [
    "QCB_WITHDRAW_TYPE_URL",
    "QCB_CANCEL_WITHDRAWAL_TYPE_URL",
    "to_qcb_hex32",
    "qcb_withdraw_msg",
    "qcb_cancel_withdrawal_msg",
]
