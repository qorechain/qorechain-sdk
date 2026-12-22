/**
 * The chain's key structure rule (versions 1 and 2), checked locally.
 *
 * An honest key generation gives a public vector whose coefficients are spread
 * over their whole range. The chain refuses a public key whose vector does not
 * look like that, wherever it takes a key in: registration, rotation,
 * migration, a key embedded in a hybrid signature, multisig members and KEM
 * keys. The SDK applies the same rule before it registers, rotates to, embeds,
 * verifies against or encapsulates to a key, so a refusal comes before any
 * transaction is sent.
 *
 * Version 1, per polynomial of the public vector:
 *   - ML-DSA-87 / ML-DSA-65 (FIPS 204), `pk = rho(32) || t1`, `t1` packed as
 *     10-bit little-endian coefficients, 4 per 5 bytes: at least 64 of the 256
 *     coefficients lie in [64, 959];
 *   - ML-KEM-1024 (FIPS 203), `t_hat` = the first 4 x 384 bytes, 12-bit
 *     coefficients: at least 64 of the 256 lie in [208, 3120].
 *
 * Version 2 adds, per polynomial:
 *   - ML-DSA: at least 64 of the 256 `t1` coefficients lie in [64, 447] or
 *     [576, 959];
 *   - ML-DSA-87 only: the structure probe ({@link structureProbeSignatureMlDsa87}
 *     over {@link KEY_STRUCTURE_PROBE_MESSAGE}) must not verify;
 *   - ML-KEM-1024: `t = NTT^-1(t_hat)` (FIPS 203 Algorithm 10) has at least 64
 *     coefficients whose centred value (in (-q/2, q/2]) is above 208 in
 *     absolute value.
 *
 * An honest key fails either version with probability below 1e-62: key
 * generation never needs to retry.
 */

import { shake256 } from "@noble/hashes/sha3";
// The plain FIPS 204 verifier. The probe must not go through a wrapper that
// refuses some keys before verifying (as `@qorechain/pqc` 0.2.6 does for keys
// whose public vector is all zero): the probe is judged on exactly those keys.
import { ml_dsa87 } from "@noble/post-quantum/ml-dsa.js";

/** The refusal text of the rule, as the chain words it. */
export const WEAK_KEY_STRUCTURE_MESSAGE =
  "the key's public vector is not the shape an honest key generation produces " +
  "(a polynomial has fewer than 64 of 256 coefficients in the expected range, or the key accepts the structure probe signature)";

/** The fixed message the structure probe is tried on (pure ML-DSA, empty context). */
export const KEY_STRUCTURE_PROBE_MESSAGE: Uint8Array = new TextEncoder().encode(
  "qorechain pqc key structure probe v2",
);

// Algorithm ids (core x/pqc): 0 unspecified (judged as ML-DSA-87, as the chain
// does), 1 ML-DSA-87, 2 ML-KEM-1024, 3 ML-DSA-65.
const ALG_UNSPECIFIED = 0;
const ALG_MLDSA87 = 1;
const ALG_MLKEM1024 = 2;
const ALG_MLDSA65 = 3;

const MIN_COEFFS = 64;
const POLY_COEFFS = 256;
const RHO = 32;
const T1_POLY_BYTES = 320;
const MLDSA87_PUBLIC = RHO + 8 * T1_POLY_BYTES; // 2592
const MLDSA65_PUBLIC = RHO + 6 * T1_POLY_BYTES; // 1952
const MLKEM_Q = 3329;
const T_HAT_POLY_BYTES = 384;
const MLKEM1024_POLYS = 4;
const MLKEM1024_PUBLIC = MLKEM1024_POLYS * T_HAT_POLY_BYTES + 32; // 1568

function unpackT1Poly(b: Uint8Array, off: number): Uint16Array {
  const c = new Uint16Array(POLY_COEFFS);
  for (let i = 0, j = 0; i < T1_POLY_BYTES; i += 5, j += 4) {
    const b0 = b[off + i];
    const b1 = b[off + i + 1];
    const b2 = b[off + i + 2];
    const b3 = b[off + i + 3];
    const b4 = b[off + i + 4];
    c[j] = b0 | ((b1 & 0x03) << 8);
    c[j + 1] = (b1 >> 2) | ((b2 & 0x0f) << 6);
    c[j + 2] = (b2 >> 4) | ((b3 & 0x3f) << 4);
    c[j + 3] = (b3 >> 6) | (b4 << 2);
  }
  return c;
}

function unpackTHatPoly(b: Uint8Array, off: number): Uint32Array {
  const c = new Uint32Array(POLY_COEFFS);
  for (let i = 0, j = 0; i < T_HAT_POLY_BYTES; i += 3, j += 2) {
    const b0 = b[off + i];
    const b1 = b[off + i + 1];
    const b2 = b[off + i + 2];
    c[j] = b0 | ((b1 & 0x0f) << 8);
    c[j + 1] = (b1 >> 4) | (b2 << 4);
  }
  return c;
}

/** Some t1 polynomial has fewer than 64 coefficients for which `inRange` holds. */
function weakT1(pub: Uint8Array, k: number, inRange: (v: number) => boolean): boolean {
  for (let p = 0; p < k; p++) {
    const c = unpackT1Poly(pub, RHO + p * T1_POLY_BYTES);
    let n = 0;
    for (const v of c) if (inRange(v)) n++;
    if (n < MIN_COEFFS) return true;
  }
  return false;
}

const v1MldsaMiddle = (v: number): boolean => v >= 64 && v <= 959;
const v2MldsaBand = (v: number): boolean => (v >= 64 && v <= 447) || (v >= 576 && v <= 959);

function weakTHatV1(pub: Uint8Array): boolean {
  for (let p = 0; p < MLKEM1024_POLYS; p++) {
    const c = unpackTHatPoly(pub, p * T_HAT_POLY_BYTES);
    let n = 0;
    for (const v of c) if (v >= 208 && v <= 3120) n++;
    if (n < MIN_COEFFS) return true;
  }
  return false;
}

// zetas[i] = 17^BitRev7(i) mod q (FIPS 203, Appendix A).
const MLKEM_ZETAS: Uint32Array = (() => {
  const z = new Uint32Array(128);
  for (let i = 0; i < 128; i++) {
    let r = 0;
    for (let b = 0; b < 7; b++) if (i & (1 << b)) r |= 1 << (6 - b);
    let v = 1;
    for (let e = 0; e < r; e++) v = (v * 17) % MLKEM_Q;
    z[i] = v;
  }
  return z;
})();

/** FIPS 203 Algorithm 10 (NTT^-1), ending with the factor 128^-1 = 3303 mod q. */
function mlkemInvNtt(f: Uint32Array): void {
  let i = 127;
  for (let len = 2; len <= 128; len <<= 1) {
    for (let start = 0; start < POLY_COEFFS; start += 2 * len) {
      const zeta = MLKEM_ZETAS[i--];
      for (let j = start; j < start + len; j++) {
        const t = f[j];
        f[j] = (t + f[j + len]) % MLKEM_Q;
        f[j + len] = (zeta * ((f[j + len] + MLKEM_Q - t) % MLKEM_Q)) % MLKEM_Q;
      }
    }
  }
  for (let j = 0; j < POLY_COEFFS; j++) f[j] = (f[j] * 3303) % MLKEM_Q;
}

function weakSmallT(pub: Uint8Array): boolean {
  for (let p = 0; p < MLKEM1024_POLYS; p++) {
    const f = unpackTHatPoly(pub, p * T_HAT_POLY_BYTES);
    // A coefficient not reduced mod q is refused by the KEM key check; here it
    // is reduced so the transform stays defined, as on the chain.
    for (let j = 0; j < POLY_COEFFS; j++) f[j] %= MLKEM_Q;
    mlkemInvNtt(f);
    let n = 0;
    for (const v of f) {
      const c = v > MLKEM_Q / 2 ? v - MLKEM_Q : v;
      if (c > 208 || c < -208) n++;
    }
    if (n < MIN_COEFFS) return true;
  }
  return false;
}

function isMlDsa87(algorithmId: number, pub: Uint8Array): boolean {
  return (algorithmId === ALG_MLDSA87 || algorithmId === ALG_UNSPECIFIED) && pub.length === MLDSA87_PUBLIC;
}

/**
 * Version 1 of the rule: true when a polynomial of the public vector has fewer
 * than 64 of its 256 coefficients in the middle of the range (an all-zero
 * vector included). Only ML-DSA-87 (algorithm 1, or 0), ML-DSA-65 (3) and
 * ML-KEM-1024 (2) keys of the exact size are judged; anything else returns
 * `false` (it is refused elsewhere).
 */
export function hasWeakKeyStructure(algorithmId: number, publicKey: Uint8Array): boolean {
  if (isMlDsa87(algorithmId, publicKey)) return weakT1(publicKey, 8, v1MldsaMiddle);
  if (algorithmId === ALG_MLDSA65 && publicKey.length === MLDSA65_PUBLIC) return weakT1(publicKey, 6, v1MldsaMiddle);
  if (algorithmId === ALG_MLKEM1024 && publicKey.length === MLKEM1024_PUBLIC) return weakTHatV1(publicKey);
  return false;
}

/**
 * Version 2 of the rule (the one the SDK applies): version 1, the ML-DSA band,
 * the ML-DSA-87 structure probe and the ML-KEM inverse NTT rule. Same
 * scope as {@link hasWeakKeyStructure}.
 */
export function hasWeakKeyStructureV2(algorithmId: number, publicKey: Uint8Array): boolean {
  if (hasWeakKeyStructure(algorithmId, publicKey)) return true;
  if (isMlDsa87(algorithmId, publicKey)) {
    return weakT1(publicKey, 8, v2MldsaBand) || structureProbeVerifiesMlDsa87(publicKey);
  }
  if (algorithmId === ALG_MLDSA65 && publicKey.length === MLDSA65_PUBLIC) return weakT1(publicKey, 6, v2MldsaBand);
  if (algorithmId === ALG_MLKEM1024 && publicKey.length === MLKEM1024_PUBLIC) return weakSmallT(publicKey);
  return false;
}

// ML-DSA-87 sizes (FIPS 204).
const CTILDE = 64;
const Z_BYTES = 7 * 640;
const HINT_BYTES = 83;
const SIG_BYTES = CTILDE + Z_BYTES + HINT_BYTES; // 4627
const W1_ZERO_BYTES = 8 * 128;

function shake(n: number, ...parts: Uint8Array[]): Uint8Array {
  let len = 0;
  for (const p of parts) len += p.length;
  const buf = new Uint8Array(len);
  let off = 0;
  for (const p of parts) {
    buf.set(p, off);
    off += p.length;
  }
  return shake256(buf, { dkLen: n });
}

/**
 * The structure probe signature for an ML-DSA-87 public key over `msg`
 * (pure ML-DSA, empty context): `c~ = SHAKE256(mu || w1Encode(0))`, `z = 0`,
 * `h = 0`, 4627 bytes. It never verifies for an honestly generated key.
 */
export function structureProbeSignatureMlDsa87(publicKey: Uint8Array, msg: Uint8Array): Uint8Array {
  const tr = shake(64, publicKey);
  const mu = shake(64, tr, new Uint8Array([0, 0]), msg);
  const cTilde = shake(CTILDE, mu, new Uint8Array(W1_ZERO_BYTES));
  const sig = new Uint8Array(SIG_BYTES);
  sig.set(cTilde, 0);
  // z = 0 packs as gamma1 = 2^19 in 20 bits: the group 00 00 08 00 80.
  for (let i = CTILDE; i < CTILDE + Z_BYTES; i += 5) {
    sig[i + 2] = 0x08;
    sig[i + 4] = 0x80;
  }
  return sig;
}

/**
 * True when the structure probe verifies against an ML-DSA-87 public key
 * for {@link KEY_STRUCTURE_PROBE_MESSAGE}, with a plain FIPS 204 verifier
 * (`@noble/post-quantum`, pure ML-DSA, empty context) that judges every key of
 * the right size, the all-zero key included. `false` for a key of another size.
 */
export function structureProbeVerifiesMlDsa87(publicKey: Uint8Array): boolean {
  if (publicKey.length !== MLDSA87_PUBLIC) return false;
  try {
    return (
      ml_dsa87.verify(
        structureProbeSignatureMlDsa87(publicKey, KEY_STRUCTURE_PROBE_MESSAGE),
        KEY_STRUCTURE_PROBE_MESSAGE,
        publicKey,
      ) === true
    );
  } catch {
    return false;
  }
}

/**
 * Alias of {@link structureProbeSignatureMlDsa87}, under the name
 * `@qorechain/qoresign` uses. Same function, same result.
 */
export const keyStructureProbeSignature = structureProbeSignatureMlDsa87;

/**
 * Alias of {@link structureProbeVerifiesMlDsa87}, under the name
 * `@qorechain/qoresign` uses. Same function, same result.
 */
export const keyStructureProbeVerifies = structureProbeVerifiesMlDsa87;

/**
 * Alias of {@link structureProbeVerifiesMlDsa87}, under the name
 * `@qorechain/pqc` uses. Same function, same result.
 */
export const keyStructureProbeVerifiesMlDsa87 = structureProbeVerifiesMlDsa87;

/**
 * Alias of {@link structureProbeSignatureMlDsa87}, under the name
 * `@qorechain/pqc` uses. Same function, same result.
 */
export const keyStructureProbeMlDsa87 = structureProbeSignatureMlDsa87;
