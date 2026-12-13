"""The readable authorization a linked browser-wallet key signs.

Networks differ in what a linked key signs to authorise a ``MsgExecuteCosmos`` or
a ``MsgExecuteEVM``: the 32-byte digest, or a text that names the action, the
chain, the account and the details and ends with that digest. Where the text is
required the bare digest is refused. A 33-byte secp256k1 key always signs the
digest.
"""

from __future__ import annotations

from collections.abc import Sequence
from typing import Any

from .protocol_features import lookup_protocol_feature_rest

AUTHORIZATION_TEXT_HEADER = "QoreChain authorization v1"

#: The switch under which a 20-byte address key (MetaMask) signs the text.
AA_ETH_SIGN_READABLE_FEATURE = "aa-eth-sign-typed"

#: The switch under which an ed25519 key (Phantom) signs the text.
AA_ED25519_SIGN_READABLE_FEATURE = "aa-ed25519-sign-readable"


class AuthorizationFormError(RuntimeError):
    """The network could not be asked what a linked key must sign."""


def format_wei_as_qor(value: str | int) -> str:
    """Wei as ``<QOR> QOR (<wei> wei)``, e.g. ``1.5 QOR (1500000000000000000 wei)``."""
    text = str(value) or "0"
    if not (text.isascii() and text.isdigit()):
        raise ValueError(f"value {value!r} is not a decimal wei amount")
    wei = int(text)
    whole, rest = divmod(wei, 10**18)
    frac = f"{rest:018d}".rstrip("0")
    return f"{whole}{'.' + frac if frac else ''} QOR ({wei} wei)"


def _text(
    action: str, chain_id: str, account: str, details: Sequence[tuple[str, str]], digest: bytes
) -> str:
    if len(digest) != 32:
        raise ValueError(f"digest must be 32 bytes, got {len(digest)}")
    return "\n".join(
        [
            AUTHORIZATION_TEXT_HEADER,
            f"action: {action}",
            f"chain: {chain_id}",
            f"account: {account}",
            *(f"{name}: {value}" for name, value in details),
            f"digest: 0x{digest.hex()}",
        ]
    )


def cosmos_authorization_text(
    chain_id: str, account: str, to: str, amount: str, nonce: int, digest: bytes
) -> str:
    """The text for a ``MsgExecuteCosmos``, byte for byte as the chain rebuilds it.

    :param account: The account the key is linked to.
    :param amount: The canonical coins string, as in the digest (``100uqor``).
    :param digest: :func:`~qorsdk.authenticator.cosmos_auth_sign_bytes` of the same fields.
    """
    details = [("to", to), ("amount", amount), ("nonce", str(int(nonce)))]
    return _text("send", chain_id, account, details, digest)


def evm_authorization_text(
    chain_id: str,
    account: str,
    to: str,
    value: str | int,
    data: bytes,
    gas_limit: int,
    nonce: int,
    digest: bytes,
) -> str:
    """The text for a ``MsgExecuteEVM``, byte for byte as the chain rebuilds it.

    :param to: The message's ``to`` string, empty for a contract creation.
    :param value: Decimal wei; empty is 0.
    :param digest: The v1 or v2 EVM digest of the same fields, as the network verifies.
    """
    details = [
        ("to", to or "none (contract creation)"),
        ("value", format_wei_as_qor(value)),
        ("data", f"{len(data)} bytes, starts 0x{data[:4].hex()}" if data else "none"),
        ("gas limit", str(int(gas_limit))),
        ("nonce", str(int(nonce))),
    ]
    return _text("evm call" if to else "evm deploy", chain_id, account, details, digest)


def authorization_is_readable(rest: Any, scheme: str, pubkey: bytes) -> bool:
    """Whether the network asks this linked key to sign the text (else the digest).

    :param rest: A :class:`~qorsdk.rest.RestClient` (or anything with ``get``).
    :raises AuthorizationFormError: When the network could not be asked. Never
        guess: the other form is refused.
    """
    n = len(pubkey)
    if scheme == "secp256k1" and n == 33:
        return False
    if scheme == "ed25519" and n == 32:
        name = AA_ED25519_SIGN_READABLE_FEATURE
    elif scheme == "secp256k1" and n == 20:
        name = AA_ETH_SIGN_READABLE_FEATURE
    else:
        raise ValueError(f"unknown linked key: scheme {scheme!r}, {n} bytes")
    lookup = lookup_protocol_feature_rest(rest, name)
    if lookup.state == "error":
        raise AuthorizationFormError(
            f"cannot ask the node what a linked key must sign ({lookup.detail}); retry"
        )
    return bool(lookup.found and lookup.enabled)
