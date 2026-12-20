package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.crossvm.CrossVmSvm;
import io.github.qorechain.evm.EvmCrossVmBridge;
import io.github.qorechain.evm.EvmCrossVmBridge.CrossVmTargetVmException;
import io.github.qorechain.utils.Hashing;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Chain v3.3.0: the cross-VM callback method on 0x0901 . */
class V330CrossVmTest {

    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] PAYLOAD = {0x7b, 0x7d};

    // `cast calldata "executeCrossVMCallWithCallback(uint8,string,bytes)" 1 "qor1contract" 0x7b7d`
    private static final String TAIL =
            "0000000000000000000000000000000000000000000000000000000000000001"
                    + "0000000000000000000000000000000000000000000000000000000000000060"
                    + "00000000000000000000000000000000000000000000000000000000000000a0"
                    + "000000000000000000000000000000000000000000000000000000000000000c"
                    + "716f7231636f6e74726163740000000000000000000000000000000000000000"
                    + "0000000000000000000000000000000000000000000000000000000000000002"
                    + "7b7d000000000000000000000000000000000000000000000000000000000000";

    @Test
    void selectorsAreTheKeccakOfTheSignatures() {
        assertEquals(
                "0x" + HEX.formatHex(Hashing.keccak256(EvmCrossVmBridge.CALLBACK_SIGNATURE)).substring(0, 8),
                EvmCrossVmBridge.CALLBACK_SELECTOR);
        assertEquals("0xe152b7a0", EvmCrossVmBridge.CALLBACK_SELECTOR);
        assertEquals(
                "e152b7a0",
                HEX.formatHex(
                                Hashing.keccak256(
                                        "executeCrossVMCallWithCallback(uint8,string,bytes)"
                                                .getBytes(StandardCharsets.UTF_8)))
                        .substring(0, 8));
        assertEquals(
                "0x" + HEX.formatHex(Hashing.keccak256(EvmCrossVmBridge.SIGNATURE)).substring(0, 8),
                EvmCrossVmBridge.SELECTOR);
        assertEquals("0x3c11078c", EvmCrossVmBridge.SELECTOR);
    }

    @Test
    void callbackCalldataIsExact() {
        assertEquals(
                "e152b7a0" + TAIL,
                HEX.formatHex(EvmCrossVmBridge.encodeCallWithCallback(1, "qor1contract", PAYLOAD)));
        assertEquals(
                "3c11078c" + TAIL,
                HEX.formatHex(EvmCrossVmBridge.encodeCall(1, "qor1contract", PAYLOAD)));
    }

    @Test
    void plainMethodRefusesTheCallbackBit() {
        for (int vm : new int[] {0x80, 0x81, 0x82, 0xff}) {
            CrossVmTargetVmException e =
                    assertThrows(
                            CrossVmTargetVmException.class,
                            () -> EvmCrossVmBridge.encodeCall(vm, "qor1contract", PAYLOAD));
            assertEquals("crossvm_callback_bit", e.kind);
            assertEquals(vm, e.targetVm);
            assertTrue(e.getMessage().contains("executeCrossVMCallWithCallback"), e.getMessage());
        }
    }

    @Test
    void callbackMethodTakesOnlyCosmWasmOrSvm() {
        for (int vm : new int[] {0, 3, 0x81, 0x82, 255}) {
            CrossVmTargetVmException e =
                    assertThrows(
                            CrossVmTargetVmException.class,
                            () -> EvmCrossVmBridge.encodeCallWithCallback(vm, "x", PAYLOAD));
            assertEquals("crossvm_callback_target_vm", e.kind);
        }
        EvmCrossVmBridge.encodeCallWithCallback(2, "11111111111111111111111111111111", PAYLOAD);
    }

    @Test
    void svmCallbackCalldataSwapsOnlyTheSelector() {
        byte[] a = new byte[32];
        for (int i = 0; i < 32; i++) {
            a[i] = (byte) (i + 1);
        }
        List<CrossVmSvm.AccountMeta> accounts = List.of(new CrossVmSvm.AccountMeta(a, true, true));
        byte[] data = HEX.parseHex("0200000040420f0000000000");
        String plain = HEX.formatHex(EvmCrossVmBridge.svmCallData("11111111111111111111111111111111", accounts, data));
        String cb =
                HEX.formatHex(
                        EvmCrossVmBridge.svmCallDataWithCallback(
                                "11111111111111111111111111111111", accounts, data));
        assertEquals("e152b7a0" + plain.substring(8), cb);
        EvmCrossVmBridge.CallRequest req =
                EvmCrossVmBridge.svmCallRequestWithCallback("11111111111111111111111111111111", accounts, data);
        assertEquals(EvmCrossVmBridge.ADDRESS, req.to);
        assertEquals("0x" + cb, req.data);
        assertEquals(java.math.BigInteger.ZERO, req.value);
    }
}
