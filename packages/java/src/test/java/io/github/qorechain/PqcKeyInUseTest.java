package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.accounts.UnifiedAccounts;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.Authenticator;
import io.github.qorechain.tx.TxError;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** A post-quantum key binds to one account: pqc 417 and per-account derivation. */
class PqcKeyInUseTest {

    private static final String MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
    private static final String IN_USE_TEXT =
            "post-quantum public key already registered for another account";
    private static final String IN_USE_MESSAGE =
            "this post-quantum key is already used by another account; generate a new key";

    @Test
    void keyInUseIsDecoded() {
        TxError.QoreTxException e = TxError.decode(417, "pqc", "", "");
        assertEquals("pqc_key_in_use", e.kind);
        assertTrue(e.getMessage().startsWith(IN_USE_MESSAGE));
        assertTrue(e.getMessage().contains("Authenticator.derivePqcCanonical"));
    }

    @Test
    void keyInUseIsNamedFromText() {
        String text = "failed to execute message; message index: 0: " + IN_USE_TEXT;
        TxError.RegisteredError named = TxError.errorFromText(text);
        assertEquals("pqc", named.codespace());
        assertEquals(417, named.code());
        TxError.QoreTxException e = TxError.decode(0, null, text, null);
        assertEquals(417, e.code);
        assertEquals("pqc_key_in_use", e.kind);
        // The account's own key registered again stays pqc 7.
        assertEquals(7, TxError.errorFromText("PQC account already registered").code());
    }

    @Test
    void pqcKeyIsPerAccount() {
        UnifiedAccounts.UnifiedAccount a0 = UnifiedAccounts.deriveUnifiedAccount(MNEMONIC, 0);
        UnifiedAccounts.UnifiedAccount a1 = UnifiedAccounts.deriveUnifiedAccount(MNEMONIC, 1);
        assertNotEquals(a0.cosmos, a1.cosmos);
        assertFalse(Arrays.equals(a0.pqc.publicKey, a1.pqc.publicKey));

        PqcKeypair k0 = Authenticator.derivePqcCanonical(a0.cosmos, MNEMONIC);
        PqcKeypair k1 = Authenticator.derivePqcCanonical(a1.cosmos, MNEMONIC);
        assertFalse(Arrays.equals(k0.publicKey, k1.publicKey));
        assertArrayEquals(a0.pqc.publicKey, k0.publicKey);
        assertArrayEquals(a1.pqc.publicKey, k1.publicKey);
    }
}
