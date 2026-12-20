package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.Any;
import io.github.qorechain.accounts.Account;
import io.github.qorechain.accounts.Accounts;
import io.github.qorechain.messages.Messages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.HybridTx;
import io.github.qorechain.tx.MultiSignerHybridTx;
import io.github.qorechain.tx.MultiSignerHybridTx.MultiSignerHybridException;
import io.github.qorechain.tx.MultiSignerHybridTx.PqcSingleHybridExtensionException;
import io.github.qorechain.tx.NativeTx;
import io.github.qorechain.tx.SignBytes;
import io.github.qorechain.tx.StdFee;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Several hybrid signers in one transaction: at most one distinct post-quantum key (chain v3.3.0). */
class MultiSignerHybridTxTest {

    private static final String MNEMONIC =
            "test test test test test test test test test test test junk";
    private static final String CHAIN_ID = "qorechain-diana";

    private static final Account[] ACCS = {
        Accounts.deriveNativeAccount(MNEMONIC, 0),
        Accounts.deriveNativeAccount(MNEMONIC, 1),
        Accounts.deriveNativeAccount(MNEMONIC, 2)
    };
    private static final PqcKeypair[] KEYS = {key(1), key(2), key(3)};

    private static PqcKeypair key(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return Pqc.generatePqcKeypair(seed);
    }

    private static StdFee fee() {
        return StdFee.of("uqor", "5000", "400000");
    }

    private static TypedMessage msg(Account a) {
        return NativeTx.bankSend(a.address, a.address, List.of(new StdFee.Coin("uqor", "1")));
    }

    private static MultiSignerHybridTx.Built build(
            int n, PqcKeypair[] keys, boolean allowKeyless) {
        MultiSignerHybridTx.Options o = new MultiSignerHybridTx.Options();
        o.signers = new ArrayList<>();
        o.messages = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            o.signers.add(
                    new MultiSignerHybridTx.Signer(
                            ACCS[i].privateKey, ACCS[i].publicKey, 10 + i, i, keys[i]));
            o.messages.add(msg(ACCS[i]));
        }
        o.fee = fee();
        o.chainId = CHAIN_ID;
        o.signBytesVersion = SignBytes.Version.V2;
        o.allowKeylessSigners = allowKeyless;
        return MultiSignerHybridTx.build(o);
    }

    private static List<qorechain.pqc.v1.Hybrid.PQCHybridSignature> extensions(byte[] body)
            throws Exception {
        List<qorechain.pqc.v1.Hybrid.PQCHybridSignature> out = new ArrayList<>();
        for (Any o :
                cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(body).getExtensionOptionsList()) {
            assertEquals(Pqc.HYBRID_SIG_TYPE_URL, o.getTypeUrl());
            out.add(qorechain.pqc.v1.Hybrid.PQCHybridSignature.parseFrom(o.getValue()));
        }
        return out;
    }

    private static byte[] b0(byte[] body) throws Exception {
        return cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(body)
                .toBuilder()
                .clearExtensionOptions()
                .build()
                .toByteArray();
    }

    private static MultiSignerHybridTx.SignRequest request(int n, List<byte[]> pubkeys) {
        cosmos.tx.v1beta1.TxOuterClass.TxBody.Builder body =
                cosmos.tx.v1beta1.TxOuterClass.TxBody.newBuilder();
        List<MultiSignerHybridTx.SignerKey> classical = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            body.addMessages(Messages.pack(msg(ACCS[i])));
            classical.add(new MultiSignerHybridTx.SignerKey(ACCS[i].publicKey, i));
        }
        return MultiSignerHybridTx.signBytes(
                body.build().toByteArray(),
                MultiSignerHybridTx.authInfo(classical, fee()),
                CHAIN_ID,
                pubkeys,
                SignBytes.Version.V2,
                false);
    }

    @Test
    void twoSignersTwoKeysAreRefused() {
        // Chain v3.3.0: a transaction carries at most one hybrid signature extension.
        PqcSingleHybridExtensionException e =
                assertThrows(PqcSingleHybridExtensionException.class, () -> build(2, KEYS, false));
        assertEquals("pqc_single_hybrid_extension", e.kind);
        assertEquals(2, e.distinctKeys);
        assertEquals(
                "a transaction carries at most one post-quantum signature; send one transaction"
                        + " per post-quantum signer or use a post-quantum multisig account",
                e.getMessage());
        // Still a MultiSignerHybridException for callers that catch that.
        assertThrows(
                MultiSignerHybridException.class,
                () -> build(3, new PqcKeypair[] {KEYS[1], KEYS[0], KEYS[1]}, false));
    }

    @Test
    void sharedKeyTakesOneExtension() throws Exception {
        MultiSignerHybridTx.Built built =
                build(3, new PqcKeypair[] {KEYS[1], KEYS[1], KEYS[1]}, false);
        var exts = extensions(built.bodyBytes);
        assertEquals(1, exts.size());
        assertArrayEquals(KEYS[1].publicKey, built.pqcPublicKeys.get(0));
        byte[] expected =
                SignBytes.hybrid(
                        SignBytes.Version.V2, CHAIN_ID, b0(built.bodyBytes), built.authInfoBytes);
        assertArrayEquals(expected, built.pqcSignedMessage);
        assertTrue(
                Pqc.pqcVerify(
                        KEYS[1].publicKey,
                        built.pqcSignedMessage,
                        exts.get(0).getPqcSignature().toByteArray()));
        var auth = cosmos.tx.v1beta1.TxOuterClass.AuthInfo.parseFrom(built.authInfoBytes);
        assertEquals(0, auth.getSignerInfos(0).getSequence());
        assertEquals(1, auth.getSignerInfos(1).getSequence());
        assertEquals(3, built.txRaw.getSignaturesCount());
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(
                    MultiSignerHybridTx.signDirect(
                            ACCS[i].privateKey,
                            built.bodyBytes,
                            built.authInfoBytes,
                            CHAIN_ID,
                            10 + i),
                    built.txRaw.getSignatures(i).toByteArray());
        }
    }

    @Test
    void singleKeyIsTodaysSingleSignerTx() {
        MultiSignerHybridTx.Built built = build(1, KEYS, false);
        HybridTx.Options o = new HybridTx.Options();
        o.messages = List.of(msg(ACCS[0]));
        o.secp256k1PrivateKey = ACCS[0].privateKey;
        o.secp256k1PublicKey = ACCS[0].publicKey;
        o.pqcKeypair = KEYS[0];
        o.fee = fee();
        o.chainId = CHAIN_ID;
        o.accountNumber = 10;
        o.sequence = 0;
        o.signBytesVersion = SignBytes.Version.V2;
        assertArrayEquals(HybridTx.buildHybridTx(o).txRawBytes, built.txRawBytes);
    }

    @Test
    void keylessSignerRefusedUnlessAllowed() throws Exception {
        PqcKeypair[] keys = {KEYS[0], null};
        var err = assertThrows(MultiSignerHybridException.class, () -> build(2, keys, false));
        assertTrue(err.getMessage().contains("no post-quantum key"));
        assertEquals(1, extensions(build(2, keys, true).bodyBytes).size());
        var none =
                assertThrows(
                        MultiSignerHybridException.class,
                        () -> build(2, new PqcKeypair[] {null, null}, true));
        assertTrue(none.getMessage().contains("no signer holds"));
    }

    @Test
    void keypairMismatchRefused() {
        PqcKeypair bad = new PqcKeypair(KEYS[0].publicKey, KEYS[1].secretKey);
        var err =
                assertThrows(
                        MultiSignerHybridException.class,
                        () -> build(2, new PqcKeypair[] {bad, bad}, false));
        assertTrue(err.getMessage().contains("does not verify"));
    }

    @Test
    void duplicateClassicalSignerRefused() {
        var k = new MultiSignerHybridTx.SignerKey(ACCS[0].publicKey, 0);
        assertThrows(
                MultiSignerHybridException.class,
                () -> MultiSignerHybridTx.authInfo(List.of(k, k), fee()));
    }

    @Test
    void distributedFlowMatchesOneShot() {
        List<byte[]> pubs = List.of(KEYS[0].publicKey, KEYS[0].publicKey, KEYS[0].publicKey);
        MultiSignerHybridTx.SignRequest req = request(3, pubs);
        assertEquals(Arrays.asList(0, 0, 0), req.signerKeyIndex);
        List<byte[]> sigs = List.of(Pqc.pqcSign(KEYS[0].secretKey, req.signBytes));
        byte[] body = MultiSignerHybridTx.attachSignatures(req, sigs);
        MultiSignerHybridTx.Built built =
                build(3, new PqcKeypair[] {KEYS[0], KEYS[0], KEYS[0]}, false);
        assertArrayEquals(built.bodyBytes, body);
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(
                    built.txRaw.getSignatures(i).toByteArray(),
                    MultiSignerHybridTx.signDirect(
                            ACCS[i].privateKey, body, req.authInfoBytes, CHAIN_ID, 10 + i));
        }
        // The bytes to sign ignore any hybrid extension already in the body.
        var again =
                MultiSignerHybridTx.signBytes(
                        body, req.authInfoBytes, CHAIN_ID, pubs, SignBytes.Version.V2, false);
        assertArrayEquals(req.signBytes, again.signBytes);
    }

    @Test
    void distributedFlowRefusesTwoDistinctKeys() {
        PqcSingleHybridExtensionException e =
                assertThrows(
                        PqcSingleHybridExtensionException.class,
                        () -> request(2, List.of(KEYS[0].publicKey, KEYS[1].publicKey)));
        assertEquals("pqc_single_hybrid_extension", e.kind);
    }

    @Test
    void attachRefusesWrongSignatures() {
        MultiSignerHybridTx.SignRequest req =
                request(2, List.of(KEYS[0].publicKey, KEYS[0].publicKey));
        byte[] s0 = Pqc.pqcSign(KEYS[0].secretKey, req.signBytes);
        byte[] s2 = Pqc.pqcSign(KEYS[2].secretKey, req.signBytes);
        byte[] other = Arrays.copyOf(req.signBytes, req.signBytes.length + 1);
        Map<String, List<byte[]>> cases =
                Map.of(
                        "missing", List.of(),
                        "extra", List.of(s0, s0),
                        "foreign", List.of(s2),
                        "other bytes", List.of(Pqc.pqcSign(KEYS[0].secretKey, other)));
        cases.forEach(
                (name, sigs) ->
                        assertThrows(
                                MultiSignerHybridException.class,
                                () -> MultiSignerHybridTx.attachSignatures(req, sigs),
                                name));
    }

    @Test
    void weakOrMalformedKeyRefused() {
        byte[] weak = KEYS[1].publicKey.clone();
        Arrays.fill(weak, 32, weak.length, (byte) 0);
        var err =
                assertThrows(
                        MultiSignerHybridException.class,
                        () -> request(2, List.of(KEYS[0].publicKey, weak)));
        assertTrue(err.getMessage().contains("all zero"));
        var len =
                assertThrows(
                        MultiSignerHybridException.class,
                        () -> request(2, List.of(KEYS[0].publicKey, new byte[10])));
        assertTrue(len.getMessage().contains("2592"));
    }
}
