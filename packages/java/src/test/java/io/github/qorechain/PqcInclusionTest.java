package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.accounts.Account;
import io.github.qorechain.accounts.Accounts;
import io.github.qorechain.pqc.KeyIntegrity;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.StdFee;
import io.github.qorechain.tx.TxError;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The ensure helpers wait for the block, not only for CheckTx: a registration or a proof can
 * pass CheckTx and still be refused in the block (pqc 231, with the fee charged).
 */
class PqcInclusionTest {

    private static final String MNEMONIC =
            "test test test test test test test test test test test junk";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final PqcKeypair MINE = Pqc.generatePqcKeypair(fill(2));
    private static final String REFUSED_231 =
            "{\"code\":231,\"codespace\":\"pqc\",\"log\":\"PQC proof of possession does not verify\"}";

    private HttpServer server;
    private String baseUrl;
    private volatile String accountBody = "{\"found\":false}";
    /** The delivered result, or null while the tx is not in a block. */
    private volatile String delivered = "{\"code\":0}";
    /** Answer "not found" this many times before the delivered result. */
    private volatile int pendingReads = 0;
    private final AtomicInteger restTxReads = new AtomicInteger();
    private final AtomicInteger rpcTxReads = new AtomicInteger();
    private final List<String> broadcasts = new ArrayList<>();

    private static byte[] fill(int b) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) b);
        return seed;
    }

    @BeforeEach
    void start() throws IOException {
        PqcDx.clearPqcStatusCache();
        PqcDx.clearProofOfPossessionCache();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/qorechain/pqc/v1/account/", ex -> respond(ex, 200, accountBody));
        server.createContext(
                "/qorechain/pqc/v1/protocol_features",
                ex ->
                        respond(
                                ex,
                                200,
                                "{\"features\":["
                                        + "{\"name\":\"pqc-possession-flag\",\"enabled\":true,\"known\":true},"
                                        + "{\"name\":\"pqc-possession-proof\",\"enabled\":true,\"known\":true}"
                                        + "],\"height\":\"10\"}"));
        server.createContext(
                "/cosmos/tx/v1beta1/txs/",
                ex -> {
                    String hash = ex.getRequestURI().getPath().replaceAll(".*/", "");
                    if (restTxReads.getAndIncrement() < pendingReads || delivered == null) {
                        respond(ex, 404, "{\"code\":5,\"message\":\"tx not found: " + hash + "\"}");
                        return;
                    }
                    JsonNode d = MAPPER.readTree(delivered);
                    respond(
                            ex,
                            200,
                            "{\"tx_response\":{\"txhash\":\"" + hash + "\",\"height\":\"12\",\"code\":"
                                    + d.path("code").asInt()
                                    + ",\"codespace\":\"" + d.path("codespace").asText("")
                                    + "\",\"raw_log\":\"" + d.path("log").asText("") + "\"}}");
                });
        server.createContext(
                "/",
                ex -> {
                    JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
                    String method = req.path("method").asText();
                    if (method.startsWith("broadcast_tx")) {
                        synchronized (broadcasts) {
                            broadcasts.add(method);
                        }
                        respond(
                                ex,
                                200,
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"code\":0,\"hash\":\"C0FFEE\",\"log\":\"\"}}");
                    } else if ("tx".equals(method)) {
                        if (rpcTxReads.getAndIncrement() < pendingReads || delivered == null) {
                            respond(
                                    ex,
                                    200,
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,"
                                            + "\"message\":\"Internal error\",\"data\":\"tx (C0FFEE) not found\"}}");
                            return;
                        }
                        respond(
                                ex,
                                200,
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"hash\":\"C0FFEE\",\"height\":\"12\","
                                        + "\"tx_result\":" + delivered + "}}");
                    } else {
                        respond(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}");
                    }
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String b) throws IOException {
        byte[] bytes = b.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private PqcDx.Signer signer(boolean withRest) {
        Account acct = Accounts.deriveNativeAccount(MNEMONIC, 0);
        PqcDx.Signer s = new PqcDx.Signer();
        s.sender = acct.address;
        s.secp256k1PrivateKey = acct.privateKey;
        s.secp256k1PublicKey = acct.publicKey;
        s.pqcKeypair = MINE;
        s.fee = StdFee.of("uqor", "5000", "200000");
        s.chainId = "qorechain-diana";
        s.accountNumber = 7;
        s.sequence = 3;
        s.signBytesMode = io.github.qorechain.tx.SignBytes.Mode.V2;
        s.waitPollIntervalMs = 10;
        if (withRest) {
            s.restUrl = baseUrl;
        }
        return s;
    }

    private Broadcaster bc() {
        return new Broadcaster(baseUrl);
    }

    private static PqcDx.EnsureOptions forced() {
        PqcDx.EnsureOptions o = new PqcDx.EnsureOptions();
        o.force = true;
        o.attachProofOfPossession = Boolean.TRUE;
        return o;
    }

    private static String registered(byte[] key, boolean proven) {
        return "{\"found\":true,\"account\":{\"public_key\":\""
                + Base64.getEncoder().encodeToString(key)
                + "\",\"algorithm_id\":1,\"possession_proven\":" + proven + "}}";
    }

    @Test
    void registrationRefusedInTheBlockThrowsTheDecodedError() {
        delivered = REFUSED_231;
        TxError.QoreTxException e =
                assertThrows(
                        TxError.QoreTxException.class,
                        () -> PqcDx.ensurePqcRegistered(signer(true), bc(), null, null));
        assertEquals(231, e.code);
        assertEquals("pqc", e.codespace);
        assertEquals("pqc_proof_of_possession_invalid", e.kind);
        assertEquals("C0FFEE", e.txHash);
        assertEquals(1, broadcasts.size());
    }

    @Test
    void registrationIncludedWithCodeZeroReturnsTheHashAfterPolling() {
        pendingReads = 2;
        PqcDx.EnsureResult r = PqcDx.ensurePqcRegistered(signer(true), bc(), null, null);
        assertFalse(r.alreadyRegistered);
        assertEquals("C0FFEE", r.txHash);
        assertEquals(3, restTxReads.get());
    }

    @Test
    void withoutRestTheTxIsReadOverRpc() {
        delivered = REFUSED_231;
        TxError.QoreTxException e =
                assertThrows(
                        TxError.QoreTxException.class,
                        () -> PqcDx.ensurePqcRegistered(signer(false), bc(), null, forced()));
        assertEquals(231, e.code);
        assertTrue(rpcTxReads.get() >= 1);
        assertEquals(0, restTxReads.get());
    }

    @Test
    void neverIncludedTimesOut() {
        delivered = null;
        PqcDx.Signer s = signer(true);
        s.waitTimeoutMs = 50;
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> PqcDx.ensurePqcRegistered(s, bc(), null, null));
        assertTrue(e.getMessage().contains("C0FFEE"), e.getMessage());
    }

    @Test
    void alreadyRegisteredInTheBlockStillCountsAsRegistered() {
        delivered = "{\"code\":7,\"codespace\":\"pqc\",\"log\":\"PQC account already registered\"}";
        PqcDx.EnsureResult r = PqcDx.ensurePqcRegistered(signer(true), bc(), null, null);
        assertTrue(r.alreadyRegistered);
    }

    @Test
    void possessionProofRefusedInTheBlockThrows() {
        accountBody = registered(MINE.publicKey, false);
        delivered = REFUSED_231;
        TxError.QoreTxException e =
                assertThrows(
                        TxError.QoreTxException.class,
                        () -> PqcDx.ensurePqcPossessionProven(signer(true), bc(), null));
        assertEquals(231, e.code);
    }

    @Test
    void possessionAlreadyProvenInTheBlockCountsAsProven() {
        accountBody = registered(MINE.publicKey, false);
        delivered = "{\"code\":231,\"codespace\":\"pqc\",\"log\":\"failed to execute message; message index: 0:"
                + " the key of qor1x is already proven: PQC proof of possession does not verify\"}";
        PqcDx.ProveResult r = PqcDx.ensurePqcPossessionProven(signer(true), bc(), null);
        assertTrue(r.alreadyProven);
        assertEquals(1, broadcasts.size());
    }

    @Test
    void provenKeyIsSkippedWithoutSending() {
        accountBody = registered(MINE.publicKey, true);
        PqcDx.ProveResult r = PqcDx.ensurePqcPossessionProven(signer(true), bc(), null);
        assertTrue(r.alreadyProven);
        assertEquals(0, broadcasts.size());
    }

    @Test
    void proofWithoutAChainIdIsRefusedClearly() {
        PqcDx.Signer s = signer(true);
        PqcDx.EnsureOptions o = new PqcDx.EnsureOptions();
        o.proofOfPossession =
                io.github.qorechain.pqc.KeyIntegrity.signProofOfPossession("qorechain-diana", s.sender, MINE);
        s.chainId = null;
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> PqcDx.buildRegisterPqcKeyMsg(s, o));
        assertTrue(e.getMessage().contains("chain id"), e.getMessage());
        s.chainId = "qorechain-diana";
        PqcDx.buildRegisterPqcKeyMsg(s, o);
    }

    @Test
    void possessionProofIncludedReturnsTheHash() {
        accountBody = registered(MINE.publicKey, false);
        PqcDx.ProveResult r = PqcDx.ensurePqcPossessionProven(signer(true), bc(), null);
        assertFalse(r.alreadyProven);
        assertEquals("C0FFEE", r.txHash);
        assertEquals(1, restTxReads.get());
    }

    // ------------------------------------------------------------------
    // Proofs of possession are checked locally before anything is sent: a
    // proof the block would refuse still costs the fee.
    // ------------------------------------------------------------------

    private static final String OTHER_ACCOUNT = "qor1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq";

    /** The bytes a multisig member key signs: another domain than the proof of possession. */
    private static byte[] multisigMemberBytes(String chainId, String account, byte[] publicKey) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(("qorechain-pqc-multisig-pop-v1|" + chainId + "|").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(new byte[] {0, 0, 0, 1});
        out.writeBytes(("|" + account + "|").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(publicKey);
        return out.toByteArray();
    }

    private PqcDx.EnsureOptions withProof(byte[] proof) {
        PqcDx.EnsureOptions o = new PqcDx.EnsureOptions();
        o.proofOfPossession = proof;
        return o;
    }

    private void refusedLocally(byte[] proof) {
        KeyIntegrity.ProofOfPossessionMismatchException e =
                assertThrows(
                        KeyIntegrity.ProofOfPossessionMismatchException.class,
                        () -> PqcDx.ensurePqcRegistered(signer(true), bc(), null, withProof(proof)));
        assertEquals("pqc_proof_of_possession_mismatch", e.kind);
        assertTrue(e.getMessage().contains("not for this account, key and message"), e.getMessage());
        assertEquals(0, broadcasts.size());
    }

    @Test
    void popValidProofPassesAndIsSent() {
        PqcDx.Signer s = signer(true);
        byte[] proof = KeyIntegrity.signProofOfPossession(s.chainId, s.sender, MINE);
        KeyIntegrity.assertProofOfPossession(s.chainId, s.sender, MINE.publicKey, proof);
        PqcDx.EnsureResult r = PqcDx.ensurePqcRegistered(s, bc(), null, withProof(proof));
        assertEquals("C0FFEE", r.txHash);
        assertEquals(1, broadcasts.size());
    }

    @Test
    void popProofForAnotherAccountIsRefusedAndNothingIsSent() {
        refusedLocally(KeyIntegrity.signProofOfPossession("qorechain-diana", OTHER_ACCOUNT, MINE));
    }

    @Test
    void popProofOverMultisigMemberBytesIsRefused() {
        PqcDx.Signer s = signer(true);
        refusedLocally(Pqc.pqcSign(MINE.secretKey, multisigMemberBytes(s.chainId, s.sender, MINE.publicKey)));
    }

    @Test
    void popCorruptedProofIsRefused() {
        PqcDx.Signer s = signer(true);
        byte[] proof = KeyIntegrity.signProofOfPossession(s.chainId, s.sender, MINE);
        proof[10] ^= (byte) 0xff;
        refusedLocally(proof);
    }

    @Test
    void popMismatchedKeypairIsRefusedForTheProofOfPossession() {
        accountBody = registered(MINE.publicKey, false);
        PqcDx.Signer s = signer(true);
        PqcKeypair other = Pqc.generatePqcKeypair(fill(9));
        s.pqcKeypair = new PqcKeypair(MINE.publicKey, other.secretKey);
        assertThrows(
                KeyIntegrity.ProofOfPossessionMismatchException.class,
                () -> PqcDx.ensurePqcPossessionProven(s, bc(), null));
        assertEquals(0, broadcasts.size());
    }
}
