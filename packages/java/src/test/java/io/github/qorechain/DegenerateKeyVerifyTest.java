package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.pqc.KeyIntegrity;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcAlgorithm;
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.pqc.PqcKeypair;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.bouncycastle.crypto.digests.SHAKEDigest;
import org.junit.jupiter.api.Test;

/** Verifiers and the migration builder refuse a degenerate ML-DSA-87 key. */
class DegenerateKeyVerifyTest {

    private static byte[] shake64(byte[]... parts) {
        SHAKEDigest d = new SHAKEDigest(256);
        for (byte[] p : parts) {
            d.update(p, 0, p.length);
        }
        byte[] out = new byte[64];
        d.doFinal(out, 0, 64);
        return out;
    }

    /**
     * A signature that satisfies the ML-DSA-87 equations for the all-zero key without a
     * secret: with t1 = 0 and z = 0, w'1 = 0.
     */
    private static byte[] forgeForZeroKey(byte[] message) {
        byte[] pk = new byte[2592];
        byte[] mPrime = new byte[2 + message.length];
        System.arraycopy(message, 0, mPrime, 2, message.length);
        byte[] mu = shake64(shake64(pk), mPrime);
        byte[] ctilde = shake64(mu, new byte[1024]);
        byte[] sig = new byte[4627];
        System.arraycopy(ctilde, 0, sig, 0, 64);
        for (int i = 0; i < 896; i++) {
            sig[64 + i * 5 + 2] = 8;
            sig[64 + i * 5 + 4] = (byte) 0x80;
        }
        return sig;
    }

    @Test
    void pqcVerifyRefusesDegenerateKey() {
        byte[] msg = "degenerate key forgery".getBytes(StandardCharsets.UTF_8);
        byte[] pk = new byte[2592];
        assertTrue(KeyIntegrity.isDegeneratePublicKey(pk));
        assertFalse(Pqc.pqcVerify(pk, msg, forgeForZeroKey(msg)));
        PqcKeypair kp = Pqc.generatePqcKeypair();
        assertTrue(Pqc.pqcVerify(kp.publicKey, msg, Pqc.pqcSign(kp.secretKey, msg)));
    }

    @Test
    void verifyProofOfPossessionRefusesDegenerateKey() {
        byte[] pk = new byte[2592];
        byte[] bz =
                KeyIntegrity.proofOfPossessionSignBytes(
                        "qorechain-diana", PqcAlgorithm.ALGORITHM_DILITHIUM5, "qor1test", pk);
        assertFalse(
                KeyIntegrity.verifyProofOfPossession(
                        "qorechain-diana", "qor1test", pk, forgeForZeroKey(bz)));
    }

    @Test
    void buildMigrateRefusesDegenerateNewKey() {
        PqcDx.Signer s = new PqcDx.Signer();
        s.sender = "qor1x";
        PqcDx.MigrateOptions o = new PqcDx.MigrateOptions();
        o.oldPublicKey = new byte[2592];
        o.newPublicKey = new byte[2592];
        Arrays.fill(o.newPublicKey, 0, 32, (byte) 7);
        o.oldSignature = new byte[] {1};
        o.newSignature = new byte[] {2};
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> PqcDx.buildMigratePqcKeyMsg(s, o));
        assertTrue(e.getMessage().contains("t1"), e.getMessage());
        assertEquals(2592, o.newPublicKey.length);
    }
}
