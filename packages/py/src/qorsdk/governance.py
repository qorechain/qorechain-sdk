"""Client-side checks for the governance params messages (chain v3.2.5, extended
in v3.2.8).

``MsgUpdateParams`` of ``x/crossvm`` and ``x/rdk`` and ``MsgUpdateConfig`` of
``x/abstractaccount`` replace a module's settings wholesale, and only execute
from a passed proposal (``authority`` is the governance module account). A
proposal copies the current values from the module's params query and changes
only what it means to change. The checks below mirror the chain's, so a
proposal that would fail on execution is refused before it is submitted.

**Every field is required (v3.2.8).** The crossvm, svm and rdk ``MsgUpdateParams``
replace the module's parameters wholesale, so a field left out is set to zero: a
proposal that omitted the crossvm ``bridge_target_pins`` would wipe them, and one
that omitted the svm custody ceilings would remove them. The composers therefore
refuse a missing (or ``None``) field, naming it. Build a params proposal with
:func:`crossvm_update_params_from_current`, :func:`svm_update_params_from_current`
or :func:`rdk_update_params_from_current`: they read the parameters in force over
REST and apply only the ``changes`` you pass.
"""

from __future__ import annotations

import base64
import binascii
from collections.abc import Iterable, Mapping
from decimal import Decimal, InvalidOperation
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from .messages._composer import Msg

from .address import is_valid_account_address
from .crossvm_svm import is_canonical_svm_program
from .protocol_features import (
    ProtocolFeatureQueryError,
    lookup_protocol_feature_rest,
    lookup_protocol_feature_rest_async,
)
from .upgrades import CHAIN_UPGRADE_V3_2_10, is_upgrade_applied, is_upgrade_applied_async

#: Type URLs.
UPDATE_CROSSVM_PARAMS_TYPE_URL = "/qorechain.crossvm.v1.MsgUpdateParams"
UPDATE_RDK_PARAMS_TYPE_URL = "/qorechain.rdk.v1.MsgUpdateParams"
UPDATE_SVM_PARAMS_TYPE_URL = "/qorechain.svm.v1.MsgUpdateParams"

#: Every field of crossvm ``MsgUpdateParams`` but ``authority`` (v3.2.8, fields 2..18).
CROSSVM_UPDATE_PARAMS_FIELDS: tuple[str, ...] = (
    "max_message_size",
    "max_queue_size",
    "queue_timeout_blocks",
    "enabled",
    "bridge_allowed_targets",
    "bridge_target_pins",
    "max_pending_per_sender",
    "max_cosmos_tx_gas",
    "record_retention_blocks",
    "max_block_wasm_gas",
    "max_tx_wasm_share_bps",
    "max_block_level_wasm_gas",
    "queue_wasm_reserve_bps",
    "wasm_congestion_max_factor",
    "wasm_congestion_target_bps",
    "max_block_upload_bps",
    "max_queue_timeouts_per_block",
)

#: The optional crossvm ``MsgUpdateParams`` fields of chain v3.2.10 (19, 20):
#: the strict CPI list and the flag that clears a strict entry. Left out they
#: encode as nothing, so a message without them is the one an older chain takes.
CROSSVM_UPDATE_PARAMS_SVM_FIELDS: tuple[str, ...] = (
    "bridge_svm_strict_cpi",
    "clear_bridge_svm_strict_cpi",
)

#: The protocol switch that opens the EVM bridge to SVM programs (chain v3.2.10).
CROSSVM_BRIDGE_SVM_FEATURE = "crossvm-bridge-svm"

#: Programs the SVM runtime runs natively (System, SPL Token, associated token,
#: Memo, address lookup tables). The bridge lists them unpinned only, and the
#: chain refuses them in strict CPI mode.
SVM_BRIDGE_BUILTIN_PROGRAMS: tuple[str, ...] = (
    "11111111111111111111111111111111",
    "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
    "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL",
    "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr",
    "AddressLookupTab1e1111111111111111111111111",
)

#: Every field of rdk ``MsgUpdateParams`` but ``authority`` (v3.2.8, fields 2..14).
RDK_UPDATE_PARAMS_FIELDS: tuple[str, ...] = (
    "max_rollups",
    "min_stake_for_rollup",
    "rollup_creation_burn_rate",
    "default_challenge_window",
    "max_da_blob_size",
    "blob_retention_blocks",
    "max_batches_per_block",
    "finalized_batch_retention_blocks",
    "max_posted_data_bytes",
    "max_posted_data_bytes_per_block",
    "posted_data_fee_per_byte",
    "posted_data_retention_blocks",
    "min_submitter_bond",
)

#: Every field of the svm ``SVMParams`` (v3.2.8, fields 1..12).
SVM_PARAMS_FIELDS: tuple[str, ...] = (
    "max_program_size",
    "max_account_data_size",
    "compute_budget_max",
    "lamports_per_byte",
    "rent_exemption_multi",
    "enabled",
    "svm_slot_offset",
    "default_sig_scheme",
    "max_cpi",
    "max_custody_uqor",
    "max_custody_hard_uqor",
    "max_account_excess_uqor",
)

#: REST routes of the params queries the copy-from-query helpers read.
CROSSVM_PARAMS_PATH = "/qorechain/crossvm/v1/params"
SVM_PARAMS_PATH = "/qorechain/svm/v1/params"
RDK_PARAMS_PATH = "/qorechain/rdk/v1/params"

#: crossvm ceilings a governance update must respect.
CROSSVM_MAX_MESSAGE_SIZE = 1 << 20
CROSSVM_MAX_QUEUE_SIZE = 10_000
CROSSVM_MAX_QUEUE_TIMEOUT_BLOCKS = 100_000
CROSSVM_MAX_BRIDGE_ALLOWED_TARGETS = 64
CROSSVM_MAX_BRIDGE_ALLOWED_TARGET_SIZE = 256

#: rdk bounds of ``default_challenge_window`` (seconds) and ``max_da_blob_size``.
RDK_MIN_CHALLENGE_WINDOW_SEC = 60
RDK_MAX_CHALLENGE_WINDOW_SEC = 30 * 24 * 3600
RDK_MAX_DA_BLOB_SIZE = 8 << 20


def _positive_int(value: object, name: str, what: str, ceiling: int | None = None) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        raise ValueError(f"{what}: {name} must be a positive integer, got {value!r}")
    if ceiling is not None and value > ceiling:
        raise ValueError(f"{what}: {name} {value} exceeds {ceiling}")
    return value


def _authority(authority: str, what: str) -> None:
    if not authority:
        raise ValueError(f"{what}: authority (the governance module account) is required")


def require_fields(what: str, given: Mapping[str, Any], names: tuple[str, ...]) -> None:
    """Refuse a params update that leaves out a field (absent or ``None``).

    :raises ValueError: Naming every missing field.
    """
    missing = [n for n in names if given.get(n) is None]
    if missing:
        raise ValueError(
            f"{what}: the message replaces every parameter, so each must be given explicitly "
            f"(a field left out would be set to zero); missing: {', '.join(missing)}. "
            "Copy the current values with the *_update_params_from_current helpers."
        )


def _non_negative_int(value: object, name: str, what: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise ValueError(f"{what}: {name} must be a non-negative integer, got {value!r}")
    return value


def _pin_field(pin: Any, name: str) -> Any:
    if isinstance(pin, Mapping):
        return pin.get(name)
    return getattr(pin, name, None)


def _pin_uint(pin: Any, field: str, target: Any, what: str) -> int:
    v = _pin_field(pin, field)
    if v is None or v == "":
        return 0
    if isinstance(v, bool) or not isinstance(v, int) or v < 0:
        raise ValueError(f"{what}: bridge target pin {target!r} has an invalid {field}: {v!r}")
    return v


def validate_crossvm_target_pins(pins: Any, targets: list[str], what: str) -> None:
    """The chain's checks on ``bridge_target_pins``: each pin names an allowlist
    entry, once. A ``cosmwasm:`` pin has a non-zero ``code_id`` and
    ``history_len`` and no SVM fields (v3.2.8); an ``svm:`` pin (v3.2.10) has
    ``code_id`` and ``history_len`` 0 and a 32-byte ``svm_code_hash``."""
    listed = set(targets)
    pinned: set[str] = set()
    for pin in pins or ():
        target = _pin_field(pin, "target")
        if not isinstance(target, str) or target not in listed:
            raise ValueError(f"{what}: bridge target pin {target!r} names no allowlist entry")
        if target in pinned:
            raise ValueError(f"{what}: bridge target {target!r} is pinned twice")
        pinned.add(target)
        raw_hash = _pin_field(pin, "svm_code_hash")
        hash_len = len(raw_hash) if isinstance(raw_hash, (bytes, bytearray)) else 0
        if raw_hash is not None and not isinstance(raw_hash, (bytes, bytearray)):
            raise ValueError(f"{what}: bridge target pin {target!r}: svm_code_hash must be bytes")
        if target.startswith("svm:"):
            if (
                _pin_uint(pin, "code_id", target, what) != 0
                or _pin_uint(pin, "history_len", target, what) != 0
            ):
                raise ValueError(
                    f"{what}: bridge target pin {target!r} names an SVM program and cannot "
                    "carry a CosmWasm code"
                )
            if hash_len != 32:
                raise ValueError(
                    f"{what}: bridge target pin {target!r} has no 32-byte SVM code hash"
                )
            _pin_uint(pin, "svm_deploy_slot", target, what)
            continue
        if hash_len != 0 or _pin_uint(pin, "svm_deploy_slot", target, what) != 0:
            raise ValueError(
                f"{what}: bridge target pin {target!r} names no SVM program and cannot carry "
                "an SVM code hash"
            )
        for field in ("code_id", "history_len"):
            v = _pin_field(pin, field)
            if isinstance(v, bool) or not isinstance(v, int) or v <= 0:
                raise ValueError(f"{what}: bridge target pin {target!r} has no {field}")


def _strings(value: Any, name: str, what: str) -> list[str]:
    if value is None:
        return []
    if isinstance(value, str) or not isinstance(value, Iterable):
        raise ValueError(f"{what}: {name} must be a list of strings")
    out = list(value)
    for e in out:
        if not isinstance(e, str):
            raise ValueError(f"{what}: {name} entry {e!r} is not a string")
    return out


def validate_crossvm_update_params(
    *,
    authority: str,
    max_message_size: int,
    max_queue_size: int,
    queue_timeout_blocks: int,
    enabled: bool = False,
    bridge_allowed_targets: list[str] | tuple[str, ...] | None = None,
    bridge_target_pins: Iterable[Any] | None = None,
    bridge_svm_strict_cpi: Iterable[str] | None = None,
    clear_bridge_svm_strict_cpi: bool = False,
    svm_bridge: bool = False,
    current_strict_cpi: Iterable[str] | None = None,
    current_strict_delisted: Iterable[str] | None = None,
) -> None:
    """The chain's checks on crossvm ``MsgUpdateParams``.

    Each ``bridge_allowed_targets`` entry is ``"cosmwasm:<contract>"``, at most
    64 entries of at most 256 bytes, no duplicates. An empty list keeps the
    bridge shut. ``bridge_target_pins``, when given, is checked with
    :func:`validate_crossvm_target_pins`.

    From chain v3.2.10 (``svm_bridge=True``, see
    :func:`is_crossvm_bridge_svm_enabled`) an entry may also be
    ``"svm:<program>"`` (canonical base58 of 32 bytes), and
    ``bridge_svm_strict_cpi`` lists ``svm:`` entries the bridge runs in strict
    CPI mode: each a listed ``svm:`` entry, once, and not a built-in program
    (:data:`SVM_BRIDGE_BUILTIN_PROGRAMS`). Off (the default), ``svm:`` entries,
    a strict list and ``clear_bridge_svm_strict_cpi`` are refused as a chain
    below v3.2.10 refuses them.

    :param current_strict_cpi: ``bridge_svm_strict_cpi`` in force. When given,
        an update that keeps a strict entry listed but drops it from strict mode
        is refused unless ``clear_bridge_svm_strict_cpi`` is set.
    :param current_strict_delisted: ``bridge_svm_strict_delisted`` in force
        (entries taken off the allowlist while strict). When given, relisting
        one without strict mode is refused unless ``clear_bridge_svm_strict_cpi``
        is set.
    :raises ValueError: Naming the field.
    """
    what = "crossvm update_params"
    _authority(authority, what)
    _positive_int(max_message_size, "max_message_size", what, CROSSVM_MAX_MESSAGE_SIZE)
    _positive_int(max_queue_size, "max_queue_size", what, CROSSVM_MAX_QUEUE_SIZE)
    _positive_int(
        queue_timeout_blocks, "queue_timeout_blocks", what, CROSSVM_MAX_QUEUE_TIMEOUT_BLOCKS
    )
    targets = list(bridge_allowed_targets or ())
    if len(targets) > CROSSVM_MAX_BRIDGE_ALLOWED_TARGETS:
        raise ValueError(
            f"{what}: bridge allowlist has {len(targets)} entries, "
            f"max {CROSSVM_MAX_BRIDGE_ALLOWED_TARGETS}"
        )
    seen: set[str] = set()
    for entry in targets:
        if not isinstance(entry, str):
            raise ValueError(f"{what}: bridge allowed target {entry!r} is not a string")
        vm, sep, contract = entry.partition(":")
        if not sep or not contract:
            raise ValueError(f"{what}: bridge allowed target {entry!r} must be <vm>:<contract>")
        if len(entry.encode()) > CROSSVM_MAX_BRIDGE_ALLOWED_TARGET_SIZE:
            raise ValueError(
                f"{what}: bridge allowed target {entry!r} is longer than "
                f"{CROSSVM_MAX_BRIDGE_ALLOWED_TARGET_SIZE} bytes"
            )
        if entry in seen:
            raise ValueError(f"{what}: bridge allowed target {entry!r} is listed twice")
        seen.add(entry)
        if vm == "svm" and svm_bridge:
            if not is_canonical_svm_program(contract):
                raise ValueError(
                    f"{what}: bridge allowed target {entry!r}: invalid program address "
                    "(canonical base58 of 32 bytes)"
                )
            continue
        if vm != "cosmwasm":
            hint = (
                " (svm: entries need chain v3.2.10; pass svm_bridge=True on such a network)"
                if vm == "svm"
                else ""
            )
            raise ValueError(
                f"{what}: bridge allowed target {entry!r}: the bridge only calls cosmwasm "
                f"contracts{hint}"
            )
        if not is_valid_account_address(contract):
            raise ValueError(f"{what}: bridge allowed target {entry!r}: invalid contract address")
    if bridge_target_pins is not None:
        validate_crossvm_target_pins(list(bridge_target_pins), targets, what)
    strict = _strings(bridge_svm_strict_cpi, "bridge_svm_strict_cpi", what)
    if strict and not svm_bridge:
        raise ValueError(
            f"{what}: bridge_svm_strict_cpi needs chain v3.2.10 "
            "(pass svm_bridge=True on such a network)"
        )
    clear = clear_bridge_svm_strict_cpi is True
    if clear and not svm_bridge:
        raise ValueError(f"{what}: clear_bridge_svm_strict_cpi needs chain v3.2.10")
    strict_seen: set[str] = set()
    for e in strict:
        if not e.startswith("svm:") or e not in seen:
            raise ValueError(f"{what}: bridge strict CPI entry {e!r} names no listed svm: entry")
        if e in strict_seen:
            raise ValueError(f"{what}: bridge strict CPI entry {e!r} is listed twice")
        if e[len("svm:") :] in SVM_BRIDGE_BUILTIN_PROGRAMS:
            raise ValueError(
                f"{what}: {e} is a built-in program; strict CPI mode is refused for "
                "built-in programs"
            )
        strict_seen.add(e)
    if current_strict_delisted is not None and not clear:
        relisted = [
            e
            for e in _strings(current_strict_delisted, "current_strict_delisted", what)
            if e in seen and e not in strict_seen
        ]
        if relisted:
            raise ValueError(
                f"{what}: {', '.join(relisted)} was taken off the allowlist while in strict "
                "CPI mode; list it in bridge_svm_strict_cpi again, or set "
                "clear_bridge_svm_strict_cpi"
            )
    if current_strict_cpi is not None and not clear:
        dropped = [
            e
            for e in _strings(current_strict_cpi, "current_strict_cpi", what)
            if e in seen and e not in strict_seen
        ]
        if dropped:
            raise ValueError(
                f"{what}: the update takes {', '.join(dropped)} out of strict CPI mode while "
                "it stays listed; set clear_bridge_svm_strict_cpi if that is intended"
            )


def validate_svm_params(params: Mapping[str, Any]) -> None:
    """Checks on the svm ``SVMParams`` of a ``MsgUpdateParams`` (v3.2.8).

    Every field must be given, and ``enabled = true`` needs a non-zero
    ``max_custody_hard_uqor``.

    :raises ValueError: Naming the field.
    """
    what = "svm update_params"
    if not isinstance(params, Mapping):
        raise ValueError(
            f"{what}: pass params as a mapping with every SVMParams field "
            f"({', '.join(SVM_PARAMS_FIELDS)})"
        )
    require_fields(what, params, SVM_PARAMS_FIELDS)
    for name in (
        "max_program_size",
        "max_account_data_size",
        "compute_budget_max",
        "lamports_per_byte",
        "default_sig_scheme",
        "max_cpi",
        "max_custody_uqor",
        "max_custody_hard_uqor",
        "max_account_excess_uqor",
    ):
        _non_negative_int(params[name], name, what)
    if params["enabled"] and int(params["max_custody_hard_uqor"]) == 0:
        raise ValueError(
            f"{what}: governance must set a hard custody ceiling before opening the lane "
            "(enabled = true needs max_custody_hard_uqor > 0)"
        )


def validate_rdk_update_params(
    *,
    authority: str,
    max_rollups: int,
    min_stake_for_rollup: int,
    rollup_creation_burn_rate: str,
    default_challenge_window: int,
    max_da_blob_size: int,
    blob_retention_blocks: int,
    max_batches_per_block: int,
) -> None:
    """The chain's checks on rdk ``MsgUpdateParams``.

    ``rollup_creation_burn_rate`` is a decimal string in [0, 1);
    ``default_challenge_window`` is 60 seconds to 30 days; ``max_da_blob_size``
    is 1 byte to 8 MiB; every other value is positive.

    :raises ValueError: Naming the field.
    """
    what = "rdk update_params"
    _authority(authority, what)
    _positive_int(max_rollups, "max_rollups", what)
    _positive_int(min_stake_for_rollup, "min_stake_for_rollup", what)
    try:
        rate = (
            Decimal(rollup_creation_burn_rate)
            if isinstance(rollup_creation_burn_rate, str)
            else None
        )
    except InvalidOperation:
        rate = None
    if rate is None or not rate.is_finite() or rate < 0 or rate >= 1:
        raise ValueError(
            f"{what}: rollup_creation_burn_rate must be a decimal in [0, 1), "
            f"got {rollup_creation_burn_rate!r}"
        )
    _positive_int(default_challenge_window, "default_challenge_window", what)
    if not RDK_MIN_CHALLENGE_WINDOW_SEC <= default_challenge_window <= RDK_MAX_CHALLENGE_WINDOW_SEC:
        raise ValueError(
            f"{what}: default_challenge_window must be {RDK_MIN_CHALLENGE_WINDOW_SEC}.."
            f"{RDK_MAX_CHALLENGE_WINDOW_SEC} seconds, got {default_challenge_window}"
        )
    _positive_int(max_da_blob_size, "max_da_blob_size", what, RDK_MAX_DA_BLOB_SIZE)
    _positive_int(blob_retention_blocks, "blob_retention_blocks", what)
    _positive_int(max_batches_per_block, "max_batches_per_block", what)


# --------------------------------------------------------------------------- #
# copy-from-query: build a params proposal from the values in force
# --------------------------------------------------------------------------- #


def _camel(name: str) -> str:
    head, *rest = name.split("_")
    return head + "".join(w.title() for w in rest)


def _get(payload: Mapping[str, Any], name: str) -> Any:
    if name in payload:
        return payload[name]
    return payload.get(_camel(name))


def _as_uint(value: Any, name: str, what: str) -> int:
    if value is None or value == "":
        return 0
    if isinstance(value, bool):
        raise ValueError(f"{what}: {name} in the params answer is not an integer: {value!r}")
    try:
        return int(value)
    except (TypeError, ValueError):
        raise ValueError(
            f"{what}: {name} in the params answer is not an integer: {value!r}"
        ) from None


def _unwrap(payload: Any, what: str) -> Mapping[str, Any]:
    if not isinstance(payload, Mapping):
        raise ValueError(f"{what}: the params answer is not an object")
    inner = payload.get("params")
    return inner if isinstance(inner, Mapping) else payload


def _apply_changes(
    what: str, current: dict[str, Any], changes: Mapping[str, Any] | None, names: tuple[str, ...]
) -> dict[str, Any]:
    out = dict(current)
    for key, value in (changes or {}).items():
        if key not in names:
            raise ValueError(f"{what}: unknown parameter {key!r} in changes")
        out[key] = value
    return out


_CROSSVM_BOOL = ("enabled",)
_CROSSVM_LISTS = ("bridge_allowed_targets", "bridge_target_pins")


def parse_crossvm_params(payload: Any) -> dict[str, Any]:
    """The crossvm params answer as ``MsgUpdateParams`` fields (v3.2.8).

    The query lists the values IN FORCE (defaults substituted for zero), so
    copying them is correct. ``wasm_congestion_factor_micro`` is a live reading,
    not a parameter, and is left out.
    """
    what = "crossvm params"
    p = _unwrap(payload, what)
    out: dict[str, Any] = {}
    for name in CROSSVM_UPDATE_PARAMS_FIELDS:
        raw = _get(p, name)
        if name in _CROSSVM_BOOL:
            out[name] = raw is True
        elif name == "bridge_allowed_targets":
            out[name] = [str(t) for t in (raw or ())]
        elif name == "bridge_target_pins":
            out[name] = [
                {
                    "target": str(_get(pin, "target") or ""),
                    "code_id": _as_uint(_get(pin, "code_id"), "code_id", what),
                    "history_len": _as_uint(_get(pin, "history_len"), "history_len", what),
                    # v3.2.10 SVM pins: bytes come as base64 over REST.
                    "svm_code_hash": _b64(_get(pin, "svm_code_hash"), "svm_code_hash", what),
                    "svm_deploy_slot": _as_uint(
                        _get(pin, "svm_deploy_slot"), "svm_deploy_slot", what
                    ),
                }
                for pin in (raw or ())
                if isinstance(pin, Mapping)
            ]
        else:
            out[name] = _as_uint(raw, name, what)
    out["bridge_svm_strict_cpi"] = [str(t) for t in (_get(p, "bridge_svm_strict_cpi") or ())]
    return out


def _b64(value: Any, name: str, what: str) -> bytes:
    if value is None or value == "":
        return b""
    if isinstance(value, (bytes, bytearray)):
        return bytes(value)
    try:
        return base64.b64decode(str(value), validate=True)
    except (binascii.Error, ValueError):
        raise ValueError(f"{what}: {name} in the params answer is not base64: {value!r}") from None


def parse_crossvm_strict_delisted(payload: Any) -> list[str]:
    """``bridge_svm_strict_delisted`` from the crossvm params answer (chain
    v3.2.10): entries taken off the bridge allowlist while in strict CPI mode.
    Not part of ``MsgUpdateParams``; empty from an older node."""
    p = _unwrap(payload, "crossvm params")
    raw = _get(p, "bridge_svm_strict_delisted")
    if raw is None and isinstance(payload, Mapping):
        raw = _get(payload, "bridge_svm_strict_delisted")
    return [str(t) for t in raw] if isinstance(raw, list) else []


def fetch_crossvm_strict_delisted(rest: Any) -> list[str]:
    """Read :func:`parse_crossvm_strict_delisted` from
    ``/qorechain/crossvm/v1/params``."""
    return parse_crossvm_strict_delisted(rest.get(CROSSVM_PARAMS_PATH))


async def fetch_crossvm_strict_delisted_async(rest: Any) -> list[str]:
    """Asynchronous mirror of :func:`fetch_crossvm_strict_delisted`."""
    return parse_crossvm_strict_delisted(await rest.get(CROSSVM_PARAMS_PATH))


def _bridge_svm_cannot_ask(detail: str) -> ProtocolFeatureQueryError:
    return ProtocolFeatureQueryError(
        f"cannot ask the node whether it admits svm: bridge entries (switch "
        f"{CROSSVM_BRIDGE_SVM_FEATURE}; {detail}); the network could not be asked, so the "
        "SDK does not guess from the upgrade plans. Retry, or pass svm_bridge explicitly"
    )


def is_crossvm_bridge_svm_enabled(
    rest: Any, *, cache_key: str | None = None, fresh: bool = False
) -> bool:
    """Whether the network admits ``svm:`` bridge entries (chain v3.2.10).

    The protocol switch :data:`CROSSVM_BRIDGE_SVM_FEATURE` decides when the node
    lists it (a network may skip straight to a later release); only when the
    node does not list it does this fall back to the exact upgrade plan
    :data:`~qorsdk.upgrades.CHAIN_UPGRADE_V3_2_10`.

    :param rest: A :class:`~qorsdk.rest.RestClient` (or anything with ``get``).
    :param cache_key: Passed to :func:`~qorsdk.upgrades.is_upgrade_applied`.
    :raises ProtocolFeatureQueryError: When the network cannot be asked.
    """
    lookup = lookup_protocol_feature_rest(rest, CROSSVM_BRIDGE_SVM_FEATURE)
    if lookup.found:
        return lookup.enabled
    if lookup.state == "error":
        raise _bridge_svm_cannot_ask(lookup.detail)
    return is_upgrade_applied(rest, CHAIN_UPGRADE_V3_2_10, cache_key=cache_key, fresh=fresh)


async def is_crossvm_bridge_svm_enabled_async(
    rest: Any, *, cache_key: str | None = None, fresh: bool = False
) -> bool:
    """Asynchronous mirror of :func:`is_crossvm_bridge_svm_enabled`."""
    lookup = await lookup_protocol_feature_rest_async(rest, CROSSVM_BRIDGE_SVM_FEATURE)
    if lookup.found:
        return lookup.enabled
    if lookup.state == "error":
        raise _bridge_svm_cannot_ask(lookup.detail)
    return await is_upgrade_applied_async(
        rest, CHAIN_UPGRADE_V3_2_10, cache_key=cache_key, fresh=fresh
    )


def parse_rdk_params(payload: Any) -> dict[str, Any]:
    """The rdk params answer (``{"params": ParamsView}``) as ``MsgUpdateParams`` fields."""
    what = "rdk params"
    p = _unwrap(payload, what)
    out: dict[str, Any] = {}
    for name in RDK_UPDATE_PARAMS_FIELDS:
        raw = _get(p, name)
        if name == "rollup_creation_burn_rate":
            out[name] = "" if raw is None else str(raw)
        else:
            out[name] = _as_uint(raw, name, what)
    return out


def parse_svm_params(payload: Any) -> dict[str, Any]:
    """An svm params object (``{"params": {...}}`` or the bare ``SVMParams``) as a
    mapping of every ``SVMParams`` field."""
    what = "svm params"
    p = _unwrap(payload, what)
    out: dict[str, Any] = {}
    for name in SVM_PARAMS_FIELDS:
        raw = _get(p, name)
        if name == "enabled":
            out[name] = raw is True
        elif name == "rent_exemption_multi":
            if raw is None or raw == "":
                raise ValueError(f"{what}: rent_exemption_multi is missing from the answer")
            out[name] = str(raw)
        else:
            out[name] = _as_uint(raw, name, what)
    return out


_CROSSVM_CHANGEABLE = (*CROSSVM_UPDATE_PARAMS_FIELDS, *CROSSVM_UPDATE_PARAMS_SVM_FIELDS)


def _crossvm_from(
    payload: Any,
    authority: str,
    changes: Mapping[str, Any] | None,
    svm_bridge: bool,
) -> Msg:
    from .messages.qorechain import crossvm

    current = parse_crossvm_params(payload)
    fields = _apply_changes("crossvm update_params", current, changes, _CROSSVM_CHANGEABLE)
    return crossvm.update_params(  # type: ignore[no-any-return]
        authority=authority,
        svm_bridge=svm_bridge,
        current_strict_cpi=current["bridge_svm_strict_cpi"],
        current_strict_delisted=parse_crossvm_strict_delisted(payload) if svm_bridge else [],
        **fields,
    )


def crossvm_update_params_from_current(
    rest: Any,
    *,
    authority: str,
    changes: Mapping[str, Any] | None = None,
    svm_bridge: bool | None = None,
) -> Msg:
    """Build a crossvm ``MsgUpdateParams`` from the parameters in force plus
    ``changes`` (the way to build a crossvm params proposal).

    Copies every field, the v3.2.10 SVM pins (``svm_code_hash``,
    ``svm_deploy_slot``) and ``bridge_svm_strict_cpi`` included, and checks the
    result against the strict CPI state in force (a strict entry silently
    dropped, or a strict-delisted entry relisted without strict mode, is
    refused unless ``clear_bridge_svm_strict_cpi`` is set in ``changes``).

    :param rest: A :class:`~qorsdk.rest.RestClient` (anything with ``get``).
    :param authority: The governance module account.
    :param changes: Field name to new value; any other field keeps its value.
    :param svm_bridge: Whether the network admits ``svm:`` entries (chain
        v3.2.10). Unset, it is asked from the network
        (:func:`is_crossvm_bridge_svm_enabled`, which raises when the network
        cannot be asked).
    """
    payload = rest.get(CROSSVM_PARAMS_PATH)
    if svm_bridge is None:
        svm_bridge = is_crossvm_bridge_svm_enabled(rest)
    return _crossvm_from(payload, authority, changes, svm_bridge)


async def crossvm_update_params_from_current_async(
    rest: Any,
    *,
    authority: str,
    changes: Mapping[str, Any] | None = None,
    svm_bridge: bool | None = None,
) -> Msg:
    """Asynchronous mirror of :func:`crossvm_update_params_from_current`."""
    payload = await rest.get(CROSSVM_PARAMS_PATH)
    if svm_bridge is None:
        svm_bridge = await is_crossvm_bridge_svm_enabled_async(rest)
    return _crossvm_from(payload, authority, changes, svm_bridge)


def rdk_update_params_from_current(
    rest: Any, *, authority: str, changes: Mapping[str, Any] | None = None
) -> Msg:
    """Build an rdk ``MsgUpdateParams`` from ``/qorechain/rdk/v1/params`` plus
    ``changes`` (the way to build an rdk params proposal)."""
    from .messages.qorechain import rdk

    current = parse_rdk_params(rest.get(RDK_PARAMS_PATH))
    fields = _apply_changes("rdk update_params", current, changes, RDK_UPDATE_PARAMS_FIELDS)
    return rdk.update_params(authority=authority, **fields)  # type: ignore[no-any-return]


async def rdk_update_params_from_current_async(
    rest: Any, *, authority: str, changes: Mapping[str, Any] | None = None
) -> Msg:
    """Asynchronous mirror of :func:`rdk_update_params_from_current`."""
    from .messages.qorechain import rdk

    current = parse_rdk_params(await rest.get(RDK_PARAMS_PATH))
    fields = _apply_changes("rdk update_params", current, changes, RDK_UPDATE_PARAMS_FIELDS)
    return rdk.update_params(authority=authority, **fields)  # type: ignore[no-any-return]


def svm_update_params_from_current(
    rest: Any,
    *,
    authority: str,
    changes: Mapping[str, Any] | None = None,
    current: Mapping[str, Any] | None = None,
) -> Msg:
    """Build an svm ``MsgUpdateParams`` from the current ``SVMParams`` plus
    ``changes`` (the way to build an svm params proposal).

    Reads ``/qorechain/svm/v1/params`` (served from chain v3.2.8; ``enabled``
    is reported as in force). A node before v3.2.8 answers "Not Implemented";
    then pass the current parameters as ``current`` (every field) and ``rest``
    is not used.
    """
    from .messages.qorechain import svm

    base = parse_svm_params(current if current is not None else rest.get(SVM_PARAMS_PATH))
    params = _apply_changes("svm update_params", base, changes, SVM_PARAMS_FIELDS)
    return svm.update_params(authority=authority, params=params)  # type: ignore[no-any-return]


async def svm_update_params_from_current_async(
    rest: Any,
    *,
    authority: str,
    changes: Mapping[str, Any] | None = None,
    current: Mapping[str, Any] | None = None,
) -> Msg:
    """Asynchronous mirror of :func:`svm_update_params_from_current`."""
    from .messages.qorechain import svm

    base = parse_svm_params(current if current is not None else await rest.get(SVM_PARAMS_PATH))
    params = _apply_changes("svm update_params", base, changes, SVM_PARAMS_FIELDS)
    return svm.update_params(authority=authority, params=params)  # type: ignore[no-any-return]


__all__ = [
    "UPDATE_CROSSVM_PARAMS_TYPE_URL",
    "UPDATE_RDK_PARAMS_TYPE_URL",
    "CROSSVM_MAX_MESSAGE_SIZE",
    "CROSSVM_MAX_QUEUE_SIZE",
    "CROSSVM_MAX_QUEUE_TIMEOUT_BLOCKS",
    "CROSSVM_MAX_BRIDGE_ALLOWED_TARGETS",
    "CROSSVM_MAX_BRIDGE_ALLOWED_TARGET_SIZE",
    "RDK_MIN_CHALLENGE_WINDOW_SEC",
    "RDK_MAX_CHALLENGE_WINDOW_SEC",
    "RDK_MAX_DA_BLOB_SIZE",
    "validate_crossvm_update_params",
    "validate_rdk_update_params",
    "UPDATE_SVM_PARAMS_TYPE_URL",
    "CROSSVM_UPDATE_PARAMS_FIELDS",
    "RDK_UPDATE_PARAMS_FIELDS",
    "SVM_PARAMS_FIELDS",
    "CROSSVM_PARAMS_PATH",
    "SVM_PARAMS_PATH",
    "RDK_PARAMS_PATH",
    "require_fields",
    "validate_crossvm_target_pins",
    "validate_svm_params",
    "parse_crossvm_params",
    "parse_rdk_params",
    "parse_svm_params",
    "crossvm_update_params_from_current",
    "crossvm_update_params_from_current_async",
    "rdk_update_params_from_current",
    "rdk_update_params_from_current_async",
    "svm_update_params_from_current",
    "svm_update_params_from_current_async",
    "CROSSVM_UPDATE_PARAMS_SVM_FIELDS",
    "CROSSVM_BRIDGE_SVM_FEATURE",
    "SVM_BRIDGE_BUILTIN_PROGRAMS",
    "parse_crossvm_strict_delisted",
    "fetch_crossvm_strict_delisted",
    "fetch_crossvm_strict_delisted_async",
    "is_crossvm_bridge_svm_enabled",
    "is_crossvm_bridge_svm_enabled_async",
]
