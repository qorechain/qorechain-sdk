package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.qorechain.accounts.UnifiedAccounts.UnifiedAccount;
import io.github.qorechain.accounts.UnifiedAccounts;
import io.github.qorechain.tx.Authenticator;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** deriveUnifiedAccount puts the phrase in its canonical form first. */
class UnifiedCanonicalMnemonicTest {
    private static final String PHRASE =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                    + " abandon about";

    @Test
    void sameAccountAndPqcKeyForAnySpacingOrCase() {
        UnifiedAccount base = UnifiedAccounts.deriveUnifiedAccount(PHRASE, 0);
        assertArrayEquals(
                Authenticator.derivePqcCanonical(base.cosmos, PHRASE).publicKey,
                base.pqc.publicKey);
        String[] variants = {
            "  " + PHRASE + "\n",
            PHRASE.replaceFirst(" ", "  "),
            PHRASE.toUpperCase(Locale.ROOT),
            PHRASE.replace(' ', '\t'),
        };
        for (String v : variants) {
            UnifiedAccount acc = UnifiedAccounts.deriveUnifiedAccount(v, 0);
            assertEquals(base.cosmos, acc.cosmos);
            assertArrayEquals(base.privateKey, acc.privateKey);
            assertArrayEquals(base.pqc.publicKey, acc.pqc.publicKey);
            assertArrayEquals(
                    Authenticator.derivePqcCanonical(acc.cosmos, v).publicKey, acc.pqc.publicKey);
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> UnifiedAccounts.deriveUnifiedAccount(PHRASE.replace("about", "abandon"), 0));
    }
}
