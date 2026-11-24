"""Cross-VM calls into SVM programs (chain v3.2.10).

Three pieces:

* The payload of a call into an SVM program, used both by a native
  ``MsgCrossVMCall`` with target VM ``svm`` and, from chain v3.2.10, by an EVM
  contract or account calling the bridge precompile ``0x0901`` with target VM 2::

      BE64(n) || n x [ address(32) || flags(1) ] || BE64(len(data)) || data

  with flags = 1 (signer) | 2 (writable). The chain refuses unknown flag bits,
  short or trailing bytes. Only the caller's own address may be a signer; the
  chain checks that, not this encoder.

* The governance side of the EVM bridge to the SVM: the bridge calls only
  programs on the crossvm allowlist (``svm:<program>``), each pinned to its code
  hash and last deploy slot unless the program may be listed unpinned.
  :func:`fetch_bridge_svm_program` reads what a proposal needs and
  :func:`bridge_svm_allowlist_entry` turns it into the allowlist entry and pin
  (a pin mapping :func:`qorsdk.msg.crossvm.update_params` takes as is).

* The EVM calldata of ``executeCrossVMCall(uint8,string,bytes)`` with target VM
  2 (:func:`bridge_svm_call_data`), for an account sending the call itself, and
  :func:`decode_bridge_answer` for the program's return data.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any, Literal, Protocol
from urllib.parse import quote

import base58

from .precompiles import selector

#: The bridge precompile's target VM number for the SVM.
CROSSVM_BRIDGE_TARGET_VM_SVM = 2

#: The cross-VM bridge precompile (``IQoreCrossVM``).
CROSSVM_BRIDGE_PRECOMPILE = "0x0000000000000000000000000000000000000901"

#: The bridge function the calldata helpers encode.
CROSSVM_BRIDGE_CALL_SIGNATURE = "executeCrossVMCall(uint8,string,bytes)"

#: Pin mode of :func:`bridge_svm_allowlist_entry`.
BridgeSvmPinMode = Literal["auto", "pinned", "unpinned"]

_HEX_RE = re.compile(r"^0x(?:[0-9a-fA-F]{2})*$")
_HASH_RE = re.compile(r"^[0-9a-f]{64}$")
_WORD = 32


# --------------------------------------------------------------------------- #
# Payload codec
# --------------------------------------------------------------------------- #


@dataclass(frozen=True)
class SvmAccountMeta:
    """One account an SVM instruction touches. ``address`` is base58."""

    address: str
    is_signer: bool = False
    is_writable: bool = False


@dataclass(frozen=True)
class DecodedSvmInstruction:
    """A payload as :func:`decode_crossvm_svm_instruction` reads it."""

    accounts: tuple[SvmAccountMeta, ...]
    data: bytes


#: An account as the encoder takes it: an :class:`SvmAccountMeta`, or a mapping
#: with ``address`` (base58 or 32 raw bytes) and optional ``is_signer`` /
#: ``is_writable``.
SvmAccountMetaInput = SvmAccountMeta | Mapping[str, Any]


def _bytes_of(d: bytes | bytearray | str, what: str) -> bytes:
    if isinstance(d, (bytes, bytearray)):
        return bytes(d)
    if isinstance(d, str) and _HEX_RE.match(d):
        return bytes.fromhex(d[2:])
    raise ValueError(f"{what} must be bytes or 0x-prefixed hex")


def _address32(a: Any, what: str) -> bytes:
    if isinstance(a, str):
        try:
            raw = base58.b58decode(a)
        except ValueError:
            raise ValueError(f"{what}: {a!r} is not base58") from None
    elif isinstance(a, (bytes, bytearray)):
        raw = bytes(a)
    else:
        raise ValueError(f"{what}: an SVM address is base58 or 32 bytes, got {a!r}")
    if len(raw) != 32:
        raise ValueError(f"{what}: an SVM address is 32 bytes, got {len(raw)}")
    return raw


def _meta_fields(m: SvmAccountMetaInput) -> tuple[Any, bool, bool]:
    if isinstance(m, SvmAccountMeta):
        return m.address, m.is_signer, m.is_writable
    if isinstance(m, Mapping):
        return m.get("address"), m.get("is_signer") is True, m.get("is_writable") is True
    raise ValueError(f"an SVM account must be an SvmAccountMeta or a mapping, got {m!r}")


def encode_crossvm_svm_instruction(
    accounts: Iterable[SvmAccountMetaInput], data: bytes | bytearray | str
) -> bytes:
    """Encode the payload of a cross-VM call into an SVM program (the chain's
    ``EncodeCrossVMInstruction``).

    :param accounts: The accounts, in instruction order.
    :param data: The instruction data, bytes or ``0x`` hex.
    :raises ValueError: An address that is not 32 bytes, or data that is not bytes.
    """
    d = _bytes_of(data, "svm instruction data")
    metas = list(accounts)
    out = bytearray(len(metas).to_bytes(8, "big"))
    for i, m in enumerate(metas):
        address, signer, writable = _meta_fields(m)
        out += _address32(address, f"accounts[{i}]")
        out.append((1 if signer else 0) | (2 if writable else 0))
    out += len(d).to_bytes(8, "big")
    out += d
    return bytes(out)


def encode_crossvm_svm_instruction_hex(
    accounts: Iterable[SvmAccountMetaInput], data: bytes | bytearray | str
) -> str:
    """The same payload as ``0x`` hex."""
    return "0x" + encode_crossvm_svm_instruction(accounts, data).hex()


def decode_crossvm_svm_instruction(payload: bytes | bytearray | str) -> DecodedSvmInstruction:
    """Decode a payload the way the chain does: every length checked against what
    remains, unknown flag bits and trailing bytes refused.

    :raises ValueError: Naming what is wrong.
    """
    p = _bytes_of(payload, "svm instruction payload")
    if len(p) < 8:
        raise ValueError("payload too short for the account count")
    n = int.from_bytes(p[:8], "big")
    room = (len(p) - 8) // 33
    if n > room:
        raise ValueError(f"payload declares {n} accounts but carries at most {room}")
    accounts: list[SvmAccountMeta] = []
    at = 8
    for i in range(n):
        flags = p[at + 32]
        if flags & ~3:
            raise ValueError(f"account {i} has unknown flag bits set: {flags:08b}")
        accounts.append(
            SvmAccountMeta(
                address=base58.b58encode(p[at : at + 32]).decode(),
                is_signer=bool(flags & 1),
                is_writable=bool(flags & 2),
            )
        )
        at += 33
    if len(p) - at < 8:
        raise ValueError("payload too short for the data length")
    length = int.from_bytes(p[at : at + 8], "big")
    at += 8
    if length != len(p) - at:
        raise ValueError(f"payload declares {length} data bytes but carries {len(p) - at}")
    return DecodedSvmInstruction(accounts=tuple(accounts), data=p[at:])


# --------------------------------------------------------------------------- #
# Allowlist entries
# --------------------------------------------------------------------------- #


def is_canonical_svm_program(program: str) -> bool:
    """Whether ``program`` is the canonical base58 spelling of a 32-byte address."""
    if not isinstance(program, str) or not program:
        return False
    try:
        raw = base58.b58decode(program)
    except ValueError:
        return False
    return len(raw) == 32 and base58.b58encode(raw).decode() == program


def bridge_svm_target(program: str) -> str:
    """The allowlist entry of an SVM program, ``svm:<canonical base58>``.

    :raises ValueError: When ``program`` is not canonical base58 of 32 bytes.
    """
    if not is_canonical_svm_program(program):
        raise ValueError(
            f"{program!r} is not the canonical base58 spelling of a 32-byte program address"
        )
    return f"svm:{program}"


@dataclass(frozen=True)
class BridgeSvmProgram:
    """What ``GET /qorechain/crossvm/v1/bridge_svm_program/{program}`` answers."""

    found: bool
    #: A built-in program (System, SPL Token, ATA, Memo): listed unpinned only.
    builtin: bool
    #: Base58; empty when the program is immutable.
    upgrade_authority: str
    #: SHA-256 of the program's runnable code, lower-case hex.
    code_hash: str
    deploy_slot: int
    #: Whether the program may be listed without a pin.
    unpinned_allowed: bool
    #: The allowlist entry, ``svm:<program>``.
    target: str
    #: ``"builtin"``, ``"solana"`` or ``"legacy"``. A legacy-ABI program cannot
    #: be listed.
    abi: str


def _pick(b: Mapping[str, Any], snake: str) -> Any:
    if b.get(snake) is not None:
        return b[snake]
    head, *rest = snake.split("_")
    return b.get(head + "".join(w.title() for w in rest))


def _slot(raw: Any) -> int:
    if raw is None or raw == "":
        return 0
    if isinstance(raw, bool):
        raise ValueError(f"deploy_slot is not an integer: {raw!r}")
    try:
        n = int(raw.strip(), 10) if isinstance(raw, str) else int(raw)
    except (TypeError, ValueError):
        raise ValueError(f"deploy_slot is not an integer: {raw!r}") from None
    if n < 0:
        raise ValueError(f"deploy_slot is negative: {raw!r}")
    return n


def parse_bridge_svm_program(body: Any) -> BridgeSvmProgram:
    """Parse the REST answer of the bridge program query."""
    b: Mapping[str, Any] = body if isinstance(body, Mapping) else {}
    return BridgeSvmProgram(
        found=_pick(b, "found") is True,
        builtin=_pick(b, "builtin") is True,
        upgrade_authority=str(_pick(b, "upgrade_authority") or ""),
        code_hash=str(_pick(b, "code_hash") or "").lower(),
        deploy_slot=_slot(_pick(b, "deploy_slot")),
        unpinned_allowed=_pick(b, "unpinned_allowed") is True,
        target=str(_pick(b, "target") or ""),
        abi=str(_pick(b, "abi") or ""),
    )


def bridge_svm_program_path(program: str) -> str:
    """The REST path of the bridge program query (checks ``program`` first)."""
    bridge_svm_target(program)
    return f"/qorechain/crossvm/v1/bridge_svm_program/{quote(program, safe='')}"


class _RestGet(Protocol):
    def get(self, path: str, params: dict[str, Any] | None = ...) -> Any: ...


class _AsyncRestGet(Protocol):
    async def get(self, path: str, params: dict[str, Any] | None = ...) -> Any: ...


def fetch_bridge_svm_program(rest: _RestGet, program: str) -> BridgeSvmProgram:
    """Read what a governance proposal needs to list ``program`` on the EVM bridge
    (chain v3.2.10). A node answers an error for a large program whose code hash
    no transaction has recorded yet; retry after one does.

    :param rest: A :class:`~qorsdk.rest.RestClient` (or anything with ``get``).
    """
    return parse_bridge_svm_program(rest.get(bridge_svm_program_path(program)))


async def fetch_bridge_svm_program_async(rest: _AsyncRestGet, program: str) -> BridgeSvmProgram:
    """Asynchronous mirror of :func:`fetch_bridge_svm_program`."""
    return parse_bridge_svm_program(await rest.get(bridge_svm_program_path(program)))


@dataclass(frozen=True)
class BridgeSvmAllowlistEntry:
    """An allowlist entry and, unless listed unpinned, its pin.

    ``pin`` is a mapping with ``target``, ``code_id`` (0), ``history_len`` (0),
    ``svm_code_hash`` (32 bytes) and ``svm_deploy_slot``, the shape
    ``bridge_target_pins`` of :func:`qorsdk.msg.crossvm.update_params` takes.
    """

    target: str
    pin: dict[str, Any] | None = None


def bridge_svm_allowlist_entry(
    info: BridgeSvmProgram, *, pin: BridgeSvmPinMode = "auto"
) -> BridgeSvmAllowlistEntry:
    """Turn a :func:`fetch_bridge_svm_program` answer into the allowlist entry
    and its pin. Refuses what the chain would refuse: a program that does not
    exist, a legacy-ABI program, a pinned built-in, an unpinned program that may
    not be listed unpinned.

    :param pin: ``"auto"`` (default) pins every program except a built-in;
        ``"pinned"`` / ``"unpinned"`` force the choice.
    :raises ValueError: Naming the rule.
    """
    if pin not in ("auto", "pinned", "unpinned"):
        raise ValueError(f"pin must be 'auto', 'pinned' or 'unpinned', got {pin!r}")
    if not info.found:
        raise ValueError("the address names no deployed or built-in SVM program")
    if info.abi == "legacy":
        raise ValueError(f"{info.target}: a legacy-ABI program cannot be listed on the bridge")
    pinned = pin == "pinned" or (pin == "auto" and not info.builtin)
    if not pinned:
        if not info.unpinned_allowed:
            raise ValueError(
                f"{info.target}: may not be listed unpinned "
                "(upgradable by a key other than governance)"
            )
        return BridgeSvmAllowlistEntry(target=info.target)
    if info.builtin:
        raise ValueError(f"{info.target}: a built-in program is listed unpinned only")
    if not _HASH_RE.match(info.code_hash):
        raise ValueError(f"{info.target}: the query returned no 32-byte code hash")
    return BridgeSvmAllowlistEntry(
        target=info.target,
        pin={
            "target": info.target,
            "code_id": 0,
            "history_len": 0,
            "svm_code_hash": bytes.fromhex(info.code_hash),
            "svm_deploy_slot": info.deploy_slot,
        },
    )


# --------------------------------------------------------------------------- #
# EVM calldata of the bridge precompile
# --------------------------------------------------------------------------- #


def _word(n: int) -> bytes:
    return n.to_bytes(_WORD, "big")


def _dynamic(data: bytes) -> bytes:
    return _word(len(data)) + data + b"\x00" * ((-len(data)) % _WORD)


def bridge_svm_call_data(
    *,
    program: str,
    accounts: Iterable[SvmAccountMetaInput],
    data: bytes | bytearray | str,
) -> str:
    """Calldata for ``executeCrossVMCall(2, program, payload)`` (chain v3.2.10),
    ``0x`` hex. The payload is :func:`encode_crossvm_svm_instruction`.

    :raises ValueError: A non-canonical program or a bad account.
    """
    target = bridge_svm_target(program)[len("svm:") :].encode()
    payload = encode_crossvm_svm_instruction(accounts, data)
    string_tail = _dynamic(target)
    head = (
        _word(CROSSVM_BRIDGE_TARGET_VM_SVM) + _word(3 * _WORD) + _word(3 * _WORD + len(string_tail))
    )
    body = head + string_tail + _dynamic(payload)
    return "0x" + (selector(CROSSVM_BRIDGE_CALL_SIGNATURE) + body).hex()


def bridge_svm_call_request(
    *,
    program: str,
    accounts: Iterable[SvmAccountMetaInput],
    data: bytes | bytearray | str,
) -> dict[str, Any]:
    """A transaction request for a direct bridge call from an account:
    ``{"to": 0x...0901, "data": ..., "value": 0}`` (the bridge refuses value).
    Contracts call ``IQoreCrossVM(0x0901).executeCrossVMCall(2, program,
    payload)`` with the payload from :func:`encode_crossvm_svm_instruction`."""
    return {
        "to": CROSSVM_BRIDGE_PRECOMPILE,
        "data": bridge_svm_call_data(program=program, accounts=accounts, data=data),
        "value": 0,
    }


def decode_bridge_answer(return_data: bytes | bytearray | str) -> str:
    """Decode the bridge's answer (ABI ``bytes``) to the callee's raw return data,
    ``0x`` hex.

    :raises ValueError: When the answer is not a well-formed ABI ``bytes``.
    """
    raw = _bytes_of(return_data, "bridge answer")
    if len(raw) < 2 * _WORD:
        raise ValueError("bridge answer too short for ABI bytes")
    offset = int.from_bytes(raw[:_WORD], "big")
    if offset + _WORD > len(raw):
        raise ValueError("bridge answer: bytes offset out of range")
    length = int.from_bytes(raw[offset : offset + _WORD], "big")
    start = offset + _WORD
    if start + length > len(raw):
        raise ValueError("bridge answer: bytes length out of range")
    return "0x" + raw[start : start + length].hex()


__all__ = [
    "CROSSVM_BRIDGE_TARGET_VM_SVM",
    "CROSSVM_BRIDGE_PRECOMPILE",
    "CROSSVM_BRIDGE_CALL_SIGNATURE",
    "BridgeSvmPinMode",
    "SvmAccountMeta",
    "SvmAccountMetaInput",
    "DecodedSvmInstruction",
    "encode_crossvm_svm_instruction",
    "encode_crossvm_svm_instruction_hex",
    "decode_crossvm_svm_instruction",
    "is_canonical_svm_program",
    "bridge_svm_target",
    "BridgeSvmProgram",
    "parse_bridge_svm_program",
    "bridge_svm_program_path",
    "fetch_bridge_svm_program",
    "fetch_bridge_svm_program_async",
    "BridgeSvmAllowlistEntry",
    "bridge_svm_allowlist_entry",
    "bridge_svm_call_data",
    "bridge_svm_call_request",
    "decode_bridge_answer",
]
