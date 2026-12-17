package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Any;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.accounts.Account;
import io.github.qorechain.accounts.Accounts;
import io.github.qorechain.messages.Messages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.pqc.KeyIntegrity;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcAlgorithm;
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.query.QorClient;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.StdFee;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** PqcDx: status reads via qor_getPQCKeyStatus, idempotent ensurePqcRegistered, migrate. */
class PqcDxTest {

    private static final String MNEMONIC =
            "test test test test test test test test test test test junk";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final List<byte[]> broadcastTxs = new ArrayList<>();
    private final List<String> rpcMethods = new ArrayList<>();
    private final List<JsonNode> rpcParams = new ArrayList<>();

    /** Controls what qor_getPQCKeyStatus returns; set per-test. */
    private volatile String statusResultJson = "{\"registered\":false}";
    /** What the REST status route answers (HTTP status, body); set per-test. */
    private volatile int restStatus = 200;
    private volatile String restBody = "{\"found\":false,\"account\":null}";
    private final List<String> restPaths = new ArrayList<>();
    /** The v3.2.3 applied height the upgrade route reports; set per-test. */
    private volatile String v323Height = "0";
    /** The broadcast result (code, log); set per-test. */
    private volatile String broadcastResult = "{\"code\":0,\"hash\":\"DEADBEEF\",\"log\":\"\"}";

    @BeforeEach
    void start() throws IOException {
        broadcastTxs.clear();
        rpcMethods.clear();
        rpcParams.clear();
        restPaths.clear();
        PqcDx.clearPqcStatusCache();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        TxInclusionStub.install(server);
        io.github.qorechain.query.ChainUpgrades.clearCache();
        server.createContext(
                "/cosmos/upgrade/v1beta1/applied_plan/",
                ex -> {
                    String plan = ex.getRequestURI().getPath().replaceAll(".*/", "");
                    byte[] bytes =
                            ("{\"height\":\"" + ("v3.2.3".equals(plan) ? v323Height : "0") + "\"}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("content-type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/qorechain/pqc/v1/account/",
                ex -> {
                    restPaths.add(ex.getRequestURI().getPath());
                    byte[] bytes = restBody.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("content-type", "application/json");
                    ex.sendResponseHeaders(restStatus, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/",
                ex -> {
                    byte[] body = ex.getRequestBody().readAllBytes();
                    JsonNode req = MAPPER.readTree(body);
                    String included = TxInclusionStub.rpcAnswer(req);
                    if (included != null) {
                        respond(ex, included);
                        return;
                    }
                    String method = req.path("method").asText();
                    rpcMethods.add(method);
                    rpcParams.add(req.path("params"));
                    if (method.startsWith("broadcast_tx")) {
                        String txB64 = req.path("params").path(0).asText();
                        broadcastTxs.add(java.util.Base64.getDecoder().decode(txB64));
                        respond(
                                ex,
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":" + broadcastResult + "}");
                    } else {
                        // qor_getPQCKeyStatus
                        respond(
                                ex,
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":" + statusResultJson + "}");
                    }
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, String b) throws IOException {
        byte[] bytes = b.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private QorClient qor() {
        return new QorClient(baseUrl);
    }

    private PqcDx.Signer signer(PqcKeypair pqc) {
        Account acct = Accounts.deriveNativeAccount(MNEMONIC, 0);
        PqcDx.Signer s = new PqcDx.Signer();
        s.sender = acct.address;
        s.secp256k1PrivateKey = acct.privateKey;
        s.secp256k1PublicKey = acct.publicKey;
        s.pqcKeypair = pqc;
        s.fee = StdFee.of("uqor", "5000", "200000");
        s.chainId = "qorechain-diana";
        s.accountNumber = 7;
        s.sequence = 3;
        s.signBytesMode = io.github.qorechain.tx.SignBytes.Mode.V2;
        return s;
    }

    // ---- Reads ----

    @Test
    void isPqcRegisteredFalseWhenNotRegistered() {
        statusResultJson = "{\"registered\":false}";
        assertFalse(PqcDx.isPqcRegistered(qor(), "qor1addr"));
        assertTrue(rpcMethods.contains("qor_getPQCKeyStatus"));
    }

    @Test
    void isPqcRegisteredTrueWhenRegistered() {
        statusResultJson = "{\"registered\":true}";
        assertTrue(PqcDx.isPqcRegistered(qor(), "qor1addr"));
    }

    @Test
    void getPqcStatusNormalizesSnakeCaseAndHexPubkey() {
        statusResultJson =
                "{\"registered\":\"true\",\"algorithm_id\":\"1\",\"public_key\":\"0x0a0b0c\"}";
        PqcDx.PqcStatus st = PqcDx.getPqcStatus(qor(), "qor1addr");
        assertTrue(st.registered);
        assertEquals(PqcAlgorithm.ALGORITHM_DILITHIUM5, st.algorithmId);
        assertArrayEquals(new byte[] {0x0a, 0x0b, 0x0c}, st.pubkey);
    }

    private static final String LIVE_ADDR = "qor16zaknu6paaazt073zswlrdppt0efc5prfajezj";
    private static final String LIVE_EVM = "0xd0bb69f341ef7a25bfd1141df1b4215bf29c5023";
    private static final byte[] LIVE_KEY = new byte[2592];

    static {
        for (int i = 0; i < LIVE_KEY.length; i++) {
            LIVE_KEY[i] = (byte) (i * 31 + 7);
        }
    }

    /** The node's answer for a registered key, in the shape the network sends. */
    private static String foundAnswer(String publicKeyJson) {
        return "{\"found\":true,\"account\":{\"address\":\"" + LIVE_ADDR + "\","
                + "\"public_key\":" + publicKeyJson + ","
                + "\"algorithm_id\":1,\"algorithm_name\":\"dilithium5\","
                + "\"ecdsa_pubkey\":\"A5u9tC5ljKQayAevNV8lmHaPUmIYDGOapedwNY+DDB8w\","
                + "\"key_type\":\"hybrid\",\"created_at_height\":11870182,"
                + "\"classical_key_source\":\"auth_account\",\"possession_proven\":true}}";
    }

    @Test
    void getPqcStatusReadsTheFoundAnswerWithABase64Key() {
        statusResultJson =
                foundAnswer("\"" + java.util.Base64.getEncoder().encodeToString(LIVE_KEY) + "\"");
        PqcDx.PqcStatus st = PqcDx.getPqcStatus(qor(), LIVE_ADDR);
        assertTrue(st.registered);
        assertEquals(PqcAlgorithm.ALGORITHM_DILITHIUM5, st.algorithmId);
        assertArrayEquals(LIVE_KEY, st.pubkey);
        assertEquals(Boolean.TRUE, st.possessionProven);
        assertTrue(PqcDx.isPqcRegistered(qor(), LIVE_ADDR));
        assertEquals(Boolean.TRUE, PqcDx.isRegisteredPqcKey(st, LIVE_KEY));
    }

    @Test
    void getPqcStatusReadsABase64KeyThatLooksLikeHex() {
        // "abcd" is valid hex and valid base64; the found shape carries base64.
        statusResultJson = foundAnswer("\"abcd\"");
        assertArrayEquals(
                java.util.Base64.getDecoder().decode("abcd"),
                PqcDx.getPqcStatus(qor(), LIVE_ADDR).pubkey);
        // URL-safe and unpadded base64 also read.
        statusResultJson = foundAnswer("\"-_8\"");
        assertArrayEquals(new byte[] {(byte) 0xfb, (byte) 0xff}, PqcDx.getPqcStatus(qor(), LIVE_ADDR).pubkey);
    }

    @Test
    void getPqcStatusReadsAnEmptyAnswerAsNotRegistered() {
        // The node answers {} for an address without a key.
        statusResultJson = "{}";
        PqcDx.PqcStatus st = PqcDx.getPqcStatus(qor(), "qor1addr");
        assertFalse(st.registered);
        assertNull(st.pubkey);
        assertFalse(PqcDx.isPqcRegistered(qor(), "qor1addr"));
    }

    @Test
    void getPqcStatusReadsFoundFalseAsNotRegistered() {
        statusResultJson = "{\"found\":false}";
        assertFalse(PqcDx.getPqcStatus(qor(), "qor1addr").registered);
        statusResultJson = "{\"found\":false,\"account\":null}";
        assertFalse(PqcDx.getPqcStatus(qor(), "qor1addr").registered);
    }

    @Test
    void getPqcStatusSendsTheQorAddressForA0xAddress() {
        statusResultJson =
                foundAnswer("\"" + java.util.Base64.getEncoder().encodeToString(LIVE_KEY) + "\"");
        assertTrue(PqcDx.getPqcStatus(qor(), LIVE_EVM).registered);
        assertTrue(PqcDx.isPqcRegistered(qor(), LIVE_EVM.toUpperCase().replace("0X", "0x")));
        assertEquals(2, rpcParams.size());
        for (JsonNode params : rpcParams) {
            assertEquals(LIVE_ADDR, params.get(0).asText());
        }
        assertThrows(RuntimeException.class, () -> PqcDx.getPqcStatus(qor(), "0xzz"));
    }

    @Test
    void fetchPqcStatusSendsTheQorAddressForA0xAddress() {
        restBody = "{\"found\":false,\"account\":null}";
        assertFalse(PqcDx.fetchPqcStatus(baseUrl, LIVE_EVM).registered);
        assertEquals(List.of("/qorechain/pqc/v1/account/" + LIVE_ADDR), restPaths);
    }

    @Test
    void getPqcStatusRefusesUnreadableAnswers() {
        String[] unreadable = {
            "null",
            "[]",
            "[{\"found\":true}]",
            "\"registered\"",
            "1",
            "{\"found\":\"yes\"}",
            "{\"found\":null}",
            "{\"found\":true}",
            "{\"found\":true,\"account\":null}",
            "{\"found\":true,\"account\":\"x\"}",
            "{\"found\":true,\"account\":{\"address\":\"" + LIVE_ADDR + "\"}}",
            foundAnswer("\"\""),
            foundAnswer("null"),
            foundAnswer("12"),
            foundAnswer("\"not base64 !!\""),
            "{\"status\":\"ok\"}",
        };
        for (String answer : unreadable) {
            statusResultJson = answer;
            assertThrows(
                    IllegalStateException.class,
                    () -> PqcDx.getPqcStatus(qor(), "qor1addr"),
                    answer);
        }
    }

    @Test
    void getPqcStatusRefusesAnAnswerWithoutARegistrationFlag() {
        // A key without registered / isRegistered / is_registered is unknown, not "false".
        statusResultJson = "{\"public_key\":\"0x0a0b0c\",\"algorithm_id\":1}";
        assertThrows(IllegalStateException.class, () -> PqcDx.getPqcStatus(qor(), "qor1addr"));
        assertThrows(IllegalStateException.class, () -> PqcDx.isPqcRegistered(qor(), "qor1addr"));
        // Each flag spelling is an answer.
        statusResultJson = "{\"isRegistered\":true}";
        assertTrue(PqcDx.getPqcStatus(qor(), "qor1addr").registered);
        statusResultJson = "{\"is_registered\":false}";
        assertFalse(PqcDx.getPqcStatus(qor(), "qor1addr").registered);
    }

    // ---- ensurePqcRegistered ----

    @Test
    void ensureSkipsBroadcastWhenAlreadyRegistered() {
        statusResultJson = "{\"registered\":true,\"algorithm_id\":1}";
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.EnsureResult r =
                PqcDx.ensurePqcRegistered(signer(kp), new Broadcaster(baseUrl), qor(), null);
        assertTrue(r.alreadyRegistered);
        assertNull(r.txHash);
        assertEquals(0, broadcastTxs.size());
        assertTrue(rpcMethods.contains("qor_getPQCKeyStatus"));
        assertFalse(rpcMethods.stream().anyMatch(m -> m.startsWith("broadcast_tx")));
    }

    @Test
    void ensureBroadcastsRegisterMsgWhenMissing() throws Exception {
        statusResultJson = "{\"registered\":false}";
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        Account acct = Accounts.deriveNativeAccount(MNEMONIC, 0);

        PqcDx.EnsureResult r =
                PqcDx.ensurePqcRegistered(signer(kp), new Broadcaster(baseUrl), qor(), null);

        assertFalse(r.alreadyRegistered);
        assertEquals("DEADBEEF", r.txHash);
        assertEquals(1, broadcastTxs.size());

        // Decode the broadcast tx and verify the single MsgRegisterPQCKeyV2 + fields.
        qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2 msg = soleRegisterMsg(broadcastTxs.get(0));
        assertEquals(acct.address, msg.getSender());
        assertArrayEquals(kp.publicKey, msg.getPublicKey().toByteArray());
        assertEquals(PqcAlgorithm.ALGORITHM_DILITHIUM5, msg.getAlgorithmId());
        assertArrayEquals(acct.publicKey, msg.getEcdsaPubkey().toByteArray());
        assertEquals("hybrid", msg.getKeyType());
    }

    @Test
    void ensureRefusesToRegisterBlind() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        assertThrows(
                IllegalStateException.class,
                () -> PqcDx.ensurePqcRegistered(signer(kp), new Broadcaster(baseUrl), null, null));
        assertEquals(0, broadcastTxs.size());
    }

    @Test
    void ensureRegistersWithoutCheckOnlyWhenForced() {
        PqcDx.EnsureOptions o = new PqcDx.EnsureOptions();
        o.force = true;
        PqcDx.EnsureResult r =
                PqcDx.ensurePqcRegistered(
                        signer(Pqc.generatePqcKeypair(new byte[32])), new Broadcaster(baseUrl), null, o);
        assertFalse(r.alreadyRegistered);
        assertEquals(1, broadcastTxs.size());
    }

    @Test
    void ensureChecksOverRestAndCachesAPositiveAnswer() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        restBody =
                "{\"found\":true,\"account\":{\"public_key\":\""
                        + java.util.Base64.getEncoder().encodeToString(kp.publicKey)
                        + "\"}}";
        PqcDx.Signer s = signer(kp);
        s.restUrl = baseUrl + "/";
        assertTrue(PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null).alreadyRegistered);
        assertTrue(PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null).alreadyRegistered);
        assertEquals(0, broadcastTxs.size());
        assertEquals(List.of("/qorechain/pqc/v1/account/" + s.sender), restPaths);
    }

    @Test
    void ensureRegistersOverRestWhenNotFound() {
        PqcDx.Signer s = signer(Pqc.generatePqcKeypair(new byte[32]));
        s.restUrl = baseUrl;
        assertFalse(PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null).alreadyRegistered);
        assertEquals(1, broadcastTxs.size());
    }

    @Test
    void ensureNeverRegistersOnAnUnclearAnswer() {
        restStatus = 501;
        restBody = "{\"code\":12,\"message\":\"Not Implemented\"}";
        PqcDx.Signer s = signer(Pqc.generatePqcKeypair(new byte[32]));
        s.restUrl = baseUrl;
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null));
        assertTrue(e.getMessage().contains("cannot tell"));
        assertTrue(restPaths.size() >= 2, "retried before giving up");
        assertEquals(0, broadcastTxs.size());
    }

    @Test
    void ensureTreatsAlreadyRegisteredRefusalAsSuccess() {
        broadcastResult = "{\"code\":7,\"codespace\":\"pqc\",\"hash\":\"AB\",\"log\":\"PQC account already registered\"}";
        PqcDx.Signer s = signer(Pqc.generatePqcKeypair(new byte[32]));
        s.restUrl = baseUrl;
        assertTrue(PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null).alreadyRegistered);
    }

    @Test
    void ensureHonorsExplicitEcdsaPubkeyAndKeyType() throws Exception {
        statusResultJson = "{\"registered\":false}";
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.EnsureOptions opts = new PqcDx.EnsureOptions();
        // An explicit empty key overrides the signer's own (the default). From
        // chain v3.2.2 a non-empty key must be the sender's, so an arbitrary one
        // is refused before broadcast (see V322Test).
        opts.ecdsaPubkey = new byte[0];
        opts.keyType = "pqc-only";

        PqcDx.ensurePqcRegistered(signer(kp), new Broadcaster(baseUrl), qor(), opts);

        qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2 msg = soleRegisterMsg(broadcastTxs.get(0));
        assertArrayEquals(new byte[0], msg.getEcdsaPubkey().toByteArray());
        assertEquals("pqc-only", msg.getKeyType());
    }

    @Test
    void ensureUsesPreReadStatusWithoutRpc() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.EnsureOptions opts = new PqcDx.EnsureOptions();
        opts.status = new PqcDx.PqcStatus(true, PqcAlgorithm.ALGORITHM_DILITHIUM5, null);

        PqcDx.EnsureResult r =
                PqcDx.ensurePqcRegistered(signer(kp), new Broadcaster(baseUrl), qor(), opts);
        assertTrue(r.alreadyRegistered);
        assertEquals(0, broadcastTxs.size());
        assertFalse(rpcMethods.contains("qor_getPQCKeyStatus"));
    }

    // ---- migratePqcKey ----

    @Test
    void migratePqcKeyBroadcastsMigrateMsg() throws Exception {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.MigrateOptions opts = new PqcDx.MigrateOptions();
        opts.oldPublicKey = new byte[] {0x01};
        opts.newPublicKey = new byte[] {0x02};
        opts.oldSignature = new byte[] {0x03};
        opts.newSignature = new byte[] {0x04};

        Broadcaster.Result r = PqcDx.migratePqcKey(signer(kp), new Broadcaster(baseUrl), opts);
        assertEquals("DEADBEEF", r.transactionHash);
        assertEquals(1, broadcastTxs.size());

        Any only = soleMessage(broadcastTxs.get(0));
        assertTrue(only.getTypeUrl().endsWith("MsgMigratePQCKey"));
        qorechain.pqc.v1.Tx.MsgMigratePQCKey msg =
                (qorechain.pqc.v1.Tx.MsgMigratePQCKey) Messages.unpack(only);
        assertArrayEquals(new byte[] {0x01}, msg.getOldPublicKey().toByteArray());
        assertArrayEquals(new byte[] {0x02}, msg.getNewPublicKey().toByteArray());
        assertEquals(PqcAlgorithm.ALGORITHM_DILITHIUM5, msg.getNewAlgorithmId());
    }

    // ---- migrateToHybrid ----

    @Test
    void migrateToHybridEnsuresThenSendsHybridTx() throws Exception {
        statusResultJson = "{\"registered\":false}";
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);

        PqcDx.HybridSendPath path =
                PqcDx.migrateToHybrid(signer(kp), new Broadcaster(baseUrl), qor(), null);
        assertFalse(path.alreadyRegistered);
        // This call sent the registration: nothing was compared.
        assertNull(path.keyVerified);
        assertEquals("DEADBEEF", path.registrationTxHash);
        // 1 broadcast so far: the registration tx.
        assertEquals(1, broadcastTxs.size());

        // Now send a hybrid bank tx; verify it carries the PQC extension.
        TypedMessage send =
                io.github.qorechain.tx.NativeTx.bankSend(
                        signer(kp).sender,
                        "qor1recipient",
                        List.of(new StdFee.Coin("uqor", "10")));
        Broadcaster.Result r = path.send(List.of(send));
        assertEquals("DEADBEEF", r.transactionHash);
        assertEquals(2, broadcastTxs.size());
        assertTrue(hasPqcExtension(broadcastTxs.get(1)));
    }

    // ---- decode helpers ----

    private static Any soleMessage(byte[] txRawBytes) throws Exception {
        cosmos.tx.v1beta1.TxOuterClass.TxRaw txRaw =
                cosmos.tx.v1beta1.TxOuterClass.TxRaw.parseFrom(txRawBytes);
        cosmos.tx.v1beta1.TxOuterClass.TxBody bodyMsg =
                cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(txRaw.getBodyBytes());
        assertEquals(1, bodyMsg.getMessagesCount());
        return bodyMsg.getMessages(0);
    }

    private static qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2 soleRegisterMsg(byte[] txRawBytes)
            throws Exception {
        Any only = soleMessage(txRawBytes);
        assertTrue(only.getTypeUrl().endsWith("MsgRegisterPQCKeyV2"));
        return (qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2) Messages.unpack(only);
    }

    private static boolean hasPqcExtension(byte[] txRawBytes) throws Exception {
        cosmos.tx.v1beta1.TxOuterClass.TxRaw txRaw =
                cosmos.tx.v1beta1.TxOuterClass.TxRaw.parseFrom(txRawBytes);
        cosmos.tx.v1beta1.TxOuterClass.TxBody bodyMsg =
                cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(txRaw.getBodyBytes());
        for (Any ext : bodyMsg.getExtensionOptionsList()) {
            if (ext.getTypeUrl().equals(Pqc.HYBRID_SIG_TYPE_URL)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void ensureAttachesProofOfPossessionOnceV323IsApplied() throws Exception {
        v323Height = "8003746";
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.Signer s = signer(kp);
        s.restUrl = baseUrl;
        PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null);
        qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2 msg = soleRegisterMsg(broadcastTxs.get(0));
        assertEquals(4627, msg.getProofOfPossession().size());
        assertTrue(KeyIntegrity.verifyProofOfPossession(
                s.chainId, s.sender, kp.publicKey, msg.getProofOfPossession().toByteArray()));
    }

    @Test
    void ensureLeavesProofOfPossessionOffBeforeV323() throws Exception {
        PqcDx.Signer s = signer(Pqc.generatePqcKeypair(new byte[32]));
        s.restUrl = baseUrl;
        PqcDx.ensurePqcRegistered(s, new Broadcaster(baseUrl), null, null);
        assertEquals(0, soleRegisterMsg(broadcastTxs.get(0)).getProofOfPossession().size());
    }
}
