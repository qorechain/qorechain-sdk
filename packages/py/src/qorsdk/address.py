"""Conversion and validation for QoreChain bech32 addresses (e.g. ``qor1...``)
and their underlying byte payloads expressed as ``0x``-prefixed hex.

bech32 stores data as 5-bit groups ("words"), so encoding/decoding converts
between those groups and the 8-bit byte representation callers work with.
"""

from __future__ import annotations

import re

from bech32 import bech32_decode, bech32_encode, convertbits

#: Default bech32 human-readable prefix for QoreChain account addresses.
DEFAULT_PREFIX = "qor"

_HEX_RE = re.compile(r"^[0-9a-fA-F]+$")


def _strip_hex_prefix(hex_str: str) -> str:
    return hex_str[2:] if hex_str[:2] in ("0x", "0X") else hex_str


def _hex_to_bytes(hex_str: str) -> bytes:
    body = _strip_hex_prefix(hex_str)
    if not body or len(body) % 2 != 0 or not _HEX_RE.match(body):
        raise ValueError(f"invalid hex string: {hex_str}")
    return bytes.fromhex(body)


def bytes_to_bech32(data: bytes, prefix: str = DEFAULT_PREFIX) -> str:
    """Encode raw bytes to a bech32 address with the given prefix.

    This is the primitive encoder; callers holding a ``bytes`` payload (e.g. the
    20-byte ``ripemd160(sha256(pubkey))`` account hash) should use it directly
    rather than round-tripping through hex.
    """
    words = convertbits(data, 8, 5, pad=True)
    if words is None:
        raise ValueError("failed to convert bytes to bech32 words")
    encoded = bech32_encode(prefix, words)
    if encoded is None:
        raise ValueError("failed to encode bech32 address")
    return encoded


def hex_to_bech32(hex_str: str, prefix: str = DEFAULT_PREFIX) -> str:
    """Encode hex bytes to a bech32 address with the given prefix.

    :raises ValueError: If ``hex_str`` is not a valid hex string.
    """
    return bytes_to_bech32(_hex_to_bytes(hex_str), prefix)


def bech32_to_hex(addr: str) -> str:
    """Decode a bech32 address to a ``0x``-prefixed hex string of its payload.

    :raises ValueError: If ``addr`` is not a valid bech32 string.
    """
    _hrp, words = bech32_decode(addr)
    if words is None:
        raise ValueError(f"invalid bech32 address: {addr}")
    data = convertbits(words, 5, 8, pad=False)
    if data is None:
        raise ValueError(f"invalid bech32 payload: {addr}")
    return "0x" + bytes(data).hex()


def is_valid_bech32(addr: str, prefix: str | None = None) -> bool:
    """Validate a bech32 address, optionally requiring a specific prefix.

    :returns: ``True`` if ``addr`` is a structurally valid bech32 string
        (correct checksum) and, when ``prefix`` is supplied, its prefix matches;
        ``False`` otherwise. Never raises.
    """
    hrp, words = bech32_decode(addr)
    if hrp is None or words is None:
        return False
    return True if prefix is None else hrp == prefix


#: bech32 prefix of account addresses (``qor1...``).
ACCOUNT_PREFIX = "qor"
#: bech32 prefix of validator operator addresses (``qorvaloper1...``).
VALIDATOR_PREFIX = "qorvaloper"
#: bech32 prefix of validator consensus addresses (``qorvalcons1...``).
CONSENSUS_PREFIX = "qorvalcons"


def _decode_strict(addr: str, kind: str, prefix: str, lengths: tuple[int, ...]) -> bytes:
    """Decode a BIP-173 bech32 string and check its prefix and payload length.

    ``bech32_decode`` accepts only the bech32 checksum (not bech32m) and refuses
    mixed case; an all upper-case string is compared after lower-casing.
    """
    want = " or ".join(str(n) for n in lengths)
    if not isinstance(addr, str):
        raise ValueError(f"invalid {kind} address {addr!r}: not a string")
    hrp, words = bech32_decode(addr)
    if hrp is None or words is None:
        raise ValueError(f"invalid {kind} address {addr!r}: want bech32 with prefix {prefix!r}")
    data = convertbits(words, 5, 8, pad=False)
    if data is None:
        raise ValueError(f"invalid {kind} address {addr!r}: bad bech32 payload")
    if hrp != prefix:
        raise ValueError(
            f"invalid {kind} address {addr!r}: want prefix {prefix!r}, "
            f"got prefix {hrp!r} ({len(data)} bytes)"
        )
    if len(data) not in lengths:
        raise ValueError(
            f"invalid {kind} address {addr!r}: want prefix {prefix!r} and {want} bytes, "
            f"got {len(data)} bytes"
        )
    return bytes(data)


def validate_account_address(addr: str) -> bytes:
    """Check a ``qor1...`` account address and return its payload.

    The payload is 20 bytes (a key-derived account) or 32 bytes (a CosmWasm
    contract or other module-derived account). The string must be valid bech32
    (correct checksum), all lower or all upper case.

    :raises ValueError: Naming the address, the expected prefix and the length found.
    """
    return _decode_strict(addr, "account", ACCOUNT_PREFIX, (20, 32))


def validate_validator_address(addr: str) -> bytes:
    """Check a ``qorvaloper1...`` validator operator address (20-byte payload).

    :raises ValueError: Naming the address, the expected prefix and the length found.
    """
    return _decode_strict(addr, "validator", VALIDATOR_PREFIX, (20,))


def validate_consensus_address(addr: str) -> bytes:
    """Check a ``qorvalcons1...`` validator consensus address (20-byte payload).

    :raises ValueError: Naming the address, the expected prefix and the length found.
    """
    return _decode_strict(addr, "consensus", CONSENSUS_PREFIX, (20,))


def is_valid_account_address(addr: str) -> bool:
    """Whether :func:`validate_account_address` accepts ``addr``. Never raises."""
    try:
        validate_account_address(addr)
    except ValueError:
        return False
    return True


def is_valid_validator_address(addr: str) -> bool:
    """Whether :func:`validate_validator_address` accepts ``addr``. Never raises."""
    try:
        validate_validator_address(addr)
    except ValueError:
        return False
    return True


def is_valid_consensus_address(addr: str) -> bool:
    """Whether :func:`validate_consensus_address` accepts ``addr``. Never raises."""
    try:
        validate_consensus_address(addr)
    except ValueError:
        return False
    return True


def qor_to_evm(addr: str) -> str:
    """Convert a ``qor1...`` account address with a 20-byte payload to the
    matching lower-case ``0x`` EVM address (the same 20 bytes).

    A 32-byte account (such as a CosmWasm contract) has no EVM form.

    :raises ValueError: If ``addr`` is not a ``qor`` address of exactly 20 bytes.
    """
    return "0x" + _decode_strict(addr, "account", ACCOUNT_PREFIX, (20,)).hex()


def evm_to_qor(evm_address: str) -> str:
    """Convert a 20-byte EVM address (40 hex digits, ``0x`` optional, any case)
    to the matching ``qor1...`` account address.

    :raises ValueError: If ``evm_address`` is not exactly 20 bytes of hex.
    """
    if not isinstance(evm_address, str):
        raise ValueError(f"invalid EVM address {evm_address!r}: not a string")
    body = _strip_hex_prefix(evm_address)
    if not body or not _HEX_RE.match(body) or len(body) % 2 != 0:
        raise ValueError(f"invalid EVM address {evm_address!r}: not hex")
    if len(body) != 40:
        raise ValueError(
            f"invalid EVM address {evm_address!r}: want 20 bytes, got {len(body) // 2}"
        )
    return bytes_to_bech32(bytes.fromhex(body), ACCOUNT_PREFIX)
