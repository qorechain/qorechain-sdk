"""The SVM authorisation window (chain v3.2.9, ``x/pqc``).

The SVM counterpart of the EVM window (:mod:`qorsdk.evm_window`): a Cosmos-lane
message, signed with the account's hybrid (post-quantum) signature, lets ONE
ed25519 (Solana) key sign Solana-format transactions for the account, bounded by
blocks, transaction count and total native outflow, and optionally narrowed to
listed programs.

Opening a window needs a proof that the account holds the Solana key
(``svm_key_proof``): the key's own ed25519 signature over
:func:`svm_window_key_proof_sign_bytes`. The bytes name a per-key nonce, so read
it first with :func:`fetch_svm_window_key_proof` (or let
:func:`prepare_svm_window_key_proof` do it). The SDK always builds the bytes
itself and only compares them with the node's copy; it never signs bytes a node
handed it.

Show :func:`svm_window_limits_notice` wherever a window is opened: token amounts
are not counted in ``max_value``.

The SVM lane is off on mainnet (``qorechain-vladi``): the SVM write messages in
:data:`SVM_WRITE_TYPE_URLS` are refused locally there, before anything is signed
(see :func:`assert_svm_writes_allowed_in`).
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any, Protocol
from urllib.parse import quote

import base58

from .address import is_valid_bech32
from .messages._composer import Msg
from .proto.qorechain.pqc.v1 import tx_pb2 as pqc_tx

# --------------------------------------------------------------------------- #
# Constants
# --------------------------------------------------------------------------- #

#: Type URL of the message that opens an SVM window.
OPEN_SVM_WINDOW_TYPE_URL = "/qorechain.pqc.v1.MsgOpenSVMWindow"

#: Type URL of the message that revokes an SVM window (takes effect at once).
CLOSE_SVM_WINDOW_TYPE_URL = "/qorechain.pqc.v1.MsgCloseSVMWindow"

#: Type URL of the message that carries one Solana wire-format transaction.
SOLANA_TRANSACTION_TYPE_URL = "/qorechain.svm.v1.MsgSolanaTransaction"

#: The fixed prefix of the key-proof sign bytes.
SVM_WINDOW_KEY_PROOF_PREFIX = "qorechain-svm-window-key-v1"

#: The SPL Token program. Naming it in ``allowed_programs`` lets the window make
#: lasting token grants.
SPL_TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"

#: The Token-2022 program.
SPL_TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"

#: Chain ids whose SVM lane is off (mainnet): SVM writes are refused locally.
SVM_DISABLED_CHAIN_IDS: tuple[str, ...] = ("qorechain-vladi",)

#: Messages that write to the SVM lane. On a network whose SVM lane is off
#: (:data:`SVM_DISABLED_CHAIN_IDS`) the signing path refuses them before signing.
SVM_WRITE_TYPE_URLS: frozenset[str] = frozenset(
    {
        "/qorechain.svm.v1.MsgSolanaTransaction",
        "/qorechain.svm.v1.MsgExecuteProgram",
        "/qorechain.svm.v1.MsgDeployProgram",
        "/qorechain.svm.v1.MsgCreateAccount",
        "/qorechain.pqc.v1.MsgOpenSVMWindow",
    }
)

_U64_MAX = (1 << 64) - 1

#: A Solana public key: 32 raw bytes or its base58 form.
SvmPubkeyInput = bytes | bytearray | str


class SvmLaneDisabledError(ValueError):
    """An SVM write was refused locally because the network's SVM lane is off."""


# --------------------------------------------------------------------------- #
# Key normalisation
# --------------------------------------------------------------------------- #


def svm_pubkey_bytes(key: SvmPubkeyInput) -> bytes:
    """Normalise a Solana public key (32 raw bytes or base58) to its 32 bytes.

    :raises ValueError: If it is not 32 bytes (or not valid base58).
    """
    if isinstance(key, str):
        try:
            raw = base58.b58decode(key.strip())
        except ValueError:
            raise ValueError(f"svm pubkey {key!r} is not base58") from None
    else:
        raw = bytes(key)
    if len(raw) != 32:
        raise ValueError(f"svm pubkey must be 32 bytes, got {len(raw)}")
    return raw


def svm_pubkey_base58(key: SvmPubkeyInput) -> str:
    """The base58 (Bitcoin alphabet) form Solana prints."""
    return base58.b58encode(svm_pubkey_bytes(key)).decode("ascii")


def _to_nonce(n: int | str | None) -> int:
    if n is None:
        return 0
    if isinstance(n, bool):
        raise ValueError(f"key proof nonce must be an integer, got {n!r}")
    try:
        v = int(n.strip(), 10) if isinstance(n, str) else int(n)
    except (TypeError, ValueError):
        raise ValueError(f"key proof nonce must be an integer, got {n!r}") from None
    if v < 0 or v > _U64_MAX:
        raise ValueError(f"key proof nonce out of range: {v}")
    return v


def _require_canonical(addr: str, what: str = "sender") -> str:
    if not isinstance(addr, str) or not addr or addr != addr.lower() or not is_valid_bech32(addr):
        raise ValueError(f"{what} must be a canonical (lower-case) bech32 address")
    return addr


# --------------------------------------------------------------------------- #
# Key proof
# --------------------------------------------------------------------------- #


@dataclass(frozen=True)
class SvmWindowKeyProofParams:
    """What the key proof binds."""

    #: The chain id exactly as in the transaction, e.g. ``qorechain-diana``.
    chain_id: str
    #: The sender (bech32, lower case) exactly as in ``MsgOpenSVMWindow.sender``.
    sender: str
    #: The Solana key the window binds (32 bytes or base58).
    svm_pubkey: SvmPubkeyInput
    #: The key's window-proof nonce N (0 for its first window).
    nonce: int = 0


def svm_window_key_proof_sign_bytes(
    *,
    chain_id: str,
    sender: str,
    svm_pubkey: SvmPubkeyInput,
    nonce: int | str | None = 0,
) -> bytes:
    """The exact UTF-8 bytes the Solana key signs:
    ``qorechain-svm-window-key-v1|<chain id>|<sender>|<base58 pubkey>`` and,
    for N > 0, ``|<N>`` in decimal.

    :raises ValueError: On an empty chain id, a non-canonical sender, a key that
        is not 32 bytes, or a nonce outside ``0..2**64-1``.
    """
    if not chain_id:
        raise ValueError("chain_id is required")
    _require_canonical(sender)
    n = _to_nonce(nonce)
    parts = [SVM_WINDOW_KEY_PROOF_PREFIX, chain_id, sender, svm_pubkey_base58(svm_pubkey)]
    if n > 0:
        parts.append(str(n))
    return "|".join(parts).encode("utf-8")


def _params_bytes(p: SvmWindowKeyProofParams) -> bytes:
    return svm_window_key_proof_sign_bytes(
        chain_id=p.chain_id, sender=p.sender, svm_pubkey=p.svm_pubkey, nonce=p.nonce
    )


def sign_svm_window_key_proof(seed: bytes, params: SvmWindowKeyProofParams) -> bytes:
    """Sign the key proof with the Solana key's 32-byte ed25519 seed (pure
    Ed25519, RFC 8032). A wallet produces the same thing with
    ``signMessage(svm_window_key_proof_sign_bytes(...))``; pass that result as
    ``svm_key_proof`` instead.

    :raises ValueError: When the seed is not 32 bytes or does not belong to
        ``params.svm_pubkey``.
    """
    from nacl.signing import SigningKey

    seed = bytes(seed)
    if len(seed) != 32:
        raise ValueError(f"ed25519 seed must be 32 bytes, got {len(seed)}")
    signing = SigningKey(seed)
    if bytes(signing.verify_key) != svm_pubkey_bytes(params.svm_pubkey):
        raise ValueError("the ed25519 seed does not match svm_pubkey")
    return bytes(signing.sign(_params_bytes(params)).signature)


def verify_svm_window_key_proof(proof: bytes, params: SvmWindowKeyProofParams) -> bool:
    """Check a key proof locally before broadcasting; ``False`` if it does not verify."""
    from nacl.signing import VerifyKey

    proof = bytes(proof)
    if len(proof) != 64:
        return False
    try:
        VerifyKey(svm_pubkey_bytes(params.svm_pubkey)).verify(_params_bytes(params), proof)
        return True
    except Exception:
        return False


@dataclass(frozen=True)
class SvmWindowKeyProofInfo:
    """The node's answer to the key-proof nonce query."""

    svm_pubkey: str
    #: The next nonce N the proof must sign.
    nonce: int
    key_proof_required: bool
    #: The node's copy of the sign bytes (only with a sender); a cross-check only.
    sign_bytes: str
    chain_id: str


class _RestGet(Protocol):
    def get(self, path: str, params: dict[str, Any] | None = ...) -> Any: ...


class _AsyncRestGet(Protocol):
    async def get(self, path: str, params: dict[str, Any] | None = ...) -> Any: ...


def svm_window_key_proof_path(svm_pubkey: SvmPubkeyInput) -> str:
    """The REST path of the key-proof nonce query."""
    return f"/qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey_base58(svm_pubkey)}"


def _big(payload: Mapping[str, Any], *fields: str) -> int:
    raw: Any = None
    for f in fields:
        if payload.get(f) is not None:
            raw = payload[f]
            break
    if raw is None or raw == "":
        return 0
    if isinstance(raw, bool):
        raise ValueError(f"field {fields[0]!r} is a boolean, expected an integer")
    if isinstance(raw, int):
        return raw
    if isinstance(raw, str):
        try:
            return int(raw.strip(), 10)
        except ValueError:
            raise ValueError(f"field {fields[0]!r} is not an integer: {raw!r}") from None
    raise ValueError(f"field {fields[0]!r} is not an integer: {raw!r}")


def _flag(payload: Mapping[str, Any], *fields: str) -> bool:
    return any(payload.get(f) is True for f in fields)


def _text(payload: Mapping[str, Any], *fields: str, default: str = "") -> str:
    for f in fields:
        v = payload.get(f)
        if v is not None:
            return str(v)
    return default


def _strings(payload: Mapping[str, Any], *fields: str) -> tuple[str, ...]:
    for f in fields:
        v = payload.get(f)
        if isinstance(v, list):
            return tuple(t for t in v if isinstance(t, str))
    return ()


def _as_object(body: Any, what: str) -> Mapping[str, Any]:
    if not isinstance(body, Mapping):
        raise ValueError(f"{what} query returned no JSON object")
    return body


def parse_svm_window_key_proof(body: Any, svm_pubkey: str = "") -> SvmWindowKeyProofInfo:
    """Parse the REST answer of ``/qorechain/pqc/v1/svm_window_key_proof/{key}``."""
    b = _as_object(body, "svm_window_key_proof")
    return SvmWindowKeyProofInfo(
        svm_pubkey=_text(b, "svm_pubkey", "svmPubkey", default=svm_pubkey),
        nonce=_to_nonce(_big(b, "nonce")),
        key_proof_required=_flag(b, "key_proof_required", "keyProofRequired"),
        sign_bytes=_text(b, "sign_bytes", "signBytes"),
        chain_id=_text(b, "chain_id", "chainId"),
    )


def _key_proof_query(
    svm_pubkey: SvmPubkeyInput, sender: str | None
) -> tuple[str, str, dict[str, Any] | None]:
    key = svm_pubkey_base58(svm_pubkey)
    return key, svm_window_key_proof_path(key), ({"sender": sender} if sender else None)


def fetch_svm_window_key_proof(
    rest: _RestGet, svm_pubkey: SvmPubkeyInput, sender: str | None = None
) -> SvmWindowKeyProofInfo:
    """Read a key's next proof nonce
    (``GET /qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey}?sender=``).

    :param rest: A :class:`~qorsdk.rest.RestClient` (or anything with ``get``).
    """
    key, path, params = _key_proof_query(svm_pubkey, sender)
    return parse_svm_window_key_proof(rest.get(path, params), key)


async def fetch_svm_window_key_proof_async(
    rest: _AsyncRestGet, svm_pubkey: SvmPubkeyInput, sender: str | None = None
) -> SvmWindowKeyProofInfo:
    """Asynchronous mirror of :func:`fetch_svm_window_key_proof`."""
    key, path, params = _key_proof_query(svm_pubkey, sender)
    return parse_svm_window_key_proof(await rest.get(path, params), key)


@dataclass(frozen=True)
class PreparedSvmWindowKeyProof:
    """What :func:`prepare_svm_window_key_proof` returns."""

    #: The params to sign (with the node's nonce).
    params: SvmWindowKeyProofParams
    #: The sign bytes built locally.
    sign_bytes: bytes
    #: The node's answer.
    info: SvmWindowKeyProofInfo


def _prepare(
    info: SvmWindowKeyProofInfo, chain_id: str, sender: str, svm_pubkey: SvmPubkeyInput
) -> PreparedSvmWindowKeyProof:
    if info.chain_id and info.chain_id != chain_id:
        raise ValueError(f"the node is on {info.chain_id}, not {chain_id}")
    params = SvmWindowKeyProofParams(
        chain_id=chain_id, sender=sender, svm_pubkey=svm_pubkey, nonce=info.nonce
    )
    sign_bytes = _params_bytes(params)
    if info.sign_bytes and info.sign_bytes.encode("utf-8") != sign_bytes:
        raise ValueError(
            "the node's key-proof sign bytes differ from the ones built locally; not signing"
        )
    return PreparedSvmWindowKeyProof(params=params, sign_bytes=sign_bytes, info=info)


def prepare_svm_window_key_proof(
    rest: _RestGet, *, chain_id: str, sender: str, svm_pubkey: SvmPubkeyInput
) -> PreparedSvmWindowKeyProof:
    """Read the nonce, build the sign bytes locally and check them against the
    node's copy (and the chain id against ``chain_id``). Pair the result with
    :func:`sign_svm_window_key_proof` or a wallet's ``signMessage``.

    :raises ValueError: When the node reports another chain id or other sign bytes.
    """
    _require_canonical(sender)
    info = fetch_svm_window_key_proof(rest, svm_pubkey, sender)
    return _prepare(info, chain_id, sender, svm_pubkey)


async def prepare_svm_window_key_proof_async(
    rest: _AsyncRestGet, *, chain_id: str, sender: str, svm_pubkey: SvmPubkeyInput
) -> PreparedSvmWindowKeyProof:
    """Asynchronous mirror of :func:`prepare_svm_window_key_proof`."""
    _require_canonical(sender)
    info = await fetch_svm_window_key_proof_async(rest, svm_pubkey, sender)
    return _prepare(info, chain_id, sender, svm_pubkey)


# --------------------------------------------------------------------------- #
# Message builders
# --------------------------------------------------------------------------- #


def assert_svm_writes_allowed(chain_id: str) -> None:
    """Refuse SVM writes on a network whose SVM lane is off (mainnet).

    :raises SvmLaneDisabledError: On :data:`SVM_DISABLED_CHAIN_IDS`.
    """
    if chain_id in SVM_DISABLED_CHAIN_IDS:
        raise SvmLaneDisabledError(
            f"the SVM lane is not open on {chain_id}; SVM windows and Solana "
            "transactions are refused there"
        )


def _type_url(message: Any) -> str | None:
    if isinstance(message, Mapping):
        v = message.get("type_url")
    else:
        v = getattr(message, "type_url", None)
    return v if isinstance(v, str) else None


def assert_svm_writes_allowed_in(messages: Iterable[Any], chain_id: str) -> None:
    """The signing-path guard: refuse a transaction that carries any message in
    :data:`SVM_WRITE_TYPE_URLS` when ``chain_id`` is a network whose SVM lane is
    off.

    :raises SvmLaneDisabledError: Before anything is signed.
    """
    if chain_id not in SVM_DISABLED_CHAIN_IDS:
        return
    if any(_type_url(m) in SVM_WRITE_TYPE_URLS for m in messages):
        raise SvmLaneDisabledError(
            f"the SVM lane is not open on {chain_id}; SVM windows, programs and "
            "Solana transactions are refused there"
        )


def _non_neg(name: str, v: int | str | None) -> int:
    if v is None:
        return 0
    if isinstance(v, bool):
        raise ValueError(f"{name} must be an integer, got {v!r}")
    try:
        n = int(v.strip(), 10) if isinstance(v, str) else int(v)
    except (TypeError, ValueError):
        raise ValueError(f"{name} must be an integer, got {v!r}") from None
    if n < 0:
        raise ValueError(f"{name} must not be negative")
    return n


def _program_id(pid: str) -> str:
    try:
        ok = isinstance(pid, str) and len(base58.b58decode(pid)) == 32
    except ValueError:
        ok = False
    if not ok:
        raise ValueError(f"allowed_programs: {pid} is not a 32-byte base58 id")
    return pid


def open_svm_window_msg(
    *,
    sender: str,
    svm_pubkey: SvmPubkeyInput,
    blocks: int | str,
    max_txs: int | str,
    max_value: int | str,
    svm_key_proof: bytes,
    allowed_programs: Iterable[str] = (),
    on_behalf_max_txs: int | str | None = None,
    on_behalf_max_value: int | str | None = None,
    svm_flat_fee: int | str | None = None,
    bridge_max_txs: int | str | None = None,
    bridge_max_value: int | str | None = None,
    chain_id: str | None = None,
) -> Msg:
    """Build ``MsgOpenSVMWindow`` (chain v3.2.9), checking the bounds the chain
    enforces first.

    :param sender: Canonical (lower-case) bech32 sender.
    :param svm_pubkey: The Solana key the window binds (32 bytes or base58).
    :param blocks: How many blocks the window stays open (at least 1).
    :param max_txs: How many Solana transactions it admits (at least 1).
    :param max_value: Total native outflow, fees included, in uqor. Token
        amounts are NOT counted (see :func:`svm_window_limits_notice`).
    :param svm_key_proof: The 64-byte ed25519 key proof
        (:func:`sign_svm_window_key_proof`).
    :param allowed_programs: Base58 program ids; empty admits any program.
    :param on_behalf_max_txs: Executions sent in the account's name under an
        authz grant (0 = none).
    :param on_behalf_max_value: Their total outflow in uqor; left unset when not
        given, so the encoding equals a window without the budget.
    :param svm_flat_fee: The SVM flat fee in uqor (:func:`fetch_svm_flat_fee`);
        when given with ``on_behalf_max_txs > 0``, the on-behalf budget must
        cover ``on_behalf_max_txs`` x the fee, and the bridge budget
        ``bridge_max_txs`` x the fee.
    :param bridge_max_txs: Calls into the SVM through the EVM bridge precompile
        ``0x0901`` for this account (its own EVM-lane key, or code it delegated
        to with EIP-7702) that the window admits (chain v3.2.10). 0 (the
        default) admits none. A separate budget from ``max_txs`` and the
        on-behalf budget. Refused by a network below v3.2.10, even as 0 with
        ``bridge_max_value`` set.
    :param bridge_max_value: Total outflow in uqor those bridge calls may cause,
        the SVM flat fee each one pays included. Left unset when not given, so
        the encoding equals a window without the budget. Token changes need
        ``allowed_programs`` to name the token program.
    :param chain_id: When given, refused locally on networks whose SVM lane is off.
    :raises ValueError: Naming the violated rule.
    """
    if chain_id:
        assert_svm_writes_allowed(chain_id)
    _require_canonical(sender)
    pub = svm_pubkey_bytes(svm_pubkey)
    n_blocks = _non_neg("blocks", blocks)
    n_max_txs = _non_neg("max_txs", max_txs)
    n_max_value = _non_neg("max_value", max_value)
    if n_blocks == 0:
        raise ValueError("blocks must be at least 1")
    if n_max_txs == 0:
        raise ValueError("max_txs must be at least 1")
    proof = bytes(svm_key_proof) if svm_key_proof is not None else b""
    if len(proof) != 64:
        raise ValueError(
            "svm_key_proof must be the 64-byte ed25519 signature (see sign_svm_window_key_proof)"
        )
    programs = [_program_id(p) for p in allowed_programs]
    ob_txs = _non_neg("on_behalf_max_txs", on_behalf_max_txs)
    ob_value = None
    if on_behalf_max_value is not None:
        ob_value = _non_neg("on_behalf_max_value", on_behalf_max_value)
    if ob_txs > 0 and svm_flat_fee is not None:
        minimum = ob_txs * _non_neg("svm_flat_fee", svm_flat_fee)
        if (ob_value or 0) < minimum:
            raise ValueError(
                "on_behalf_max_value must be at least on_behalf_max_txs x the SVM flat fee "
                f"({minimum} uqor), plus what the grantee is meant to move"
            )
    br_txs = _non_neg("bridge_max_txs", bridge_max_txs)
    br_value = None
    if bridge_max_value is not None:
        br_value = _non_neg("bridge_max_value", bridge_max_value)
    if br_txs > 0 and svm_flat_fee is not None:
        minimum = br_txs * _non_neg("svm_flat_fee", svm_flat_fee)
        if (br_value or 0) < minimum:
            raise ValueError(
                "bridge_max_value must be at least bridge_max_txs x the SVM flat fee "
                f"({minimum} uqor), plus what the bridge calls are meant to move"
            )
    fields: dict[str, Any] = {
        "sender": sender,
        "svm_pubkey": pub,
        "blocks": n_blocks,
        "max_txs": n_max_txs,
        "max_value": str(n_max_value),
        "allowed_programs": programs,
        "svm_key_proof": proof,
        "on_behalf_max_txs": ob_txs,
    }
    # Nullable on chain: unset keeps the encoding of a window without an
    # on-behalf budget.
    if ob_value is not None:
        fields["on_behalf_max_value"] = str(ob_value)
    # v3.2.10. Zero / unset encode as nothing, so a window without a bridge
    # budget is the same message an older network accepts.
    if br_txs:
        fields["bridge_max_txs"] = br_txs
    if br_value is not None:
        fields["bridge_max_value"] = str(br_value)
    return Msg(type_url=OPEN_SVM_WINDOW_TYPE_URL, value=pqc_tx.MsgOpenSVMWindow(**fields))


def close_svm_window_msg(sender: str) -> Msg:
    """Build ``MsgCloseSVMWindow``; the revocation takes effect at once.

    :raises ValueError: If ``sender`` is not canonical lower-case bech32.
    """
    _require_canonical(sender)
    return Msg(type_url=CLOSE_SVM_WINDOW_TYPE_URL, value=pqc_tx.MsgCloseSVMWindow(sender=sender))


# --------------------------------------------------------------------------- #
# Limits notice and refusal classifier
# --------------------------------------------------------------------------- #


def svm_window_limits_notice(allowed_programs: Iterable[str] = ()) -> list[str]:
    """The user-facing limits to show when opening a window (from the chain's
    SDK note)."""
    progs = list(allowed_programs)
    names = set(progs)
    if SPL_TOKEN_PROGRAM_ID in names or SPL_TOKEN_2022_PROGRAM_ID in names:
        return [
            "Grants made under an explicit token scope outlive the window. Delegates and "
            "authority changes made through the window stay in place after it closes, "
            "expires, or the post-quantum key is rotated. Revoke them with the account's "
            "own signature.",
        ]
    if progs:
        return []
    return [
        "Token amounts are not counted in the window's value limit, which counts native "
        "QOR only. With the default scope the authorised Solana key can transfer and burn "
        "this account's SPL tokens, and mint with a mint authority the account holds, for "
        "the transaction fee alone.",
        "The default scope refuses lasting grants: approving a delegate, changing a token "
        "account's owner or close authority, or changing a mint or freeze authority. These "
        "need the account's own post-quantum signature, or a window whose allowed programs "
        "name the token program.",
    ]


_GRANT_REFUSALS = (
    "cannot approve a delegate",
    "cannot hand over the ownership",
    "cannot hand over the close authority",
    "cannot change the mint or freeze authority",
    "cannot change the extension authorities",
    "cannot leave a delegate on new token account",
    "cannot leave a close authority other than its owner on new token account",
    "cannot leave a mint or freeze authority it does not hold on new mint",
    "cannot leave extension authorities on new mint",
)

#: The text to show for a lasting grant refused by a default-scope window.
SVM_WINDOW_GRANT_REFUSED_TEXT = (
    "This action needs your own signature (or a window that allows the token program)."
)


def _error_text(err: Any) -> str:
    if isinstance(err, str):
        return err
    if isinstance(err, BaseException):
        return str(err)
    if isinstance(err, Mapping):
        for k in ("raw_log", "rawLog", "message"):
            v = err.get(k)
            if isinstance(v, str):
                return v
        return ""
    for k in ("raw_log", "rawLog", "message"):
        v = getattr(err, k, None)
        if isinstance(v, str):
            return v
    return ""


def classify_svm_window_refusal(err: Any) -> str | None:
    """Map a refused window-signed Solana transaction to user text.

    Returns :data:`SVM_WINDOW_GRANT_REFUSED_TEXT` for a lasting token grant the
    window may not make, otherwise ``None``. ``err`` may be a string, an
    exception, or a mapping / object with ``raw_log`` / ``rawLog`` / ``message``.
    """
    text = _error_text(err).lower()
    if not text:
        return None
    if "the grant would outlive the window" in text or any(r in text for r in _GRANT_REFUSALS):
        return SVM_WINDOW_GRANT_REFUSED_TEXT
    return None


# --------------------------------------------------------------------------- #
# Status reads
# --------------------------------------------------------------------------- #


@dataclass(frozen=True)
class SvmWindowStatus:
    """An account's SVM window as the chain reports it. Integers are exact."""

    found: bool
    address: str
    svm_pubkey: str
    live: bool
    opened_height: int
    expiry_height: int
    max_txs: int
    used_txs: int
    max_value: int
    used_value: int
    remaining_blocks: int
    remaining_txs: int
    remaining_value: int
    allowed_programs: tuple[str, ...]
    key_proven: bool
    key_proof_required: bool
    #: Whether the bound key can sign through the window right now.
    key_usable: bool
    #: The next proof nonce for the bound key.
    key_proof_nonce: int
    #: The EVM bridge budget (chain v3.2.10; zero when the window has none).
    bridge_max_txs: int = 0
    bridge_used_txs: int = 0
    bridge_max_value: int = 0
    bridge_used_value: int = 0
    #: What is left of it, floored at zero.
    bridge_remaining_txs: int = 0
    bridge_remaining_value: int = 0


def parse_svm_window(body: Any) -> SvmWindowStatus:
    """Parse the REST answer of ``/qorechain/pqc/v1/svm_window/{address}`` (or
    ``svm_window_by_key``). Numbers arrive as JSON strings and stay exact."""
    b: Mapping[str, Any] = body if isinstance(body, Mapping) else {}
    br_max_txs = _big(b, "bridge_max_txs", "bridgeMaxTxs")
    br_used_txs = _big(b, "bridge_used_txs", "bridgeUsedTxs")
    br_max_value = _big(b, "bridge_max_value", "bridgeMaxValue")
    br_used_value = _big(b, "bridge_used_value", "bridgeUsedValue")
    return SvmWindowStatus(
        found=b.get("found") is True,
        address=_text(b, "address"),
        svm_pubkey=_text(b, "svm_pubkey", "svmPubkey"),
        live=b.get("live") is True,
        opened_height=_big(b, "opened_height", "openedHeight"),
        expiry_height=_big(b, "expiry_height", "expiryHeight"),
        max_txs=_big(b, "max_txs", "maxTxs"),
        used_txs=_big(b, "used_txs", "usedTxs"),
        max_value=_big(b, "max_value", "maxValue"),
        used_value=_big(b, "used_value", "usedValue"),
        remaining_blocks=_big(b, "remaining_blocks", "remainingBlocks"),
        remaining_txs=_big(b, "remaining_txs", "remainingTxs"),
        remaining_value=_big(b, "remaining_value", "remainingValue"),
        allowed_programs=_strings(b, "allowed_programs", "allowedPrograms"),
        key_proven=_flag(b, "key_proven", "keyProven"),
        key_proof_required=_flag(b, "key_proof_required", "keyProofRequired"),
        key_usable=_flag(b, "key_usable", "keyUsable"),
        key_proof_nonce=_big(b, "key_proof_nonce", "keyProofNonce"),
        bridge_max_txs=br_max_txs,
        bridge_used_txs=br_used_txs,
        bridge_max_value=br_max_value,
        bridge_used_value=br_used_value,
        bridge_remaining_txs=max(br_max_txs - br_used_txs, 0),
        bridge_remaining_value=max(br_max_value - br_used_value, 0),
    )


def svm_window_path(address: str) -> str:
    """REST path of the SVM window of an account."""
    return f"/qorechain/pqc/v1/svm_window/{quote(address, safe='')}"


def svm_window_by_key_path(svm_pubkey: SvmPubkeyInput) -> str:
    """REST path of the SVM window bound to a Solana key."""
    return f"/qorechain/pqc/v1/svm_window_by_key/{svm_pubkey_base58(svm_pubkey)}"


def _window_path(address: str | None, svm_pubkey: SvmPubkeyInput | None) -> str:
    if address:
        return svm_window_path(address)
    if svm_pubkey is not None:
        return svm_window_by_key_path(svm_pubkey)
    raise ValueError("fetch_svm_window: pass address or svm_pubkey")


def fetch_svm_window(
    rest: _RestGet, *, address: str | None = None, svm_pubkey: SvmPubkeyInput | None = None
) -> SvmWindowStatus:
    """Read an SVM window over REST by account (``address``) or by Solana key
    (``svm_pubkey``). Answers ``found=False`` when there is none."""
    return parse_svm_window(rest.get(_window_path(address, svm_pubkey)))


async def fetch_svm_window_async(
    rest: _AsyncRestGet,
    *,
    address: str | None = None,
    svm_pubkey: SvmPubkeyInput | None = None,
) -> SvmWindowStatus:
    """Asynchronous mirror of :func:`fetch_svm_window`."""
    return parse_svm_window(await rest.get(_window_path(address, svm_pubkey)))


#: REST path of the x/svm parameters.
SVM_PARAMS_PATH = "/qorechain/svm/v1/params"


def svm_flat_fee_from_params(body: Any) -> int:
    """``max(1, compute_budget_max // 1000)`` from an ``/qorechain/svm/v1/params``
    answer (``{"params": {...}}`` or the bare params)."""
    b = _as_object(body, "svm params")
    params = b.get("params", b)
    if not isinstance(params, Mapping):
        raise ValueError("svm params query returned no params object")
    fee = _big(params, "compute_budget_max", "computeBudgetMax") // 1000
    return fee if fee >= 1 else 1


def fetch_svm_flat_fee(rest: _RestGet) -> int:
    """The SVM flat fee in uqor, ``max(1, compute_budget_max / 1000)``, read from
    ``/qorechain/svm/v1/params``. Size ``on_behalf_max_value`` with it."""
    return svm_flat_fee_from_params(rest.get(SVM_PARAMS_PATH))


async def fetch_svm_flat_fee_async(rest: _AsyncRestGet) -> int:
    """Asynchronous mirror of :func:`fetch_svm_flat_fee`."""
    return svm_flat_fee_from_params(await rest.get(SVM_PARAMS_PATH))


__all__ = [
    "OPEN_SVM_WINDOW_TYPE_URL",
    "CLOSE_SVM_WINDOW_TYPE_URL",
    "SOLANA_TRANSACTION_TYPE_URL",
    "SVM_WINDOW_KEY_PROOF_PREFIX",
    "SPL_TOKEN_PROGRAM_ID",
    "SPL_TOKEN_2022_PROGRAM_ID",
    "SVM_DISABLED_CHAIN_IDS",
    "SVM_WRITE_TYPE_URLS",
    "SVM_WINDOW_GRANT_REFUSED_TEXT",
    "SVM_PARAMS_PATH",
    "SvmPubkeyInput",
    "SvmLaneDisabledError",
    "svm_pubkey_bytes",
    "svm_pubkey_base58",
    "SvmWindowKeyProofParams",
    "svm_window_key_proof_sign_bytes",
    "sign_svm_window_key_proof",
    "verify_svm_window_key_proof",
    "SvmWindowKeyProofInfo",
    "svm_window_key_proof_path",
    "parse_svm_window_key_proof",
    "fetch_svm_window_key_proof",
    "fetch_svm_window_key_proof_async",
    "PreparedSvmWindowKeyProof",
    "prepare_svm_window_key_proof",
    "prepare_svm_window_key_proof_async",
    "assert_svm_writes_allowed",
    "assert_svm_writes_allowed_in",
    "open_svm_window_msg",
    "close_svm_window_msg",
    "svm_window_limits_notice",
    "classify_svm_window_refusal",
    "SvmWindowStatus",
    "parse_svm_window",
    "svm_window_path",
    "svm_window_by_key_path",
    "fetch_svm_window",
    "fetch_svm_window_async",
    "svm_flat_fee_from_params",
    "fetch_svm_flat_fee",
    "fetch_svm_flat_fee_async",
]
