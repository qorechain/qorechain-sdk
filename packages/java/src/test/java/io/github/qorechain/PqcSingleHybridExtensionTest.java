package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.tx.TxError;
import org.junit.jupiter.api.Test;

/** Chain v3.3.0: the refusal of a second hybrid signature extension decodes to one kind. */
class PqcSingleHybridExtensionTest {

    private static final String CHAIN_TEXT =
            "malformed PQC extension payload: 2 PQC hybrid signature extensions; a transaction"
                    + " carries at most one";
    private static final String HINT =
            "a transaction carries at most one post-quantum signature; send one transaction per"
                    + " post-quantum signer or use a post-quantum multisig account";

    @Test
    void refusalIsDecoded() {
        TxError.QoreTxException e = TxError.decode(24, "pqc", CHAIN_TEXT, "AB12");
        assertEquals("pqc_single_hybrid_extension", e.kind);
        assertEquals(24, e.code);
        assertEquals("pqc", e.codespace);
        assertEquals("AB12", e.txHash);
        assertTrue(e.getMessage().startsWith(HINT), e.getMessage());
        assertTrue(e.getMessage().contains(CHAIN_TEXT), e.getMessage());
    }

    @Test
    void refusalIsNamedFromTextAlone() {
        TxError.QoreTxException e = TxError.decode(0, null, "rpc error: " + CHAIN_TEXT, null);
        assertEquals("pqc_single_hybrid_extension", e.kind);
        assertEquals("pqc", e.codespace);
    }

    @Test
    void multisigVariantIsNotThisKind() {
        TxError.QoreTxException e =
                TxError.decode(
                        322,
                        "pqc",
                        "malformed PQC multisig signature extension: a transaction carries at most"
                                + " one PQC multisig extension",
                        null);
        assertNotEquals("pqc_single_hybrid_extension", e.kind);
        assertEquals(TxError.PQC_SINGLE_HYBRID_EXTENSION, "pqc_single_hybrid_extension");
        assertEquals(HINT, TxError.PQC_SINGLE_HYBRID_EXTENSION_MESSAGE);
    }
}
