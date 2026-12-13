package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.accounts.Account;
import io.github.qorechain.accounts.Accounts;
import io.github.qorechain.accounts.Bip39;
import io.github.qorechain.accounts.Hd;
import io.github.qorechain.accounts.UnifiedAccounts;
import io.github.qorechain.messages.Messages;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.Authenticator;
import io.github.qorechain.tx.Authenticator.PqcDerivation;
import io.github.qorechain.utils.Hashing;
import io.github.qorechain.utils.Hex;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Accounts created from a phrase typed with other case or spacing, and account index bounds. */
class RawSpellingRecoveryTest {

    private static final String PHRASE = "test test test test test test test test test test test junk";
    private static final String RAW = "  TEST test  test\ttest test test test test test test test Junk ";
    private static final String ADDRESS = "qor17w0adeg64ky0daxwd2ugyuneellmjgnxhkv37z";
    private static final String RAW_SHA256 =
            "aabacea995b776b40bf515c3680669c93d6a3517f964baf3681227de63aa70af";
    private static final String CANONICAL_SHA256 =
            "496d22a541ab5e694f7d44b3b4bff765efdad1df463b11ffedab29aa453284cd";

    private static String sha(byte[] b) {
        return Hex.encode(Hashing.sha256(b));
    }

    // ---- derivation ----

    @Test
    void rawSpellingKeyMatchesSharedVector() {
        assertEquals(RAW_SHA256, sha(Authenticator.derivePqcRawSpelling(ADDRESS, RAW).publicKey));
        assertEquals(CANONICAL_SHA256, sha(Authenticator.derivePqcCanonical(ADDRESS, RAW).publicKey));
        assertEquals(CANONICAL_SHA256, sha(Authenticator.derivePqcCanonical(ADDRESS, PHRASE).publicKey));
        // The canonical spelling hashed raw is the canonical key.
        assertEquals(CANONICAL_SHA256, sha(Authenticator.derivePqcRawSpelling(ADDRESS, PHRASE).publicKey));
        // The classical address does not depend on the spelling.
        assertEquals(ADDRESS, UnifiedAccounts.deriveUnifiedAccount(RAW, 0).cosmos);
    }

    @Test
    void rawSpellingAcceptsEvmAndUpperCaseAddress() {
        String evm = UnifiedAccounts.deriveUnifiedAccount(PHRASE, 0).evm;
        assertEquals(RAW_SHA256, sha(Authenticator.derivePqcRawSpelling(evm, RAW).publicKey));
        assertEquals(
                RAW_SHA256,
                sha(Authenticator.derivePqcRawSpelling(ADDRESS.toUpperCase(java.util.Locale.ROOT), RAW).publicKey));
    }

    @Test
    void rawSpellingRefusesAnInvalidPhrase() {
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> Authenticator.derivePqcRawSpelling(ADDRESS, "  TEST test  not a phrase "));
        assertEquals("invalid mnemonic", e.getMessage());
        assertThrows(
                IllegalArgumentException.class,
                () -> Authenticator.derivePqcRawSpelling("qor1notanaddress", RAW));
    }

    // ---- detector ----

    @Test
    void detectorReportsEachDerivation() {
        byte[] canonical = Authenticator.derivePqcCanonical(ADDRESS, PHRASE).publicKey;
        byte[] raw = Authenticator.derivePqcRawSpelling(ADDRESS, RAW).publicKey;
        byte[] legacy = Authenticator.derivePqcLegacy(RAW).publicKey;
        byte[] other = Pqc.generatePqcKeypair(new byte[32]).publicKey;

        assertEquals(PqcDerivation.CANONICAL, Authenticator.detectPqcDerivation(canonical, ADDRESS, RAW));
        assertEquals(PqcDerivation.RAW_SPELLING, Authenticator.detectPqcDerivation(raw, ADDRESS, RAW));
        assertEquals(PqcDerivation.LEGACY, Authenticator.detectPqcDerivation(legacy, ADDRESS, RAW));
        assertEquals(PqcDerivation.UNKNOWN, Authenticator.detectPqcDerivation(other, ADDRESS, RAW));
        assertEquals(PqcDerivation.UNKNOWN, Authenticator.detectPqcDerivation(null, ADDRESS, RAW));
        // Canonical spelling: the raw-spelling key is the canonical key, so canonical wins.
        assertEquals(PqcDerivation.CANONICAL, Authenticator.detectPqcDerivation(canonical, ADDRESS, PHRASE));

        assertEquals("canonical", PqcDerivation.CANONICAL.id());
        assertEquals("raw-spelling", PqcDerivation.RAW_SPELLING.id());
        assertEquals("legacy", PqcDerivation.LEGACY.toString());
        assertEquals("unknown", PqcDerivation.UNKNOWN.id());
    }

    // ---- rotation ----

    @Test
    void rotationFromRawSpellingToCanonical() throws Exception {
        String evm = UnifiedAccounts.deriveUnifiedAccount(PHRASE, 0).evm;
        for (String input : new String[] {ADDRESS, evm}) {
            Authenticator.RotationResult r =
                    Authenticator.rotatePqcKeyMsgFromRawSpelling(input, RAW, "qorechain-diana");
            assertEquals("/qorechain.pqc.v1.MsgRotatePQCKey", r.msg.typeUrl);
            assertEquals(RAW_SHA256, sha(r.oldKeypair.publicKey));
            assertEquals(CANONICAL_SHA256, sha(r.newKeypair.publicKey));

            qorechain.pqc.v1.Tx.MsgRotatePQCKey m =
                    (qorechain.pqc.v1.Tx.MsgRotatePQCKey) Messages.unpack(Messages.pack(r.msg));
            assertEquals(ADDRESS, m.getSender());
            assertEquals(RAW_SHA256, sha(m.getOldPublicKey().toByteArray()));
            assertEquals(CANONICAL_SHA256, sha(m.getNewPublicKey().toByteArray()));

            byte[] signBytes =
                    Authenticator.rotationSignBytes(
                                    "qorechain-diana",
                                    1,
                                    ADDRESS,
                                    m.getOldPublicKey().toByteArray(),
                                    m.getNewPublicKey().toByteArray())
                            .getBytes(StandardCharsets.UTF_8);
            assertTrue(Pqc.pqcVerify(r.oldKeypair.publicKey, signBytes, m.getOldSignature().toByteArray()));
            assertTrue(Pqc.pqcVerify(r.newKeypair.publicKey, signBytes, m.getNewSignature().toByteArray()));
        }
    }

    @Test
    void rotationRefusedWhenPhraseIsAlreadyCanonical() {
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> Authenticator.rotatePqcKeyMsgFromRawSpelling(ADDRESS, PHRASE, "qorechain-diana"));
        assertTrue(e.getMessage().contains("nothing to rotate"));
        assertThrows(
                IllegalArgumentException.class,
                () -> Authenticator.rotatePqcKeyMsgFromRawSpelling(ADDRESS, "not a phrase", "qorechain-diana"));
    }

    @Test
    void keyMismatchMessagePointsToTheRecoveryHelpers() {
        PqcKeypair a = Pqc.generatePqcKeypair(new byte[32]);
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 1);
        PqcKeypair b = Pqc.generatePqcKeypair(seed);
        PqcDx.PqcKeyMismatchException e =
                new PqcDx.PqcKeyMismatchException(ADDRESS, a.publicKey, b.publicKey);
        assertTrue(e.getMessage().contains("Nothing was sent"));
        assertTrue(e.getMessage().contains("Authenticator.detectPqcDerivation"));
        assertTrue(e.getMessage().contains("Authenticator.rotatePqcKeyMsgFromRawSpelling"));
    }

    // ---- account index bounds ----

    private static final int MAX = Integer.MAX_VALUE; // 2^31 - 1
    private static final int WRAPPED = (int) 2147483648L; // 2^31 cast to int

    @Test
    void indexTwoToThe31IsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Accounts.deriveNativeAccount(PHRASE, WRAPPED));
        assertThrows(IllegalArgumentException.class, () -> Accounts.deriveEvmAccount(PHRASE, WRAPPED));
        assertThrows(IllegalArgumentException.class, () -> Accounts.deriveSvmAccount(PHRASE, WRAPPED));
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UnifiedAccounts.deriveUnifiedAccount(PHRASE, WRAPPED));
        assertTrue(e.getMessage().contains("2147483647"));

        byte[] seed = Bip39.toSeed(PHRASE);
        assertThrows(
                IllegalArgumentException.class,
                () -> Hd.deriveSecp256k1(seed, "m/44'/60'/0'/0/2147483648"));
        assertThrows(
                IllegalArgumentException.class,
                () -> Hd.deriveEd25519(seed, "m/44'/501'/2147483648'/0'"));
    }

    @Test
    void indexTwoToThe31MinusOneIsAccepted() {
        Account nat = Accounts.deriveNativeAccount(PHRASE, MAX);
        Account evm = Accounts.deriveEvmAccount(PHRASE, MAX);
        Account svm = Accounts.deriveSvmAccount(PHRASE, MAX);
        UnifiedAccounts.UnifiedAccount uni = UnifiedAccounts.deriveUnifiedAccount(PHRASE, MAX);
        assertTrue(nat.address.startsWith("qor1"));
        assertTrue(evm.address.startsWith("0x"));
        assertNotEquals(Accounts.deriveSvmAccount(PHRASE, 0).address, svm.address);
        assertArrayEquals(evm.publicKey, uni.publicKey);
        assertNotEquals(ADDRESS, uni.cosmos);
    }
}
