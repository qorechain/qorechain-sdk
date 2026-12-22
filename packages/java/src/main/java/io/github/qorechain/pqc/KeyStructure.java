package io.github.qorechain.pqc;

import java.nio.charset.StandardCharsets;
import org.bouncycastle.crypto.digests.SHAKEDigest;
import org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters;
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters;
import org.bouncycastle.pqc.crypto.mldsa.MLDSASigner;

/**
 * Key structure rule (version 2): the shape of a public key an honest key
 * generation produces.
 *
 * <p>The chain refuses a post-quantum key whose public vector is not the shape an
 * honest key generation produces. The SDK applies the same rule before it registers,
 * rotates or migrates to a key, verifies against one, or registers a KEM key, so the
 * refusal happens locally with a clear message.
 *
 * <p>Version 1, per polynomial of 256 coefficients:
 *
 * <ul>
 *   <li>ML-DSA (FIPS 204), {@code pk = rho (32 bytes) || t1}, {@code t1} packed 10 bits
 *       per coefficient, little-endian, 4 coefficients per 5 bytes: at least 64
 *       coefficients in {@code [64, 959]};
 *   <li>ML-KEM (FIPS 203), {@code ek = t_hat (4 x 384 bytes) || rho}, {@code t_hat}
 *       packed 12 bits per coefficient: at least 64 coefficients in {@code [208, 3120]}.
 * </ul>
 *
 * <p>Version 2 adds:
 *
 * <ul>
 *   <li>ML-DSA-87 and ML-DSA-65: at least 64 {@code t1} coefficients per polynomial in
 *       {@code [64, 447]} or {@code [576, 959]};
 *   <li>ML-DSA-87: the structure probe ({@link #structureProbeSignatureMlDsa87}) over
 *       {@link #KEY_STRUCTURE_PROBE_MESSAGE} must not verify;
 *   <li>ML-KEM-1024: {@code t = NTT^-1(t_hat)} (FIPS 203 Algorithm 10) has at least 64
 *       coefficients per polynomial whose centred value (in {@code (-q/2, q/2]}) is
 *       larger than 208 in absolute value.
 * </ul>
 *
 * <p>An honest key fails it with probability below 1e-62, so key generation is not
 * affected. Only a key of the algorithm's exact size is judged; anything else is
 * refused elsewhere.
 */
public final class KeyStructure {
    private KeyStructure() {}

    /** Algorithm id of an unspecified algorithm (judged as ML-DSA-87 at that size). */
    public static final int ALGORITHM_UNSPECIFIED = 0;
    /** Algorithm id of ML-DSA-87. */
    public static final int ALGORITHM_ML_DSA_87 = 1;
    /** Algorithm id of ML-KEM-1024. */
    public static final int ALGORITHM_ML_KEM_1024 = 2;
    /** Algorithm id of ML-DSA-65. */
    public static final int ALGORITHM_ML_DSA_65 = 3;

    /** The message the structure probe is tried on (pure ML-DSA, empty context). */
    public static final String KEY_STRUCTURE_PROBE_MESSAGE = "qorechain pqc key structure probe v2";

    /** The refusal text of the rule. */
    public static final String WEAK_KEY_STRUCTURE_MESSAGE =
            "the key's public vector is not the shape an honest key generation produces";

    private static final int MIN_COEFFS = 64;
    private static final int POLY_COEFFS = 256;
    private static final int RHO = 32;
    private static final int T1_POLY_BYTES = 320;
    private static final int T_HAT_POLY_BYTES = 384;
    private static final int Q = 3329;
    private static final int KEM_POLYS = 4;
    private static final int MLDSA87_PK = RHO + 8 * T1_POLY_BYTES;
    private static final int MLDSA65_PK = RHO + 6 * T1_POLY_BYTES;
    private static final int MLKEM1024_PK = KEM_POLYS * T_HAT_POLY_BYTES + 32;

    private static final int CTILDE = 64;
    private static final int Z_BYTES = 7 * 640;
    private static final int HINT_BYTES = 83;
    private static final int W1_BYTES = 8 * 128;
    private static final int SIG_BYTES = CTILDE + Z_BYTES + HINT_BYTES;

    private static final int[] ZETAS = zetas();

    /**
     * Whether {@code publicKey} of {@code algorithmId} fails the key structure rule
     * (version 2, which includes version 1 and the all-zero key). Judged: ML-DSA-87 (id
     * 1, or 0 at the ML-DSA-87 size), ML-DSA-65 (id 3) and ML-KEM-1024 (id 2), each only
     * at its exact size. Anything else returns {@code false}.
     */
    public static boolean hasWeakKeyStructure(int algorithmId, byte[] publicKey) {
        return judge(algorithmId, publicKey, true);
    }

    /** Version 1 of the rule alone (the middle-of-range count), for comparison. */
    public static boolean hasWeakKeyStructureV1(int algorithmId, byte[] publicKey) {
        return judge(algorithmId, publicKey, false);
    }

    private static boolean judge(int alg, byte[] pk, boolean v2) {
        if (pk == null) {
            return false;
        }
        if ((alg == ALGORITHM_ML_DSA_87 || alg == ALGORITHM_UNSPECIFIED) && pk.length == MLDSA87_PK) {
            return weakT1(pk, 8, v2) || (v2 && structureProbeVerifiesMlDsa87(pk));
        }
        if (alg == ALGORITHM_ML_DSA_65 && pk.length == MLDSA65_PK) {
            return weakT1(pk, 6, v2);
        }
        if (alg == ALGORITHM_ML_KEM_1024 && pk.length == MLKEM1024_PK) {
            return weakTHat(pk, v2);
        }
        return false;
    }

    private static boolean weakT1(byte[] pk, int k, boolean v2) {
        for (int p = 0; p < k; p++) {
            int base = RHO + p * T1_POLY_BYTES;
            int mid = 0;
            int band = 0;
            for (int i = 0; i < T1_POLY_BYTES; i += 5) {
                int b0 = pk[base + i] & 0xFF;
                int b1 = pk[base + i + 1] & 0xFF;
                int b2 = pk[base + i + 2] & 0xFF;
                int b3 = pk[base + i + 3] & 0xFF;
                int b4 = pk[base + i + 4] & 0xFF;
                int[] c = {
                    b0 | (b1 & 0x03) << 8,
                    b1 >> 2 | (b2 & 0x0F) << 6,
                    b2 >> 4 | (b3 & 0x3F) << 4,
                    b3 >> 6 | b4 << 2,
                };
                for (int v : c) {
                    if (v >= 64 && v <= 959) {
                        mid++;
                    }
                    if ((v >= 64 && v <= 447) || (v >= 576 && v <= 959)) {
                        band++;
                    }
                }
            }
            if (mid < MIN_COEFFS || (v2 && band < MIN_COEFFS)) {
                return true;
            }
        }
        return false;
    }

    private static boolean weakTHat(byte[] pk, boolean v2) {
        for (int p = 0; p < KEM_POLYS; p++) {
            int base = p * T_HAT_POLY_BYTES;
            int[] f = new int[POLY_COEFFS];
            int mid = 0;
            for (int i = 0, j = 0; i < T_HAT_POLY_BYTES; i += 3, j += 2) {
                int b0 = pk[base + i] & 0xFF;
                int b1 = pk[base + i + 1] & 0xFF;
                int b2 = pk[base + i + 2] & 0xFF;
                f[j] = b0 | (b1 & 0x0F) << 8;
                f[j + 1] = b1 >> 4 | b2 << 4;
            }
            for (int v : f) {
                if (v >= 208 && v <= 3120) {
                    mid++;
                }
            }
            if (mid < MIN_COEFFS) {
                return true;
            }
            if (!v2) {
                continue;
            }
            for (int j = 0; j < POLY_COEFFS; j++) {
                f[j] %= Q;
            }
            invNtt(f);
            int big = 0;
            for (int v : f) {
                int centred = v > Q / 2 ? v - Q : v;
                if (Math.abs(centred) > Q / 16) {
                    big++;
                }
            }
            if (big < MIN_COEFFS) {
                return true;
            }
        }
        return false;
    }

    private static int[] zetas() {
        int[] z = new int[128];
        for (int i = 0; i < 128; i++) {
            int r = Integer.reverse(i) >>> 25;
            long v = 1;
            for (int e = 0; e < r; e++) {
                v = v * 17 % Q;
            }
            z[i] = (int) v;
        }
        return z;
    }

    /** FIPS 203 Algorithm 10 on coefficients reduced mod q. */
    private static void invNtt(int[] f) {
        int i = 127;
        for (int len = 2; len <= 128; len <<= 1) {
            for (int start = 0; start < POLY_COEFFS; start += 2 * len) {
                int zeta = ZETAS[i--];
                for (int j = start; j < start + len; j++) {
                    int t = f[j];
                    f[j] = (t + f[j + len]) % Q;
                    f[j + len] = zeta * ((f[j + len] + Q - t) % Q) % Q;
                }
            }
        }
        for (int j = 0; j < POLY_COEFFS; j++) {
            f[j] = f[j] * 3303 % Q;
        }
    }

    private static byte[] shake256(int outLen, byte[]... parts) {
        SHAKEDigest d = new SHAKEDigest(256);
        for (byte[] p : parts) {
            d.update(p, 0, p.length);
        }
        byte[] out = new byte[outLen];
        d.doFinal(out, 0, outLen);
        return out;
    }

    /**
     * The 4627-byte structure probe signature for {@code publicKey} over {@code
     * message} (pure ML-DSA, empty context): {@code c~ = H(mu || w1Encode(0))}, {@code z =
     * 0}, {@code h = 0}. It never verifies for an honestly generated key.
     */
    public static byte[] structureProbeSignatureMlDsa87(byte[] publicKey, byte[] message) {
        byte[] tr = shake256(64, publicKey);
        byte[] mu = shake256(64, tr, new byte[] {0, 0}, message);
        byte[] cTilde = shake256(CTILDE, mu, new byte[W1_BYTES]);
        byte[] sig = new byte[SIG_BYTES];
        System.arraycopy(cTilde, 0, sig, 0, CTILDE);
        for (int i = CTILDE; i < CTILDE + Z_BYTES; i += 5) {
            sig[i + 2] = 0x08;
            sig[i + 4] = (byte) 0x80;
        }
        return sig;
    }

    /**
     * Whether the structure probe verifies against {@code publicKey} for {@link
     * #KEY_STRUCTURE_PROBE_MESSAGE}, with a plain FIPS 204 verifier (Bouncy Castle's
     * {@code MLDSASigner}, pure ML-DSA, empty context) that judges every key of the right
     * size, the all-zero key included. It does not go through {@link Pqc#pqcVerify},
     * which refuses such keys before verifying. {@code false} for a key of another size.
     */
    public static boolean structureProbeVerifiesMlDsa87(byte[] publicKey) {
        if (publicKey == null || publicKey.length != MLDSA87_PK) {
            return false;
        }
        byte[] msg = KEY_STRUCTURE_PROBE_MESSAGE.getBytes(StandardCharsets.US_ASCII);
        try {
            MLDSASigner verifier = new MLDSASigner();
            verifier.init(false, new MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_87, publicKey));
            verifier.update(msg, 0, msg.length);
            return verifier.verifySignature(structureProbeSignatureMlDsa87(publicKey, msg));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Alias of {@link #structureProbeSignatureMlDsa87}, under the name qoresign uses. Same
     * function, same result.
     */
    public static byte[] keyStructureProbeSignature(byte[] publicKey, byte[] message) {
        return structureProbeSignatureMlDsa87(publicKey, message);
    }

    /**
     * Alias of {@link #structureProbeVerifiesMlDsa87}, under the name qoresign uses. Same
     * function, same result.
     */
    public static boolean keyStructureProbeVerifies(byte[] publicKey) {
        return structureProbeVerifiesMlDsa87(publicKey);
    }

    /**
     * Alias of {@link #structureProbeSignatureMlDsa87}, under the name the pqc bindings
     * use. Same function, same result.
     */
    public static byte[] keyStructureProbeMlDsa87(byte[] publicKey, byte[] message) {
        return structureProbeSignatureMlDsa87(publicKey, message);
    }

    /**
     * Alias of {@link #structureProbeVerifiesMlDsa87}, under the name the pqc bindings
     * use. Same function, same result.
     */
    public static boolean keyStructureProbeVerifiesMlDsa87(byte[] publicKey) {
        return structureProbeVerifiesMlDsa87(publicKey);
    }
}
