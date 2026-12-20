"""The readable authorization a linked browser-wallet key signs.

Networks differ in what a linked key signs to authorise a ``MsgExecuteCosmos`` or
a ``MsgExecuteEVM``: the 32-byte digest, or a text that names the action, the
chain, the account and the details and ends with that digest. Where the text is
required the bare digest is refused. A 33-byte secp256k1 key always signs the
digest.

A 20-byte address key (MetaMask) signs the text with ``personal_sign``
(EIP-191), or the same fields as EIP-712 typed data with
``eth_signTypedData_v4`` (:func:`cosmos_authorization_typed_data`,
:func:`evm_authorization_typed_data`, :func:`authorization_typed_data`). The
65-byte signature goes in the message's ``signature`` field either way.

EIP-712 form, as the chain verifies it::

    domain:  EIP712Domain(string name,string version)
             name = "QoreChain", version = "1" (no chainId: the chain id is a
             field of the message)
    primary: QoreChainAuthorization(string action,string chain,string account,
             string details,bytes32 digest)
             details = the detail lines joined by "\n"
"""

from __future__ import annotations

from collections.abc import Sequence
from typing import Any

from .protocol_features import lookup_protocol_feature_rest
from .utils.hash import keccak256

AUTHORIZATION_TEXT_HEADER = "QoreChain authorization v1"

#: The switch under which a 20-byte address key (MetaMask) signs the text.
AA_ETH_SIGN_READABLE_FEATURE = "aa-eth-sign-typed"

#: The switch under which an ed25519 key (Phantom) signs the text.
AA_ED25519_SIGN_READABLE_FEATURE = "aa-ed25519-sign-readable"


#: EIP-712 domain name of the typed authorization.
AUTHORIZATION_TYPED_DOMAIN_NAME = "QoreChain"
#: EIP-712 domain version of the typed authorization.
AUTHORIZATION_TYPED_DOMAIN_VERSION = "1"
#: EIP-712 primary type of the typed authorization.
AUTHORIZATION_TYPED_PRIMARY_TYPE = "QoreChainAuthorization"

_DOMAIN_TYPE = "EIP712Domain(string name,string version)"
_STRUCT_TYPE = (
    "QoreChainAuthorization(string action,string chain,string account,"
    "string details,bytes32 digest)"
)

#: Detail lines: ``[(name, value), ...]`` or the lines already joined by ``"\n"``.
Details = Sequence[tuple[str, str]] | str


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


def _details_text(details: Details) -> str:
    if isinstance(details, str):
        return details
    return "\n".join(f"{name}: {value}" for name, value in details)


def _check_digest(digest: bytes) -> bytes:
    digest = bytes(digest)
    if len(digest) != 32:
        raise ValueError(f"digest must be 32 bytes, got {len(digest)}")
    return digest


def authorization_text(
    action: str, chain_id: str, account: str, details: Details, digest: bytes
) -> str:
    """The readable authorization text for any lane (the chain's
    ``AuthorizationText``): header, action, chain, account, the detail lines
    (none for an empty ``details``) and the digest, joined by ``"\n"``."""
    digest = _check_digest(digest)
    d = _details_text(details)
    lines = [
        AUTHORIZATION_TEXT_HEADER,
        f"action: {action}",
        f"chain: {chain_id}",
        f"account: {account}",
    ]
    if d:
        lines.append(d)
    lines.append(f"digest: 0x{digest.hex()}")
    return "\n".join(lines)


def _text(
    action: str, chain_id: str, account: str, details: Sequence[tuple[str, str]], digest: bytes
) -> str:
    return authorization_text(action, chain_id, account, details, digest)


def authorization_typed_data(
    action: str, chain_id: str, account: str, details: Details, digest: bytes
) -> dict[str, Any]:
    """The EIP-712 typed data (``eth_signTypedData_v4`` JSON) of a readable
    authorization. Pass it to the wallet as is; :func:`typed_data_hash` is the
    hash it signs."""
    digest = _check_digest(digest)
    return {
        "types": {
            "EIP712Domain": [
                {"name": "name", "type": "string"},
                {"name": "version", "type": "string"},
            ],
            AUTHORIZATION_TYPED_PRIMARY_TYPE: [
                {"name": "action", "type": "string"},
                {"name": "chain", "type": "string"},
                {"name": "account", "type": "string"},
                {"name": "details", "type": "string"},
                {"name": "digest", "type": "bytes32"},
            ],
        },
        "primaryType": AUTHORIZATION_TYPED_PRIMARY_TYPE,
        "domain": {
            "name": AUTHORIZATION_TYPED_DOMAIN_NAME,
            "version": AUTHORIZATION_TYPED_DOMAIN_VERSION,
        },
        "message": {
            "action": action,
            "chain": chain_id,
            "account": account,
            "details": _details_text(details),
            "digest": "0x" + digest.hex(),
        },
    }


def authorization_typed_data_hash(
    action: str, chain_id: str, account: str, details: Details, digest: bytes
) -> bytes:
    """The 32-byte EIP-712 hash ``keccak256(0x1901 || domainSeparator ||
    hashStruct(message))`` that ``eth_signTypedData_v4`` signs (the chain's
    ``AuthorizationTypedDataHash``)."""
    digest = _check_digest(digest)
    domain = keccak256(
        keccak256(_DOMAIN_TYPE.encode())
        + keccak256(AUTHORIZATION_TYPED_DOMAIN_NAME.encode())
        + keccak256(AUTHORIZATION_TYPED_DOMAIN_VERSION.encode())
    )
    struct = keccak256(
        keccak256(_STRUCT_TYPE.encode())
        + keccak256(action.encode())
        + keccak256(chain_id.encode())
        + keccak256(account.encode())
        + keccak256(_details_text(details).encode())
        + digest
    )
    return keccak256(b"\x19\x01" + domain + struct)


def typed_data_hash(typed: dict[str, Any]) -> bytes:
    """:func:`authorization_typed_data_hash` of typed data built by
    :func:`authorization_typed_data` (or the per-lane builders).

    :raises ValueError: Another domain or primary type, or a digest that is
        not 32 bytes of ``0x`` hex.
    """
    domain = typed.get("domain") or {}
    if typed.get("primaryType", AUTHORIZATION_TYPED_PRIMARY_TYPE) != (
        AUTHORIZATION_TYPED_PRIMARY_TYPE
    ) or domain.get("name") not in (None, AUTHORIZATION_TYPED_DOMAIN_NAME):
        raise ValueError("not a QoreChain authorization typed data")
    m = typed.get("message") or {}
    raw = str(m.get("digest", ""))
    if not raw.startswith("0x"):
        raise ValueError("digest must be 0x hex")
    return authorization_typed_data_hash(
        str(m.get("action", "")),
        str(m.get("chain", "")),
        str(m.get("account", "")),
        str(m.get("details", "")),
        bytes.fromhex(raw[2:]),
    )


def cosmos_authorization_text(
    chain_id: str, account: str, to: str, amount: str, nonce: int, digest: bytes
) -> str:
    """The text for a ``MsgExecuteCosmos``, byte for byte as the chain rebuilds it.

    :param account: The account the key is linked to.
    :param amount: The canonical coins string, as in the digest (``100uqor``).
    :param digest: :func:`~qorsdk.authenticator.cosmos_auth_sign_bytes` of the same fields.
    """
    return _text("send", chain_id, account, _cosmos_details(to, amount, nonce), digest)


def _cosmos_details(to: str, amount: str, nonce: int) -> list[tuple[str, str]]:
    return [("to", to), ("amount", amount), ("nonce", str(int(nonce)))]


def cosmos_authorization_typed_data(
    chain_id: str, account: str, to: str, amount: str, nonce: int, digest: bytes
) -> dict[str, Any]:
    """The EIP-712 typed data of a ``MsgExecuteCosmos`` authorization, same
    fields as :func:`cosmos_authorization_text`."""
    return authorization_typed_data(
        "send", chain_id, account, _cosmos_details(to, amount, nonce), digest
    )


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
    details = _evm_details(to, value, data, gas_limit, nonce)
    return _text("evm call" if to else "evm deploy", chain_id, account, details, digest)


def _evm_details(
    to: str, value: str | int, data: bytes, gas_limit: int, nonce: int
) -> list[tuple[str, str]]:
    return [
        ("to", to or "none (contract creation)"),
        ("value", format_wei_as_qor(value)),
        ("data", f"{len(data)} bytes, starts 0x{data[:4].hex()}" if data else "none"),
        ("gas limit", str(int(gas_limit))),
        ("nonce", str(int(nonce))),
    ]


def evm_authorization_typed_data(
    chain_id: str,
    account: str,
    to: str,
    value: str | int,
    data: bytes,
    gas_limit: int,
    nonce: int,
    digest: bytes,
) -> dict[str, Any]:
    """The EIP-712 typed data of a ``MsgExecuteEVM`` authorization, same
    fields as :func:`evm_authorization_text`."""
    details = _evm_details(to, value, data, gas_limit, nonce)
    return authorization_typed_data(
        "evm call" if to else "evm deploy", chain_id, account, details, digest
    )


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
