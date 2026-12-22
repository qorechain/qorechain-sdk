"""Post-quantum (PQC) signing for QoreChain, using ML-DSA-87 (Dilithium-5,
NIST FIPS 204) for digital signatures.

QoreChain treats PQC as a first-class signature scheme via a hybrid
architecture: a transaction carries the usual classical (secp256k1 / ed25519)
signature PLUS an ML-DSA-87 signature attached as a ``PQCHybridSignature`` TX
extension. The chain's ante handler verifies both, so PQC-registered wallets stay
compatible with classical verification.

This module provides the signing PRIMITIVES (keygen / sign / verify) and a
builder for the on-chain hybrid-signature extension object. Crypto is delegated
to the audited, pure-Python ``dilithium-py`` (``ML_DSA_87``); no primitives are
reimplemented here.

Key and signature SIZES, however, are enforced here rather than left to the
library: :func:`pqc_sign` and :func:`pqc_verify` require the exact FIPS 204
lengths, so this SDK cannot disagree with QoreChain's other official bindings
about whether an over-long or truncated signature is acceptable.
"""

from __future__ import annotations

import base64
from dataclasses import dataclass
from typing import TypedDict

from dilithium_py.ml_dsa import ML_DSA_87

from .key_structure import ALGORITHM_ML_DSA_87, has_weak_key_structure
from .proto.qorechain.pqc.v1.hybrid_pb2 import PQCHybridSignature

#: ML-DSA-87 public-key length, in bytes (FIPS 204 / core: 2592).
ML_DSA_87_PUBLIC_KEY_LENGTH = 2592
#: ML-DSA-87 secret-key length, in bytes (FIPS 204 / core: 4896).
ML_DSA_87_SECRET_KEY_LENGTH = 4896
#: ML-DSA-87 signature length, in bytes (FIPS 204 / core: 4627).
ML_DSA_87_SIGNATURE_LENGTH = 4627

# PQC algorithm identifiers, mirroring the chain's x/pqc framework.
#: Unset / invalid algorithm.
ALGORITHM_UNSPECIFIED = 0
#: Dilithium-5 = ML-DSA-87, NIST FIPS 204 signatures.
ALGORITHM_DILITHIUM5 = 1
#: ML-KEM-1024, NIST FIPS 203 key encapsulation.
ALGORITHM_MLKEM1024 = 2

#: The TX-extension type URL for the on-chain ``PQCHybridSignature`` message.
HYBRID_SIG_TYPE_URL = "/qorechain.pqc.v1.PQCHybridSignature"


def algorithm_name(algorithm_id: int) -> str:
    """Human-readable name for an algorithm ID (matches core ``String()``)."""
    return {
        ALGORITHM_UNSPECIFIED: "unspecified",
        ALGORITHM_DILITHIUM5: "dilithium5",
        ALGORITHM_MLKEM1024: "mlkem1024",
    }.get(algorithm_id, f"algorithm_{algorithm_id}")


def is_signature_algorithm(algorithm_id: int) -> bool:
    """True if the algorithm is a digital-signature scheme."""
    return algorithm_id == ALGORITHM_DILITHIUM5


@dataclass(frozen=True)
class PqcKeypair:
    """An ML-DSA-87 (Dilithium-5) keypair. Treat ``secret_key`` as a secret."""

    public_key: bytes
    secret_key: bytes


def generate_pqc_keypair() -> PqcKeypair:
    """Generate an ML-DSA-87 (Dilithium-5) keypair."""
    public_key, secret_key = ML_DSA_87.keygen()
    return PqcKeypair(public_key=bytes(public_key), secret_key=bytes(secret_key))


def pqc_sign(secret_key: bytes, message: bytes, *, hedged: bool = False) -> bytes:
    """Sign a message with an ML-DSA-87 (Dilithium-5) secret key.

    DETERMINISTIC (FIPS-204 §3.4, ``rnd`` = 32 zero bytes) by default: the same
    ``(secret_key, message)`` always yields the same signature, reproducible
    against the shared test vectors. Pass ``hedged=True`` for randomized
    (hedged) signing; the chain verifies any valid FIPS-204 ML-DSA-87
    signature, hedged or deterministic, so both are accepted on-chain.

    ``secret_key`` must be EXACTLY :data:`ML_DSA_87_SECRET_KEY_LENGTH` bytes
    (see :func:`pqc_verify` for why the SDK checks sizes itself).

    :raises ValueError: If ``secret_key`` is not exactly the ML-DSA-87 length.
    """
    if len(secret_key) != ML_DSA_87_SECRET_KEY_LENGTH:
        raise ValueError(
            f"ML-DSA-87 secret key must be exactly {ML_DSA_87_SECRET_KEY_LENGTH} bytes, "
            f"got {len(secret_key)}"
        )
    return bytes(ML_DSA_87.sign(secret_key, message, deterministic=not hedged))


_ML_DSA_87_RHO_LENGTH = 32


def is_degenerate_pqc_public_key(public_key: bytes) -> bool:
    """True for an ML-DSA-87 public key nobody needs a secret for: right length,
    every byte after ``rho`` (the ``t1`` part) zero. Keys of another length are
    not judged.

    This is the one place the SDK decides which keys are too weak to trust:
    :func:`pqc_verify` returns ``False`` for them and the registration, rotation
    and migration builders refuse them.
    """
    if len(public_key) != ML_DSA_87_PUBLIC_KEY_LENGTH:
        return False
    return not any(public_key[_ML_DSA_87_RHO_LENGTH:])


def pqc_verify(public_key: bytes, message: bytes, signature: bytes) -> bool:
    """Verify an ML-DSA-87 (Dilithium-5) signature over a message.

    STRICT about sizes: the public key must be exactly
    :data:`ML_DSA_87_PUBLIC_KEY_LENGTH` bytes and the signature exactly
    :data:`ML_DSA_87_SIGNATURE_LENGTH` bytes. Anything else - a truncated
    signature, or one carrying extra trailing bytes - returns ``False`` without
    reaching the underlying library.

    The SDK enforces this itself rather than trusting the library, because the
    ML-DSA implementations behind QoreChain's official bindings do NOT agree on
    it: at least one accepts a signature with an extra trailing byte as valid
    while others reject it. A signature that one binding accepts and another
    refuses is a consensus hazard and a malleability surface (the same signature
    re-encoded N ways), so every binding pins the exact FIPS 204 sizes.

    A degenerate key (see :func:`is_degenerate_pqc_public_key`), or one whose
    public vector is not the shape an honest key generation produces
    (:func:`qorsdk.key_structure.has_weak_key_structure`), returns ``False``:
    the chain refuses such keys.

    :returns: ``True`` only for an exactly-sized, valid signature.
    """
    if len(public_key) != ML_DSA_87_PUBLIC_KEY_LENGTH:
        return False
    if len(signature) != ML_DSA_87_SIGNATURE_LENGTH:
        return False
    if is_degenerate_pqc_public_key(public_key):
        return False
    if has_weak_key_structure(ALGORITHM_ML_DSA_87, public_key):
        return False
    return bool(ML_DSA_87.verify(public_key, message, signature))


class HybridSignatureExtension(TypedDict, total=False):
    """The on-chain ``PQCHybridSignature`` TX extension, as a plain dict.

    This is a convenience/inspection view of the extension's fields. It is NOT
    the on-wire encoding: the chain reads the extension as a PROTOBUF-encoded
    ``PQCHybridSignature`` message (see :func:`encode_hybrid_signature_extension`),
    not JSON. ``pqc_signature`` / ``pqc_public_key`` are standard padded base64
    strings here purely for readability; ``pqc_public_key`` is omitted entirely
    when no public key is supplied (``omitempty``).
    """

    algorithm_id: int
    pqc_signature: str
    pqc_public_key: str


def build_hybrid_signature_extension(
    algorithm_id: int,
    signature: bytes,
    public_key: bytes | None = None,
) -> HybridSignatureExtension:
    """Build the on-chain ``PQCHybridSignature`` extension object.

    Validation mirrors the core ``PQCHybridSignature.Validate()``: the algorithm
    must be a signature scheme, the signature must be non-empty, and for
    Dilithium-5 the signature/public-key lengths are enforced. ``pqc_public_key``
    is omitted when ``public_key`` is ``None``.

    :raises ValueError: On an invalid algorithm, empty signature, or wrong
        Dilithium-5 lengths.
    """
    if not is_signature_algorithm(algorithm_id):
        raise ValueError(
            f"algorithm {algorithm_name(algorithm_id)} is not a PQC signature algorithm"
        )
    if len(signature) == 0:
        raise ValueError("PQC signature cannot be empty")
    if algorithm_id == ALGORITHM_DILITHIUM5:
        if len(signature) != ML_DSA_87_SIGNATURE_LENGTH:
            raise ValueError(
                f"dilithium5 signature must be {ML_DSA_87_SIGNATURE_LENGTH} bytes, "
                f"got {len(signature)}"
            )
        if public_key is not None and len(public_key) != ML_DSA_87_PUBLIC_KEY_LENGTH:
            raise ValueError(
                f"dilithium5 public key must be {ML_DSA_87_PUBLIC_KEY_LENGTH} bytes, "
                f"got {len(public_key)}"
            )

    ext: HybridSignatureExtension = {
        "algorithm_id": algorithm_id,
        "pqc_signature": base64.b64encode(signature).decode("ascii"),
    }
    if public_key is not None:
        ext["pqc_public_key"] = base64.b64encode(public_key).decode("ascii")
    return ext


def encode_hybrid_signature_extension(
    algorithm_id: int,
    signature: bytes,
    public_key: bytes | None = None,
) -> bytes:
    """Protobuf-encode the on-chain ``PQCHybridSignature`` extension value.

    Returns the wire bytes that go in the ``Any.value`` of the ``TxBody``
    extension option (``type_url`` :data:`HYBRID_SIG_TYPE_URL`). This is the
    generated ``PQCHybridSignature`` codec's serialization (fields
    ``algorithm_id`` = 1, ``pqc_signature`` = 2, ``pqc_public_key`` = 3), so the
    result ALWAYS begins with byte ``0x08`` (field-1 varint tag) - never
    ``0x7b`` (``{``).

    The chain's ante handler extracts the extension by type URL and
    protobuf-decodes it. A prior release encoded this value as Go-JSON; the
    chain's tx decoder rejected every such tx at CheckTx because the leading
    ``0x7b`` was misread as protobuf field 15 ``start_group``. Verified live on
    testnet 2026-07-05: the JSON tx was rejected, the proto-encoded identical tx
    succeeded (code 0). This matches the TypeScript SDK's ``encodeHybridExtension``.

    Validation mirrors :func:`build_hybrid_signature_extension` (algorithm must be
    a signature scheme, signature non-empty, Dilithium-5 lengths enforced).
    ``pqc_public_key`` is left unset (empty proto field) when ``public_key`` is
    ``None``.

    :raises ValueError: On an invalid algorithm, empty signature, or wrong
        Dilithium-5 lengths.
    """
    # Reuse the shared validation (raises on invalid algorithm / lengths).
    build_hybrid_signature_extension(algorithm_id, signature, public_key)
    message = PQCHybridSignature(
        algorithm_id=algorithm_id,
        pqc_signature=signature,
        pqc_public_key=public_key if public_key is not None else b"",
    )
    serialized: bytes = message.SerializeToString()
    return serialized
