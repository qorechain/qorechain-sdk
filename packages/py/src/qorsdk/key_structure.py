"""Key structure rule (version 2): the shape of a public key an honest key
generation produces.

The chain refuses a post-quantum key whose public vector is not the shape an
honest key generation produces. The SDK applies the same rule before it
registers, rotates or migrates to a key, verifies against one, or registers a
KEM key, so the refusal happens locally with a clear message.

Version 1, per polynomial of 256 coefficients:

* ML-DSA (FIPS 204), ``pk = rho (32 bytes) || t1``, ``t1`` packed 10 bits per
  coefficient, little-endian, 4 coefficients per 5 bytes: at least 64
  coefficients in ``[64, 959]``;
* ML-KEM (FIPS 203), ``ek = t_hat (4 x 384 bytes) || rho``, ``t_hat`` packed
  12 bits per coefficient: at least 64 coefficients in ``[208, 3120]``.

Version 2 adds:

* ML-DSA-87 and ML-DSA-65: at least 64 ``t1`` coefficients per polynomial in
  ``[64, 447]`` or ``[576, 959]``;
* ML-DSA-87: the structure probe (:func:`structure_probe_signature_ml_dsa_87`) over
  :data:`KEY_STRUCTURE_PROBE_MESSAGE` must not verify;
* ML-KEM-1024: ``t = NTT^-1(t_hat)`` (FIPS 203 Algorithm 10) has at least 64
  coefficients per polynomial whose centred value (in ``(-q/2, q/2]``) is
  larger than 208 in absolute value.

An honest key fails it with probability below 1e-62, so key generation is not
affected. Only a key of the algorithm's exact size is judged; anything else is
refused elsewhere.
"""

from __future__ import annotations

import hashlib

from dilithium_py.ml_dsa import ML_DSA_87

#: Algorithm ids the rule judges (the chain's ``AlgorithmID``).
ALGORITHM_UNSPECIFIED = 0
ALGORITHM_ML_DSA_87 = 1
ALGORITHM_ML_KEM_1024 = 2
ALGORITHM_ML_DSA_65 = 3

#: The message the structure probe is tried on (pure ML-DSA, empty context).
KEY_STRUCTURE_PROBE_MESSAGE = b"qorechain pqc key structure probe v2"

#: The refusal text of the rule.
WEAK_KEY_STRUCTURE_MESSAGE = (
    "the key's public vector is not the shape an honest key generation produces"
)

_MIN_COEFFS = 64
_POLY_COEFFS = 256
_RHO = 32
_T1_POLY_BYTES = 320
_T_HAT_POLY_BYTES = 384
_MLKEM_Q = 3329
_MLKEM_POLYS = 4
_MLDSA87_PK = _RHO + 8 * _T1_POLY_BYTES  # 2592
_MLDSA65_PK = _RHO + 6 * _T1_POLY_BYTES  # 1952
_MLKEM1024_PK = _MLKEM_POLYS * _T_HAT_POLY_BYTES + 32  # 1568

# ML-DSA-87 signature layout (FIPS 204).
_MLDSA87_CTILDE = 64
_MLDSA87_Z_BYTES = 7 * 640
_MLDSA87_HINT_BYTES = 83
_MLDSA87_W1_BYTES = 8 * 128


def _t1_poly(b: bytes) -> list[int]:
    c: list[int] = []
    for i in range(0, _T1_POLY_BYTES, 5):
        b0, b1, b2, b3, b4 = b[i], b[i + 1], b[i + 2], b[i + 3], b[i + 4]
        c.append(b0 | (b1 & 0x03) << 8)
        c.append(b1 >> 2 | (b2 & 0x0F) << 6)
        c.append(b2 >> 4 | (b3 & 0x3F) << 4)
        c.append(b3 >> 6 | b4 << 2)
    return c


def _t_hat_poly(b: bytes) -> list[int]:
    c: list[int] = []
    for i in range(0, _T_HAT_POLY_BYTES, 3):
        c.append(b[i] | (b[i + 1] & 0x0F) << 8)
        c.append(b[i + 1] >> 4 | b[i + 2] << 4)
    return c


def _weak_ml_dsa_t1(t1: bytes, k: int, v2: bool) -> bool:
    for p in range(k):
        c = _t1_poly(t1[p * _T1_POLY_BYTES : (p + 1) * _T1_POLY_BYTES])
        if sum(1 for v in c if 64 <= v <= 959) < _MIN_COEFFS:
            return True
        if v2 and sum(1 for v in c if 64 <= v <= 447 or 576 <= v <= 959) < _MIN_COEFFS:
            return True
    return False


def _bitrev7(i: int) -> int:
    return int(f"{i:07b}"[::-1], 2)


_ZETAS = [pow(17, _bitrev7(i), _MLKEM_Q) for i in range(128)]


def _inv_ntt(f: list[int]) -> list[int]:
    """FIPS 203 Algorithm 10 on coefficients reduced mod q."""
    f = list(f)
    i = 127
    length = 2
    while length <= 128:
        for start in range(0, _POLY_COEFFS, 2 * length):
            zeta = _ZETAS[i]
            i -= 1
            for j in range(start, start + length):
                t = f[j]
                f[j] = (t + f[j + length]) % _MLKEM_Q
                f[j + length] = zeta * (f[j + length] - t) % _MLKEM_Q
        length <<= 1
    return [x * 3303 % _MLKEM_Q for x in f]


def _weak_ml_kem_t_hat(t_hat: bytes, v2: bool) -> bool:
    for p in range(_MLKEM_POLYS):
        c = _t_hat_poly(t_hat[p * _T_HAT_POLY_BYTES : (p + 1) * _T_HAT_POLY_BYTES])
        if sum(1 for v in c if 208 <= v <= 3120) < _MIN_COEFFS:
            return True
        if v2:
            t = _inv_ntt([v % _MLKEM_Q for v in c])
            big = 0
            for v in t:
                centred = v - _MLKEM_Q if v > _MLKEM_Q // 2 else v
                if abs(centred) > _MLKEM_Q // 16:
                    big += 1
            if big < _MIN_COEFFS:
                return True
    return False


def structure_probe_signature_ml_dsa_87(public_key: bytes, message: bytes) -> bytes:
    """The 4627-byte structure probe signature for ``public_key`` over
    ``message`` (pure ML-DSA, empty context): ``c~ = H(mu || w1Encode(0))``,
    ``z = 0``, ``h = 0``. It never verifies for an honestly generated key."""
    tr = hashlib.shake_256(public_key).digest(64)
    mu = hashlib.shake_256(tr + b"\x00\x00" + message).digest(64)
    c_tilde = hashlib.shake_256(mu + bytes(_MLDSA87_W1_BYTES)).digest(_MLDSA87_CTILDE)
    z = bytes([0x00, 0x00, 0x08, 0x00, 0x80]) * (_MLDSA87_Z_BYTES // 5)
    return c_tilde + z + bytes(_MLDSA87_HINT_BYTES)


def structure_probe_verifies_ml_dsa_87(public_key: bytes) -> bool:
    """Whether the structure probe verifies against ``public_key`` for
    :data:`KEY_STRUCTURE_PROBE_MESSAGE`, with a plain FIPS 204 verifier
    (``dilithium_py``, pure ML-DSA, empty context) that judges every key of the
    right size, the all-zero key included. It does not go through
    :func:`qorsdk.pqc_verify`, which refuses such keys before verifying. False
    for a key of another size."""
    if len(public_key) != _MLDSA87_PK:
        return False
    sig = structure_probe_signature_ml_dsa_87(public_key, KEY_STRUCTURE_PROBE_MESSAGE)
    try:
        return bool(ML_DSA_87.verify(bytes(public_key), KEY_STRUCTURE_PROBE_MESSAGE, sig))
    except Exception:  # noqa: BLE001 - an undecodable key does not verify
        return False


#: Alias of :func:`structure_probe_signature_ml_dsa_87`, under the name
#: ``qoresign`` uses. Same function, same result.
key_structure_probe_signature = structure_probe_signature_ml_dsa_87

#: Alias of :func:`structure_probe_verifies_ml_dsa_87`, under the name
#: ``qoresign`` uses. Same function, same result.
key_structure_probe_verifies = structure_probe_verifies_ml_dsa_87

#: Alias of :func:`structure_probe_signature_ml_dsa_87`, under the name the
#: ``qorpqc`` bindings use. Same function, same result.
key_structure_probe_mldsa87 = structure_probe_signature_ml_dsa_87

#: Alias of :func:`structure_probe_verifies_ml_dsa_87`, under the name the
#: ``qorpqc`` bindings use. Same function, same result.
key_structure_probe_verifies_mldsa87 = structure_probe_verifies_ml_dsa_87


def has_weak_key_structure(algorithm_id: int, public_key: bytes) -> bool:
    """Whether ``public_key`` of ``algorithm_id`` fails the key structure rule
    (version 2, which includes version 1 and the all-zero key).

    Judged: ML-DSA-87 (id 1, or 0 with the ML-DSA-87 size), ML-DSA-65 (id 3)
    and ML-KEM-1024 (id 2), each only at its exact size. Anything else returns
    ``False``.
    """
    pk = bytes(public_key)
    if algorithm_id in (ALGORITHM_ML_DSA_87, ALGORITHM_UNSPECIFIED) and len(pk) == _MLDSA87_PK:
        return _weak_ml_dsa_t1(pk[_RHO:], 8, True) or structure_probe_verifies_ml_dsa_87(pk)
    if algorithm_id == ALGORITHM_ML_DSA_65 and len(pk) == _MLDSA65_PK:
        return _weak_ml_dsa_t1(pk[_RHO:], 6, True)
    if algorithm_id == ALGORITHM_ML_KEM_1024 and len(pk) == _MLKEM1024_PK:
        return _weak_ml_kem_t_hat(pk[: _MLKEM_POLYS * _T_HAT_POLY_BYTES], True)
    return False


def has_weak_key_structure_v1(algorithm_id: int, public_key: bytes) -> bool:
    """Version 1 of the rule alone (the middle-of-range count), for comparison."""
    pk = bytes(public_key)
    if algorithm_id in (ALGORITHM_ML_DSA_87, ALGORITHM_UNSPECIFIED) and len(pk) == _MLDSA87_PK:
        return _weak_ml_dsa_t1(pk[_RHO:], 8, False)
    if algorithm_id == ALGORITHM_ML_DSA_65 and len(pk) == _MLDSA65_PK:
        return _weak_ml_dsa_t1(pk[_RHO:], 6, False)
    if algorithm_id == ALGORITHM_ML_KEM_1024 and len(pk) == _MLKEM1024_PK:
        return _weak_ml_kem_t_hat(pk[: _MLKEM_POLYS * _T_HAT_POLY_BYTES], False)
    return False
