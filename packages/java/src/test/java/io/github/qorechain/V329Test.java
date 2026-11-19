package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.bridge.Qcb;
import io.github.qorechain.evm.EvmWindowStatus;
import io.github.qorechain.messages.Messages;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.pqc.SvmWindow;
import io.github.qorechain.pqc.SvmWindowStatus;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.HybridTx;
import io.github.qorechain.tx.NativeTx;
import io.github.qorechain.tx.SignEth;
import io.github.qorechain.tx.StdFee;
import io.github.qorechain.utils.Hex;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qorechain.bridge.v1.Qcb.MsgQCBCancelWithdrawal;
import qorechain.bridge.v1.Qcb.MsgQCBWithdraw;
import qorechain.pqc.v1.Tx.MsgOpenSVMWindow;

/** Chain v3.2.9 client changes. */
class V329Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // The chain's published svm_key_proof vector (core TestSVMWindowKeyProofVector*).
    private static final String CHAIN = "qorechain-diana";
    private static final String SENDER = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d";
    private static final byte[] SEED = Hex.decode("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20");
    private static final String PUB_HEX = "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664";
    private static final String PUB58 = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj";
    private static final String MSG0_HEX =
            "716f7265636861696e2d73766d2d77696e646f772d6b65792d76317c716f7265636861696e2d6469616e617c716f72317a7967337a7967337a7967337a7967337a7967337a7967337a7967337a796733346b717038647c3943366879626851364179636570396a61556e5036754c395a5976446a55703161536b46575055464a74706a";
    private static final String SIG0 =
            "786b449dcd4b85c2225819c9ac993fbe97a2cfdce7f9ffba07e6895fad0b9b8d3a0634aae5b21d28d366590b3858c7085c8c856a90770fd919ee1bff728b0801";
    private static final String SIG1 =
            "73cbac750db584e0d58e112c79e176e2b74ce3bab4553ceb004585e8cdac2a0eff59d609362be8dd12831cf697fd488085ff1f842196e4c274e72ea12e122403";
    private static final String SIG_MAX =
            "2a57b1f03459ca3d57ee285df9bdde96869a5e15b330c6e3166895ab3a5164b13d7d23faaeafc28bf7eb11e92dae99fb952bb24e0e88bf3d71358852ac3a480d";
    private static final BigInteger U64_MAX = new BigInteger("18446744073709551615");

    private HttpServer server;
    private String baseUrl;
    private final Map<String, String> routes = new ConcurrentHashMap<>();
    private final List<String> queries = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String q = ex.getRequestURI().getRawQuery();
            queries.add(path + "?" + (q == null ? "" : java.net.URLDecoder.decode(q, StandardCharsets.UTF_8)));
            String body = routes.get(path);
            respond(ex, body == null ? 404 : 200, body == null ? "{}" : body);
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

    private RestClient rest() {
        io.github.qorechain.query.Http.Options o = new io.github.qorechain.query.Http.Options();
        o.retries = 0;
        return new RestClient(baseUrl, o);
    }

    private static SvmWindow.KeyProofParams params(BigInteger n) {
        return new SvmWindow.KeyProofParams(CHAIN, SENDER, PUB58, n);
    }

    // ---- key proof vector ----

    @Test
    void derivesThePublishedKey() {
        assertEquals(PUB_HEX, Hex.encode(SvmWindow.ed25519PublicKey(SEED)));
        assertEquals(PUB58, SvmWindow.svmPubkeyBase58(Hex.decode(PUB_HEX)));
        assertArrayEquals(Hex.decode(PUB_HEX), SvmWindow.svmPubkeyBytes(PUB58));
    }

    @Test
    void signBytesN0() {
        byte[] b = SvmWindow.keyProofSignBytes(params(BigInteger.ZERO));
        assertEquals(131, b.length);
        assertEquals(MSG0_HEX, Hex.encode(b));
        assertArrayEquals(b, SvmWindow.keyProofSignBytes(
                new SvmWindow.KeyProofParams(CHAIN, SENDER, Hex.decode(PUB_HEX), 0L)));
        assertArrayEquals(b, SvmWindow.keyProofSignBytes(params(null)));
    }

    @Test
    void signBytesN1AndMax() {
        byte[] b1 = SvmWindow.keyProofSignBytes(params(BigInteger.ONE));
        assertEquals(133, b1.length);
        assertEquals(new String(Hex.decode(MSG0_HEX), StandardCharsets.UTF_8) + "|1",
                new String(b1, StandardCharsets.UTF_8));
        byte[] bm = SvmWindow.keyProofSignBytes(params(U64_MAX));
        assertEquals(152, bm.length);
        assertTrue(new String(bm, StandardCharsets.UTF_8).endsWith("|18446744073709551615"));
        // A long is read as unsigned: -1L is 2^64 - 1.
        assertArrayEquals(bm, SvmWindow.keyProofSignBytes(new SvmWindow.KeyProofParams(CHAIN, SENDER, PUB58, -1L)));
    }

    @Test
    void signaturesMatchTheVector() {
        assertEquals(SIG0, Hex.encode(SvmWindow.signKeyProof(SEED, params(BigInteger.ZERO))));
        assertEquals(SIG1, Hex.encode(SvmWindow.signKeyProof(SEED, params(BigInteger.ONE))));
        assertEquals(SIG_MAX, Hex.encode(SvmWindow.signKeyProof(SEED, params(U64_MAX))));
    }

    @Test
    void verifyChecksTheBoundNonce() {
        assertTrue(SvmWindow.verifyKeyProof(Hex.decode(SIG0), params(BigInteger.ZERO)));
        assertTrue(SvmWindow.verifyKeyProof(Hex.decode(SIG1), params(BigInteger.ONE)));
        assertTrue(SvmWindow.verifyKeyProof(Hex.decode(SIG_MAX), params(U64_MAX)));
        assertFalse(SvmWindow.verifyKeyProof(Hex.decode(SIG0), params(BigInteger.ONE)));
        assertFalse(SvmWindow.verifyKeyProof(Arrays.copyOf(Hex.decode(SIG0), 63), params(BigInteger.ZERO)));
        assertFalse(SvmWindow.verifyKeyProof(Hex.decode(SIG0),
                new SvmWindow.KeyProofParams("qorechain-other", SENDER, PUB58, BigInteger.ZERO)));
    }

    @Test
    void keyProofRefusals() {
        byte[] other = SEED.clone();
        other[0] ^= 1;
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> SvmWindow.signKeyProof(other, params(BigInteger.ZERO)));
        assertEquals("the ed25519 seed does not match svmPubkey", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.signKeyProof(new byte[31], params(BigInteger.ZERO)));
        assertThrows(IllegalArgumentException.class,
                () -> SvmWindow.keyProofSignBytes(new SvmWindow.KeyProofParams(CHAIN, SENDER.toUpperCase(), PUB58, 0L)));
        assertThrows(IllegalArgumentException.class,
                () -> SvmWindow.keyProofSignBytes(new SvmWindow.KeyProofParams("", SENDER, PUB58, 0L)));
        assertThrows(IllegalArgumentException.class, () -> params(U64_MAX.add(BigInteger.ONE)));
        assertThrows(IllegalArgumentException.class, () -> params(BigInteger.valueOf(-1)));
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.svmPubkeyBytes(new byte[31]));
    }

    // ---- key proof query + prepare ----

    @Test
    void fetchAndPrepareKeyProof() {
        String bytes1 = new String(Hex.decode(MSG0_HEX), StandardCharsets.UTF_8) + "|1";
        routes.put("/qorechain/pqc/v1/svm_window_key_proof/" + PUB58,
                "{\"svm_pubkey\":\"" + PUB58 + "\",\"nonce\":\"1\",\"key_proof_required\":true,"
                        + "\"sign_bytes\":\"" + bytes1 + "\",\"chain_id\":\"" + CHAIN + "\"}");
        SvmWindow.KeyProofInfo info = SvmWindow.fetchKeyProof(rest(), PUB58, SENDER);
        assertEquals(BigInteger.ONE, info.nonce);
        assertTrue(info.keyProofRequired);
        assertEquals(CHAIN, info.chainId);
        assertEquals("/qorechain/pqc/v1/svm_window_key_proof/" + PUB58 + "?sender=" + SENDER, queries.get(0));

        SvmWindow.PreparedKeyProof p = SvmWindow.prepareKeyProof(rest(), CHAIN, SENDER, PUB58);
        assertEquals(bytes1, new String(p.signBytes, StandardCharsets.UTF_8));
        assertEquals(SIG1, Hex.encode(SvmWindow.signKeyProof(SEED, p.params)));
    }

    @Test
    void prepareRefusesAnotherChainOrOtherBytes() {
        routes.put("/qorechain/pqc/v1/svm_window_key_proof/" + PUB58,
                "{\"nonce\":\"0\",\"chain_id\":\"qorechain-vladi\"}");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> SvmWindow.prepareKeyProof(rest(), CHAIN, SENDER, PUB58));
        assertTrue(e.getMessage().contains("is on qorechain-vladi, not qorechain-diana"));

        routes.put("/qorechain/pqc/v1/svm_window_key_proof/" + PUB58,
                "{\"nonce\":\"0\",\"chain_id\":\"" + CHAIN + "\",\"sign_bytes\":\"something else\"}");
        e = assertThrows(IllegalStateException.class, () -> SvmWindow.prepareKeyProof(rest(), CHAIN, SENDER, PUB58));
        assertEquals("the node's key-proof sign bytes differ from the ones built locally; not signing", e.getMessage());

        // No sign bytes and no chain id: built locally, nonce honoured.
        routes.put("/qorechain/pqc/v1/svm_window_key_proof/" + PUB58, "{\"nonce\":\"18446744073709551615\"}");
        SvmWindow.PreparedKeyProof p = SvmWindow.prepareKeyProof(rest(), CHAIN, SENDER, PUB58);
        assertEquals(152, p.signBytes.length);
        assertEquals(U64_MAX, p.info.nonce);
    }

    // ---- open / close ----

    private static SvmWindow.OpenParams open() {
        SvmWindow.OpenParams p = new SvmWindow.OpenParams();
        p.sender = SENDER;
        p.svmPubkeyBase58 = PUB58;
        p.blocks = 100;
        p.maxTxs = 5;
        p.maxValue = BigInteger.valueOf(1_000_000);
        p.svmKeyProof = Hex.decode(SIG0);
        return p;
    }

    @Test
    void openEncodesAndRoundTrips() throws Exception {
        SvmWindow.OpenParams p = open();
        p.allowedPrograms = List.of(SvmWindow.SPL_TOKEN_PROGRAM_ID);
        TypedMessage tm = SvmWindow.open(p);
        assertEquals("/qorechain.pqc.v1.MsgOpenSVMWindow", tm.typeUrl);
        MsgOpenSVMWindow m = (MsgOpenSVMWindow) Messages.unpack(Messages.pack(tm));
        assertEquals(SENDER, m.getSender());
        assertEquals(PUB_HEX, Hex.encode(m.getSvmPubkey().toByteArray()));
        assertEquals(100, m.getBlocks());
        assertEquals(5, m.getMaxTxs());
        assertEquals("1000000", m.getMaxValue());
        assertEquals(List.of(SvmWindow.SPL_TOKEN_PROGRAM_ID), m.getAllowedProgramsList());
        assertEquals(SIG0, Hex.encode(m.getSvmKeyProof().toByteArray()));
        assertEquals("", m.getOnBehalfMaxValue());

        // Raw-bytes key gives the same message.
        SvmWindow.OpenParams raw = open();
        raw.svmPubkeyBase58 = null;
        raw.svmPubkey = Hex.decode(PUB_HEX);
        raw.allowedPrograms = p.allowedPrograms;
        assertEquals(tm.message, SvmWindow.openMessage(raw));
    }

    @Test
    void onBehalfBudgetFieldNineUnsetWhenNotGiven() {
        byte[] plain = SvmWindow.openMessage(open()).toByteArray();
        // Built by hand without fields 8 and 9: identical bytes.
        MsgOpenSVMWindow hand = MsgOpenSVMWindow.newBuilder()
                .setSender(SENDER)
                .setSvmPubkey(ByteString.copyFrom(Hex.decode(PUB_HEX)))
                .setBlocks(100).setMaxTxs(5).setMaxValue("1000000")
                .setSvmKeyProof(ByteString.copyFrom(Hex.decode(SIG0)))
                .build();
        assertArrayEquals(hand.toByteArray(), plain);

        SvmWindow.OpenParams p = open();
        p.onBehalfMaxTxs = 3;
        p.onBehalfMaxValue = BigInteger.valueOf(15);
        p.svmFlatFee = BigInteger.valueOf(5);
        MsgOpenSVMWindow m = SvmWindow.openMessage(p);
        assertEquals(3, m.getOnBehalfMaxTxs());
        assertEquals("15", m.getOnBehalfMaxValue());
        assertTrue(m.toByteArray().length > plain.length);
    }

    @Test
    void openRefusals() {
        SvmWindow.OpenParams p = open();
        p.blocks = 0;
        assertEquals("blocks must be at least 1",
                assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(p)).getMessage());
        SvmWindow.OpenParams q = open();
        q.maxTxs = 0;
        assertEquals("maxTxs must be at least 1",
                assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(q)).getMessage());
        SvmWindow.OpenParams r = open();
        r.svmKeyProof = new byte[63];
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(r));
        SvmWindow.OpenParams s = open();
        s.allowedPrograms = List.of("11111111");
        assertEquals("allowedPrograms: 11111111 is not a 32-byte base58 id",
                assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(s)).getMessage());
        SvmWindow.OpenParams t = open();
        t.sender = SENDER.toUpperCase();
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(t));
        SvmWindow.OpenParams u = open();
        u.svmPubkeyBase58 = "1111";
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(u));
        SvmWindow.OpenParams v = open();
        v.chainId = "qorechain-vladi";
        assertEquals("the SVM lane is not open on qorechain-vladi; SVM windows and Solana transactions are refused there",
                assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(v)).getMessage());
        SvmWindow.OpenParams w = open();
        w.chainId = CHAIN;
        SvmWindow.open(w);
        SvmWindow.OpenParams x = open();
        x.maxValue = BigInteger.valueOf(-1);
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(x));
    }

    @Test
    void onBehalfBudgetMustCoverFlatFees() {
        SvmWindow.OpenParams p = open();
        p.onBehalfMaxTxs = 3;
        p.onBehalfMaxValue = BigInteger.valueOf(14);
        p.svmFlatFee = BigInteger.valueOf(5);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(p));
        assertEquals("onBehalfMaxValue must be at least onBehalfMaxTxs x the SVM flat fee (15 uqor), plus what the grantee is meant to move",
                e.getMessage());
        p.onBehalfMaxValue = null;
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.open(p));
        // Without a flat fee the budget is not checked locally.
        p.svmFlatFee = null;
        SvmWindow.open(p);
    }

    @Test
    void closeNeedsCanonicalSender() throws Exception {
        TypedMessage tm = SvmWindow.close(SENDER);
        assertEquals("/qorechain.pqc.v1.MsgCloseSVMWindow", tm.typeUrl);
        assertEquals(tm.message, Messages.unpack(Messages.pack(tm)));
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.close(SENDER.toUpperCase()));
        assertThrows(IllegalArgumentException.class, () -> SvmWindow.close("not-an-address"));
    }

    @Test
    void registryHasTheNewMessages() throws Exception {
        for (String u : List.of(
                "/qorechain.pqc.v1.MsgOpenSVMWindow",
                "/qorechain.pqc.v1.MsgCloseSVMWindow",
                "/qorechain.svm.v1.MsgSolanaTransaction",
                "/qorechain.bridge.v1.MsgQCBWithdraw",
                "/qorechain.bridge.v1.MsgQCBCancelWithdrawal")) {
            assertTrue(Messages.isRegistered(u), u);
        }
        assertFalse(Messages.isRegistered("/qorechain.bridge.v1.MsgQCBReleaseSignature"));
        TypedMessage sol = QorechainMessages.svm.solanaTransaction(
                qorechain.svm.v1.Tx.MsgSolanaTransaction.newBuilder()
                        .setRelayer(SENDER)
                        .setTransaction(ByteString.copyFrom(new byte[] {1, 2, 3}))
                        .build());
        assertEquals("/qorechain.svm.v1.MsgSolanaTransaction", sol.typeUrl);
        assertEquals(sol.message, Messages.unpack(Messages.pack(sol)));
    }

    // ---- window status + flat fee ----

    private static final String WINDOW_JSON =
            "{\"found\":true,\"address\":\"" + SENDER + "\",\"svm_pubkey\":\"" + PUB58 + "\",\"live\":true,"
                    + "\"opened_height\":\"10\",\"expiry_height\":\"110\",\"max_txs\":\"5\",\"used_txs\":\"1\","
                    + "\"max_value\":\"100000000000000000000000\",\"used_value\":\"7\",\"remaining_blocks\":\"90\","
                    + "\"remaining_txs\":\"4\",\"remaining_value\":\"99999999999999999999993\","
                    + "\"allowed_programs\":[\"" + SvmWindow.SPL_TOKEN_PROGRAM_ID + "\"],\"key_proven\":true,"
                    + "\"key_proof_required\":true,\"key_usable\":true,\"key_proof_nonce\":\"18446744073709551615\"}";

    @Test
    void parsesSvmWindow() {
        SvmWindowStatus w = SvmWindowStatus.parse(WINDOW_JSON);
        assertTrue(w.found);
        assertEquals(SENDER, w.address);
        assertEquals(PUB58, w.svmPubkey);
        assertTrue(w.live);
        assertEquals(10, w.openedHeight);
        assertEquals(110, w.expiryHeight);
        assertEquals(5, w.maxTxs);
        assertEquals(1, w.usedTxs);
        assertEquals(new BigInteger("100000000000000000000000"), w.maxValue);
        assertEquals(BigInteger.valueOf(7), w.usedValue);
        assertEquals(90, w.remainingBlocks);
        assertEquals(4, w.remainingTxs);
        assertEquals(new BigInteger("99999999999999999999993"), w.remainingValue);
        assertEquals(List.of(SvmWindow.SPL_TOKEN_PROGRAM_ID), w.allowedPrograms);
        assertTrue(w.keyProven);
        assertTrue(w.keyProofRequired);
        assertTrue(w.keyUsable);
        assertEquals(U64_MAX, w.keyProofNonce);
        assertFalse(w.exhausted());

        SvmWindowStatus none = SvmWindowStatus.parse("{\"found\":false}");
        assertFalse(none.found);
        assertEquals(BigInteger.ZERO, none.maxValue);
        assertEquals(BigInteger.ZERO, none.keyProofNonce);
        assertTrue(none.allowedPrograms.isEmpty());
    }

    @Test
    void readsSvmWindowRoutes() {
        routes.put("/qorechain/pqc/v1/svm_window/" + SENDER, WINDOW_JSON);
        routes.put("/qorechain/pqc/v1/svm_window_by_key/" + PUB58, WINDOW_JSON);
        assertEquals(PUB58, rest().svmWindow(SENDER).svmPubkey);
        assertEquals(SENDER, rest().svmWindowByKey(PUB58).address);
        assertEquals(SENDER, SvmWindow.fetchWindow(rest(), SENDER).address);
        assertEquals(SENDER, SvmWindow.fetchWindowByKey(rest(), Hex.decode(PUB_HEX)).address);
    }

    @Test
    void flatFee() {
        routes.put("/qorechain/svm/v1/params", "{\"params\":{\"compute_budget_max\":\"1400000\"}}");
        assertEquals(BigInteger.valueOf(1400), rest().svmFlatFee());
        routes.put("/qorechain/svm/v1/params", "{\"params\":{\"compute_budget_max\":\"999\"}}");
        assertEquals(BigInteger.ONE, SvmWindow.fetchFlatFee(rest()));
        routes.put("/qorechain/svm/v1/params", "{\"params\":{}}");
        assertEquals(BigInteger.ONE, SvmWindow.fetchFlatFee(rest()));
    }

    // ---- EVM window scope lists ----

    @Test
    void evmWindowScopeLists() throws Exception {
        EvmWindowStatus w = EvmWindowStatus.parse(
                "{\"found\":true,\"live\":true,\"max_value\":\"1\",\"validators\":[\"0x" + "11".repeat(20) + "\"],"
                        + "\"staking_validators\":[\"qorvaloper1abc\"],\"ibc_receivers\":[\"channel-0/cosmos1xyz\"]}");
        assertEquals(List.of("0x" + "11".repeat(20)), w.validators);
        assertEquals(List.of("qorvaloper1abc"), w.stakingValidators);
        assertEquals(List.of("channel-0/cosmos1xyz"), w.ibcReceivers);
        EvmWindowStatus old = EvmWindowStatus.parse("{\"found\":false}");
        assertTrue(old.validators.isEmpty());
        assertTrue(old.stakingValidators.isEmpty());
        assertTrue(old.ibcReceivers.isEmpty());

        EvmWindowStatus fromProto = EvmWindowStatus.of(
                qorechain.pqc.v1.QueryOuterClass.QueryEVMWindowResponse.newBuilder()
                        .setFound(true)
                        .addValidators("0xab")
                        .addStakingValidators("qorvaloper1x")
                        .addIbcReceivers("channel-1/x")
                        .build());
        assertEquals(List.of("0xab"), fromProto.validators);
        assertEquals(List.of("qorvaloper1x"), fromProto.stakingValidators);
        assertEquals(List.of("channel-1/x"), fromProto.ibcReceivers);
    }

    // ---- notice + classifier ----

    @Test
    void limitsNotice() {
        List<String> def = SvmWindow.limitsNotice();
        assertEquals(2, def.size());
        assertTrue(def.get(0).startsWith("Token amounts are not counted in the window's value limit"));
        assertTrue(def.get(1).startsWith("The default scope refuses lasting grants"));
        List<String> token = SvmWindow.limitsNotice(List.of(SvmWindow.SPL_TOKEN_2022_PROGRAM_ID));
        assertEquals(1, token.size());
        assertTrue(token.get(0).startsWith("Grants made under an explicit token scope outlive the window."));
        assertTrue(SvmWindow.limitsNotice(List.of("11111111111111111111111111111111")).isEmpty());
    }

    @Test
    void classifiesGrantRefusals() {
        assertEquals(SvmWindow.GRANT_REFUSED_TEXT,
                SvmWindow.classifyRefusal("svm window: Cannot Approve A Delegate under the default scope"));
        assertEquals(SvmWindow.GRANT_REFUSED_TEXT,
                SvmWindow.classifyRefusal(new RuntimeException("x: the grant would outlive the window")));
        Broadcaster.Result r = new Broadcaster.Result("", 5);
        r.rawLog = "cannot leave extension authorities on new mint";
        assertEquals(SvmWindow.GRANT_REFUSED_TEXT, SvmWindow.classifyRefusal(r));
        assertNull(SvmWindow.classifyRefusal("insufficient funds"));
        assertNull(SvmWindow.classifyRefusal(null));
        assertEquals("This action needs your own signature (or a window that allows the token program).",
                SvmWindow.GRANT_REFUSED_TEXT);
    }

    // ---- QCB ----

    @Test
    void qcbHex32() {
        String addr = "0x" + "AB".repeat(20);
        assertEquals("0".repeat(24) + "ab".repeat(20), Qcb.toQcbHex32(addr));
        assertEquals("cd".repeat(32), Qcb.toQcbHex32("0X" + "CD".repeat(32)));
        assertEquals("01".repeat(32), Qcb.toQcbHex32(fill(32, (byte) 1)));
        assertEquals("0".repeat(24) + "02".repeat(20), Qcb.toQcbHex32(fill(20, (byte) 2)));
        assertThrows(IllegalArgumentException.class, () -> Qcb.toQcbHex32("zz"));
        assertEquals("expected 32 bytes (or a 20-byte EVM address), got 31 bytes",
                assertThrows(IllegalArgumentException.class, () -> Qcb.toQcbHex32("00".repeat(31))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Qcb.toQcbHex32(new byte[33]));
    }

    private static byte[] fill(int n, byte b) {
        byte[] out = new byte[n];
        Arrays.fill(out, b);
        return out;
    }

    @Test
    void qcbWithdrawAndCancel() throws Exception {
        TypedMessage w = Qcb.withdraw(SENDER, "ethereum", "0x" + "aa".repeat(20), "bb".repeat(32), BigInteger.valueOf(42));
        assertEquals("/qorechain.bridge.v1.MsgQCBWithdraw", w.typeUrl);
        MsgQCBWithdraw m = (MsgQCBWithdraw) Messages.unpack(Messages.pack(w));
        assertEquals(SENDER, m.getSender());
        assertEquals("ethereum", m.getRoute());
        assertEquals("0".repeat(24) + "aa".repeat(20), m.getToken());
        assertEquals("bb".repeat(32), m.getRecipient());
        assertEquals("42", m.getAmount());

        assertEquals("amount must be positive", assertThrows(IllegalArgumentException.class,
                () -> Qcb.withdraw(SENDER, "ethereum", "aa".repeat(32), "bb".repeat(32), BigInteger.ZERO)).getMessage());
        assertEquals("route is required", assertThrows(IllegalArgumentException.class,
                () -> Qcb.withdraw(SENDER, "", "aa".repeat(32), "bb".repeat(32), BigInteger.ONE)).getMessage());
        assertEquals("sender must be a canonical (lower-case) bech32 address", assertThrows(IllegalArgumentException.class,
                () -> Qcb.withdraw(SENDER.toUpperCase(), "base", "aa".repeat(32), "bb".repeat(32), BigInteger.ONE)).getMessage());

        TypedMessage c = Qcb.cancelWithdrawal(SENDER, "0x" + "CC".repeat(32));
        assertEquals("/qorechain.bridge.v1.MsgQCBCancelWithdrawal", c.typeUrl);
        MsgQCBCancelWithdrawal cm = (MsgQCBCancelWithdrawal) Messages.unpack(Messages.pack(c));
        assertEquals(SENDER, cm.getSigner());
        assertEquals("cc".repeat(32), cm.getSubject());
        assertEquals("signer must be a canonical (lower-case) bech32 address", assertThrows(IllegalArgumentException.class,
                () -> Qcb.cancelWithdrawal("qor1bad", "cc".repeat(32))).getMessage());
    }

    // ---- REST reads ----

    @Test
    void restReads() {
        String[] paths = {
            "/qorechain/xqore/v1/totals",
            "/qorechain/xqore/v1/params",
            "/qorechain/qca/v1/pool/qorvaloper1v",
            "/qorechain/rdk/v1/suggest_profile/gaming",
            "/qorechain/babylon/v1/positions/" + SENDER,
            "/qorechain/fairblock/v1/config",
            "/qorechain/bridge/v1/qcb/params",
            "/qorechain/bridge/v1/qcb/routes",
            "/qorechain/bridge/v1/qcb/assets/ethereum",
            "/qorechain/bridge/v1/qcb/deposit/d1",
            "/qorechain/bridge/v1/qcb/withdrawal/w1",
            "/qorechain/bridge/v1/qcb/withdrawals/ethereum",
        };
        for (String p : paths) {
            routes.put(p, "{\"path\":\"" + p + "\"}");
        }
        RestClient r = rest();
        assertEquals(paths[0], r.getXqoreTotals().get("path").asText());
        assertEquals(paths[1], r.getXqoreParams().get("path").asText());
        assertEquals(paths[2], r.getQcaPool("qorvaloper1v").get("path").asText());
        assertEquals(paths[3], r.getSuggestedRollupProfile("gaming").get("path").asText());
        assertEquals(paths[4], r.getBabylonPositions(SENDER, "a2V5", 50).get("path").asText());
        assertEquals(paths[4] + "?pagination.key=a2V5&pagination.limit=50", queries.get(queries.size() - 1));
        assertEquals(paths[4], r.getBabylonPositions(SENDER).get("path").asText());
        assertEquals(paths[4] + "?", queries.get(queries.size() - 1));
        assertEquals(paths[5], r.getFairblockConfig().get("path").asText());
        assertEquals(paths[6], r.getQcbParams().get("path").asText());
        assertEquals(paths[7], r.getQcbRoutes().get("path").asText());
        assertEquals(paths[8], r.getQcbAssets("ethereum").get("path").asText());
        assertEquals(paths[9], r.getQcbDeposit("d1").get("path").asText());
        assertEquals(paths[10], r.getQcbWithdrawal("w1").get("path").asText());
        assertEquals(paths[11], r.getQcbWithdrawals("ethereum", null, 10).get("path").asText());
        assertEquals(paths[11] + "?pagination.limit=10", queries.get(queries.size() - 1));
        assertEquals(paths[11], r.getQcbWithdrawals("ethereum").get("path").asText());
    }

    // ---- mainnet refusal of SVM writes ----

    private static final String REFUSAL =
            "the SVM lane is not open on qorechain-vladi; SVM windows, programs and Solana transactions are refused there";

    @Test
    void svmWritesRefusedOnMainnet() {
        TypedMessage sol = QorechainMessages.svm.solanaTransaction(
                qorechain.svm.v1.Tx.MsgSolanaTransaction.newBuilder().setRelayer(SENDER).build());
        TypedMessage open = QorechainMessages.pqc.openSvmWindow(MsgOpenSVMWindow.newBuilder().setSender(SENDER).build());
        TypedMessage exec = QorechainMessages.svm.executeProgram(
                qorechain.svm.v1.Tx.MsgExecuteProgram.newBuilder().build());
        TypedMessage deploy = QorechainMessages.svm.deployProgram(
                qorechain.svm.v1.Tx.MsgDeployProgram.newBuilder().build());
        TypedMessage create = QorechainMessages.svm.createAccount(
                qorechain.svm.v1.Tx.MsgCreateAccount.newBuilder().build());
        for (TypedMessage m : List.of(sol, open, exec, deploy, create)) {
            NativeTx.Options n = new NativeTx.Options();
            n.chainId = "qorechain-vladi";
            n.messages = List.of(m);
            assertEquals(REFUSAL, assertThrows(IllegalArgumentException.class, () -> NativeTx.buildAndSign(n)).getMessage());

            HybridTx.Options h = new HybridTx.Options();
            h.chainId = "qorechain-vladi";
            h.messages = List.of(m);
            assertEquals(REFUSAL, assertThrows(IllegalArgumentException.class, () -> HybridTx.buildHybridTx(h)).getMessage());

            SignEth.Options e = new SignEth.Options();
            e.chainId = "qorechain-vladi";
            e.messages = List.of(m);
            assertEquals(REFUSAL, assertThrows(IllegalArgumentException.class, () -> SignEth.signClassicalEth(e)).getMessage());
        }

        // A close is not a write; other chains are not refused.
        SvmWindow.assertNoSvmWritesOnDisabledChain("qorechain-vladi", List.of(SvmWindow.close(SENDER)));
        SvmWindow.assertNoSvmWritesOnDisabledChain(CHAIN, List.of(sol, open));

        byte[] priv = io.github.qorechain.utils.Hashing.sha256("v329 key");
        NativeTx.Options ok = new NativeTx.Options();
        ok.chainId = CHAIN;
        ok.messages = List.of(sol);
        ok.secp256k1PrivateKey = priv;
        ok.secp256k1PublicKey = io.github.qorechain.accounts.Secp256k1.publicKey(priv, true);
        ok.fee = new StdFee(List.of(new StdFee.Coin("uqor", "1000")), "200000");
        assertTrue(NativeTx.buildAndSign(ok).txRawBytes.length > 0);
    }

    @Test
    void anyHelperStillPacksBareTypeUrls() {
        Any any = Messages.pack(SvmWindow.close(SENDER));
        assertEquals("/qorechain.pqc.v1.MsgCloseSVMWindow", any.getTypeUrl());
    }
}
