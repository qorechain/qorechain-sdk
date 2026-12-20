"""Native transaction building, broadcast, and hybrid (classical + post-quantum)
signing for QoreChain.

This module mirrors the QoreChain TypeScript SDK's tx surface using ``cosmpy``'s
Cosmos protobuf types (``TxBody`` / ``AuthInfo`` / ``SignDoc`` / ``TxRaw`` /
``MsgSend``) and its secp256k1 keypair for SIGN_MODE_DIRECT signing. It provides:

- :func:`bank_send` - build and sign a ``MsgSend`` into a broadcast-ready
  ``TxRaw`` (classical secp256k1 only).
- :func:`broadcast` - POST signed tx bytes to the REST ``/cosmos/tx/v1beta1/txs``
  endpoint (modes ``sync`` / ``async`` / ``block``). Broadcasting needs a live
  node, so unit tests mock this HTTP POST.
- :func:`build_hybrid_tx` - assemble a hybrid transaction carrying a classical
  secp256k1 signature in ``TxRaw.signatures`` PLUS an ML-DSA-87 (Dilithium-5)
  signature attached to the ``TxBody`` as a ``PQCHybridSignature`` extension.

──────────────────────────────────────────────────────────────────────────────
 The wallet ↔ chain hybrid contract (enforced by the chain; matches the TS SDK)
──────────────────────────────────────────────────────────────────────────────
The chain verifies the ML-DSA-87 signature over the tx body WITH the PQC
extension REMOVED:

- ``B0`` = canonical protobuf bytes of the ``TxBody`` containing the
  messages/memo/timeout but NOT the ``PQCHybridSignature`` extension.
- ``A``  = the ``AuthInfo`` bytes (signer secp256k1 pubkey, SIGN_MODE_DIRECT,
  sequence, fee) - the exact bytes that are broadcast.
- PQC signed message = the per-network sign-bytes form (NO hashing):

  - v1: ``BE32(len(B0)) || B0 || BE32(len(A)) || A``
  - v2 (chain v3.2.0+): ``"qorechain-pqc-hybrid-v2" || BE64(len(chain_id)) ||
    chain_id || BE32(len(B0)) || B0 || BE32(len(A)) || A``

  Each network verifies exactly one form at any height: a chain born on
  v3.2.0+ is always v2; ``qorechain-vladi`` / ``qorechain-diana`` are v1 until
  the v2 upgrade is applied on them (mainnet as ``v3.2.0``, the testnet as
  ``v3.1.98``), then v2. See :mod:`qorsdk.signbytes`.
- PQC signature = ``pqc_sign(pqc_secret, message)`` - pure ML-DSA-87, 4627 bytes.
- The ``PQCHybridSignature`` extension is then added to
  ``TxBody.extension_options`` (the CRITICAL extension-options slot) as an
  ``Any`` whose ``type_url`` is ``/qorechain.pqc.v1.PQCHybridSignature`` and
  whose ``value`` is the PROTOBUF encoding of the ``PQCHybridSignature`` message
  (generated codec; fields ``algorithm_id`` = 1, ``pqc_signature`` = 2,
  ``pqc_public_key`` = 3; the ``pqc_public_key`` field is left empty when not
  supplied) → final body bytes. The chain protobuf-decodes this extension, so
  the ``value`` always starts with byte ``0x08`` (field-1 varint tag). A prior
  release Go-JSON-encoded the ``value``; the chain's tx decoder rejected every
  such tx at CheckTx (the leading ``0x7b`` = ``{`` was misread as protobuf field
  15 ``start_group``). Verified live on testnet 2026-07-05.
- The CLASSICAL secp256k1 SIGN_MODE_DIRECT signature is computed over
  ``SignDoc(final_body, A, chain_id, account_number)`` and goes in
  ``TxRaw.signatures`` (outside the body). The classical signature never signs
  itself.

The signer's PQC key must be registered on-chain (``MsgRegisterPQCKeyV2`` with
its possession proof; ``ensure_pqc_registered`` does this once) before hybrid
txs PQC-verify. The chain does not register a key from the extension, so
``include_pqc_public_key`` only copies the key there. Registering the key is the
caller's responsibility.

Determinism note (same caveat as the TS SDK): the sign-bytes framing is byte-for-byte
deterministic on the wallet side. Cross-implementation determinism (this
``cosmpy`` proto encoding vs. the chain's re-marshal of the same ``TxBody``) is
confirmed for the default bank message types; callers using custom message types
with non-canonical field ordering must ensure their encoding is canonical.
"""

from __future__ import annotations

import base64
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any as TypingAny
from typing import Literal

import httpx
from cosmpy.crypto.keypairs import PrivateKey
from cosmpy.protos.cosmos.bank.v1beta1.tx_pb2 import MsgSend
from cosmpy.protos.cosmos.base.v1beta1.coin_pb2 import Coin
from cosmpy.protos.cosmos.crypto.secp256k1.keys_pb2 import PubKey as Secp256k1PubKey
from cosmpy.protos.cosmos.tx.signing.v1beta1.signing_pb2 import SignMode
from cosmpy.protos.cosmos.tx.v1beta1.tx_pb2 import (
    AuthInfo,
    Fee,
    ModeInfo,
    SignDoc,
    SignerInfo,
    TxBody,
    TxRaw,
)
from google.protobuf.any_pb2 import Any as ProtoAny

from .accounts import Secp256k1Account
from .crossvm_features import require_crossvm_async_fields_supported_in_tx
from .errors import (
    DecodedTxError,
    QoreTxError,
    decode_refusal_text,
    raise_if_check_tx_refused,
)
from .pqc import (
    ALGORITHM_DILITHIUM5,
    HYBRID_SIG_TYPE_URL,
    PqcKeypair,
    encode_hybrid_signature_extension,
    pqc_sign,
)
from .signbytes import (
    SignBytesResolver,
    SignBytesVersion,
    default_sign_bytes_resolver,
    hybrid_sign_bytes,
    is_hybrid_signature_rejection,
    pick_build_sign_bytes_version,
)
from .svm_window import assert_svm_writes_allowed_in

#: The ``/cosmos.bank.v1beta1.MsgSend`` type URL.
MSG_SEND_TYPE_URL = "/cosmos.bank.v1beta1.MsgSend"

#: The largest gas limit a Cosmos-lane transaction may ask for (chain v3.2.8).
#: A higher limit is refused here, before anything is signed.
COSMOS_TX_MAX_GAS = 50_000_000


def check_cosmos_gas_limit(gas: int) -> int:
    """Refuse a Cosmos-lane gas limit above :data:`COSMOS_TX_MAX_GAS`.

    :raises ValueError: If ``gas`` is negative or above the cap.
    """
    if gas < 0:
        raise ValueError(f"gas limit must be non-negative, got {gas}")
    if gas > COSMOS_TX_MAX_GAS:
        raise ValueError(
            f"gas limit {gas} exceeds the chain's Cosmos transaction cap of "
            f"{COSMOS_TX_MAX_GAS:,} (chain v3.2.8); lower it or split the transaction"
        )
    return gas

#: Broadcast mode for the REST ``/cosmos/tx/v1beta1/txs`` endpoint.
BroadcastMode = Literal["sync", "async", "block"]

_BROADCAST_MODE_MAP: dict[str, str] = {
    "sync": "BROADCAST_MODE_SYNC",
    "async": "BROADCAST_MODE_ASYNC",
    "block": "BROADCAST_MODE_BLOCK",
}

#: A Native coin as a plain dict, e.g. ``{"denom": "uqor", "amount": "1000"}``.
CoinDict = dict[str, str]
#: A Native ``StdFee``-shaped dict (as produced by :func:`~qorechain.fees.estimate_fee`).
FeeDict = dict[str, TypingAny]


@dataclass(frozen=True)
class BuiltTx:
    """A built, signed transaction plus the intermediate artifacts.

    For a plain :func:`bank_send` the PQC fields are empty; for
    :func:`build_hybrid_tx` they expose the exact bytes signed by ML-DSA-87 so
    the contract can be asserted/audited.
    """

    #: The assembled ``TxRaw`` (final body + authInfo + classical signature).
    tx_raw: TxRaw
    #: Encoded ``TxRaw`` bytes, ready to broadcast.
    tx_raw_bytes: bytes
    #: The ``AuthInfo`` bytes (``A``) - identical in the PQC framing and SignDoc.
    auth_info_bytes: bytes
    #: The exact bytes the ML-DSA-87 signature covered (empty for non-hybrid).
    pqc_signed_message: bytes = b""
    #: The raw ML-DSA-87 signature (Dilithium-5: 4627 bytes; empty if non-hybrid).
    pqc_signature: bytes = b""
    #: The hybrid sign-bytes form used (``"v1"`` / ``"v2"``; empty if non-hybrid).
    sign_bytes_version: str = ""


def _to_coins(amount: list[CoinDict]) -> list[Coin]:
    return [Coin(denom=c["denom"], amount=str(c["amount"])) for c in amount]


def _fee_to_proto(fee: FeeDict) -> Fee:
    """Convert an ``estimate_fee``-style dict into a protobuf ``Fee``."""
    amount = _to_coins(list(fee.get("amount", [])))
    gas = check_cosmos_gas_limit(int(fee.get("gas", 0)))
    granter = fee.get("granter", "") or ""
    payer = fee.get("payer", "") or ""
    return Fee(amount=amount, gas_limit=gas, granter=granter, payer=payer)


def _encode_pubkey_any(compressed_pubkey: bytes) -> ProtoAny:
    """Pack a compressed secp256k1 pubkey into a Native ``Any``."""
    any_pub = ProtoAny()
    any_pub.Pack(Secp256k1PubKey(key=compressed_pubkey), type_url_prefix="/")
    return any_pub


def _build_auth_info_bytes(
    compressed_pubkey: bytes, sequence: int, fee: FeeDict
) -> bytes:
    """Build the single-signer SIGN_MODE_DIRECT ``AuthInfo`` bytes (``A``)."""
    mode_info = ModeInfo(single=ModeInfo.Single(mode=SignMode.SIGN_MODE_DIRECT))
    signer_info = SignerInfo(
        public_key=_encode_pubkey_any(compressed_pubkey),
        mode_info=mode_info,
        sequence=int(sequence),
    )
    auth_info = AuthInfo(signer_infos=[signer_info], fee=_fee_to_proto(fee))
    serialized: bytes = auth_info.SerializeToString()
    return serialized


def _message_parts(message: TypingAny) -> tuple[str, TypingAny]:
    """Extract ``(type_url, value)`` from a :class:`~qorechain.messages.Msg` or dict.

    Accepts either a composer-produced :class:`Msg` (with ``type_url`` /
    ``value`` attributes) or a plain ``{"type_url", "value"}`` dict, so callers
    can pass composer output or hand-built messages interchangeably.
    """
    if isinstance(message, dict):
        return message["type_url"], message["value"]
    return message.type_url, message.value


def _encode_message(message: TypingAny) -> ProtoAny:
    """Encode a message into a protobuf ``Any``.

    ``message`` is a :class:`~qorechain.messages.Msg` or a ``{"type_url",
    "value"}`` dict. ``value`` may be a protobuf message instance (it is
    serialized) or raw ``bytes`` (used verbatim).
    """
    type_url, value = _message_parts(message)
    raw: bytes = (
        value.SerializeToString() if hasattr(value, "SerializeToString") else value
    )
    return ProtoAny(type_url=type_url, value=raw)


def _sign_direct(private_key: bytes, sign_doc: SignDoc) -> bytes:
    """Produce a 64-byte canonical secp256k1 SIGN_MODE_DIRECT signature.

    cosmpy's ``PrivateKey.sign`` signs ``sha256(message)`` deterministically and
    returns the canonical 64-byte ``r || s`` encoding - exactly what the Native lane
    SIGN_MODE_DIRECT expects over the serialized ``SignDoc``.
    """
    priv = PrivateKey(private_key)
    signature: bytes = priv.sign(sign_doc.SerializeToString())
    return signature


def send_messages(
    *,
    account: Secp256k1Account,
    messages: list[TypingAny],
    chain_id: str,
    account_number: int,
    sequence: int,
    fee: FeeDict,
    memo: str = "",
    timeout_height: int = 0,
) -> BuiltTx:
    """Build and sign a tx carrying ANY supported messages (classical only).

    This is the generic counterpart to :func:`bank_send`: it accepts a list of
    composer-produced :class:`~qorechain.messages.Msg` objects (or ``{"type_url",
    "value"}`` dicts), packs each into a Native ``Any``, builds the single-signer
    SIGN_MODE_DIRECT ``AuthInfo`` from the account's compressed secp256k1 pubkey,
    signs the ``SignDoc``, and assembles the ``TxRaw``. It does not broadcast -
    pass :attr:`BuiltTx.tx_raw_bytes` to :func:`broadcast`.

    For a hybrid (classical + ML-DSA-87) transaction over the same
    messages, use :func:`build_hybrid_tx` instead.

    :param messages: Messages to include (``Msg`` objects or
        ``{"type_url", "value"}`` dicts). Must be non-empty.
    """
    if not messages:
        raise ValueError("send_messages requires at least one message")
    # Chain v3.2.9: the SVM lane is off on mainnet; refuse SVM writes before
    # anything is signed (next to the cross-VM field check in broadcast()).
    assert_svm_writes_allowed_in(messages, chain_id)

    body = TxBody(
        messages=[_encode_message(m) for m in messages],
        memo=memo,
        timeout_height=int(timeout_height),
    )
    body_bytes = body.SerializeToString()
    auth_info_bytes = _build_auth_info_bytes(account.public_key, sequence, fee)

    sign_doc = SignDoc(
        body_bytes=body_bytes,
        auth_info_bytes=auth_info_bytes,
        chain_id=chain_id,
        account_number=int(account_number),
    )
    signature = _sign_direct(account.private_key, sign_doc)

    tx_raw = TxRaw(
        body_bytes=body_bytes,
        auth_info_bytes=auth_info_bytes,
        signatures=[signature],
    )
    return BuiltTx(
        tx_raw=tx_raw,
        tx_raw_bytes=tx_raw.SerializeToString(),
        auth_info_bytes=auth_info_bytes,
    )


def bank_send(
    *,
    account: Secp256k1Account,
    to_address: str,
    amount: list[CoinDict],
    chain_id: str,
    account_number: int,
    sequence: int,
    fee: FeeDict,
    memo: str = "",
    timeout_height: int = 0,
) -> BuiltTx:
    """Build and sign a bank ``MsgSend`` into a broadcast-ready ``TxRaw``.

    A thin convenience over :func:`send_messages` that constructs
    ``/cosmos.bank.v1beta1.MsgSend`` from ``account.address`` to ``to_address``.
    This does not broadcast - pass :attr:`BuiltTx.tx_raw_bytes` to
    :func:`broadcast`.
    """
    msg = MsgSend(
        from_address=account.address,
        to_address=to_address,
        amount=_to_coins(amount),
    )
    return send_messages(
        account=account,
        messages=[{"type_url": MSG_SEND_TYPE_URL, "value": msg}],
        chain_id=chain_id,
        account_number=account_number,
        sequence=sequence,
        fee=fee,
        memo=memo,
        timeout_height=timeout_height,
    )


def build_hybrid_tx(
    *,
    account: Secp256k1Account,
    pqc_keypair: PqcKeypair,
    messages: list[TypingAny],
    fee: FeeDict,
    chain_id: str,
    account_number: int,
    sequence: int,
    memo: str = "",
    timeout_height: int = 0,
    include_pqc_public_key: bool = False,
    sign_bytes_version: SignBytesVersion | None = None,
) -> BuiltTx:
    """Build a fully signed hybrid (classical + PQC) transaction.

    Follows the chain contract (see the module header). The build sequence:

    1. Encode ``B0`` - the ``TxBody`` WITHOUT the PQC extension.
    2. Encode ``A`` - the single-signer SIGN_MODE_DIRECT ``AuthInfo``.
    3. ``message = hybrid_sign_bytes(version, chain_id, B0, A)`` (v1 or v2, see
       :mod:`qorsdk.signbytes`); ML-DSA-87 sign it.
    4. Build the ``PQCHybridSignature`` extension ``Any`` and attach it to a new
       body identical to step 1 but with ``extension_options = [ext]`` → final
       body bytes.
    5. Classical SIGN_MODE_DIRECT signature over
       ``SignDoc(final_body, A, chain_id, account_number)``.
    6. Assemble ``TxRaw(final_body, A, [classical_sig])``.

    ``messages`` are composer-produced :class:`~qorechain.messages.Msg` objects
    (or ``{"type_url", "value"}`` dicts where ``value`` is a protobuf message or
    raw bytes), so any supported message carries a hybrid signature. The signer's
    PQC key must already be
    registered on-chain via ``MsgRegisterPQCKey`` unless
    ``include_pqc_public_key`` is ``True``.

    This builder is pure (no network). ``sign_bytes_version`` selects the form
    the TARGET network verifies: ``"v1"`` or ``"v2"``. When omitted, a chain that
    is not ``qorechain-vladi`` / ``qorechain-diana`` is v2; for those two it
    raises :class:`~qorsdk.signbytes.SignBytesVersionError` rather than guess -
    resolve it with :func:`~qorsdk.signbytes.resolve_sign_bytes_version` or use
    :func:`hybrid_sign_and_broadcast`, which resolves ``"auto"`` for you.

    :returns: A :class:`BuiltTx` exposing ``pqc_signed_message``,
        ``pqc_signature`` and ``sign_bytes_version`` so the contract can be
        asserted/audited.
    :raises SignBytesVersionError: Legacy chain and no ``sign_bytes_version``.
    :raises qorsdk.svm_window.SvmLaneDisabledError: SVM writes on a network
        whose SVM lane is off (mainnet, chain v3.2.9).
    """
    assert_svm_writes_allowed_in(messages, chain_id)
    version = pick_build_sign_bytes_version(chain_id, sign_bytes_version)
    encoded_messages = [_encode_message(m) for m in messages]

    # 1. B0 - body WITHOUT the PQC extension.
    base_body = TxBody(
        messages=encoded_messages, memo=memo, timeout_height=int(timeout_height)
    )
    b0 = base_body.SerializeToString()

    # 2. A - single-signer AuthInfo (SIGN_MODE_DIRECT).
    auth_info_bytes = _build_auth_info_bytes(account.public_key, sequence, fee)

    # 3. PQC sign-bytes (per-network form) + ML-DSA-87 signature over B0 + A
    #    (NOT the final body).
    pqc_signed_message = hybrid_sign_bytes(version, chain_id, b0, auth_info_bytes)
    pqc_signature = pqc_sign(pqc_keypair.secret_key, pqc_signed_message)

    # 4. Build the PQC extension Any and attach it to the FINAL body as a
    #    CRITICAL extension option. The Any.value is the PROTOBUF encoding of the
    #    PQCHybridSignature message (starts with 0x08; pqc_public_key omitted
    #    unless requested). The chain protobuf-decodes this - a JSON value (0x7b)
    #    is rejected at CheckTx.
    ext_value = encode_hybrid_signature_extension(
        ALGORITHM_DILITHIUM5,
        pqc_signature,
        pqc_keypair.public_key if include_pqc_public_key else None,
    )
    ext_any = ProtoAny(type_url=HYBRID_SIG_TYPE_URL, value=ext_value)
    final_body = TxBody(
        messages=encoded_messages,
        memo=memo,
        timeout_height=int(timeout_height),
        extension_options=[ext_any],
    )
    body_bytes_final = final_body.SerializeToString()

    # 5. Classical SIGN_MODE_DIRECT signature over the FINAL body + A.
    sign_doc = SignDoc(
        body_bytes=body_bytes_final,
        auth_info_bytes=auth_info_bytes,
        chain_id=chain_id,
        account_number=int(account_number),
    )
    classical_sig = _sign_direct(account.private_key, sign_doc)

    # 6. Assemble TxRaw.
    tx_raw = TxRaw(
        body_bytes=body_bytes_final,
        auth_info_bytes=auth_info_bytes,
        signatures=[classical_sig],
    )
    return BuiltTx(
        tx_raw=tx_raw,
        tx_raw_bytes=tx_raw.SerializeToString(),
        auth_info_bytes=auth_info_bytes,
        pqc_signed_message=pqc_signed_message,
        pqc_signature=pqc_signature,
        sign_bytes_version=version,
    )


class BroadcastRefusedError(QoreTxError, httpx.HTTPStatusError):
    """A broadcast answered with an HTTP error whose text names a chain
    refusal (``codespace: <name> code: <n>``, ``Query failed with (<n>)``, or a
    registered description). Both a :class:`~qorsdk.errors.QoreTxError`
    (``codespace`` / ``code`` / ``kind`` / ``raw_log``) and the original
    ``httpx.HTTPStatusError``, so existing handlers still catch it."""

    def __init__(self, decoded: DecodedTxError, err: httpx.HTTPStatusError) -> None:
        Exception.__init__(self, f"broadcast refused: {decoded.message}")
        self.code = decoded.code
        self.codespace = decoded.codespace
        self.kind = decoded.kind
        self.raw_log = decoded.raw_log
        self.tx_hash = None
        self.request = err.request
        self.response = err.response


def _http_refusal(err: httpx.HTTPStatusError) -> BroadcastRefusedError | None:
    resp = err.response
    texts = []
    try:
        body = resp.json()
        if isinstance(body, dict) and isinstance(body.get("message"), str):
            texts.append(body["message"])
    except ValueError:
        pass
    texts.append(resp.text)
    for text in texts:
        decoded = decode_refusal_text(text)
        if decoded is not None:
            return BroadcastRefusedError(decoded, err)
    return None


def broadcast(
    rest_url: str,
    tx_bytes: bytes,
    *,
    mode: BroadcastMode = "sync",
    timeout: float = 30.0,
    client: httpx.Client | None = None,
    skip_feature_check: bool = False,
    raise_on_refusal: bool = False,
) -> TypingAny:
    """Broadcast signed ``TxRaw`` bytes via the REST ``/cosmos/tx/v1beta1/txs``.

    POSTs ``{"tx_bytes": <base64>, "mode": "BROADCAST_MODE_*"}`` and returns the
    decoded JSON response. Broadcasting requires a live node; unit tests mock
    this POST.

    Before sending, a ``MsgCrossVMCall`` that sets ``async_gas_limit`` (field
    8) or ``async_max_factor`` (field 9) is checked against the node's protocol
    feature switches (chain v3.2.8, see :mod:`qorsdk.crossvm_features`): a node
    that has not switched them on would refuse the tx with an unclear parse
    error. Transactions without those fields cause no extra request.

    :param mode: ``sync`` (after CheckTx), ``async`` (fire-and-forget), or
        ``block`` (wait for inclusion).
    :param skip_feature_check: Do not run the v3.2.8 cross-VM field check.
    :param raise_on_refusal: Raise the decoded :class:`~qorsdk.errors.QoreTxError`
        when the answer carries a CheckTx refusal (a non-zero code other than
        ``sdk`` 19, see :func:`~qorsdk.errors.raise_if_check_tx_refused`)
        instead of returning it.
    :raises BroadcastRefusedError: On a non-2xx response whose text names a
        chain refusal (a subclass of ``httpx.HTTPStatusError``).
    :raises httpx.HTTPStatusError: On any other non-2xx response.
    :raises qorsdk.crossvm_features.CrossVmAsyncFieldsUnsupportedError: See above.
    :raises qorsdk.crossvm_features.CrossVmFeatureQueryError: The node could
        not be asked for its protocol features.
    """
    require_crossvm_async_fields_supported_in_tx(
        tx_bytes, rest_url, skip_feature_check=skip_feature_check, client=client
    )
    proto_mode = _BROADCAST_MODE_MAP[mode]
    payload = {
        "tx_bytes": base64.b64encode(tx_bytes).decode("ascii"),
        "mode": proto_mode,
    }
    url = f"{rest_url.rstrip('/')}/cosmos/tx/v1beta1/txs"
    owns_client = client is None
    http = client or httpx.Client(timeout=timeout)
    try:
        resp = http.post(url, json=payload)
        try:
            resp.raise_for_status()
        except httpx.HTTPStatusError as err:
            refused = _http_refusal(err)
            if refused is not None:
                raise refused from err
            raise
        answer = resp.json()
        if raise_on_refusal:
            raise_if_check_tx_refused(answer)
        return answer
    finally:
        if owns_client:
            http.close()


def hybrid_sign_and_broadcast(
    build: Callable[[SignBytesVersion], BuiltTx],
    *,
    chain_id: str,
    rest_url: str,
    sign_bytes_version: str = "auto",
    mode: BroadcastMode = "sync",
    client: httpx.Client | None = None,
    resolver: SignBytesResolver | None = None,
    skip_feature_check: bool = False,
    raise_on_refusal: bool = False,
) -> TypingAny:
    """Resolve the sign-bytes form, build via ``build(version)``, and broadcast.

    ``build`` receives the resolved ``"v1"`` / ``"v2"`` and returns a
    :class:`BuiltTx` (e.g. a closure over :func:`build_hybrid_tx` or
    :func:`~qorsdk.sign_eth.sign_hybrid_eth`).

    With ``sign_bytes_version="auto"`` (default) the form is read from the node
    (cached briefly). If the broadcast is then refused because the hybrid PQC
    signature failed (``pqc`` code 21), the resolver is force-refreshed, the tx is
    rebuilt and re-signed ONCE with the fresh answer and broadcast ONCE more;
    any error after that is surfaced. An explicit ``"v1"`` / ``"v2"`` never
    touches the network for resolution and is never retried.

    Each signed tx goes through :func:`broadcast`, so the v3.2.8 cross-VM
    field check applies (``skip_feature_check`` is passed on).

    With ``raise_on_refusal=True`` a CheckTx refusal of the final attempt is
    raised as the decoded :class:`~qorsdk.errors.QoreTxError` instead of
    returned.

    :returns: The decoded broadcast response of the final attempt.
    :raises SignBytesVersionError: If ``"auto"`` cannot be resolved.
    """
    res = resolver or default_sign_bytes_resolver
    version = res.resolve(
        chain_id, rest_url=rest_url, sign_bytes_version=sign_bytes_version, client=client
    )
    auto = sign_bytes_version == "auto"
    try:
        response = broadcast(
            rest_url,
            build(version).tx_raw_bytes,
            mode=mode,
            client=client,
            skip_feature_check=skip_feature_check,
        )
    except httpx.HTTPStatusError as err:
        if not (auto and is_hybrid_signature_rejection(err)):
            raise
    else:
        if not (auto and is_hybrid_signature_rejection(response)):
            if raise_on_refusal:
                raise_if_check_tx_refused(response)
            return response
    version = res.resolve(
        chain_id,
        rest_url=rest_url,
        sign_bytes_version="auto",
        force_refresh=True,
        client=client,
    )
    final = broadcast(
        rest_url,
        build(version).tx_raw_bytes,
        mode=mode,
        client=client,
        skip_feature_check=skip_feature_check,
    )
    if raise_on_refusal:
        raise_if_check_tx_refused(final)
    return final
