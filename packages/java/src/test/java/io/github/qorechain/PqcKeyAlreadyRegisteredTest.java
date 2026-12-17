package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.tx.TxError;
import org.junit.jupiter.api.Test;

/** pqc 7 (the account already has a post-quantum key) decodes to a specific kind. */
class PqcKeyAlreadyRegisteredTest {

    private static final String CHAIN_TEXT = "PQC account already registered";
    private static final String HINT =
            "this account already has a post-quantum key registered; use rotation to change it";

    @Test
    void alreadyRegisteredIsDecoded() {
        TxError.QoreTxException e =
                TxError.decode(7, "pqc", "failed to execute message; " + CHAIN_TEXT, "AB");
        assertEquals("pqc_key_already_registered", e.kind);
        assertTrue(e.getMessage().startsWith(HINT), e.getMessage());
        assertTrue(e.getMessage().contains(CHAIN_TEXT), e.getMessage());
    }

    @Test
    void alreadyRegisteredIsNamedFromText() {
        TxError.QoreTxException e = TxError.decode(0, null, "rpc error: " + CHAIN_TEXT + " [abc]", null);
        assertEquals(7, e.code);
        assertEquals("pqc", e.codespace);
        assertEquals("pqc_key_already_registered", e.kind);
    }
}
