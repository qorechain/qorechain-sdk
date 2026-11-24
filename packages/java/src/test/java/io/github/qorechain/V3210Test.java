package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.crossvm.CrossVmSvm;
import io.github.qorechain.evm.EvmCrossVmBridge;
import io.github.qorechain.evm.EvmPrecompiles;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.pqc.SvmWindow;
import io.github.qorechain.pqc.SvmWindowStatus;
import io.github.qorechain.query.ChainUpgrades;
import io.github.qorechain.query.ProtocolFeatures;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.utils.Base58;
import io.github.qorechain.utils.Hex;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qorechain.crossvm.v1.Tx.BridgeTargetPin;
import qorechain.crossvm.v1.Tx.MsgUpdateParams;
import qorechain.pqc.v1.Tx.MsgOpenSVMWindow;

/** Chain v3.2.10 client changes: the EVM bridge to SVM programs. */
class V3210Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SYSTEM = "11111111111111111111111111111111";
    private static final String PROG = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj";
    private static final String GOV = "qor10d07y265gmmuvt4z0w9aw880jnsr700jx6rch9";
    private static final String SENDER = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d";
    private static final byte[] A = new byte[32];
    private static final byte[] B = new byte[32];
    private static final byte[] DATA = {2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0};
    // Produced by the chain's EncodeCrossVMInstruction (x/svm/types/crossvm_payload.go).
    private static final String VECTOR = "0000000000000002"
            + "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20" + "03"
            + "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0" + "02"
            + "000000000000000c" + "0200000040420f0000000000";

    static {
        for (int i = 0; i < 32; i++) {
            A[i] = (byte) (i + 1);
            B[i] = (byte) (0xff - i);
        }
    }

    private HttpServer server;
    private String baseUrl;
    private final Map<String, String> routes = new ConcurrentHashMap<>();
    private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
    private final List<String> paths = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            synchronized (paths) {
                paths.add(path);
            }
            String body = routes.get(path);
            int status = statuses.getOrDefault(path, body == null ? 404 : 200);
            byte[] out = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ChainUpgrades.clearCache();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        ChainUpgrades.clearCache();
    }

    private RestClient rest() {
        return new RestClient(baseUrl);
    }

    // ---- 1. payload codec ----

    @Test
    void payloadMatchesTheChainEncoding() {
        byte[] p = CrossVmSvm.encodeInstruction(
                List.of(new CrossVmSvm.AccountMeta(A, true, true), new CrossVmSvm.AccountMeta(B, false, true)),
                DATA);
        assertEquals(VECTOR, Hex.encode(p));
        assertEquals("0x" + "00".repeat(16), CrossVmSvm.encodeInstructionHex(List.of(), new byte[0]));
        // Base58 addresses, leading zero bytes included.
        byte[] sys = CrossVmSvm.encodeInstruction(
                List.of(new CrossVmSvm.AccountMeta(SYSTEM, false, true)), new byte[] {1});
        assertEquals("0000000000000001" + "00".repeat(32) + "02" + "0000000000000001" + "01", Hex.encode(sys));
    }

    @Test
    void payloadDecodesAndRefusesWhatTheChainRefuses() {
        CrossVmSvm.Instruction d = CrossVmSvm.decodeInstruction("0x" + VECTOR);
        assertEquals(2, d.accounts.size());
        assertTrue(d.accounts.get(0).isSigner);
        assertArrayEquals(A, d.accounts.get(0).address);
        assertFalse(d.accounts.get(1).isSigner);
        assertTrue(d.accounts.get(1).isWritable);
        assertArrayEquals(DATA, d.data);
        assertEquals(0, CrossVmSvm.decodeInstruction("0x" + "00".repeat(16)).accounts.size());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CrossVmSvm.decodeInstruction(Hex.decode(VECTOR + "00")));
        assertTrue(e.getMessage().contains("declares 12 data bytes but carries 13"), e.getMessage());
        String badFlag = VECTOR.substring(0, 16 + 64) + "04" + VECTOR.substring(16 + 66);
        e = assertThrows(IllegalArgumentException.class, () -> CrossVmSvm.decodeInstruction(Hex.decode(badFlag)));
        assertTrue(e.getMessage().contains("unknown flag bits"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class,
                () -> CrossVmSvm.decodeInstruction(Hex.decode("00000000000000ff")));
        assertTrue(e.getMessage().contains("declares 255 accounts"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class,
                () -> CrossVmSvm.decodeInstruction(Hex.decode("0000000000000000000000")));
        assertTrue(e.getMessage().contains("too short for the data length"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> CrossVmSvm.decodeInstruction(new byte[7]));
        assertTrue(e.getMessage().contains("too short for the account count"), e.getMessage());
        // A count with the top bit set must not wrap negative.
        assertThrows(IllegalArgumentException.class,
                () -> CrossVmSvm.decodeInstruction(Hex.decode("ff00000000000000" + "00".repeat(8))));
        e = assertThrows(IllegalArgumentException.class, () -> new CrossVmSvm.AccountMeta(new byte[31], false, false));
        assertTrue(e.getMessage().contains("32 bytes"), e.getMessage());
    }

    // ---- 2. canonical program, target ----

    @Test
    void base58AllOnesIsZeroBytes() {
        assertArrayEquals(new byte[32], Base58.decode(SYSTEM));
        assertArrayEquals(new byte[1], Base58.decode("1"));
        assertEquals(SYSTEM, Base58.encode(new byte[32]));
    }

    @Test
    void targetIsSpelledCanonically() {
        assertEquals("svm:" + SYSTEM, CrossVmSvm.bridgeTarget(SYSTEM));
        assertTrue(CrossVmSvm.isCanonicalProgram(PROG));
        assertFalse(CrossVmSvm.isCanonicalProgram("abc"));
        assertFalse(CrossVmSvm.isCanonicalProgram("0OIl"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CrossVmSvm.bridgeTarget("1" + SYSTEM));
        assertTrue(e.getMessage().contains("canonical"), e.getMessage());
    }

    // ---- 3. program query, allowlist entry ----

    private static String answer(boolean builtin, boolean unpinnedAllowed, String abi, String target) {
        return "{\"found\":true,\"builtin\":" + builtin
                + ",\"upgrade_authority\":\"8NfyW2mBxZ8UMmspqXgX2Fs6fYxkZ3a3t7z5DkJ2s4ab\","
                + "\"code_hash\":\"" + "AB".repeat(32) + "\",\"deploy_slot\":\"12345\","
                + "\"unpinned_allowed\":" + unpinnedAllowed + ",\"target\":\"" + target + "\",\"abi\":\"" + abi + "\"}";
    }

    @Test
    void programQueryBuildsAPinnedEntry() {
        routes.put(CrossVmSvm.BRIDGE_SVM_PROGRAM_PATH + PROG, answer(false, false, "solana", "svm:" + PROG));
        CrossVmSvm.BridgeSvmProgram info = CrossVmSvm.fetchBridgeSvmProgram(new RestClient(baseUrl + "/"), PROG);
        assertTrue(paths.contains("/qorechain/crossvm/v1/bridge_svm_program/" + PROG), paths.toString());
        assertEquals(BigInteger.valueOf(12345), info.deploySlot);
        assertEquals("ab".repeat(32), info.codeHash);
        CrossVmSvm.AllowlistEntry e = CrossVmSvm.allowlistEntry(info);
        assertEquals("svm:" + PROG, e.target);
        assertEquals(12345L, e.pin.getSvmDeploySlot());
        assertEquals("ab".repeat(32), Hex.encode(e.pin.getSvmCodeHash().toByteArray()));
        assertEquals(0L, e.pin.getCodeId());
        assertEquals(0L, e.pin.getHistoryLen());
        // A number deploy slot reads too.
        assertEquals(BigInteger.valueOf(7), CrossVmSvm.BridgeSvmProgram.of(json("{\"deploy_slot\":7}")).deploySlot);
        assertThrows(IllegalArgumentException.class, () -> CrossVmSvm.fetchBridgeSvmProgram(rest(), "abc"));
    }

    @Test
    void allowlistEntryRefusesWhatTheChainRefuses() {
        CrossVmSvm.BridgeSvmProgram info = CrossVmSvm.BridgeSvmProgram.of(json(answer(false, false, "solana", "svm:" + PROG)));
        assertMessage(() -> CrossVmSvm.allowlistEntry(info, CrossVmSvm.PinMode.UNPINNED), "unpinned");
        assertMessage(() -> CrossVmSvm.allowlistEntry(
                CrossVmSvm.BridgeSvmProgram.of(json(answer(false, false, "legacy", "svm:" + PROG)))), "legacy-ABI");
        assertMessage(() -> CrossVmSvm.allowlistEntry(
                CrossVmSvm.BridgeSvmProgram.of(json("{\"found\":false}"))), "no deployed");
        CrossVmSvm.BridgeSvmProgram badHash = new CrossVmSvm.BridgeSvmProgram(
                true, false, "", "abcd", BigInteger.ONE, false, "svm:" + PROG, "solana");
        assertMessage(() -> CrossVmSvm.allowlistEntry(badHash), "32-byte code hash");
        CrossVmSvm.BridgeSvmProgram builtin =
                CrossVmSvm.BridgeSvmProgram.of(json(answer(true, true, "builtin", "svm:" + SYSTEM)));
        CrossVmSvm.AllowlistEntry e = CrossVmSvm.allowlistEntry(builtin);
        assertEquals("svm:" + SYSTEM, e.target);
        assertNull(e.pin);
        assertMessage(() -> CrossVmSvm.allowlistEntry(builtin, CrossVmSvm.PinMode.PINNED), "built-in");
    }

    // ---- 4. SVM window bridge budget ----

    private static SvmWindow.OpenParams window() {
        SvmWindow.OpenParams p = new SvmWindow.OpenParams();
        p.sender = SENDER;
        p.svmPubkeyBase58 = PROG;
        p.blocks = 100;
        p.maxTxs = 5;
        p.maxValue = BigInteger.valueOf(1_000_000);
        p.svmKeyProof = new byte[64];
        Arrays.fill(p.svmKeyProof, (byte) 1);
        return p;
    }

    @Test
    void windowEncodesFields10And11AndLeavesThemOutWhenUnset() throws Exception {
        SvmWindow.OpenParams p = window();
        p.bridgeMaxTxs = 3;
        p.bridgeMaxValue = BigInteger.valueOf(50_000);
        MsgOpenSVMWindow back = MsgOpenSVMWindow.parseFrom(SvmWindow.openMessage(p).toByteArray());
        assertEquals(3L, back.getBridgeMaxTxs());
        assertEquals("50000", back.getBridgeMaxValue());
        byte[] plain = SvmWindow.openMessage(window()).toByteArray();
        assertEquals(0x3a, plain[plain.length - 66] & 0xff); // ends with field 7, the proof
    }

    @Test
    void windowBridgeBudgetCoversTheFlatFee() {
        SvmWindow.OpenParams p = window();
        p.bridgeMaxTxs = 3;
        p.bridgeMaxValue = BigInteger.valueOf(4000);
        p.svmFlatFee = BigInteger.valueOf(1400);
        assertMessage(() -> SvmWindow.openMessage(p), "4200 uqor");
        p.bridgeMaxValue = BigInteger.valueOf(4200);
        assertDoesNotThrow(() -> SvmWindow.openMessage(p));
        p.bridgeMaxValue = null;
        assertMessage(() -> SvmWindow.openMessage(p), "bridgeMaxValue");
        p.bridgeMaxTxs = -1;
        assertMessage(() -> SvmWindow.openMessage(p), "bridgeMaxTxs must not be negative");
    }

    @Test
    void windowQueryReadsTheBridgeBudget() {
        SvmWindowStatus w = SvmWindowStatus.parse("{\"found\":true,\"bridge_max_txs\":\"3\",\"bridge_used_txs\":\"1\","
                + "\"bridge_max_value\":\"5000\",\"bridge_used_value\":\"1400\"}");
        assertEquals(3L, w.bridgeMaxTxs);
        assertEquals(1L, w.bridgeUsedTxs);
        assertEquals(2L, w.bridgeRemainingTxs);
        assertEquals(BigInteger.valueOf(3600), w.bridgeRemainingValue);
        SvmWindowStatus over = SvmWindowStatus.parse("{\"found\":true,\"bridgeMaxTxs\":\"1\",\"bridgeUsedTxs\":\"2\","
                + "\"bridgeMaxValue\":\"10\",\"bridgeUsedValue\":\"20\"}");
        assertEquals(0L, over.bridgeRemainingTxs);
        assertEquals(BigInteger.ZERO, over.bridgeRemainingValue);
        SvmWindowStatus none = SvmWindowStatus.parse("{\"found\":true}");
        assertEquals(0L, none.bridgeMaxTxs);
        assertEquals(BigInteger.ZERO, none.bridgeMaxValue);
    }

    // ---- 5. crossvm MsgUpdateParams ----

    private static final Set<String> ZEROS = Set.of("bridge_target_pins", "max_pending_per_sender",
            "max_cosmos_tx_gas", "record_retention_blocks", "max_block_wasm_gas", "max_tx_wasm_share_bps",
            "max_block_level_wasm_gas", "queue_wasm_reserve_bps", "wasm_congestion_max_factor",
            "wasm_congestion_target_bps", "max_block_upload_bps", "max_queue_timeouts_per_block");

    private static MsgUpdateParams.Builder base() {
        return MsgUpdateParams.newBuilder()
                .setAuthority(GOV)
                .setMaxMessageSize(1024)
                .setMaxQueueSize(100)
                .setQueueTimeoutBlocks(100)
                .setEnabled(true)
                .addBridgeAllowedTargets("svm:" + PROG);
    }

    private static QorechainMessages.crossvm.UpdateParamsOptions on() {
        return QorechainMessages.crossvm.UpdateParamsOptions.svmBridge(true);
    }

    private static TypedMessage validate(MsgUpdateParams.Builder b, QorechainMessages.crossvm.UpdateParamsOptions o) {
        return QorechainMessages.crossvm.updateParams(b.build(), ZEROS, o);
    }

    @Test
    void svmEntriesNeedV3210() {
        assertMessage(() -> validate(base(), null), "need chain v3.2.10");
        assertMessage(() -> QorechainMessages.crossvm.updateParams(base().build(), ZEROS), "need chain v3.2.10");
        assertDoesNotThrow(() -> validate(base(), on()));
        assertMessage(() -> validate(base().clearBridgeAllowedTargets().addBridgeAllowedTargets("svm:abc"), on()),
                "invalid program address");
        assertMessage(() -> validate(base().addBridgeAllowedTargets("svm:" + PROG), on()), "listed twice");
        // The v3.2.10 fields never count as missing.
        assertDoesNotThrow(() -> validate(base().clearBridgeAllowedTargets().addBridgeAllowedTargets("cosmwasm:qor1x"),
                null));
    }

    @Test
    void svmPinsKeepTheirShape() {
        String target = "svm:" + PROG;
        BridgeTargetPin pin = BridgeTargetPin.newBuilder().setTarget(target)
                .setSvmCodeHash(ByteString.copyFrom(new byte[32])).setSvmDeploySlot(7).build();
        assertDoesNotThrow(() -> validate(base().addBridgeTargetPins(pin), on()));
        assertMessage(() -> validate(base().addBridgeTargetPins(pin.toBuilder().setCodeId(3)), on()),
                "cannot carry a CosmWasm code");
        assertMessage(() -> validate(base().addBridgeTargetPins(
                pin.toBuilder().setSvmCodeHash(ByteString.copyFrom(new byte[31]))), on()), "32-byte SVM code hash");
        assertMessage(() -> validate(base().addBridgeTargetPins(pin).addBridgeTargetPins(pin), on()), "pinned twice");
        assertMessage(() -> validate(base().addBridgeAllowedTargets("cosmwasm:qor1x").addBridgeTargetPins(
                BridgeTargetPin.newBuilder().setTarget("cosmwasm:qor1x").setCodeId(1).setHistoryLen(1)
                        .setSvmDeploySlot(4)), on()), "cannot carry an SVM code hash");
        assertMessage(() -> validate(base().addBridgeTargetPins(pin.toBuilder().setTarget("svm:" + SYSTEM)), on()),
                "not in bridge_allowed_targets");
    }

    @Test
    void strictCpiEntriesAndASilentDrop() {
        String target = "svm:" + PROG;
        assertMessage(() -> validate(base().addBridgeSvmStrictCpi("svm:other"), on()), "names no listed svm: entry");
        assertMessage(() -> validate(base().addBridgeSvmStrictCpi(target), null), "v3.2.10");
        assertMessage(() -> validate(base().setClearBridgeSvmStrictCpi(true), null), "v3.2.10");
        assertMessage(() -> validate(base().addBridgeSvmStrictCpi(target).addBridgeSvmStrictCpi(target), on()),
                "listed twice");
        var withCurrent = on();
        withCurrent.currentStrictCpi = List.of(target);
        assertMessage(() -> validate(base(), withCurrent), "out of strict CPI mode");
        assertDoesNotThrow(() -> validate(base().setClearBridgeSvmStrictCpi(true), withCurrent));
        assertDoesNotThrow(() -> validate(base().addBridgeSvmStrictCpi(target), withCurrent));
        // Delisting needs no flag.
        Set<String> zeros = new java.util.HashSet<>(ZEROS);
        zeros.add("bridge_allowed_targets");
        assertDoesNotThrow(() -> QorechainMessages.crossvm.updateParams(
                base().clearBridgeAllowedTargets().build(), zeros, withCurrent));
    }

    @Test
    void strictModeIsRefusedForABuiltInProgram() {
        String sys = "svm:" + SYSTEM;
        assertMessage(() -> validate(base().clearBridgeAllowedTargets().addBridgeAllowedTargets(sys)
                .addBridgeSvmStrictCpi(sys), on()), "built-in");
        assertEquals(5, CrossVmSvm.BUILTIN_PROGRAMS.size());
        for (String p : CrossVmSvm.BUILTIN_PROGRAMS) {
            assertTrue(CrossVmSvm.isCanonicalProgram(p), p);
        }
    }

    @Test
    void relistingADelistedStrictEntryNeedsStrictMode() {
        String target = "svm:" + PROG;
        var o = on();
        o.currentStrictDelisted = List.of(target);
        assertMessage(() -> validate(base(), o), "taken off the allowlist while in strict CPI mode");
        assertDoesNotThrow(() -> validate(base().addBridgeSvmStrictCpi(target), o));
        assertDoesNotThrow(() -> validate(base().setClearBridgeSvmStrictCpi(true), o));
    }

    // ---- 6. from current ----

    private String params(String extra) {
        String target = "svm:" + PROG;
        String hash = Base64.getEncoder().encodeToString(filled(32, 7));
        return "{\"params\":{\"max_message_size\":\"1024\",\"max_queue_size\":100,\"queue_timeout_blocks\":\"100\","
                + "\"enabled\":true,\"bridge_allowed_targets\":[\"" + target + "\"],"
                + "\"bridge_target_pins\":[{\"target\":\"" + target + "\",\"code_id\":\"0\",\"history_len\":\"0\","
                + "\"svm_code_hash\":\"" + hash + "\",\"svm_deploy_slot\":\"9\"}],"
                + "\"max_pending_per_sender\":100,\"max_cosmos_tx_gas\":\"50000000\",\"record_retention_blocks\":\"100000\","
                + "\"max_block_wasm_gas\":\"3000000\",\"max_tx_wasm_share_bps\":5000,"
                + "\"max_block_level_wasm_gas\":\"10000000\",\"queue_wasm_reserve_bps\":2500,"
                + "\"wasm_congestion_max_factor\":20,\"wasm_congestion_target_bps\":5000,\"max_block_upload_bps\":5000,"
                + "\"max_queue_timeouts_per_block\":100,\"bridge_svm_strict_cpi\":[\"" + target + "\"]" + extra + "}}";
    }

    @Test
    void fromCurrentCopiesSvmPinsAndStrictEntries() {
        String target = "svm:" + PROG;
        routes.put(QorechainMessages.crossvm.PARAMS_PATH, params(""));
        MsgUpdateParams v = (MsgUpdateParams) QorechainMessages.crossvm
                .updateParamsFromCurrent(rest(), GOV, null, true).message;
        assertEquals(9L, v.getBridgeTargetPins(0).getSvmDeploySlot());
        assertArrayEquals(filled(32, 7), v.getBridgeTargetPins(0).getSvmCodeHash().toByteArray());
        assertEquals(List.of(target), v.getBridgeSvmStrictCpiList());
        assertFalse(v.getClearBridgeSvmStrictCpi());
        assertMessage(() -> QorechainMessages.crossvm.updateParamsFromCurrent(
                rest(), GOV, Map.of("bridge_svm_strict_cpi", List.of()), true), "out of strict CPI mode");
        MsgUpdateParams cleared = (MsgUpdateParams) QorechainMessages.crossvm.updateParamsFromCurrent(rest(), GOV,
                Map.of("bridge_svm_strict_cpi", List.of(), "clear_bridge_svm_strict_cpi", true), true).message;
        assertTrue(cleared.getClearBridgeSvmStrictCpi());
        // A pin given as a map with raw bytes.
        Map<String, Object> pin = Map.of("target", target, "svm_code_hash", ByteString.copyFrom(filled(32, 9)),
                "svm_deploy_slot", 11);
        MsgUpdateParams repinned = (MsgUpdateParams) QorechainMessages.crossvm.updateParamsFromCurrent(rest(), GOV,
                Map.of("bridge_target_pins", List.of(pin)), true).message;
        assertArrayEquals(filled(32, 9), repinned.getBridgeTargetPins(0).getSvmCodeHash().toByteArray());
        assertEquals(11L, repinned.getBridgeTargetPins(0).getSvmDeploySlot());
        // Below v3.2.10 the same params are refused.
        assertMessage(() -> QorechainMessages.crossvm.updateParamsFromCurrent(rest(), GOV, null, false),
                "need chain v3.2.10");
    }

    @Test
    void fromCurrentReadsTheStrictDelistedList() {
        String other = "svm:" + SYSTEM;
        routes.put(QorechainMessages.crossvm.PARAMS_PATH, params(",\"bridge_svm_strict_delisted\":[\"" + other + "\"]"));
        assertEquals(List.of(other), CrossVmSvm.fetchStrictDelisted(rest()));
        Map<String, Object> relist = Map.of("bridge_allowed_targets", List.of("svm:" + PROG, other));
        assertMessage(() -> QorechainMessages.crossvm.updateParamsFromCurrent(rest(), GOV, relist, true),
                "taken off the allowlist while in strict CPI mode");
    }

    @Test
    void fromCurrentAsksTheNetworkForTheSwitch() {
        routes.put(QorechainMessages.crossvm.PARAMS_PATH, params(""));
        routes.put(ProtocolFeatures.PATH, "{\"features\":[{\"name\":\"crossvm-bridge-svm\",\"enabled\":true}]}");
        MsgUpdateParams v = (MsgUpdateParams) QorechainMessages.crossvm.updateParamsFromCurrent(rest(), GOV, null).message;
        assertEquals(1, v.getBridgeAllowedTargetsCount());
        routes.put(ProtocolFeatures.PATH, "{\"features\":[{\"name\":\"crossvm-bridge-svm\",\"enabled\":false}]}");
        assertMessage(() -> QorechainMessages.crossvm.updateParamsFromCurrent(rest(), GOV, null), "need chain v3.2.10");
    }

    // ---- detecting the SVM bridge ----

    @Test
    void switchIsReadFirst() {
        routes.put(ProtocolFeatures.PATH, "{\"features\":[{\"name\":\"crossvm-bridge-svm\",\"enabled\":true}]}");
        assertTrue(CrossVmSvm.isBridgeSvmEnabled(rest()));
        routes.put(ProtocolFeatures.PATH, "{\"features\":[{\"name\":\"crossvm-bridge-svm\",\"enabled\":false}]}");
        assertFalse(CrossVmSvm.isBridgeSvmEnabled(rest()));
        assertFalse(paths.stream().anyMatch(p -> p.contains("applied_plan")), paths.toString());
    }

    @Test
    void fallsBackToTheExactPlanOnlyWhenTheSwitchIsNotListed() {
        routes.put(ProtocolFeatures.PATH, "{\"features\":[]}");
        routes.put(ChainUpgrades.appliedPlanPath("v3.2.10"), "{\"height\":\"123\"}");
        assertTrue(CrossVmSvm.isBridgeSvmEnabled(rest()));
        assertTrue(paths.contains("/cosmos/upgrade/v1beta1/applied_plan/v3.2.10"), paths.toString());
        ChainUpgrades.clearCache();
        routes.put(ChainUpgrades.appliedPlanPath("v3.2.10"), "{\"height\":\"0\"}");
        assertFalse(CrossVmSvm.isBridgeSvmEnabled(rest()));
        // A node below v3.2.4 (route not served) also falls back.
        ChainUpgrades.clearCache();
        routes.remove(ProtocolFeatures.PATH);
        routes.put(ChainUpgrades.appliedPlanPath("v3.2.10"), "{\"height\":\"5\"}");
        assertTrue(CrossVmSvm.isBridgeSvmEnabled(rest()));
    }

    @Test
    void doesNotGuessWhenTheNetworkCannotBeAsked() {
        routes.put(ProtocolFeatures.PATH, "boom");
        statuses.put(ProtocolFeatures.PATH, 500);
        assertThrows(ProtocolFeatures.FeatureQueryException.class, () -> CrossVmSvm.isBridgeSvmEnabled(rest()));
        assertFalse(paths.stream().anyMatch(p -> p.contains("applied_plan")), paths.toString());
    }

    // ---- EVM bridge calldata ----

    @Test
    void bridgeCallDataForTheSvm() {
        List<CrossVmSvm.AccountMeta> accounts = List.of(new CrossVmSvm.AccountMeta(A, true, true));
        EvmCrossVmBridge.CallRequest req = EvmCrossVmBridge.svmCallRequest(SYSTEM, accounts, DATA);
        assertEquals("0x0000000000000000000000000000000000000901", req.to);
        assertEquals(BigInteger.ZERO, req.value);
        byte[] cd = Hex.decode(req.data);
        assertArrayEquals(EvmPrecompiles.selector("executeCrossVMCall(uint8,string,bytes)"), Arrays.copyOf(cd, 4));
        byte[] args = Arrays.copyOfRange(cd, 4, cd.length);
        assertEquals(BigInteger.TWO, EvmPrecompiles.word(args, 0));
        int strOff = EvmPrecompiles.word(args, 1).intValue();
        int bytesOff = EvmPrecompiles.word(args, 2).intValue();
        assertEquals(0x60, strOff);
        int strLen = EvmPrecompiles.word(args, strOff / 32).intValue();
        assertEquals(SYSTEM, new String(args, strOff + 32, strLen, StandardCharsets.US_ASCII));
        int payLen = EvmPrecompiles.word(args, bytesOff / 32).intValue();
        byte[] payload = Arrays.copyOfRange(args, bytesOff + 32, bytesOff + 32 + payLen);
        assertArrayEquals(CrossVmSvm.encodeInstruction(accounts, DATA), payload);
        assertEquals(0, args.length % 32);
        // The selector is the published one.
        assertEquals("0x" + Hex.encode(Arrays.copyOf(cd, 4)), "0x" + Hex.encode(
                io.github.qorechain.utils.Hashing.keccak256("executeCrossVMCall(uint8,string,bytes)")).substring(0, 8));

        assertMessage(() -> EvmCrossVmBridge.svmCallData("1" + SYSTEM, List.of(), new byte[0]), "canonical");
        assertThrows(IllegalArgumentException.class,
                () -> EvmCrossVmBridge.svmCallData("0OIl", List.of(), new byte[0]));
    }

    @Test
    void bridgeAnswerDecodes() {
        String ret = "0000000000000000000000000000000000000000000000000000000000000020"
                + "0000000000000000000000000000000000000000000000000000000000000003"
                + "0102030000000000000000000000000000000000000000000000000000000000";
        assertArrayEquals(new byte[] {1, 2, 3}, EvmCrossVmBridge.decodeAnswer("0x" + ret));
        assertThrows(IllegalArgumentException.class, () -> EvmCrossVmBridge.decodeAnswer(ret.substring(0, 128)));
    }

    @Test
    void upgradeConstant() {
        assertEquals("v3.2.10", ChainUpgrades.V3_2_10);
        assertEquals("crossvm-bridge-svm", CrossVmSvm.BRIDGE_SVM_FEATURE);
        assertEquals(2, EvmCrossVmBridge.TARGET_VM_SVM);
    }

    // ---- helpers ----

    private static byte[] filled(int n, int v) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) v);
        return b;
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String s) {
        try {
            return MAPPER.readTree(s);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Golden calldata produced by @qorechain/evm bridgeSvmCallData for the same input. */
    @Test
    void bridgeSvmCallDataMatchesTypeScript() {
        byte[] a = new byte[32];
        for (int i = 0; i < 32; i++) {
            a[i] = (byte) (i + 1);
        }
        byte[] got = EvmCrossVmBridge.svmCallData(
                "11111111111111111111111111111111",
                java.util.List.of(new CrossVmSvm.AccountMeta(a, true, true)),
                java.util.HexFormat.of().parseHex("0200000040420f0000000000"));
        assertEquals("3c11078c0000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000", java.util.HexFormat.of().formatHex(got));
    }

    private static void assertMessage(org.junit.jupiter.api.function.Executable run, String part) {
        Throwable e = assertThrows(IllegalArgumentException.class, run);
        assertTrue(e.getMessage().contains(part), "expected \"" + part + "\" in: " + e.getMessage());
    }
}
