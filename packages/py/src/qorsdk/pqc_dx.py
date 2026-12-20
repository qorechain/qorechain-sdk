"""Developer-experience (DX) helpers for QoreChain's ``x/pqc`` module.

On QoreChain's native lane **hybrid signing is the default**: an account can register an ML-DSA-87
(Dilithium-5) post-quantum key, after which its transactions carry a hybrid
signature (classical secp256k1 + PQC) that the chain's ante handler verifies
end-to-end. These helpers make that migration a one-liner instead of
hand-rolling key-registration messages and status queries.

Status is read via the ``qor_getPQCKeyStatus`` JSON-RPC method (exposed as
``get_pqc_key_status`` on :class:`~qorsdk.qor.QorClient` /
:class:`~qorsdk.qor.AsyncQorClient`). The method takes a ``qor1`` address (a
``0x`` EVM address is converted to its ``qor1`` form first) and answers::

    {
        "found": true,
        "account": {
            "address": "qor1...",
            "public_key": "<base64>",
            "algorithm_id": 1,
            "algorithm_name": "dilithium5",
            "key_type": "hybrid",
            "created_at_height": 1234,
            "possession_proven": true
        }
    }

for an account with a registered key, and ``{}`` (or ``{"found": false}``) for
an account without one. Older answers carrying a ``has_pqc_key`` or
``registered`` boolean are still read.

Registration is done with ``MsgRegisterPQCKeyV2``
(``/qorechain.pqc.v1.MsgRegisterPQCKeyV2``, the chain's classical-exempt
bootstrap path), which carries the signer's ML-DSA-87 public key with an
explicit ``algorithm_id`` plus its classical ECDSA (secp256k1) public key. Once
registered, send transactions through the hybrid signing path
(:func:`qorsdk.tx.build_hybrid_tx`) so every native tx is hybrid-signed.

This helper mirrors the ergonomic cross-VM / rollup helpers: it wraps the typed
``msg.pqc.register_pqc_key_v2`` / ``msg.pqc.migrate_pqc_key`` composers and the
SDK's tx surface (:func:`~qorsdk.tx.send_messages` /
:func:`~qorsdk.tx.build_hybrid_tx` + :func:`~qorsdk.tx.broadcast`) so an app can
check status and register/migrate keys without touching raw messages.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
from typing import Any, TypedDict
from urllib.parse import quote

import httpx

from .accounts import Secp256k1Account
from .classical_key import validate_classical_key_for_sender
from .errors import (
    PQC_POSSESSION_ALREADY_PROVEN_KIND,
    QoreTxError,
    parse_tx_code,
    tx_error_from,
    unreadable_code_error,
)
from .key_integrity import (
    assert_proof_of_possession,
    should_attach_proof_of_possession,
    sign_proof_of_possession,
    validate_registered_pqc_key,
)
from .messages import msg
from .messages._composer import Msg
from .pqc import ALGORITHM_DILITHIUM5, PqcKeypair
from .protocol_features import lookup_protocol_feature
from .qor import pqc_status_address
from .rest import RestClient
from .signbytes import SignBytesVersion
from .track import is_transient_network_error, tx_hash_of, wait_for_tx
from .tx import broadcast, build_hybrid_tx, hybrid_sign_and_broadcast, send_messages

#: The default ``key_type`` registered for an ML-DSA-87 (Dilithium-5) key,
#: matching the chain's ``x/pqc`` account ``KeyType`` string for hybrid
#: (classical + PQC) accounts.
HYBRID_KEY_TYPE = "hybrid"

#: Deprecated alias kept for backwards compatibility; the chain's bootstrap
#: registration path expects ``"hybrid"``.
DILITHIUM5_KEY_TYPE = HYBRID_KEY_TYPE

#: A Native ``StdFee``-shaped dict (as produced by :func:`qorsdk.fees.estimate_fee`).
FeeDict = dict[str, Any]


class PqcStatus(TypedDict, total=False):
    """The resolved PQC registration status for an address.

    ``registered`` is always present; ``key_type``, ``algorithm_id``,
    ``created_at_height`` and ``pubkey`` are populated only when a key is
    registered. ``pubkey`` is the registered public key: the base64 string over
    REST, the decoded bytes over ``qor_getPQCKeyStatus``, hex from older answers
    (see :func:`pqc_status_public_key`).

    ``possession_proven`` (chain v3.2.4, read over REST) is whether the key was
    proven by a proof of possession: a registration carrying a valid proof, or a
    rotation or migration. ``False`` for a key registered without one; absent on
    nodes below v3.2.4.
    """

    registered: bool
    key_type: str
    algorithm_id: int
    created_at_height: int
    pubkey: str | bytes
    possession_proven: bool


class EnsureProvenResult(TypedDict, total=False):
    """Result of :func:`ensure_pqc_possession_proven`.

    ``already_proven`` is always present. ``tx_hash`` and ``response`` are set
    only when a ``MsgProvePQCKeyPossession`` was broadcast.
    """

    already_proven: bool
    tx_hash: str
    response: Any


class EnsureResult(TypedDict, total=False):
    """Result of :func:`ensure_pqc_registered`.

    ``already_registered`` is always present. ``tx_hash`` is set only when a
    ``MsgRegisterPQCKeyV2`` was broadcast (i.e. the key was missing before).

    ``key_verified`` is set when the account was already registered: ``True``
    when the registered key was compared with ``pqc_keypair`` and matched,
    ``False`` when no answer carried the key, so it could not be checked (do not
    assume it is yours). Absent when a registration was sent.
    """

    already_registered: bool
    key_verified: bool
    tx_hash: str


def _algorithm_id_for_key_type(key_type: str) -> int | None:
    """Map a chain ``key_type`` string to a PQC algorithm id, if known."""
    if key_type.lower() in ("dilithium5", "ml-dsa-87", "ml_dsa_87"):
        return ALGORITHM_DILITHIUM5
    return None


def _decode_base64_key(value: Any) -> bytes | None:
    """Decode a base64 (std or URL-safe, padded or not) key; ``None`` when it is
    not a non-empty string that decodes to non-empty bytes."""
    if not isinstance(value, str) or not value:
        return None
    b64 = value.replace("-", "+").replace("_", "/")
    try:
        decoded = base64.b64decode(b64 + "=" * (-len(b64) % 4), validate=True)
    except (binascii.Error, ValueError):
        return None
    return decoded or None


def _resolve_found_status(data: dict[str, Any], address: str) -> PqcStatus:
    """Read the node's ``{"found": ..., "account": {...}}`` answer."""
    found = data["found"]
    if not isinstance(found, bool):
        raise ValueError(
            f"qor_getPQCKeyStatus answered found={found!r} for {address}, not a "
            "boolean; cannot tell whether a PQC key is registered"
        )
    if not found:
        return {"registered": False}
    acct = data.get("account")
    pubkey = _decode_base64_key(acct.get("public_key")) if isinstance(acct, dict) else None
    if not isinstance(acct, dict) or pubkey is None:
        raise ValueError(
            f"qor_getPQCKeyStatus answered found=true for {address} without a readable "
            "public key; cannot tell whether a PQC key is registered"
        )
    status: PqcStatus = {"registered": True, "pubkey": pubkey}
    key_type = acct.get("key_type")
    if isinstance(key_type, str) and key_type:
        status["key_type"] = key_type
    algorithm_id = acct.get("algorithm_id")
    if isinstance(algorithm_id, (int, str)) and not isinstance(algorithm_id, bool) and str(
        algorithm_id
    ).isdigit():
        status["algorithm_id"] = int(algorithm_id)
    elif isinstance(key_type, str) and key_type:
        mapped = _algorithm_id_for_key_type(key_type)
        if mapped is not None:
            status["algorithm_id"] = mapped
    created = acct.get("created_at_height")
    if isinstance(created, (int, str)) and not isinstance(created, bool) and str(created).isdigit():
        status["created_at_height"] = int(created)
    possession_proven = acct.get("possession_proven")
    if isinstance(possession_proven, bool):
        status["possession_proven"] = possession_proven
    return status


def _resolve_status(raw: Any, address: str) -> PqcStatus:
    """Normalise a ``qor_getPQCKeyStatus`` result into a :class:`PqcStatus`.

    The node answers ``{"found": true, "account": {...}}`` for a registered key
    and ``{}`` (or ``{"found": false}``) for none; an older answer's
    ``has_pqc_key`` or ``registered`` boolean is still read.

    :raises ValueError: When the answer is not a readable status (not an
        object, ``found`` not a boolean, ``found: true`` without a readable
        key, or an object with none of the known fields). No answer is not "not
        registered": reading it that way makes a client re-register a key the
        chain already has, and pay the fee each time.
    """
    if not isinstance(raw, dict):
        raise ValueError(
            f"qor_getPQCKeyStatus gave no usable answer for {address}; cannot tell "
            "whether a PQC key is registered"
        )
    data: dict[str, Any] = raw
    if "found" in data:
        return _resolve_found_status(data, address)
    if not data:
        return {"registered": False}
    flag = "has_pqc_key" if "has_pqc_key" in data else "registered"
    if flag not in data:
        raise ValueError(
            f"qor_getPQCKeyStatus gave no usable answer for {address}; cannot tell "
            "whether a PQC key is registered"
        )
    if not isinstance(data[flag], bool):
        raise ValueError(
            f"qor_getPQCKeyStatus answered {flag}={data[flag]!r} for "
            f"{address}, not a boolean; cannot tell whether a PQC key is registered"
        )
    registered = data[flag]
    status: PqcStatus = {"registered": registered}
    if registered:
        key_type = data.get("key_type")
        if key_type:
            status["key_type"] = key_type
            algorithm_id = _algorithm_id_for_key_type(key_type)
            if algorithm_id is not None:
                status["algorithm_id"] = algorithm_id
        created = data.get("created_at_height")
        if created is not None:
            status["created_at_height"] = int(created)
        pubkey = data.get("pubkey", data.get("public_key"))
        if isinstance(pubkey, (str, bytes)) and pubkey:
            status["pubkey"] = pubkey
    return status


def get_pqc_status(client: Any, address: str) -> PqcStatus:
    """Read the PQC registration status for ``address``.

    ``client`` is a :class:`~qorsdk.qor.QorClient` (anything exposing
    ``get_pqc_key_status(address)``). ``address`` is a ``qor1`` address or a
    ``0x`` EVM address (sent in its ``qor1`` form). Returns a :class:`PqcStatus`
    with ``registered`` plus, when registered, ``pubkey`` (bytes),
    ``algorithm_id``, ``key_type``, ``created_at_height`` and
    ``possession_proven`` as the node reports them.

    :raises ValueError: When the answer is not a readable status, or a ``0x``
        address is not valid hex. An unknown answer is never read as "not
        registered".
    """
    address = pqc_status_address(address)
    raw = client.get_pqc_key_status(address)
    return _resolve_status(raw, address)


#: Positive answers per (rest_url, address), key included: a registered key
#: stays registered.
_REGISTERED_CACHE: dict[tuple[str, str], PqcStatus] = {}


def fetch_pqc_status(rest_url: str, address: str) -> PqcStatus:
    """Read the PQC registration status over REST
    (``GET {rest_url}/qorechain/pqc/v1/account/{address}``), the route every
    public endpoint serves (the ``qor_*`` JSON-RPC namespace is not exposed
    publicly).

    The chain answers ``{"found": false}`` for an account without a key.
    Anything that is not a readable ``found`` - an HTTP error, a missing field, a
    transport failure - is UNKNOWN: retried once, then raised. It is never read
    as "not registered". A positive answer is cached per (rest_url, address).

    ``address`` may be a ``0x`` EVM address; it is read in its ``qor1`` form.

    :raises RuntimeError: When the status cannot be read.
    :raises ValueError: When a ``0x`` address is not valid hex.
    """
    address = pqc_status_address(address)
    base = rest_url.rstrip("/")
    cached = _REGISTERED_CACHE.get((base, address))
    if cached is not None:
        return PqcStatus(**cached)
    path = f"/qorechain/pqc/v1/account/{quote(address, safe='')}"
    last: Exception | None = None
    for _attempt in range(2):
        try:
            with RestClient(base) as rest:
                body = rest.get(path)
            if not isinstance(body, dict) or not isinstance(body.get("found"), bool):
                raise ValueError(f'no "found" field in the answer from {base}{path}')
            if not body["found"]:
                return {"registered": False}
            status: PqcStatus = {"registered": True}
            acct = body.get("account") or {}
            if not isinstance(acct, dict):
                acct = {}
            key_type = acct.get("key_type")
            if key_type:
                status["key_type"] = key_type
            # The account carries algorithm_id itself; key_type is "hybrid" for
            # every key the SDK registers, so it names no algorithm.
            algorithm_id = acct.get("algorithm_id")
            if isinstance(algorithm_id, (int, str)) and str(algorithm_id).isdigit():
                status["algorithm_id"] = int(algorithm_id)
            elif key_type:
                mapped = _algorithm_id_for_key_type(key_type)
                if mapped is not None:
                    status["algorithm_id"] = mapped
            public_key = acct.get("public_key")
            if isinstance(public_key, str) and public_key:
                status["pubkey"] = public_key
            possession_proven = acct.get("possession_proven")
            if isinstance(possession_proven, bool):
                status["possession_proven"] = possession_proven
            _REGISTERED_CACHE[(base, address)] = status
            return PqcStatus(**status)
        except Exception as exc:  # noqa: BLE001 - any failure means "unknown"
            last = exc
    raise RuntimeError(
        f"cannot tell whether {address} has a registered PQC key: {last}"
    ) from last


def clear_pqc_status_cache() -> None:
    """Forget cached registration answers (tests, network switches)."""
    _REGISTERED_CACHE.clear()


def _forget_status(rest_url: str, address: str) -> None:
    """Drop one cached positive answer, so the next read asks the node."""
    _REGISTERED_CACHE.pop((rest_url.rstrip("/"), pqc_status_address(address)), None)


def pqc_status_public_key(status: PqcStatus) -> bytes | None:
    """The registered public key carried by a :class:`PqcStatus`, as bytes.

    The REST route returns it base64 (decoded here); :func:`get_pqc_status`
    stores the bytes it decoded from ``qor_getPQCKeyStatus``'s base64, returned
    as they are. A hex string from an older answer (an optional ``0x`` prefix is
    accepted) is decoded too. ``None`` when the status carries no key or it does
    not decode.
    """
    raw = status.get("pubkey")
    if isinstance(raw, (bytes, bytearray)):
        return bytes(raw) if raw else None
    if not isinstance(raw, str) or not raw:
        return None
    hex_part = raw[2:] if raw[:2] in ("0x", "0X") else raw
    if len(hex_part) % 2 == 0 and all(c in "0123456789abcdefABCDEF" for c in hex_part):
        return bytes.fromhex(hex_part)
    b64 = raw.replace("-", "+").replace("_", "/")
    try:
        decoded = base64.b64decode(b64 + "=" * (-len(b64) % 4), validate=True)
    except (binascii.Error, ValueError):
        return None
    return decoded or None


def is_registered_pqc_key(status: PqcStatus, public_key: bytes) -> bool | None:
    """Whether the key ``status`` reports registered is ``public_key``.

    ``True`` / ``False``, or ``None`` when the status carries no readable key.
    An unregistered status is ``False``.
    """
    if not status.get("registered"):
        return False
    registered = pqc_status_public_key(status)
    if registered is None:
        return None
    return registered == bytes(public_key)


def _key_fingerprint(key: bytes) -> str:
    """First 8 bytes of shake256(key), hex: enough to tell two keys apart."""
    return hashlib.shake_256(key).hexdigest(8)


class PqcKeyMismatchError(Exception):
    """Raised by :func:`ensure_pqc_registered` (and :func:`migrate_to_hybrid`)
    when the account already has a PQC key and it is NOT the caller's keypair.

    Nothing is broadcast: the chain refuses a second registration after
    charging the fee, and every hybrid transaction signed with the caller's key
    would be refused. Sign with the keypair that registered the account, or
    rotate the key (``MsgRotatePQCKey``).
    """

    #: A short stable identifier, like :attr:`qorsdk.errors.QoreTxError.kind`.
    kind = "pqc_key_mismatch"

    def __init__(self, address: str, registered_public_key: bytes, public_key: bytes) -> None:
        super().__init__(
            f"{address} already has a different PQC key registered (registered "
            f"{_key_fingerprint(registered_public_key)}, this keypair "
            f"{_key_fingerprint(public_key)}). Nothing was sent. Sign with the keypair "
            "that registered the account, or rotate its key with MsgRotatePQCKey. If the "
            "account was created from a phrase typed with different case or spacing, "
            "detect_pqc_derivation tells which key is registered and "
            "rotate_pqc_key_msg_from_raw_spelling moves it to the canonical key."
        )
        #: The account.
        self.address = address
        #: The key registered on chain.
        self.registered_public_key = registered_public_key
        #: The caller's key.
        self.public_key = public_key


def _raise_if_other_key(address: str, status: PqcStatus, public_key: bytes) -> None:
    """Raise :class:`PqcKeyMismatchError` when ``status`` is registered with a
    key other than ``public_key``."""
    if status.get("registered") and is_registered_pqc_key(status, public_key) is False:
        registered = pqc_status_public_key(status)
        assert registered is not None
        raise PqcKeyMismatchError(address, registered, public_key)


def _is_already_registered(response: Any) -> bool:
    """True when a broadcast response is the chain's refusal of a second
    registration (``pqc`` 7)."""
    tx = response.get("tx_response", response) if isinstance(response, dict) else {}
    if not isinstance(tx, dict):
        return False
    log = str(tx.get("raw_log") or tx.get("log") or "")
    if "pqc account already registered" in log.lower():
        return True
    return tx.get("codespace") == "pqc" and str(tx.get("code")) == "7"


def _raise_if_check_tx_failed(response: Any) -> None:
    """Raise :class:`~qorsdk.errors.QoreTxError` when the broadcast answer
    carries a non-zero CheckTx code, or a code that is not an integer (that is
    not proof of success either; ``kind`` is ``"unreadable_code"``). An absent
    code is ``0``.

    Only the broadcast answer is read: in ``sync`` mode a failure inside the
    block is not known yet and is left to the caller's tracking.
    """
    tx = response.get("tx_response", response) if isinstance(response, dict) else {}
    if not isinstance(tx, dict):
        return
    raw_code = tx.get("code")
    code = parse_tx_code(raw_code)
    if code is None:
        raise unreadable_code_error(
            raw_code,
            codespace=tx.get("codespace") or None,
            raw_log=tx.get("raw_log") or tx.get("log") or None,
            tx_hash=_extract_tx_hash(response),
        )
    if code == 19 and (tx.get("codespace") or "sdk") == "sdk":
        # Already in the mempool: the transaction is on its way; poll it.
        return
    if code != 0:
        raise tx_error_from(
            code,
            codespace=tx.get("codespace") or None,
            raw_log=tx.get("raw_log") or tx.get("log") or None,
            tx_hash=_extract_tx_hash(response),
        )


#: How long the ensure helpers wait for a sent transaction to be included, in
#: seconds, and how often they ask. Same as :func:`qorsdk.track.wait_for_tx`.
DEFAULT_WAIT_TIMEOUT = 60.0
DEFAULT_WAIT_POLL_INTERVAL = 2.0


def _wait_for_inclusion(
    rest_url: str, response: Any, *, timeout: float, poll_interval: float
) -> str:
    """Wait until the transaction of a broadcast answer is in a block.

    CheckTx accepting a transaction does not mean the block does: a refusal
    there (for example ``pqc`` 231) still charges the fee. Polls
    ``GET {rest_url}/cosmos/tx/v1beta1/txs/{hash}`` until the tx is found and
    raises :class:`~qorsdk.errors.QoreTxError` when its code is not 0, or
    :class:`~qorsdk.track.TxInclusionTimeoutError` (a ``TimeoutError`` carrying
    the hash) when it is not included within ``timeout`` seconds; a pause of the
    node is ridden through. Returns the hash.
    """
    tx_hash = _extract_tx_hash(response)
    if tx_hash is None:
        raise RuntimeError(
            "the broadcast answer carries no transaction hash, so its inclusion cannot be checked"
        )
    with RestClient(rest_url) as rest:
        wait_for_tx(rest, tx_hash, timeout=timeout, poll_interval=poll_interval)
    return tx_hash


def _is_already_registered_error(err: QoreTxError) -> bool:
    """True for the chain's refusal of a second registration (``pqc`` 7)."""
    if "pqc account already registered" in (err.raw_log or "").lower():
        return True
    return err.codespace == "pqc" and err.code == 7


def is_pqc_registered(client: Any, address: str) -> bool:
    """True if ``address`` has a PQC key registered (via ``qor_getPQCKeyStatus``)."""
    return get_pqc_status(client, address)["registered"]


async def get_pqc_status_async(client: Any, address: str) -> PqcStatus:
    """Async variant of :func:`get_pqc_status` (for :class:`~qorsdk.qor.AsyncQorClient`)."""
    address = pqc_status_address(address)
    raw = await client.get_pqc_key_status(address)
    return _resolve_status(raw, address)


async def is_pqc_registered_async(client: Any, address: str) -> bool:
    """Async variant of :func:`is_pqc_registered`."""
    return (await get_pqc_status_async(client, address))["registered"]


def build_register_pqc_key(
    *,
    sender: str,
    dilithium_pubkey: bytes,
    ecdsa_pubkey: bytes,
    key_type: str = HYBRID_KEY_TYPE,
    proof_of_possession: bytes = b"",
    chain_id: str | None = None,
) -> Msg:
    """Build a ``MsgRegisterPQCKeyV2`` :class:`~qorsdk.messages.Msg` (no signing).

    Uses ``/qorechain.pqc.v1.MsgRegisterPQCKeyV2`` - the chain's current
    (classical-exempt bootstrap) registration path - with an explicit
    ``algorithm_id`` (ML-DSA-87 / Dilithium-5).

    ``proof_of_possession`` (chain v3.2.3) comes from
    :func:`qorsdk.key_integrity.sign_proof_of_possession`. A node below v3.2.3
    refuses the whole transaction when it is set, so pass it only once the
    network has applied v3.2.3. With a proof, ``chain_id`` is required and the
    proof is checked locally as the chain will check it (this chain, this
    sender, this key, the proof-of-possession bytes).

    :raises ValueError: If ``ecdsa_pubkey`` is not empty and not the sender's own
        33-byte compressed key (refused from chain v3.2.2), or the key is
        ``classical_only``, empty or degenerate (refused from v3.2.3). Not
        network-gated: such a registration is wrong anywhere. Also a
        ``proof_of_possession`` without ``chain_id``.
    :raises qorsdk.key_integrity.ProofOfPossessionMismatchError: When the proof
        is not for this chain, account, key and message.
    """
    validate_classical_key_for_sender(sender, ecdsa_pubkey)
    validate_registered_pqc_key(key_type, dilithium_pubkey)
    if proof_of_possession and not chain_id:
        raise ValueError(
            "build_register_pqc_key: chain_id is required with a proof_of_possession, so the "
            "proof is checked as the chain will check it (a proof for another chain, account "
            "or key is refused after the fee is charged). Nothing was built."
        )
    if proof_of_possession:
        assert chain_id is not None
        assert_proof_of_possession(
            chain_id=chain_id,
            account=sender,
            public_key=dilithium_pubkey,
            proof=proof_of_possession,
        )
    message: Msg = msg.pqc.register_pqc_key_v2(
        sender=sender,
        public_key=dilithium_pubkey,
        algorithm_id=ALGORITHM_DILITHIUM5,
        ecdsa_pubkey=ecdsa_pubkey,
        key_type=key_type,
        proof_of_possession=proof_of_possession,
    )
    return message


#: Type URL of the message that proves possession of a registered key.
PROVE_PQC_KEY_POSSESSION_TYPE_URL = "/qorechain.pqc.v1.MsgProvePQCKeyPossession"

#: The protocol feature switch under which the chain takes
#: ``MsgProvePQCKeyPossession``.
PQC_POSSESSION_PROOF_FEATURE = "pqc-possession-proof"


def build_prove_pqc_key_possession_msg(
    address: str, *, pqc_keypair: PqcKeypair, chain_id: str
) -> Msg:
    """Build a ``MsgProvePQCKeyPossession`` for ``address``, proof signed.

    The registered key (``pqc_keypair``) signs the same proof-of-possession
    bytes as a registration (:func:`qorsdk.key_integrity.sign_proof_of_possession`,
    ML-DSA-87, over the chain, the account and the key). The chain checks the
    proof against the key registered for ``address`` and marks it
    ``possession_proven``; nothing else changes. Send it as a normal hybrid
    transaction from ``address`` (see :func:`ensure_pqc_possession_proven`).

    :raises ValueError: If ``address`` or ``chain_id`` is empty, or the key is
        empty or degenerate.
    """
    if not address:
        raise ValueError("build_prove_pqc_key_possession_msg: address is required")
    if not chain_id:
        raise ValueError("build_prove_pqc_key_possession_msg: chain_id is required")
    validate_registered_pqc_key(None, bytes(pqc_keypair.public_key))
    proof = sign_proof_of_possession(chain_id=chain_id, account=address, keypair=pqc_keypair)
    # Checked as the chain will: a keypair whose secret key is not its public
    # key's makes a proof the block refuses after charging the fee.
    assert_proof_of_possession(
        chain_id=chain_id, account=address, public_key=pqc_keypair.public_key, proof=proof
    )
    message: Msg = msg.pqc.prove_pqc_key_possession(sender=address, proof_of_possession=proof)
    return message


def build_migrate_pqc_key(
    *,
    sender: str,
    old_public_key: bytes,
    new_public_key: bytes,
    new_algorithm_id: int,
    old_signature: bytes,
    new_signature: bytes,
) -> Msg:
    """Build a ``MsgMigratePQCKey`` :class:`~qorsdk.messages.Msg` (no signing).

    Rotates an existing PQC key to ``new_public_key`` (under ``new_algorithm_id``).
    ``old_signature`` / ``new_signature`` prove control of both keys, as required
    by the chain's ``x/pqc`` migration handler.

    :raises ValueError: If the new key is one the chain refuses (empty, or
        degenerate).
    """
    validate_registered_pqc_key(None, bytes(new_public_key))
    message: Msg = msg.pqc.migrate_pqc_key(
        sender=sender,
        old_public_key=old_public_key,
        new_public_key=new_public_key,
        new_algorithm_id=new_algorithm_id,
        old_signature=old_signature,
        new_signature=new_signature,
    )
    return message


def _broadcast_messages(
    *,
    account: Secp256k1Account,
    messages: list[Msg],
    chain_id: str,
    account_number: int,
    sequence: int,
    fee: FeeDict,
    rest_url: str,
    pqc_keypair: PqcKeypair | None,
    memo: str,
    mode: str,
    sign_bytes_version: str = "auto",
) -> Any:
    """Sign (hybrid when ``pqc_keypair`` given, else classical) and broadcast.

    The hybrid path resolves the per-network sign-bytes form (``"auto"`` asks the
    node) and retries once on a ``pqc`` code 21 refusal - see
    :func:`qorsdk.tx.hybrid_sign_and_broadcast`.
    """
    # The bytes last handed to the node. When the node does not answer (a
    # connection error, a timeout or a 5xx, as during an upgrade pause) it may
    # still have the transaction, so it is not sent again: the answer becomes
    # its locally computed hash, which the caller then polls.
    last: list[bytes] = []
    try:
        if pqc_keypair is not None:
            keypair = pqc_keypair

            def build(version: SignBytesVersion) -> Any:
                built = build_hybrid_tx(
                    account=account,
                    pqc_keypair=keypair,
                    messages=messages,
                    fee=fee,
                    chain_id=chain_id,
                    account_number=account_number,
                    sequence=sequence,
                    memo=memo,
                    sign_bytes_version=version,
                )
                last[:] = [built.tx_raw_bytes]
                return built

            return hybrid_sign_and_broadcast(
                build,
                chain_id=chain_id,
                rest_url=rest_url,
                sign_bytes_version=sign_bytes_version,
                mode=mode,  # type: ignore[arg-type]
            )
        built = send_messages(
            account=account,
            messages=messages,
            chain_id=chain_id,
            account_number=account_number,
            sequence=sequence,
            fee=fee,
            memo=memo,
        )
        last[:] = [built.tx_raw_bytes]
        return broadcast(rest_url, built.tx_raw_bytes, mode=mode)  # type: ignore[arg-type]
    except Exception as err:
        if not last or not is_transient_network_error(err):
            raise
        return {"tx_response": {"txhash": tx_hash_of(last[0]), "code": 0}}


def _extract_tx_hash(response: Any) -> str | None:
    """Pull ``txhash`` out of a broadcast response, if present."""
    if isinstance(response, dict):
        tx_response = response.get("tx_response")
        if isinstance(tx_response, dict) and tx_response.get("txhash"):
            return str(tx_response["txhash"])
        if response.get("txhash"):
            return str(response["txhash"])
    return None


def ensure_pqc_registered(
    *,
    account: Secp256k1Account,
    pqc_keypair: PqcKeypair,
    chain_id: str,
    account_number: int,
    rest_url: str,
    fee: FeeDict,
    sequence: int = 0,
    qor: Any = None,
    key_type: str = HYBRID_KEY_TYPE,
    memo: str = "",
    mode: str = "sync",
    attach_proof_of_possession: bool | None = None,
    proof_of_possession: bytes | None = None,
    wait_timeout: float = DEFAULT_WAIT_TIMEOUT,
    wait_poll_interval: float = DEFAULT_WAIT_POLL_INTERVAL,
) -> EnsureResult:
    """Make sure ``account`` has a PQC key registered; register it if missing.

    Idempotent: reads the registration status over REST from ``rest_url``
    first (:func:`fetch_pqc_status`; the ``qor_*`` JSON-RPC namespace is not
    exposed on public endpoints, so ``qor`` is no longer needed and is
    ignored). An unreadable status raises instead of registering blind - a
    second registration is refused by the chain after the fee is charged.

    When the account already has a key, this returns
    ``{"already_registered": True}`` with no transaction, provided the
    registered key is ``pqc_keypair``'s. When it is a different key it raises
    :class:`PqcKeyMismatchError` and sends nothing: the caller's hybrid
    transactions would all be refused. A status that carries no public key, or a
    different one, is read once more uncached before deciding; when still no
    answer carries the key, the result says ``"key_verified": False`` instead of
    claiming the key is yours (``True`` when it was compared and matched). A
    refusal of the broadcast as "already registered" (``pqc`` 7) is checked the
    same way. Otherwise builds and
    broadcasts a ``MsgRegisterPQCKeyV2`` carrying the signer's Dilithium public key
    (``pqc_keypair.public_key``) and classical ECDSA public key
    (``account.public_key``), returning
    ``{"already_registered": False, "tx_hash": ...}`` once the registration is
    in a block. Any other non-zero CheckTx code in the broadcast answer raises
    :class:`~qorsdk.errors.QoreTxError`. After CheckTx the helper polls the tx
    by hash (every ``wait_poll_interval`` seconds, up to ``wait_timeout``) and
    raises the decoded :class:`~qorsdk.errors.QoreTxError` when the block
    refuses it (the fee is charged then), or ``TimeoutError`` when it is not
    included in time. "Already registered" (``pqc`` 7) in the block is handled
    as above.

    ``proof_of_possession`` on the registration: an explicit
    ``proof_of_possession`` (bytes) is attached as given, and
    ``attach_proof_of_possession=True`` / ``False`` signs and attaches it / leaves
    it off, all with no network question. Left at ``None`` (the default), the
    SDK asks :func:`qorsdk.key_integrity.should_attach_proof_of_possession`: the
    protocol feature ``pqc-possession-flag`` first, the v3.2.3 upgrade plan only
    when the node definitively does not serve that feature, and it raises
    :class:`~qorsdk.key_integrity.ProofOfPossessionDecisionError` (sending
    nothing) when the node cannot be asked.

    The registration tx itself is signed classically (a wallet cannot yet sign
    hybrid for the very key it is registering); subsequent txs should use the
    hybrid path - see :func:`migrate_to_hybrid`.
    """
    if proof_of_possession is not None and attach_proof_of_possession is False:
        raise ValueError(
            "proof_of_possession was given but attach_proof_of_possession=False; pass one"
        )
    status = fetch_pqc_status(rest_url, account.address)
    if status["registered"]:
        # Registered, but by whom? A different key means the caller's hybrid
        # transactions would all be refused; say so now rather than "done".
        match = is_registered_pqc_key(status, pqc_keypair.public_key)
        if match is not True:
            # A different key, or none in the answer: read once more uncached (a
            # rotation may have just landed) rather than take "registered" for
            # "yours".
            _forget_status(rest_url, account.address)
            status = fetch_pqc_status(rest_url, account.address)
            _raise_if_other_key(account.address, status, pqc_keypair.public_key)
            match = is_registered_pqc_key(status, pqc_keypair.public_key)
        return {"already_registered": True, "key_verified": match is True}

    # From chain v3.2.3 the registration carries a proof that the registrant
    # holds the key. Attach it only where the network accepts the field: a node
    # that does not refuses the whole transaction for it. An explicit choice
    # wins; otherwise the protocol feature decides (upgrade plan as fallback).
    if proof_of_possession is not None:
        proof = bytes(proof_of_possession)
    else:
        attach = attach_proof_of_possession
        if attach is None:
            attach = should_attach_proof_of_possession(chain_id, rest_url)
        proof = (
            sign_proof_of_possession(
                chain_id=chain_id, account=account.address, keypair=pqc_keypair
            )
            if attach
            else b""
        )

    register = build_register_pqc_key(
        sender=account.address,
        dilithium_pubkey=pqc_keypair.public_key,
        ecdsa_pubkey=account.public_key,
        key_type=key_type,
        proof_of_possession=proof,
        # The proof, signed here or passed in, is checked as the chain will
        # check it before anything is sent.
        chain_id=chain_id,
    )
    response = _broadcast_messages(
        account=account,
        messages=[register],
        chain_id=chain_id,
        account_number=account_number,
        sequence=sequence,
        fee=fee,
        rest_url=rest_url,
        pqc_keypair=None,
        memo=memo,
        mode=mode,
    )
    if _is_already_registered(response):
        return _registered_meanwhile(rest_url, account.address, pqc_keypair)
    # Any other refusal is a failure, not a registration.
    _raise_if_check_tx_failed(response)
    # CheckTx passed; the block may still refuse it (the fee is charged then).
    try:
        tx_hash = _wait_for_inclusion(
            rest_url, response, timeout=wait_timeout, poll_interval=wait_poll_interval
        )
    except QoreTxError as err:
        if _is_already_registered_error(err):
            return _registered_meanwhile(rest_url, account.address, pqc_keypair)
        raise
    _forget_status(rest_url, account.address)
    return {"already_registered": False, "tx_hash": tx_hash}


def _registered_meanwhile(rest_url: str, address: str, pqc_keypair: PqcKeypair) -> EnsureResult:
    """The chain answered "already registered" (a race, or a stale answer):
    fine, provided the key on chain is this keypair's."""
    _forget_status(rest_url, address)
    status = fetch_pqc_status(rest_url, address)
    _raise_if_other_key(address, status, pqc_keypair.public_key)
    return {
        "already_registered": True,
        "key_verified": is_registered_pqc_key(status, pqc_keypair.public_key) is True,
    }


def ensure_pqc_possession_proven(
    *,
    account: Secp256k1Account,
    pqc_keypair: PqcKeypair,
    chain_id: str,
    account_number: int,
    rest_url: str,
    fee: FeeDict,
    sequence: int = 0,
    memo: str = "",
    mode: str = "sync",
    sign_bytes_version: str = "auto",
    wait_timeout: float = DEFAULT_WAIT_TIMEOUT,
    wait_poll_interval: float = DEFAULT_WAIT_POLL_INTERVAL,
) -> EnsureProvenResult:
    """Make sure the PQC key registered for ``account`` is marked proven.

    Keys registered before proofs of possession were required carry
    ``possession_proven: false``. This reads the account over REST from
    ``rest_url`` (``GET /qorechain/pqc/v1/account/{address}``, never from the
    cache) and:

    - registered and proven: returns ``{"already_proven": True}``, nothing sent;
    - registered and not proven: checks that the registered key is
      ``pqc_keypair``'s (:class:`PqcKeyMismatchError` otherwise), that the
      network takes the message (protocol feature ``pqc-possession-proof``),
      then sends ``MsgProvePQCKeyPossession`` in a hybrid transaction signed by
      the account and its registered key;
    - not registered: raises ``ValueError``; register with
      :func:`ensure_pqc_registered`, which proves the key as it registers it.

    An unreadable status or feature answer raises instead of guessing. A
    non-zero CheckTx code raises :class:`~qorsdk.errors.QoreTxError`. After
    CheckTx the helper waits for the block (polling every
    ``wait_poll_interval`` seconds, up to ``wait_timeout``) and raises the
    decoded :class:`~qorsdk.errors.QoreTxError` when the block refuses the
    proof, or ``TimeoutError`` when it is not included in time.

    :raises ValueError: When the account has no registered key.
    :raises PqcKeyMismatchError: When the registered key is not ``pqc_keypair``'s.
    :raises RuntimeError: When the status or the feature switch cannot be read,
        or the network does not take the message yet.
    """
    address = account.address
    _forget_status(rest_url, address)
    status = fetch_pqc_status(rest_url, address)
    _forget_status(rest_url, address)
    if not status["registered"]:
        raise ValueError(
            f"{address} has no registered PQC key, so there is nothing to prove; "
            "register it with ensure_pqc_registered, which proves the key as it registers it. "
            "Nothing was sent."
        )
    if status.get("possession_proven") is True:
        return {"already_proven": True}
    match = is_registered_pqc_key(status, pqc_keypair.public_key)
    if match is None:
        raise RuntimeError(
            f"the network's answer for {address} carries no readable public key, so it "
            "cannot be checked against this keypair. Nothing was sent."
        )
    _raise_if_other_key(address, status, pqc_keypair.public_key)

    with httpx.Client(timeout=10.0) as http:
        lookup = lookup_protocol_feature(http, rest_url, PQC_POSSESSION_PROOF_FEATURE)
    if lookup.state == "error":
        raise RuntimeError(
            f"cannot ask {rest_url} whether it takes MsgProvePQCKeyPossession "
            f"({lookup.detail}); nothing was sent"
        )
    if not lookup.enabled:
        raise RuntimeError(
            f"the network at {rest_url} does not take MsgProvePQCKeyPossession yet "
            f"({PQC_POSSESSION_PROOF_FEATURE} is {lookup.state.replace('_', ' ')}); "
            "nothing was sent"
        )

    prove = build_prove_pqc_key_possession_msg(address, pqc_keypair=pqc_keypair, chain_id=chain_id)
    response = _broadcast_messages(
        account=account,
        messages=[prove],
        chain_id=chain_id,
        account_number=account_number,
        sequence=sequence,
        fee=fee,
        rest_url=rest_url,
        pqc_keypair=pqc_keypair,
        memo=memo,
        mode=mode,
        sign_bytes_version=sign_bytes_version,
    )
    _forget_status(rest_url, address)
    try:
        _raise_if_check_tx_failed(response)
        # CheckTx passed; the block may still refuse it (the fee is charged then).
        tx_hash = _wait_for_inclusion(
            rest_url, response, timeout=wait_timeout, poll_interval=wait_poll_interval
        )
    except QoreTxError as err:
        # Proven meanwhile (a race, or a stale answer): the goal is met.
        if err.kind == PQC_POSSESSION_ALREADY_PROVEN_KIND:
            _forget_status(rest_url, address)
            return {"already_proven": True}
        raise
    _forget_status(rest_url, address)
    return {"already_proven": False, "response": response, "tx_hash": tx_hash}


def migrate_to_hybrid(
    *,
    account: Secp256k1Account,
    pqc_keypair: PqcKeypair,
    messages: list[Msg],
    chain_id: str,
    account_number: int,
    rest_url: str,
    fee: FeeDict,
    sequence: int = 0,
    qor: Any,
    key_type: str = HYBRID_KEY_TYPE,
    register_sequence: int | None = None,
    memo: str = "",
    mode: str = "sync",
    sign_bytes_version: str = "auto",
    wait_timeout: float = DEFAULT_WAIT_TIMEOUT,
    wait_poll_interval: float = DEFAULT_WAIT_POLL_INTERVAL,
) -> Any:
    """Ensure ``account`` is PQC-registered, then send ``messages`` hybrid-signed.

    This is the "go hybrid" path: it calls :func:`ensure_pqc_registered`
    (broadcasting a ``MsgRegisterPQCKeyV2`` if needed, signed classically at
    ``register_sequence`` - defaulting to ``sequence``), then signs and
    broadcasts ``messages`` through the hybrid path
    (:func:`qorsdk.tx.build_hybrid_tx`) so the transaction carries both a
    classical and an ML-DSA-87 signature.

    ``sign_bytes_version`` (``"auto"`` | ``"v1"`` | ``"v2"``) picks the hybrid
    sign-bytes form; ``"auto"`` asks ``rest_url`` which form the network verifies
    and retries once on a ``pqc`` code 21 refusal.

    Sequencing: with ``register_sequence`` left as ``None`` the registration (if
    one is broadcast) goes out at ``sequence`` and the hybrid ``messages`` tx at
    ``sequence + 1``; if the key was already registered, the hybrid tx goes out
    at ``sequence``. Passing ``register_sequence`` explicitly puts the
    registration at that sequence and the hybrid tx at ``sequence`` unchanged -
    the caller then owns both nonces.

    Returns the decoded broadcast response for the hybrid ``messages`` tx.

    :raises ValueError: If ``messages`` is empty.
    :raises PqcKeyMismatchError: If the account already has a different PQC key
        registered (nothing is sent).
    :raises QoreTxError: If the registration is refused at CheckTx or in the
        block (the ``messages`` tx is then not sent). The registration is
        waited for (``wait_timeout`` / ``wait_poll_interval``) before the
        ``messages`` tx is signed.
    """
    if not messages:
        raise ValueError("migrate_to_hybrid requires at least one message to send")

    ensured = ensure_pqc_registered(
        account=account,
        pqc_keypair=pqc_keypair,
        chain_id=chain_id,
        account_number=account_number,
        rest_url=rest_url,
        fee=fee,
        sequence=sequence if register_sequence is None else register_sequence,
        qor=qor,
        key_type=key_type,
        memo=memo,
        mode=mode,
        wait_timeout=wait_timeout,
        wait_poll_interval=wait_poll_interval,
    )

    # A registration broadcast in this flow consumed ``sequence``; the hybrid tx
    # must sign over the next nonce (mirrors the Go ``MigrateToHybrid``).
    hybrid_sequence = sequence
    if register_sequence is None and not ensured["already_registered"]:
        hybrid_sequence = sequence + 1

    return _broadcast_messages(
        account=account,
        messages=messages,
        chain_id=chain_id,
        account_number=account_number,
        sequence=hybrid_sequence,
        fee=fee,
        rest_url=rest_url,
        pqc_keypair=pqc_keypair,
        memo=memo,
        mode=mode,
        sign_bytes_version=sign_bytes_version,
    )


def migrate_pqc_key(
    *,
    account: Secp256k1Account,
    old_public_key: bytes,
    new_public_key: bytes,
    new_algorithm_id: int,
    old_signature: bytes,
    new_signature: bytes,
    chain_id: str,
    account_number: int,
    rest_url: str,
    fee: FeeDict,
    sequence: int = 0,
    pqc_keypair: PqcKeypair | None = None,
    memo: str = "",
    mode: str = "sync",
    sign_bytes_version: str = "auto",
) -> Any:
    """Build, sign, and broadcast a ``MsgMigratePQCKey`` (rotate the PQC key).

    Rotates ``old_public_key`` to ``new_public_key`` under ``new_algorithm_id``,
    with ``old_signature`` / ``new_signature`` proving control of both keys. The
    tx is hybrid-signed when ``pqc_keypair`` is supplied (sign-bytes form per
    ``sign_bytes_version``, default ``"auto"``), else classical.

    Pass ``pqc_keypair`` - the CURRENTLY registered key. From chain v3.2.3 (and
    in the mempool of every v3.2.3 node) an account that has a PQC key must send
    ``MsgMigratePQCKey`` with the hybrid signature; a classical one is refused
    (``pqc`` 234).
    Returns the decoded broadcast response.

    ``old_signature`` / ``new_signature`` are signatures over the key-migration
    sign-bytes; build those with :func:`qorsdk.signbytes.migration_sign_bytes`
    in the form the network verifies.
    """
    migrate = build_migrate_pqc_key(
        sender=account.address,
        old_public_key=old_public_key,
        new_public_key=new_public_key,
        new_algorithm_id=new_algorithm_id,
        old_signature=old_signature,
        new_signature=new_signature,
    )
    return _broadcast_messages(
        account=account,
        messages=[migrate],
        chain_id=chain_id,
        account_number=account_number,
        sequence=sequence,
        fee=fee,
        rest_url=rest_url,
        pqc_keypair=pqc_keypair,
        memo=memo,
        mode=mode,
        sign_bytes_version=sign_bytes_version,
    )


__all__ = [
    "HYBRID_KEY_TYPE",
    "DILITHIUM5_KEY_TYPE",
    "PqcStatus",
    "EnsureResult",
    "EnsureProvenResult",
    "PROVE_PQC_KEY_POSSESSION_TYPE_URL",
    "PQC_POSSESSION_PROOF_FEATURE",
    "build_prove_pqc_key_possession_msg",
    "ensure_pqc_possession_proven",
    "PqcKeyMismatchError",
    "pqc_status_public_key",
    "is_registered_pqc_key",
    "get_pqc_status",
    "fetch_pqc_status",
    "clear_pqc_status_cache",
    "is_pqc_registered",
    "get_pqc_status_async",
    "is_pqc_registered_async",
    "build_register_pqc_key",
    "build_migrate_pqc_key",
    "ensure_pqc_registered",
    "migrate_to_hybrid",
    "migrate_pqc_key",
]
