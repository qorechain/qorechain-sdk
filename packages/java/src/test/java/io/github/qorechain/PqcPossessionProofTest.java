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
import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.accounts.Account;
import io.github.qorechain.accounts.Accounts;
import io.github.qorechain.messages.Messages;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.pqc.KeyIntegrity;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.StdFee;
import io.github.qorechain.tx.TxError;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** MsgProvePQCKeyPossession: encoding, the builder's proof, and ensurePqcPossessionProven. */
class PqcPossessionProofTest {

    private static final String TYPE_URL = "/qorechain.pqc.v1.MsgProvePQCKeyPossession";
    private static final String MNEMONIC =
            "test test test test test test test test test test test junk";
    private static final String CHAIN_ID = "qorechain-diana";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final List<byte[]> broadcastTxs = new ArrayList<>();
    private final List<String> accountReads = new ArrayList<>();
    private volatile String accountBody = "{\"found\":false}";
    private volatile String featureEnabled = "true";
    private volatile boolean listFeature = true;

    @BeforeEach
    void start() throws IOException {
        PqcDx.clearPqcStatusCache();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        TxInclusionStub.install(server);
        server.createContext(
                "/qorechain/pqc/v1/account/",
                ex -> {
                    accountReads.add(ex.getRequestURI().getPath());
                    respond(ex, accountBody);
                });
        server.createContext(
                "/qorechain/pqc/v1/protocol_features",
                ex ->
                        respond(
                                ex,
                                listFeature
                                        ? "{\"features\":[{\"name\":\"pqc-possession-proof\",\"enabled\":"
                                                + featureEnabled
                                                + ",\"known\":true,\"staged\":false}],\"height\":\"10\"}"
                                        : "{\"features\":[{\"name\":\"other\",\"enabled\":true}],\"height\":\"10\"}"));
        server.createContext(
                "/cosmos/base/tendermint/v1beta1/node_info",
                ex -> respond(ex, "{\"default_node_info\":{\"network\":\"" + CHAIN_ID + "\"}}"));
        server.createContext(
                "/",
                ex -> {
                    JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
                    String included = TxInclusionStub.rpcAnswer(req);
                    if (included != null) {
                        respond(ex, included);
                        return;
                    }
                    if (req.path("method").asText().startsWith("broadcast_tx")) {
                        broadcastTxs.add(
                                Base64.getDecoder().decode(req.path("params").path(0).asText()));
                    }
                    respond(
                            ex,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"code\":0,\"hash\":\"CAFE\",\"log\":\"\"}}");
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, String b) throws IOException {
        byte[] bytes = b.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private PqcDx.Signer signer(PqcKeypair kp) {
        Account acct = Accounts.deriveNativeAccount(MNEMONIC, 0);
        PqcDx.Signer s = new PqcDx.Signer();
        s.sender = acct.address;
        s.secp256k1PrivateKey = acct.privateKey;
        s.secp256k1PublicKey = acct.publicKey;
        s.pqcKeypair = kp;
        s.fee = StdFee.of("uqor", "5000", "200000");
        s.accountNumber = 7;
        s.sequence = 3;
        s.signBytesMode = io.github.qorechain.tx.SignBytes.Mode.V2;
        s.restUrl = baseUrl;
        return s;
    }

    private static String registered(byte[] key, String proven) {
        return "{\"found\":true,\"account\":{\"address\":\"x\",\"public_key\":\""
                + Base64.getEncoder().encodeToString(key)
                + "\",\"algorithm_id\":\"ALGORITHM_DILITHIUM5\""
                + (proven == null ? "" : ",\"possession_proven\":" + proven)
                + "}}";
    }

    // ---- encoding ----

    @Test
    void messageEncodesToGoldenBytesAndRoundTripsThroughTheRegistry() throws Exception {
        String sender = "qor1abc";
        byte[] proof = {1, 2, 3};
        TypedMessage tm =
                QorechainMessages.pqc.provePqcKeyPossession(
                        qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession.newBuilder()
                                .setSender(sender)
                                .setProofOfPossession(ByteString.copyFrom(proof))
                                .build());
        assertEquals(TYPE_URL, tm.typeUrl);
        ByteArrayOutputStream want = new ByteArrayOutputStream();
        want.write(0x0a);
        want.write(sender.length());
        want.write(sender.getBytes(StandardCharsets.UTF_8));
        want.write(0x12);
        want.write(proof.length);
        want.write(proof);
        Any any = Messages.pack(tm);
        assertEquals(TYPE_URL, any.getTypeUrl());
        assertArrayEquals(want.toByteArray(), any.getValue().toByteArray());
        assertTrue(Messages.isRegistered(TYPE_URL));
        qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession back =
                (qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession) Messages.unpack(any);
        assertEquals(sender, back.getSender());
        assertArrayEquals(proof, back.getProofOfPossession().toByteArray());
    }

    @Test
    void builderSignsAProofThatVerifiesAgainstTheKey() throws Exception {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        String addr = Accounts.deriveNativeAccount(MNEMONIC, 0).address;
        TypedMessage tm = PqcDx.buildProvePqcKeyPossessionMsg(addr, kp, CHAIN_ID);
        assertEquals(TYPE_URL, tm.typeUrl);
        qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession m =
                (qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession) Messages.unpack(Messages.pack(tm));
        assertEquals(addr, m.getSender());
        byte[] proof = m.getProofOfPossession().toByteArray();
        assertTrue(KeyIntegrity.verifyProofOfPossession(CHAIN_ID, addr, kp.publicKey, proof));
        // Same bytes as the registration proof.
        assertArrayEquals(KeyIntegrity.signProofOfPossession(CHAIN_ID, addr, kp), proof);
        assertFalse(KeyIntegrity.verifyProofOfPossession("qorechain-vladi", addr, kp.publicKey, proof));
    }

    @Test
    void builderRefusesMissingInputsAndADegenerateKey() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        assertThrows(IllegalArgumentException.class, () -> PqcDx.buildProvePqcKeyPossessionMsg("", kp, CHAIN_ID));
        assertThrows(IllegalArgumentException.class, () -> PqcDx.buildProvePqcKeyPossessionMsg("qor1x", kp, ""));
        byte[] degenerate = new byte[Pqc.ML_DSA_87_PUBLIC_KEY_LENGTH];
        degenerate[0] = 1;
        PqcKeypair bad = new PqcKeypair(degenerate, kp.secretKey);
        assertThrows(IllegalArgumentException.class, () -> PqcDx.buildProvePqcKeyPossessionMsg("qor1x", bad, CHAIN_ID));
    }

    // ---- ensurePqcPossessionProven ----

    @Test
    void provenKeySendsNothing() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        accountBody = registered(kp.publicKey, "true");
        PqcDx.ProveResult r = PqcDx.ensurePqcPossessionProven(signer(kp), new Broadcaster(baseUrl), null);
        assertTrue(r.alreadyProven);
        assertNull(r.txHash);
        assertNull(r.result);
        assertEquals(0, broadcastTxs.size());
    }

    @Test
    void unprovenKeySendsOneHybridProof() throws Exception {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.Signer s = signer(kp);
        // A stale cached "unproven" answer must not hide a fresh read.
        accountBody = registered(kp.publicKey, "true");
        PqcDx.fetchPqcStatus(baseUrl, s.sender);
        accountBody = registered(kp.publicKey, "false");
        PqcDx.clearPqcStatusCache();
        PqcDx.fetchPqcStatus(baseUrl, s.sender);
        PqcDx.ProveResult r = PqcDx.ensurePqcPossessionProven(s, new Broadcaster(baseUrl), null);
        assertFalse(r.alreadyProven);
        assertEquals("CAFE", r.txHash);
        assertEquals(1, broadcastTxs.size());

        cosmos.tx.v1beta1.TxOuterClass.TxRaw raw =
                cosmos.tx.v1beta1.TxOuterClass.TxRaw.parseFrom(broadcastTxs.get(0));
        cosmos.tx.v1beta1.TxOuterClass.TxBody body =
                cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(raw.getBodyBytes());
        assertEquals(1, body.getMessagesCount());
        assertEquals(TYPE_URL, body.getMessages(0).getTypeUrl());
        boolean hybrid = false;
        for (Any ext : body.getExtensionOptionsList()) {
            hybrid |= ext.getTypeUrl().equals(Pqc.HYBRID_SIG_TYPE_URL);
        }
        assertTrue(hybrid, "sent hybrid-signed");
        qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession m =
                (qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession) Messages.unpack(body.getMessages(0));
        assertEquals(s.sender, m.getSender());
        assertTrue(KeyIntegrity.verifyProofOfPossession(
                CHAIN_ID, s.sender, kp.publicKey, m.getProofOfPossession().toByteArray()));
    }

    @Test
    void absentFlagIsTreatedAsUnproven() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        accountBody = registered(kp.publicKey, null);
        PqcDx.ProveResult r = PqcDx.ensurePqcPossessionProven(signer(kp), new Broadcaster(baseUrl), null);
        assertFalse(r.alreadyProven);
        assertEquals(1, broadcastTxs.size());
    }

    @Test
    void anotherRegisteredKeyIsAMismatch() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        byte[] seed = new byte[32];
        seed[0] = 9;
        PqcKeypair other = Pqc.generatePqcKeypair(seed);
        accountBody = registered(other.publicKey, "false");
        assertThrows(
                PqcDx.PqcKeyMismatchException.class,
                () -> PqcDx.ensurePqcPossessionProven(signer(kp), new Broadcaster(baseUrl), null));
        assertEquals(0, broadcastTxs.size());
    }

    @Test
    void notRegisteredPointsToEnsurePqcRegistered() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        accountBody = "{\"found\":false}";
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> PqcDx.ensurePqcPossessionProven(signer(kp), new Broadcaster(baseUrl), null));
        assertTrue(e.getMessage().contains("ensurePqcRegistered"), e.getMessage());
        assertEquals(0, broadcastTxs.size());
    }

    @Test
    void featureOffOrUnlistedSendsNothing() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        accountBody = registered(kp.publicKey, "false");
        featureEnabled = "false";
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> PqcDx.ensurePqcPossessionProven(signer(kp), new Broadcaster(baseUrl), null));
        assertTrue(e.getMessage().contains("MsgProvePQCKeyPossession"), e.getMessage());
        listFeature = false;
        assertThrows(
                IllegalStateException.class,
                () -> PqcDx.ensurePqcPossessionProven(signer(kp), new Broadcaster(baseUrl), null));
        assertEquals(0, broadcastTxs.size());
    }

    @Test
    void configuredChainIdWinsOverTheNode() throws Exception {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        accountBody = registered(kp.publicKey, "false");
        PqcDx.Signer s = signer(kp);
        s.chainId = "qorechain-configured";
        PqcDx.ensurePqcPossessionProven(s, new Broadcaster(baseUrl), null);
        assertEquals(1, broadcastTxs.size());
        cosmos.tx.v1beta1.TxOuterClass.TxRaw raw =
                cosmos.tx.v1beta1.TxOuterClass.TxRaw.parseFrom(broadcastTxs.get(0));
        qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession m =
                (qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession) Messages.unpack(
                        cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(raw.getBodyBytes()).getMessages(0));
        assertTrue(KeyIntegrity.verifyProofOfPossession(
                "qorechain-configured", s.sender, kp.publicKey, m.getProofOfPossession().toByteArray()));
    }

    @Test
    void restIsRequired() {
        PqcKeypair kp = Pqc.generatePqcKeypair(new byte[32]);
        PqcDx.Signer s = signer(kp);
        s.restUrl = null;
        assertThrows(
                IllegalStateException.class,
                () -> PqcDx.ensurePqcPossessionProven(s, new Broadcaster(baseUrl), null));
    }

    @Test
    void code231HintNamesTheProvingHelper() {
        TxError.QoreTxException e = TxError.decode(231, "pqc", "PQC proof of possession does not verify", "H");
        assertTrue(e.getMessage().contains("ensurePqcPossessionProven"), e.getMessage());
        // A key already proven has its own kind and hint (chain v3.3.0).
        TxError.QoreTxException p = TxError.decode(231, "pqc", "the key of x is already proven", "H");
        assertTrue(p.getMessage().contains("already proven; nothing to send"), p.getMessage());
    }
}
