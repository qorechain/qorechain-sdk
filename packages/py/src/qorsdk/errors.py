"""Structured decoding of failed QoreChain Native transaction results.

When a transaction fails, the node returns an ABCI result with a non-zero
``code``, a ``codespace`` naming the module that rejected it, and a ``raw_log``
string. The numeric ``code`` is only meaningful *within* its codespace - code
``5`` in the ``sdk`` codespace is "insufficient funds", but code ``5`` in another
module means something else. :func:`decode_tx_error` maps the common ``sdk``
codespace codes to readable messages and falls back to the raw log for
module-specific codespaces (including QoreChain's custom modules).

:class:`QoreTxError` is the typed error raised by the broadcast/track paths on a
non-zero code, carrying the decoded fields so callers can branch on
``codespace``/``code`` rather than parse strings.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any

#: The default codespace for results that do not name one.
DEFAULT_CODESPACE = "sdk"

#: Known error codes in the core ``sdk`` codespace, mirroring the canonical
#: QoreChain Native error registry. Only the codes a dApp commonly hits get friendly
#: text; any other ``sdk`` code still decodes (with the raw log) generically.
SDK_CODES: dict[int, tuple[str, str]] = {
    2: ("tx_decode_error", "failed to decode the transaction"),
    3: (
        "invalid_sequence",
        "account sequence mismatch (nonce out of order) - refetch the account and retry",
    ),
    4: ("unauthorized", "unauthorized: signature or signer does not match"),
    5: ("insufficient_funds", "insufficient funds to cover the transfer or fee"),
    6: ("unknown_request", "unknown request"),
    7: ("invalid_address", "invalid address"),
    8: ("invalid_pubkey", "invalid public key"),
    9: ("unknown_address", "unknown address (account does not exist on chain)"),
    10: ("invalid_coins", "invalid coin amount or denomination"),
    11: (
        "out_of_gas",
        'out of gas - raise the gas limit (or use the "auto" fee path with a '
        "higher multiplier)",
    ),
    12: ("memo_too_large", "memo is too large"),
    13: (
        "insufficient_fee",
        "insufficient fee - the offered fee is below the node's minimum gas price",
    ),
    14: ("maximum_signatures_exceeded", "transaction has too many signatures"),
    15: ("no_signatures", "transaction has no signatures"),
    16: ("json_marshal_error", "failed to marshal JSON"),
    17: ("json_unmarshal_error", "failed to unmarshal JSON"),
    18: ("invalid_request", "invalid request"),
    19: ("tx_in_mempool_cache", "transaction already exists in the mempool"),
    20: ("mempool_is_full", "mempool is full - retry later"),
    21: ("tx_too_large", "transaction is too large"),
    25: ("invalid_gas_limit", "invalid gas limit"),
    30: ("tx_timeout_height", "transaction timeout height exceeded"),
}

#: Known error codes in QoreChain custom-module codespaces (v3.1.85). Only the
#: codes a dApp / relayer commonly branches on get friendly text; any other code
#: in these codespaces still decodes generically (with the raw log). The
#: ``abstractaccount`` codes cover the authenticator lanes (EVM + Native); the
#: ``pqc`` code covers hybrid verification.
MODULE_CODES: dict[str, dict[int, tuple[str, str]]] = {
    "abstractaccount": {
        5: (
            "spending_limit_exceeded",
            "authenticator spending limit exceeded - the value/amount is over the "
            "linked key's SpendingRule",
        ),
        6: (
            "session_key_expired",
            "authenticator session key expired - re-register the linked key with a "
            "fresh expiry",
        ),
        # From v3.2.5 also refused when a rule is saved: a rule that bounds
        # nothing, a denom limit without an amount, or an EVM token denom whose
        # contract address does not parse.
        8: (
            "invalid_spending_rule",
            "invalid spending rule - see the message for the rule and the field",
        ),
        9: (
            "abstractaccount_disabled",
            "the abstract account module is switched off by governance",
        ),
        10: (
            "permission_denied",
            "authenticator permission denied - the linked key lacks the required "
            "permission for this message",
        ),
        11: (
            "authenticator_replay",
            "linked key authorization refused - either the nonce is not the key's "
            "current authenticator sequence (a per-key counter, NOT the account's EVM "
            "nonce or Cosmos sequence), or the key signed the bare digest where the "
            "network asks for the readable authorization (see authorization_is_readable); "
            "re-sign",
        ),
    },
    "pqc": {
        3: (
            "pqc_key_invalid_length",
            "invalid PQC key length - an ML-DSA-87 public key is 2592 bytes",
        ),
        # The chain's text: "PQC account already registered". A second
        # registration from an account that has a key; the helpers treat it as
        # "already done".
        7: (
            "pqc_key_already_registered",
            "this account already has a post-quantum key registered; use rotation to change it",
        ),
        21: (
            "hybrid_verify_failed",
            "hybrid PQC verification failed - the ML-DSA signature did not verify "
            "against the registered key",
        ),
        # v3.2.0 EVM authorisation window. Code 28 covers two states with
        # different remedies (invalid window vs. no registered post-quantum key);
        # qorsdk.evm_window.classify_evm_window_error reads the message text to
        # tell them apart.
        26: (
            "no_evm_window",
            "no open EVM authorisation window - open one with MsgOpenEVMWindow "
            "(msg.pqc.open_evm_window) on the Cosmos lane, THEN read the nonce, "
            "THEN sign the EVM transaction",
        ),
        27: (
            "evm_window_exhausted",
            "EVM authorisation window exhausted - it ran out of blocks, "
            "transactions or value; open a new one with MsgOpenEVMWindow",
        ),
        28: (
            "invalid_evm_window",
            "invalid EVM authorisation window, or the account has no registered "
            "post-quantum key - check the log text to tell the two apart",
        ),
        # v3.2.2 EIP-7702 delegation consent (qorsdk.evm_delegation).
        60: (
            "evm_delegation_no_consent",
            "no post-quantum consent for this EIP-7702 delegation - broadcast "
            "MsgAuthorizeEVMDelegation for exactly this delegate first",
        ),
        # v3.2.3 registration integrity and key maintenance (qorsdk.key_integrity).
        230: (
            "pqc_key_weak",
            "the registration carries no usable post-quantum key (classical_only, "
            "empty, or a degenerate key) - register a real ML-DSA-87 key",
        ),
        231: (
            "pqc_proof_of_possession_invalid",
            "the proof of possession is missing or does not verify - the network "
            "requires it on a first registration; sign it with the key being registered "
            "over the v1 proof-of-possession bytes for this chain and account "
            "(ensure_pqc_registered does this; an SDK version that sends no proof must "
            "be upgraded); a key registered before proofs were required is proven with "
            "ensure_pqc_possession_proven",
        ),
        232: (
            "pqc_key_reused",
            "this account used that PQC key before - rotate or migrate to a key it "
            "has never had",
        ),
        233: ("pqc_last_signature_algorithm", "no active PQC signature algorithm would remain"),
        234: (
            "pqc_maintenance_needs_hybrid",
            "an account with a registered PQC key must send key registration or "
            "migration with the hybrid signature - pass pqc_keypair to migrate_pqc_key",
        ),
        # v3.2.5 KEM key registry (qorsdk.kem).
        250: (
            "kem_registry_not_enabled",
            "the KEM key registry is not enabled on this network yet",
        ),
        251: (
            "kem_key_invalid",
            "invalid KEM public key - an ML-KEM-1024 key is 1568 bytes and must pass "
            "the FIPS 203 encapsulation key check",
        ),
        252: ("kem_key_not_found", "no KEM key published for this account, nothing to remove"),
        253: (
            "kem_key_unchanged",
            "this KEM key is already published for this account",
        ),
        254: (
            "kem_needs_signature_key",
            "publishing a KEM key needs a registered post-quantum signature key - "
            "register an ML-DSA-87 key first and sign hybrid",
        ),
        61: (
            "evm_delegation_invalid",
            "invalid EIP-7702 delegation request - check the delegate address and "
            "the blocks bound, and that the account has a registered PQC key",
        ),
        # A post-quantum key binds to one account. Refused before any fee.
        417: (
            "pqc_key_in_use",
            "this post-quantum key is already used by another account; generate a new key "
            "- derive this account's own key with derive_pqc_canonical (bound to the "
            "account address)",
        ),
    },
    # v3.2.4 staking tiers (qorsdk.stakingtier).
    "stakingtier": {
        2: ("stakingtier_invalid_params", "invalid staking-tier parameters"),
        3: (
            "stakingtier_not_active",
            "staking tiers are not active on this network yet",
        ),
        4: ("stakingtier_disabled", "staking tiers are switched off by governance"),
        5: (
            "stakingtier_invalid_term",
            "this lock term is not offered (see the module parameters)",
        ),
        6: (
            "stakingtier_invalid_amount",
            "invalid lock amount (below the minimum, or not positive)",
        ),
        7: (
            "stakingtier_insufficient_unlocked",
            "not enough unlocked delegation to this validator to lock that amount",
        ),
        8: ("stakingtier_lock_not_found", "lock not found"),
        9: ("stakingtier_not_lock_owner", "the lock belongs to another delegator"),
        10: (
            "stakingtier_lock_expired",
            "the lock has already expired; nothing to unlock early",
        ),
        11: ("stakingtier_too_many_locks", "too many open locks for this delegator"),
        12: ("stakingtier_nothing_to_claim", "no bonus to claim"),
        13: (
            "stakingtier_stake_locked",
            "this stake is locked; undelegating or redelegating it waits for the "
            "lock to end",
        ),
    },
}

# The per-sender transaction rate limit (both lanes' ante handler) is codespace
# "ai", code 3, with the text "sender <addr> has sent <n> transactions in the
# last 30 blocks, at the configured limit of <limit> per minute". Code 3 also
# carries other AI-engine rejections, so the text decides; a transport that drops
# the codespace (EVM JSON-RPC) is matched on the text alone.


# pqc 8 and pqc 20 cover two different remedies. pqc 8 is always an account
# without a PQC key (classical fallback disabled). pqc 20 is either a keyless
# account (register the key first) or a keyed account that sent no hybrid
# extension (sign hybrid); only the text tells them apart.
_PQC_KEY_REQUIREMENT_MESSAGES = {
    "pqc_key_required": (
        "this account has no post-quantum key yet - register it first: "
        "ensure_pqc_registered sends MsgRegisterPQCKeyV2 with its proof"
    ),
    "hybrid_signature_required": (
        "this account has a registered PQC key - sign the transaction with the hybrid "
        "(ML-DSA-87) extension"
    ),
}


def _classify_pqc_key_requirement(
    codespace: str | None, code: int, raw_log: str | None
) -> str | None:
    if codespace != "pqc" or code not in (8, 20):
        return None
    low = (raw_log or "").lower()
    if "has a registered pqc key and must include" in low:
        return "hybrid_signature_required"
    if (
        code == 8
        or "has no registered pqc key" in low
        or "has no pqc key" in low
        or "must include a pqc hybrid signature extension" in low
    ):
        return "pqc_key_required"
    return None


def _is_rate_limit_log(codespace: str | None, code: int, raw_log: str | None) -> bool:
    if not raw_log:
        return False
    low = raw_log.lower()
    if "transactions in the last" not in low or "per minute" not in low:
        return False
    return not codespace or (codespace == "ai" and code == 3)


#: The chain's registered error descriptions, for refusals that arrive as text
#: only: a failed simulation (the ``fee="auto"`` path) reports the module's
#: message but no code. Kept to the codespaces this module decodes; the same
#: table as the TypeScript SDK.
REGISTERED_ERRORS: tuple[tuple[str, int, str], ...] = (
    ("sdk", 4, "unauthorized"),
    ("sdk", 5, "insufficient funds"),
    ("sdk", 11, "out of gas"),
    ("sdk", 13, "insufficient fee"),
    ("sdk", 19, "tx already in mempool"),
    ("sdk", 32, "incorrect account sequence"),
    ("pqc", 2, "PQC signature verification failed"),
    ("pqc", 3, "invalid PQC key length"),
    ("pqc", 6, "PQC account not found"),
    ("pqc", 7, "PQC account already registered"),
    ("pqc", 8, "classical fallback not allowed"),
    ("pqc", 20, "hybrid PQC signature required"),
    ("pqc", 21, "hybrid PQC signature verification failed"),
    ("pqc", 24, "malformed PQC extension payload"),
    ("pqc", 26, "no open EVM authorisation window"),
    ("pqc", 27, "EVM authorisation window exhausted"),
    ("pqc", 28, "invalid EVM authorisation window"),
    ("pqc", 45, "ecdsa_pubkey is not the signer's compressed secp256k1 key"),
    ("pqc", 60, "no post-quantum consent for this EIP-7702 delegation"),
    ("pqc", 61, "invalid EIP-7702 delegation request"),
    ("pqc", 231, "PQC proof of possession does not verify"),
    ("pqc", 250, "the KEM key registry is not enabled on this chain yet"),
    ("pqc", 251, "invalid KEM public key"),
    ("pqc", 252, "no KEM key published for this account"),
    ("pqc", 253, "this KEM key is already published for this account"),
    ("pqc", 254, "publishing a KEM key needs a registered post-quantum signature key"),
    ("pqc", 417, "post-quantum public key already registered for another account"),
    ("abstractaccount", 2, "abstract account not found"),
    ("abstractaccount", 5, "spending limit exceeded"),
    ("abstractaccount", 6, "session key expired"),
    ("abstractaccount", 8, "invalid spending rule"),
    ("abstractaccount", 9, "abstract account module is disabled"),
    ("abstractaccount", 10, "authenticator not permitted for this action"),
    ("abstractaccount", 11, "authenticator signature replay binding mismatch"),
    ("stakingtier", 3, "staking tiers are not active on this chain yet"),
    ("stakingtier", 4, "staking tiers are disabled by governance"),
    ("stakingtier", 5, "lock term is not offered"),
    ("stakingtier", 6, "invalid lock amount"),
    ("stakingtier", 7, "not enough unlocked delegation"),
    ("stakingtier", 8, "lock not found"),
    ("stakingtier", 9, "lock belongs to another delegator"),
    ("stakingtier", 10, "lock has already expired"),
    ("stakingtier", 11, "too many open locks"),
    ("stakingtier", 12, "no bonus to claim"),
    ("stakingtier", 13, "stake is locked"),
)


def error_from_text(text: str | None) -> tuple[str, int] | None:
    """The registered ``(codespace, code)`` a text-only refusal names, or ``None``.

    Matches the chain's registered error descriptions (:data:`REGISTERED_ERRORS`);
    when several are contained in ``text``, the longest description wins (so
    "hybrid PQC signature verification failed" is pqc 21, not pqc 2).
    """
    if not text:
        return None
    best: tuple[str, int, str] | None = None
    for entry in REGISTERED_ERRORS:
        if entry[2] in text and (best is None or len(entry[2]) > len(best[2])):
            best = entry
    return (best[0], best[1]) if best else None


#: :attr:`QoreTxError.kind` (and ``kind`` of the builders' refusal) for a
#: transaction with post-quantum signatures from more than one key. From chain
#: v3.3.0 a transaction carries at most one hybrid signature extension.
PQC_SINGLE_HYBRID_EXTENSION_KIND = "pqc_single_hybrid_extension"

#: The message of :data:`PQC_SINGLE_HYBRID_EXTENSION_KIND`.
PQC_SINGLE_HYBRID_EXTENSION_MESSAGE = (
    "a transaction carries at most one post-quantum signature; send one transaction "
    "per post-quantum signer or use a post-quantum multisig account"
)

# The chain's text (pqc 24, "malformed PQC extension payload: 2 PQC hybrid
# signature extensions; a transaction carries at most one"). The multisig
# variant ("... at most one PQC multisig extension") is a different refusal.
_SINGLE_EXTENSION_TEXT = "a transaction carries at most one"


#: Kind of the chain's refusal to prove a key whose possession is already
#: proven (pqc 231, "the key of <address> is already proven").
PQC_POSSESSION_ALREADY_PROVEN_KIND = "pqc_possession_already_proven"

#: The message of :data:`PQC_POSSESSION_ALREADY_PROVEN_KIND`.
PQC_POSSESSION_ALREADY_PROVEN_MESSAGE = "this key's possession is already proven; nothing to send"


def is_possession_already_proven_log(codespace: str | None, raw_log: str | None) -> bool:
    """True when ``raw_log`` is the chain's refusal of a proof for a key whose
    possession is already proven (the ``pqc`` module; a bridge deposit that is
    "already proven" is a different refusal)."""
    if not raw_log or codespace not in (None, "", "pqc"):
        return False
    low = raw_log.lower()
    return "already proven" in low and "deposit" not in low


def is_single_hybrid_extension_log(raw_log: str | None) -> bool:
    """True when ``raw_log`` is the chain's refusal of a second post-quantum
    hybrid signature extension in one transaction (chain v3.3.0)."""
    if not raw_log:
        return False
    low = raw_log.lower()
    at = low.find(_SINGLE_EXTENSION_TEXT)
    if at < 0:
        return False
    return not low[at + len(_SINGLE_EXTENSION_TEXT) :].lstrip().startswith("pqc multisig")


@dataclass(frozen=True)
class DecodedTxError:
    """A decoded, human-readable transaction error."""

    #: The ABCI result code.
    code: int
    #: The codespace the code belongs to.
    codespace: str
    #: A human-readable summary of what went wrong.
    message: str
    #: A short stable identifier for the error kind (e.g. ``insufficient_funds``).
    kind: str
    #: The original raw log, preserved for debugging.
    raw_log: str | None = None


def decode_tx_error(
    code: int,
    codespace: str | None = None,
    raw_log: str | None = None,
) -> DecodedTxError:
    """Decode a failed transaction result into a structured, readable error.

    For the ``sdk`` codespace, recognized codes get a friendly message;
    unrecognized ``sdk`` codes and all other codespaces (including QoreChain
    module codespaces such as ``pqc``, ``crossvm``, ``bridge``, ``amm``, …) fall
    back to the raw log, which the module itself populates with a descriptive
    reason.

    A refusal that arrives as text only (no positive ``code``), such as a failed
    simulation, is named from the chain's registered error descriptions
    (:data:`REGISTERED_ERRORS`, longest match wins) and decoded as that
    codespace / code. Pass ``0`` and the message text, e.g. the body of the
    ``httpx.HTTPStatusError`` a failed :func:`~qorsdk.gas.simulate_gas_used` raises
    (that error is already a :class:`SimulationRefusedError` when the text names a
    refusal).

    :param code: The ABCI result code (``0`` is success; non-zero is failure).
    :param codespace: The codespace (module) that produced the code; defaults to
        ``"sdk"``.
    :param raw_log: The raw ABCI log string, used as a fallback message.
    """
    if is_possession_already_proven_log(codespace, raw_log):
        return DecodedTxError(
            code=code if code > 0 else 231,
            codespace=codespace or "pqc",
            message=f"{PQC_POSSESSION_ALREADY_PROVEN_MESSAGE} ({raw_log})",
            kind=PQC_POSSESSION_ALREADY_PROVEN_KIND,
            raw_log=raw_log,
        )

    if is_single_hybrid_extension_log(raw_log):
        return DecodedTxError(
            code=code if code > 0 else 24,
            codespace=codespace or "pqc",
            message=f"{PQC_SINGLE_HYBRID_EXTENSION_MESSAGE} ({raw_log})",
            kind=PQC_SINGLE_HYBRID_EXTENSION_KIND,
            raw_log=raw_log,
        )

    # A refusal without a code (a failed simulation): name it from the text.
    if not code > 0 and raw_log:
        named = error_from_text(raw_log)
        if named is not None:
            return decode_tx_error(named[1], named[0], raw_log)

    space = codespace or DEFAULT_CODESPACE

    key_requirement = _classify_pqc_key_requirement(codespace, code, raw_log)
    if key_requirement:
        base = _PQC_KEY_REQUIREMENT_MESSAGES[key_requirement]
        return DecodedTxError(
            code=code,
            codespace=space,
            message=f"{base} ({raw_log})" if raw_log else base,
            kind=key_requirement,
            raw_log=raw_log,
        )

    if _is_rate_limit_log(codespace, code, raw_log):
        return DecodedTxError(
            code=code,
            codespace=space,
            message=(
                "the network is limiting this sender's transaction rate - wait and "
                f"retry ({raw_log})"
            ),
            kind="rate_limited",
            raw_log=raw_log,
        )

    if space == DEFAULT_CODESPACE and code in SDK_CODES:
        kind, base_message = SDK_CODES[code]
        message = f"{base_message} ({raw_log})" if raw_log else base_message
        return DecodedTxError(
            code=code, codespace=space, message=message, kind=kind, raw_log=raw_log
        )

    module_codes = MODULE_CODES.get(space)
    if module_codes is not None and code in module_codes:
        kind, base_message = module_codes[code]
        message = f"{base_message} ({raw_log})" if raw_log else base_message
        return DecodedTxError(
            code=code, codespace=space, message=message, kind=kind, raw_log=raw_log
        )

    # Module codespace, or an unmapped sdk code: surface the raw log verbatim.
    detail = raw_log if raw_log else "(no log provided)"
    return DecodedTxError(
        code=code,
        codespace=space,
        kind=f"{space}_{code}",
        message=f'transaction failed in module "{space}" with code {code}: {detail}',
        raw_log=raw_log,
    )


def is_tx_failure(code: int) -> bool:
    """True if the ABCI ``code`` represents a failed transaction (non-zero)."""
    return code != 0


class QoreTxError(Exception):
    """The typed error raised on a non-zero ABCI broadcast/inclusion code.

    Carries the decoded fields so callers can branch on the error kind without
    string-matching.
    """

    def __init__(self, decoded: DecodedTxError, tx_hash: str | None = None) -> None:
        suffix = f" (tx {tx_hash})" if tx_hash else ""
        super().__init__(decoded.message + suffix)
        #: ABCI result code.
        self.code = decoded.code
        #: The codespace (module) that rejected the transaction.
        self.codespace = decoded.codespace
        #: A short stable identifier for the error kind.
        self.kind = decoded.kind
        #: The raw ABCI log, when present.
        self.raw_log = decoded.raw_log
        #: The transaction hash, when known.
        self.tx_hash = tx_hash


def tx_error_from(
    code: int,
    codespace: str | None = None,
    raw_log: str | None = None,
    tx_hash: str | None = None,
) -> QoreTxError:
    """Decode the failed-tx fields and return a ready-to-raise :class:`QoreTxError`."""
    return QoreTxError(decode_tx_error(code, codespace, raw_log), tx_hash)


#: :attr:`QoreTxError.kind` for a result whose ``code`` field is not an integer.
UNREADABLE_CODE_KIND = "unreadable_code"


def parse_tx_code(raw: Any) -> int | None:
    """Read an ABCI result ``code`` from a JSON tx response.

    An absent code (``None``) is ``0``: proto3 JSON leaves a zero field out. A
    non-negative integer, or a string of decimal digits, is that number. Anything
    else (a boolean, a float, a negative number, other text) returns ``None``:
    the answer cannot be read as a success.
    """
    if raw is None:
        return 0
    if isinstance(raw, bool):
        return None
    if isinstance(raw, int):
        return raw if raw >= 0 else None
    if isinstance(raw, str) and raw.isascii() and raw.isdigit():
        return int(raw, 10)
    return None


def unreadable_code_error(
    raw_code: Any,
    codespace: str | None = None,
    raw_log: str | None = None,
    tx_hash: str | None = None,
) -> QoreTxError:
    """A :class:`QoreTxError` for a tx result whose ``code`` is not an integer.

    Such an answer is not proof of success, so it is raised like a failure.
    ``code`` is ``-1`` and ``kind`` is :data:`UNREADABLE_CODE_KIND`.
    """
    message = f"the transaction result has a code that is not an integer: {raw_code!r}"
    if raw_log:
        message += f" ({raw_log})"
    decoded = DecodedTxError(
        code=-1,
        codespace=codespace or DEFAULT_CODESPACE,
        message=message,
        kind=UNREADABLE_CODE_KIND,
        raw_log=raw_log,
    )
    return QoreTxError(decoded, tx_hash)


class ChainIdMismatchError(ValueError):
    """The node reports a chain id other than the one the client is configured for.

    Raised by :func:`qorsdk.chain_id.check_chain_id` and
    :meth:`qorsdk.client.QoreChainClient.check_chain_id`. Never sign for a chain
    id a node reports; compare it with the one you expect first.

    :ivar expected: The chain id the client is configured for.
    :ivar reported: The chain id the node reports.
    """

    def __init__(self, expected: str, reported: str) -> None:
        self.expected = expected
        self.reported = reported
        super().__init__(f'node reports chain id "{reported}", client configured for "{expected}"')


# "... codespace: pqc code: 231", "codespace=pqc code=7" or the JSON
# '"codespace":"pqc","code":231' in a refusal's text.
_CODESPACE_CODE_RE = re.compile(
    r"""codespace["']?\s*[:=]\s*["']?([A-Za-z][A-Za-z0-9_]*)["']?\s*[,;]?\s*"""
    r"""["']?code["']?\s*[:=]\s*(\d+)"""
)
# An ABCI query error as clients print it: "Query failed with (6): <log>".
_QUERY_FAILED_RE = re.compile(r"Query failed with \((\d+)\):\s*(.*)", re.S)


def decode_refusal_text(text: str | None) -> DecodedTxError | None:
    """Decode a refusal that arrives as text (a failed simulation, a broadcast
    error body), or ``None`` when the text names no refusal.

    In order: an explicit ``codespace: <name> code: <n>`` (also ``=`` and JSON
    spellings); ``Query failed with (<n>): <log>``, named from the log when it
    names a registered refusal, else ``sdk`` ``<n>``; then the chain's registered
    descriptions (:func:`error_from_text`) and the texts
    :func:`decode_tx_error` recognises on their own.
    """
    if not text:
        return None
    m = _CODESPACE_CODE_RE.search(text)
    if m:
        return decode_tx_error(int(m.group(2)), m.group(1), text)
    q = _QUERY_FAILED_RE.search(text)
    if q:
        named = decode_refusal_text(q.group(2))
        if named is not None:
            return named
        return decode_tx_error(int(q.group(1)), None, text)
    if (
        error_from_text(text) is not None
        or is_possession_already_proven_log(None, text)
        or is_single_hybrid_extension_log(text)
    ):
        return decode_tx_error(0, None, text)
    return None


def raise_if_check_tx_refused(answer: Any) -> None:
    """Raise the decoded :class:`QoreTxError` when a ``sync`` broadcast answer
    carries a CheckTx refusal (a non-zero code), or a code that is not an
    integer (``kind`` ``"unreadable_code"``). An absent code is ``0``; ``sdk``
    19 (already in the mempool) is not a refusal: the transaction is on its way.
    """
    tx = answer.get("tx_response", answer) if isinstance(answer, dict) else None
    if not isinstance(tx, dict):
        return
    raw_code = tx.get("code")
    code = parse_tx_code(raw_code)
    codespace = tx.get("codespace") or None
    raw_log = tx.get("raw_log") or tx.get("log") or None
    tx_hash = str(tx["txhash"]) if tx.get("txhash") else None
    if code is None:
        raise unreadable_code_error(raw_code, codespace=codespace, raw_log=raw_log, tx_hash=tx_hash)
    if code == 0 or (code == 19 and (codespace or DEFAULT_CODESPACE) == DEFAULT_CODESPACE):
        return
    raise tx_error_from(code, codespace=codespace, raw_log=raw_log, tx_hash=tx_hash)
