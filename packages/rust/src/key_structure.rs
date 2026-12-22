//! Key structure rule (version 2): the shape of a public key an honest key
//! generation produces.
//!
//! The chain refuses a post-quantum key whose public vector is not the shape an
//! honest key generation produces. The SDK applies the same rule before it
//! registers, rotates or migrates to a key, verifies against one, or registers
//! a KEM key, so the refusal happens locally with a clear message.
//!
//! Version 1, per polynomial of 256 coefficients:
//!
//! - ML-DSA (FIPS 204), `pk = rho (32 bytes) || t1`, `t1` packed 10 bits per
//!   coefficient, little-endian, 4 coefficients per 5 bytes: at least 64
//!   coefficients in `[64, 959]`;
//! - ML-KEM (FIPS 203), `ek = t_hat (4 x 384 bytes) || rho`, `t_hat` packed 12
//!   bits per coefficient: at least 64 coefficients in `[208, 3120]`.
//!
//! Version 2 adds:
//!
//! - ML-DSA-87 and ML-DSA-65: at least 64 `t1` coefficients per polynomial in
//!   `[64, 447]` or `[576, 959]`;
//! - ML-DSA-87: the structure probe ([`structure_probe_signature_ml_dsa_87`]) over
//!   [`KEY_STRUCTURE_PROBE_MESSAGE`] must not verify;
//! - ML-KEM-1024: `t = NTT^-1(t_hat)` (FIPS 203 Algorithm 10) has at least 64
//!   coefficients per polynomial whose centred value (in `(-q/2, q/2]`) is
//!   larger than 208 in absolute value.
//!
//! An honest key fails it with probability below 1e-62, so key generation is
//! not affected. Only a key of the algorithm's exact size is judged; anything
//! else is refused elsewhere.

use fips204::ml_dsa_87;
use fips204::traits::{SerDes, Verifier};
use sha3::digest::{ExtendableOutput, Update, XofReader};
use sha3::Shake256;

/// Algorithm id the chain gives an unspecified algorithm (judged as ML-DSA-87
/// at the ML-DSA-87 size).
pub const ALGORITHM_UNSPECIFIED: u32 = 0;
/// Algorithm id of ML-DSA-87.
pub const ALGORITHM_ML_DSA_87: u32 = 1;
/// Algorithm id of ML-KEM-1024.
pub const ALGORITHM_ML_KEM_1024: u32 = 2;
/// Algorithm id of ML-DSA-65.
pub const ALGORITHM_ML_DSA_65: u32 = 3;

/// The message the structure probe is tried on (pure ML-DSA, empty
/// context).
pub const KEY_STRUCTURE_PROBE_MESSAGE: &[u8] = b"qorechain pqc key structure probe v2";

/// The refusal text of the rule.
pub const WEAK_KEY_STRUCTURE_MESSAGE: &str =
    "the key's public vector is not the shape an honest key generation produces";

const MIN_COEFFS: usize = 64;
const POLY_COEFFS: usize = 256;
const RHO: usize = 32;
const T1_POLY_BYTES: usize = 320;
const T_HAT_POLY_BYTES: usize = 384;
const MLKEM_Q: u32 = 3329;
const MLKEM_POLYS: usize = 4;
const MLDSA87_PK: usize = RHO + 8 * T1_POLY_BYTES;
const MLDSA65_PK: usize = RHO + 6 * T1_POLY_BYTES;
const MLKEM1024_PK: usize = MLKEM_POLYS * T_HAT_POLY_BYTES + 32;

const MLDSA87_CTILDE: usize = 64;
const MLDSA87_Z_BYTES: usize = 7 * 640;
const MLDSA87_HINT_BYTES: usize = 83;
const MLDSA87_W1_BYTES: usize = 8 * 128;
const MLDSA87_SIG: usize = MLDSA87_CTILDE + MLDSA87_Z_BYTES + MLDSA87_HINT_BYTES;

fn t1_poly(b: &[u8]) -> [u16; POLY_COEFFS] {
    let mut c = [0u16; POLY_COEFFS];
    for (j, g) in b.chunks_exact(5).enumerate() {
        let (b0, b1, b2, b3, b4) = (
            u16::from(g[0]),
            u16::from(g[1]),
            u16::from(g[2]),
            u16::from(g[3]),
            u16::from(g[4]),
        );
        c[4 * j] = b0 | (b1 & 0x03) << 8;
        c[4 * j + 1] = b1 >> 2 | (b2 & 0x0f) << 6;
        c[4 * j + 2] = b2 >> 4 | (b3 & 0x3f) << 4;
        c[4 * j + 3] = b3 >> 6 | b4 << 2;
    }
    c
}

fn t_hat_poly(b: &[u8]) -> [u32; POLY_COEFFS] {
    let mut c = [0u32; POLY_COEFFS];
    for (j, g) in b.chunks_exact(3).enumerate() {
        c[2 * j] = u32::from(g[0]) | u32::from(g[1] & 0x0f) << 8;
        c[2 * j + 1] = u32::from(g[1] >> 4) | u32::from(g[2]) << 4;
    }
    c
}

fn weak_ml_dsa_t1(t1: &[u8], k: usize, v2: bool) -> bool {
    t1.chunks_exact(T1_POLY_BYTES).take(k).any(|poly| {
        let c = t1_poly(poly);
        let mid = c.iter().filter(|&&v| (64..=959).contains(&v)).count();
        let band = c
            .iter()
            .filter(|&&v| (64..=447).contains(&v) || (576..=959).contains(&v))
            .count();
        mid < MIN_COEFFS || (v2 && band < MIN_COEFFS)
    })
}

fn zetas() -> [u32; 128] {
    let mut z = [0u32; 128];
    for (i, slot) in z.iter_mut().enumerate() {
        let r = (i as u8).reverse_bits() >> 1;
        let mut v = 1u32;
        for _ in 0..r {
            v = v * 17 % MLKEM_Q;
        }
        *slot = v;
    }
    z
}

/// FIPS 203 Algorithm 10 on coefficients reduced mod q.
fn inv_ntt(f: &mut [u32; POLY_COEFFS]) {
    let z = zetas();
    let mut i = 127usize;
    let mut len = 2usize;
    while len <= 128 {
        let mut start = 0;
        while start < POLY_COEFFS {
            let zeta = z[i];
            i = i.wrapping_sub(1);
            for j in start..start + len {
                let t = f[j];
                f[j] = (t + f[j + len]) % MLKEM_Q;
                f[j + len] = zeta * ((f[j + len] + MLKEM_Q - t) % MLKEM_Q) % MLKEM_Q;
            }
            start += 2 * len;
        }
        len <<= 1;
    }
    for x in f.iter_mut() {
        *x = *x * 3303 % MLKEM_Q;
    }
}

fn weak_ml_kem_t_hat(t_hat: &[u8], v2: bool) -> bool {
    t_hat
        .chunks_exact(T_HAT_POLY_BYTES)
        .take(MLKEM_POLYS)
        .any(|poly| {
            let c = t_hat_poly(poly);
            if c.iter().filter(|&&v| (208..=3120).contains(&v)).count() < MIN_COEFFS {
                return true;
            }
            if !v2 {
                return false;
            }
            let mut f = c.map(|v| v % MLKEM_Q);
            inv_ntt(&mut f);
            let big = f
                .iter()
                .filter(|&&v| {
                    let centred = if v > MLKEM_Q / 2 {
                        v as i32 - MLKEM_Q as i32
                    } else {
                        v as i32
                    };
                    centred.unsigned_abs() > MLKEM_Q / 16
                })
                .count();
            big < MIN_COEFFS
        })
}

fn shake256(out_len: usize, parts: &[&[u8]]) -> Vec<u8> {
    let mut h = Shake256::default();
    for p in parts {
        h.update(p);
    }
    let mut out = vec![0u8; out_len];
    h.finalize_xof().read(&mut out);
    out
}

/// The 4627-byte structure probe signature for `public_key` over
/// `message` (pure ML-DSA, empty context): `c~ = H(mu || w1Encode(0))`,
/// `z = 0`, `h = 0`. It never verifies for an honestly generated key.
pub fn structure_probe_signature_ml_dsa_87(public_key: &[u8], message: &[u8]) -> Vec<u8> {
    let tr = shake256(64, &[public_key]);
    let mu = shake256(64, &[&tr, &[0, 0], message]);
    let c_tilde = shake256(MLDSA87_CTILDE, &[&mu, &[0u8; MLDSA87_W1_BYTES]]);
    let mut sig = Vec::with_capacity(MLDSA87_SIG);
    sig.extend_from_slice(&c_tilde);
    for _ in 0..MLDSA87_Z_BYTES / 5 {
        sig.extend_from_slice(&[0x00, 0x00, 0x08, 0x00, 0x80]);
    }
    sig.resize(MLDSA87_SIG, 0);
    sig
}

/// Whether the structure probe verifies against `public_key` for
/// [`KEY_STRUCTURE_PROBE_MESSAGE`], with a plain FIPS 204 verifier (the
/// `fips204` crate, pure ML-DSA, empty context) that judges every key of the
/// right size, the all-zero key included. It does not go through
/// [`crate::pqc::pqc_verify`], which refuses such keys before verifying.
/// `false` for a key of another size.
pub fn structure_probe_verifies_ml_dsa_87(public_key: &[u8]) -> bool {
    let Ok(pk_bytes) = <[u8; ml_dsa_87::PK_LEN]>::try_from(public_key) else {
        return false;
    };
    let Ok(pk) = ml_dsa_87::PublicKey::try_from_bytes(pk_bytes) else {
        return false;
    };
    let sig = structure_probe_signature_ml_dsa_87(public_key, KEY_STRUCTURE_PROBE_MESSAGE);
    let Ok(sig) = <[u8; ml_dsa_87::SIG_LEN]>::try_from(sig.as_slice()) else {
        return false;
    };
    pk.verify(KEY_STRUCTURE_PROBE_MESSAGE, &sig, &[])
}

/// Alias of [`structure_probe_signature_ml_dsa_87`], under the name `qoresign`
/// uses. Same function, same result.
pub fn key_structure_probe_signature(public_key: &[u8], message: &[u8]) -> Vec<u8> {
    structure_probe_signature_ml_dsa_87(public_key, message)
}

/// Alias of [`structure_probe_verifies_ml_dsa_87`], under the name `qoresign`
/// uses. Same function, same result.
pub fn key_structure_probe_verifies(public_key: &[u8]) -> bool {
    structure_probe_verifies_ml_dsa_87(public_key)
}

/// Alias of [`structure_probe_signature_ml_dsa_87`], under the name the pqc
/// bindings use. Same function, same result.
pub fn key_structure_probe_mldsa87(public_key: &[u8], message: &[u8]) -> Vec<u8> {
    structure_probe_signature_ml_dsa_87(public_key, message)
}

/// Alias of [`structure_probe_verifies_ml_dsa_87`], under the name the pqc
/// bindings use. Same function, same result.
pub fn key_structure_probe_verifies_mldsa87(public_key: &[u8]) -> bool {
    structure_probe_verifies_ml_dsa_87(public_key)
}

/// Whether `public_key` of `algorithm_id` fails the key structure rule
/// (version 2, which includes version 1 and the all-zero key).
///
/// Judged: ML-DSA-87 (id 1, or 0 at the ML-DSA-87 size), ML-DSA-65 (id 3) and
/// ML-KEM-1024 (id 2), each only at its exact size. Anything else is `false`.
pub fn has_weak_key_structure(algorithm_id: u32, public_key: &[u8]) -> bool {
    judge(algorithm_id, public_key, true)
}

/// Version 1 of the rule alone (the middle-of-range count), for comparison.
pub fn has_weak_key_structure_v1(algorithm_id: u32, public_key: &[u8]) -> bool {
    judge(algorithm_id, public_key, false)
}

fn judge(algorithm_id: u32, pk: &[u8], v2: bool) -> bool {
    match algorithm_id {
        ALGORITHM_ML_DSA_87 | ALGORITHM_UNSPECIFIED if pk.len() == MLDSA87_PK => {
            weak_ml_dsa_t1(&pk[RHO..], 8, v2) || (v2 && structure_probe_verifies_ml_dsa_87(pk))
        }
        ALGORITHM_ML_DSA_65 if pk.len() == MLDSA65_PK => weak_ml_dsa_t1(&pk[RHO..], 6, v2),
        ALGORITHM_ML_KEM_1024 if pk.len() == MLKEM1024_PK => {
            weak_ml_kem_t_hat(&pk[..MLKEM_POLYS * T_HAT_POLY_BYTES], v2)
        }
        _ => false,
    }
}
