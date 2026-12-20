"""Several hybrid signers in one transaction.

From chain v3.3.0 a transaction carries at most one post-quantum hybrid
signature extension, so all its post-quantum signers must share ONE key. Two
different accounts that each sign with their own post-quantum key cannot sign
one transaction together: the builders here refuse that with
:class:`PqcSingleHybridExtensionError` (``kind``
``"pqc_single_hybrid_extension"``). Send one transaction per post-quantum
signer, or use a post-quantum multisig account for joint control. The rules
below for several distinct keys describe networks before v3.3.0 and are kept
for reference.

A network with the multi-signer support switched on (protocol feature
``pqc-hybrid-multi-signer``) accepts a transaction whose signers hold
DIFFERENT registered ML-DSA-87 keys. Such a transaction carries one
``PQCHybridSignature`` extension per distinct key:

* the extensions follow the order in which each key is first seen among the
  signers (the transaction's signer order: the messages' signers,
  deduplicated);
* every extension signs the SAME bytes, the hybrid sign-bytes the single
  signer path computes (:func:`qorsdk.signbytes.hybrid_sign_bytes`, in the
  form the network verifies) over the body with every hybrid extension removed
  and the full ``AuthInfo`` (all signer infos and the fee);
* with two or more extensions, no extension carries a public key;
* signers that share a key share one extension;
* each classical SIGN_MODE_DIRECT signature (one per signer, with its own
  account number and sequence) covers the final body WITH all the extensions.

With one distinct key the result is exactly today's single-signer hybrid
transaction. A signer with no post-quantum key takes no extension; a network
in the required hybrid mode refuses it, so the builders refuse such a signer
unless the caller passes ``allow_keyless_signers=True`` for a network in the
optional mode.

Two ways to use it:

* :func:`build_multi_signer_hybrid_tx` when every key is local: it returns the
  signed ``TxRaw`` bytes.
* Distributed signing: :func:`multi_signer_hybrid_sign_bytes` computes the
  bytes to sign and the ordered distinct keys, each key holder signs them with
  :func:`qorsdk.pqc.pqc_sign`, :func:`attach_multi_signer_hybrid_signatures`
  checks the signatures and returns the final body, and then every signer signs
  it classically (:func:`sign_direct`).

Before signing, :func:`build_multi_signer_hybrid_tx` compares each signer's key
with the key the network has registered for it whenever ``rest_url`` is given
(opt out with ``check_registered_keys=False``). The distributed flow runs the
same check with :func:`check_multi_signer_registered_keys`.
"""

from __future__ import annotations

import base64
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any as TypingAny
from urllib.parse import quote

from cosmpy.protos.cosmos.tx.signing.v1beta1.signing_pb2 import SignMode
from cosmpy.protos.cosmos.tx.v1beta1.tx_pb2 import (
    AuthInfo,
    ModeInfo,
    SignDoc,
    SignerInfo,
    TxBody,
    TxRaw,
)
from google.protobuf.any_pb2 import Any as ProtoAny

from .accounts import Secp256k1Account
from .errors import PQC_SINGLE_HYBRID_EXTENSION_KIND, PQC_SINGLE_HYBRID_EXTENSION_MESSAGE
from .pqc import (
    ALGORITHM_DILITHIUM5,
    HYBRID_SIG_TYPE_URL,
    ML_DSA_87_PUBLIC_KEY_LENGTH,
    PqcKeypair,
    encode_hybrid_signature_extension,
    is_degenerate_pqc_public_key,
    pqc_sign,
    pqc_verify,
)
from .rest import RestClient
from .signbytes import SignBytesVersion, hybrid_sign_bytes, pick_build_sign_bytes_version
from .svm_window import assert_svm_writes_allowed_in
from .tx import FeeDict, _encode_message, _encode_pubkey_any, _fee_to_proto, _sign_direct

#: The protocol feature switch a network needs for several post-quantum keys.
PQC_HYBRID_MULTI_SIGNER_FEATURE = "pqc-hybrid-multi-signer"


class MultiSignerHybridError(ValueError):
    """A multi-signer hybrid transaction the network would refuse."""


class PqcSingleHybridExtensionError(MultiSignerHybridError):
    """The signers carry two or more distinct post-quantum keys.

    From chain v3.3.0 a transaction carries at most one post-quantum hybrid
    signature extension. Nothing was signed.
    """

    #: A short stable identifier, like :attr:`qorsdk.errors.QoreTxError.kind`.
    kind = PQC_SINGLE_HYBRID_EXTENSION_KIND

    def __init__(self, distinct_keys: int) -> None:
        super().__init__(PQC_SINGLE_HYBRID_EXTENSION_MESSAGE)
        #: How many distinct post-quantum keys the signers carry.
        self.distinct_keys = distinct_keys


def _require_single_key(count: int) -> None:
    if count > 1:
        raise PqcSingleHybridExtensionError(count)


@dataclass(frozen=True)
class HybridSigner:
    """One signer of a multi-signer hybrid transaction, with local keys.

    ``pqc_keypair`` is ``None`` for a signer with no post-quantum key (see
    ``allow_keyless_signers``).
    """

    account: Secp256k1Account
    account_number: int
    sequence: int
    pqc_keypair: PqcKeypair | None = None


@dataclass(frozen=True)
class MultiSignerHybridSignRequest:
    """What every key holder signs, from :func:`multi_signer_hybrid_sign_bytes`."""

    #: The hybrid sign-bytes every post-quantum key signs (the same for all).
    sign_bytes: bytes
    #: The form of :attr:`sign_bytes` (``"v1"`` / ``"v2"``).
    sign_bytes_version: SignBytesVersion
    #: The body with every hybrid extension removed (``B0``).
    body_without_pqc_ext: bytes
    #: The full ``AuthInfo`` bytes (all signer infos and the fee).
    auth_info_bytes: bytes
    #: The distinct post-quantum public keys, in first-seen signer order: one
    #: signature is expected per key, in this order.
    pqc_public_keys: tuple[bytes, ...]
    #: For each signer (in signer order), the index of its key in
    #: :attr:`pqc_public_keys`, or ``None`` for a keyless signer.
    signer_key_index: tuple[int | None, ...]


@dataclass(frozen=True)
class MultiSignerBuiltTx:
    """A signed multi-signer hybrid transaction and the bytes behind it."""

    tx_raw: TxRaw
    #: Encoded ``TxRaw`` bytes, ready to broadcast.
    tx_raw_bytes: bytes
    #: The final body bytes (with every hybrid extension).
    body_bytes: bytes
    #: The ``AuthInfo`` bytes.
    auth_info_bytes: bytes
    #: The bytes every post-quantum signature covers.
    pqc_signed_message: bytes
    #: One ML-DSA-87 signature per distinct key, in extension order.
    pqc_signatures: tuple[bytes, ...]
    #: The distinct post-quantum public keys, in extension order.
    pqc_public_keys: tuple[bytes, ...]
    #: The hybrid sign-bytes form used.
    sign_bytes_version: SignBytesVersion


def build_multi_signer_auth_info(
    signers: Sequence[tuple[bytes, int]], fee: FeeDict
) -> bytes:
    """The ``AuthInfo`` bytes for several SIGN_MODE_DIRECT signers.

    :param signers: ``(compressed secp256k1 public key, sequence)`` per signer,
        in the transaction's signer order.
    :raises MultiSignerHybridError: No signer, or the same key twice.
    """
    if not signers:
        raise MultiSignerHybridError("a transaction needs at least one signer")
    seen: set[bytes] = set()
    infos = []
    for pub, sequence in signers:
        if bytes(pub) in seen:
            raise MultiSignerHybridError(
                "the same classical key appears twice; list each signer once, in signer order"
            )
        seen.add(bytes(pub))
        infos.append(
            SignerInfo(
                public_key=_encode_pubkey_any(bytes(pub)),
                mode_info=ModeInfo(single=ModeInfo.Single(mode=SignMode.SIGN_MODE_DIRECT)),
                sequence=int(sequence),
            )
        )
    serialized: bytes = AuthInfo(signer_infos=infos, fee=_fee_to_proto(fee)).SerializeToString()
    return serialized


def _strip_hybrid_extensions(body_bytes: bytes) -> TxBody:
    body = TxBody()
    body.ParseFromString(bytes(body_bytes))
    keep = [o for o in body.extension_options if o.type_url != HYBRID_SIG_TYPE_URL]
    del body.extension_options[:]
    body.extension_options.extend(keep)
    return body


def _check_pqc_public_key(public_key: bytes, signer: int) -> None:
    if len(public_key) != ML_DSA_87_PUBLIC_KEY_LENGTH:
        raise MultiSignerHybridError(
            f"signer {signer}: an ML-DSA-87 public key is {ML_DSA_87_PUBLIC_KEY_LENGTH} "
            f"bytes, got {len(public_key)}"
        )
    if is_degenerate_pqc_public_key(public_key):
        raise MultiSignerHybridError(
            f"signer {signer}: the key's t1 part is all zero, so anyone can forge its signatures"
        )


def multi_signer_hybrid_sign_bytes(
    *,
    body_bytes: bytes,
    auth_info_bytes: bytes,
    chain_id: str,
    signer_pqc_public_keys: Sequence[bytes | None],
    sign_bytes_version: SignBytesVersion | None = None,
    allow_keyless_signers: bool = False,
) -> MultiSignerHybridSignRequest:
    """Step one of distributed signing: what each post-quantum key signs.

    :param body_bytes: The unsigned ``TxBody`` (any hybrid extension in it is
        ignored, as the network does).
    :param auth_info_bytes: The full ``AuthInfo`` (see
        :func:`build_multi_signer_auth_info`).
    :param signer_pqc_public_keys: Each signer's registered ML-DSA-87 public
        key, in the transaction's signer order (``None`` for a keyless signer).
    :param sign_bytes_version: The form the network verifies; see
        :func:`qorsdk.signbytes.pick_build_sign_bytes_version`.
    :param allow_keyless_signers: Accept a signer with no post-quantum key. Only
        a network in the optional hybrid mode accepts that.
    :raises MultiSignerHybridError: No signer, no key at all, a keyless signer
        without ``allow_keyless_signers``, or a key the network refuses.
    :raises PqcSingleHybridExtensionError: Two or more distinct post-quantum
        keys (chain v3.3.0 takes one hybrid signature extension per transaction).
    """
    if not signer_pqc_public_keys:
        raise MultiSignerHybridError("a transaction needs at least one signer")
    version = pick_build_sign_bytes_version(chain_id, sign_bytes_version)
    keys: list[bytes] = []
    index: list[int | None] = []
    for i, key in enumerate(signer_pqc_public_keys):
        if key is None:
            if not allow_keyless_signers:
                raise MultiSignerHybridError(
                    f"signer {i} has no post-quantum key; a network in the required hybrid "
                    "mode refuses the transaction. Register its key first, or pass "
                    "allow_keyless_signers=True for a network in the optional mode"
                )
            index.append(None)
            continue
        key = bytes(key)
        if key not in keys:
            _check_pqc_public_key(key, i)
            keys.append(key)
        index.append(keys.index(key))
    if not keys:
        raise MultiSignerHybridError(
            "no signer holds a post-quantum key; build a classical transaction instead"
        )
    _require_single_key(len(keys))
    b0 = _strip_hybrid_extensions(body_bytes).SerializeToString()
    return MultiSignerHybridSignRequest(
        sign_bytes=hybrid_sign_bytes(version, chain_id, b0, bytes(auth_info_bytes)),
        sign_bytes_version=version,
        body_without_pqc_ext=b0,
        auth_info_bytes=bytes(auth_info_bytes),
        pqc_public_keys=tuple(keys),
        signer_key_index=tuple(index),
    )


def attach_multi_signer_hybrid_signatures(
    request: MultiSignerHybridSignRequest, signatures: Sequence[bytes]
) -> bytes:
    """Step two of distributed signing: the final body with every extension.

    ``signatures`` holds one ML-DSA-87 signature per key of
    :attr:`MultiSignerHybridSignRequest.pqc_public_keys`, in that order. Each
    must verify against its key over
    :attr:`MultiSignerHybridSignRequest.sign_bytes`. No extension carries a
    public key. Every signer then signs the returned body classically
    (:func:`sign_direct`).

    :raises MultiSignerHybridError: A missing or extra signature, or one that
        does not verify against its key (which also catches a swapped order or
        the same signature twice).
    """
    keys = request.pqc_public_keys
    _require_single_key(len(keys))
    if len(signatures) != len(keys):
        raise MultiSignerHybridError(
            f"expected {len(keys)} post-quantum signature(s), one per distinct key in "
            f"first-seen signer order, got {len(signatures)}"
        )
    exts = []
    for i, (key, sig) in enumerate(zip(keys, signatures, strict=True)):
        if not pqc_verify(key, request.sign_bytes, bytes(sig)):
            raise MultiSignerHybridError(
                f"post-quantum signature {i} does not verify against key {i} over the "
                "transaction's hybrid sign-bytes (wrong key, wrong order, or other bytes)"
            )
        exts.append(
            ProtoAny(
                type_url=HYBRID_SIG_TYPE_URL,
                value=encode_hybrid_signature_extension(ALGORITHM_DILITHIUM5, bytes(sig)),
            )
        )
    body = TxBody()
    body.ParseFromString(request.body_without_pqc_ext)
    body.extension_options.extend(exts)
    serialized: bytes = body.SerializeToString()
    return serialized


@dataclass(frozen=True)
class MultiSignerRegisteredKey:
    """One signer of :func:`check_multi_signer_registered_keys`."""

    #: The signer's ``qor1...`` address.
    address: str
    #: The ML-DSA-87 public key the signer will sign with, or ``None``.
    pqc_public_key: bytes | None = None


def _fetch_registered_pqc_key(rest: RestClient, address: str) -> bytes | None:
    """The key registered for ``address``, ``None`` when it has none.

    An answer that cannot be read is retried once, then raised; it is never
    read as "no key".
    """
    path = f"/qorechain/pqc/v1/account/{quote(address, safe='')}"
    last: Exception | None = None
    for _attempt in range(2):
        try:
            body = rest.get(path)
            if not isinstance(body, dict) or not isinstance(body.get("found"), bool):
                raise ValueError('no "found" field in the answer')
            if not body["found"]:
                return None
            acct = body.get("account")
            public_key = acct.get("public_key") if isinstance(acct, dict) else None
            if not isinstance(public_key, str) or not public_key:
                raise ValueError("the answer carries no public key")
            return base64.b64decode(public_key, validate=True)
        except Exception as exc:  # noqa: BLE001 - any failure means "unknown"
            last = exc
    raise RuntimeError(
        f"cannot read the registered post-quantum key of {address}: {last}"
    ) from last


def check_multi_signer_registered_keys(
    rest_url: str, signers: Sequence[MultiSignerRegisteredKey]
) -> None:
    """Compare each signer's post-quantum key with the key the network has
    registered for its address (``GET {rest_url}/qorechain/pqc/v1/account/{address}``).

    Run it before signing: the network refuses a transaction whose hybrid
    signatures do not come from the registered keys.

    :raises MultiSignerHybridError: Naming the signer's address, when its key
        differs from the registered one, when it supplies a key but has none
        registered, or when it supplies no key but has one registered.
    :raises RuntimeError: When a registration cannot be read.
    """
    with RestClient(rest_url.rstrip("/")) as rest:
        for s in signers:
            registered = _fetch_registered_pqc_key(rest, s.address)
            supplied = bytes(s.pqc_public_key) if s.pqc_public_key else None
            if supplied is not None and registered is None:
                raise MultiSignerHybridError(
                    f"signer {s.address} has no registered post-quantum key: "
                    "register it first, or sign without one"
                )
            if supplied is None and registered is not None:
                raise MultiSignerHybridError(
                    f"signer {s.address} has a registered post-quantum key but none was "
                    "supplied: the network expects its signature"
                )
            if supplied is not None and supplied != registered:
                raise MultiSignerHybridError(
                    f"signer {s.address}'s post-quantum key differs from the key "
                    "registered on the network"
                )


def sign_direct(
    private_key: bytes,
    *,
    body_bytes: bytes,
    auth_info_bytes: bytes,
    chain_id: str,
    account_number: int,
) -> bytes:
    """One signer's classical SIGN_MODE_DIRECT signature over the final body."""
    return _sign_direct(
        private_key,
        SignDoc(
            body_bytes=bytes(body_bytes),
            auth_info_bytes=bytes(auth_info_bytes),
            chain_id=chain_id,
            account_number=int(account_number),
        ),
    )


def build_multi_signer_hybrid_tx(
    *,
    signers: Sequence[HybridSigner],
    messages: list[TypingAny],
    fee: FeeDict,
    chain_id: str,
    memo: str = "",
    timeout_height: int = 0,
    sign_bytes_version: SignBytesVersion | None = None,
    allow_keyless_signers: bool = False,
    rest_url: str | None = None,
    check_registered_keys: bool | None = None,
) -> MultiSignerBuiltTx:
    """Build and sign a hybrid transaction for several local signers.

    ``signers`` must be in the transaction's signer order (the messages'
    signers, deduplicated); the network assigns the extensions by that order.
    With one distinct post-quantum key the result is byte for byte what
    :func:`qorsdk.tx.build_hybrid_tx` builds. The network must have the
    multi-signer support switched on (:data:`PQC_HYBRID_MULTI_SIGNER_FEATURE`)
    for two or more distinct keys.

    With ``rest_url``, each signer's key is first compared with the key
    registered for its address (:func:`check_multi_signer_registered_keys`);
    ``check_registered_keys=False`` skips it. The check needs ``rest_url``.

    :raises MultiSignerHybridError: See :func:`multi_signer_hybrid_sign_bytes`;
        also a keypair whose secret does not match its public key, and a key
        that is not the signer's registered key.
    :raises RuntimeError: When a registration cannot be read.
    :raises SignBytesVersionError: Legacy chain and no ``sign_bytes_version``.
    """
    if not messages:
        raise ValueError("build_multi_signer_hybrid_tx requires at least one message")
    if not signers:
        raise MultiSignerHybridError("a transaction needs at least one signer")
    assert_svm_writes_allowed_in(messages, chain_id)
    body_bytes = TxBody(
        messages=[_encode_message(m) for m in messages],
        memo=memo,
        timeout_height=int(timeout_height),
    ).SerializeToString()
    auth_info_bytes = build_multi_signer_auth_info(
        [(s.account.public_key, s.sequence) for s in signers], fee
    )
    request = multi_signer_hybrid_sign_bytes(
        body_bytes=body_bytes,
        auth_info_bytes=auth_info_bytes,
        chain_id=chain_id,
        signer_pqc_public_keys=[
            s.pqc_keypair.public_key if s.pqc_keypair is not None else None for s in signers
        ],
        sign_bytes_version=sign_bytes_version,
        allow_keyless_signers=allow_keyless_signers,
    )
    if check_registered_keys is None:
        check_registered_keys = rest_url is not None
    if check_registered_keys:
        if rest_url is None:
            raise ValueError("check_registered_keys needs rest_url, the network's REST URL")
        check_multi_signer_registered_keys(
            rest_url,
            [
                MultiSignerRegisteredKey(
                    s.account.address,
                    s.pqc_keypair.public_key if s.pqc_keypair is not None else None,
                )
                for s in signers
            ],
        )
    secrets: dict[bytes, bytes] = {}
    for s in signers:
        if s.pqc_keypair is not None:
            secrets.setdefault(bytes(s.pqc_keypair.public_key), s.pqc_keypair.secret_key)
    pqc_signatures = tuple(
        pqc_sign(secrets[key], request.sign_bytes) for key in request.pqc_public_keys
    )
    final_body = attach_multi_signer_hybrid_signatures(request, pqc_signatures)
    classical = [
        sign_direct(
            s.account.private_key,
            body_bytes=final_body,
            auth_info_bytes=auth_info_bytes,
            chain_id=chain_id,
            account_number=s.account_number,
        )
        for s in signers
    ]
    tx_raw = TxRaw(body_bytes=final_body, auth_info_bytes=auth_info_bytes, signatures=classical)
    return MultiSignerBuiltTx(
        tx_raw=tx_raw,
        tx_raw_bytes=tx_raw.SerializeToString(),
        body_bytes=final_body,
        auth_info_bytes=auth_info_bytes,
        pqc_signed_message=request.sign_bytes,
        pqc_signatures=pqc_signatures,
        pqc_public_keys=request.pqc_public_keys,
        sign_bytes_version=request.sign_bytes_version,
    )


__all__ = [
    "PQC_HYBRID_MULTI_SIGNER_FEATURE",
    "MultiSignerHybridError",
    "PqcSingleHybridExtensionError",
    "HybridSigner",
    "MultiSignerHybridSignRequest",
    "MultiSignerBuiltTx",
    "build_multi_signer_auth_info",
    "multi_signer_hybrid_sign_bytes",
    "attach_multi_signer_hybrid_signatures",
    "MultiSignerRegisteredKey",
    "check_multi_signer_registered_keys",
    "sign_direct",
    "build_multi_signer_hybrid_tx",
]
