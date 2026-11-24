package io.github.qorechain.evm;

import io.github.qorechain.crossvm.CrossVmSvm;
import io.github.qorechain.utils.Hex;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * The cross-VM bridge precompile {@code 0x0901}:
 * {@code executeCrossVMCall(uint8 targetVM, string targetContract, bytes payload) returns (bytes)}.
 *
 * <p>Target VM 1 is CosmWasm. From chain v3.2.10, target VM 2 is the SVM: an EVM
 * contract (acting as itself) or an account (within its SVM window's bridge budget)
 * calls a program on the crossvm allowlist. The payload is an SVM instruction with its
 * accounts ({@link CrossVmSvm#encodeInstruction}); the answer is the program's return
 * data as ABI {@code bytes}. A refusal reverts with an {@code Error(string)} reason.
 *
 * <p>The call is synchronous, carries no value, and may not be a STATICCALL or a
 * DELEGATECALL. An account caller also needs a live EVM window that lists
 * {@code 0x0901}.
 */
public final class EvmCrossVmBridge {

    private EvmCrossVmBridge() {}

    /** The bridge precompile address. */
    public static final String ADDRESS = "0x0000000000000000000000000000000000000901";

    /** The function signature the selector is taken from. */
    public static final String SIGNATURE = "executeCrossVMCall(uint8,string,bytes)";

    /** Bridge target VM number of CosmWasm. */
    public static final int TARGET_VM_COSMWASM = 1;

    /** Bridge target VM number of the SVM (chain v3.2.10). */
    public static final int TARGET_VM_SVM = CrossVmSvm.BRIDGE_TARGET_VM_SVM;

    /** A transaction request for a direct bridge call: send to {@link #to} with no value. */
    public static final class CallRequest {
        public final String to;
        /** {@code 0x}-prefixed calldata. */
        public final String data;
        /** Always 0: the bridge refuses a value. */
        public final BigInteger value;

        public CallRequest(String to, String data, BigInteger value) {
            this.to = to;
            this.data = data;
            this.value = value;
        }
    }

    /** Calldata of {@code executeCrossVMCall(targetVm, targetContract, payload)}. */
    public static byte[] encodeCall(int targetVm, String targetContract, byte[] payload) {
        if (targetVm < 0 || targetVm > 255) {
            throw new IllegalArgumentException("targetVM is a uint8, got " + targetVm);
        }
        byte[] contract = (targetContract == null ? "" : targetContract).getBytes(StandardCharsets.UTF_8);
        byte[] p = payload == null ? new byte[0] : payload;
        byte[] contractTail = rightPad(contract);
        long contractOffset = 3 * 32;
        long payloadOffset = contractOffset + 32 + contractTail.length;
        return concat(
                EvmPrecompiles.selector(SIGNATURE),
                EvmPrecompiles.leftPad32(BigInteger.valueOf(targetVm)),
                EvmPrecompiles.leftPad32(BigInteger.valueOf(contractOffset)),
                EvmPrecompiles.leftPad32(BigInteger.valueOf(payloadOffset)),
                EvmPrecompiles.leftPad32(BigInteger.valueOf(contract.length)),
                contractTail,
                EvmPrecompiles.leftPad32(BigInteger.valueOf(p.length)),
                rightPad(p));
    }

    /**
     * Calldata of {@code executeCrossVMCall(2, program, payload)} (chain v3.2.10): the
     * program must be the canonical base58 spelling of a 32-byte address.
     */
    public static byte[] svmCallData(String program, List<CrossVmSvm.AccountMeta> accounts, byte[] data) {
        CrossVmSvm.bridgeTarget(program);
        return encodeCall(TARGET_VM_SVM, program, CrossVmSvm.encodeInstruction(accounts, data));
    }

    /**
     * A transaction request for a direct bridge call from an account (no value: the
     * bridge refuses one). Contracts call
     * {@code IQoreCrossVM(0x0901).executeCrossVMCall(2, program, payload)} with the
     * payload from {@link CrossVmSvm#encodeInstruction}.
     */
    public static CallRequest svmCallRequest(String program, List<CrossVmSvm.AccountMeta> accounts, byte[] data) {
        return new CallRequest(ADDRESS, Hex.encodePrefixed(svmCallData(program, accounts, data)), BigInteger.ZERO);
    }

    /** Decode the bridge's answer (ABI {@code bytes}) to the callee's raw return data. */
    public static byte[] decodeAnswer(byte[] returnData) {
        if (returnData == null) {
            throw new IllegalArgumentException("bridge answer is empty");
        }
        BigInteger off = EvmPrecompiles.word(returnData, 0);
        if (off.bitLength() > 31 || off.intValue() % 32 != 0) {
            throw new IllegalArgumentException("bridge answer: bad bytes offset " + off);
        }
        int at = off.intValue();
        if (returnData.length < at + 32) {
            throw new IllegalArgumentException("bridge answer too short for the bytes length");
        }
        BigInteger len = new BigInteger(1, Arrays.copyOfRange(returnData, at, at + 32));
        if (len.bitLength() > 31 || returnData.length - at - 32 < len.intValue()) {
            throw new IllegalArgumentException("bridge answer declares " + len + " bytes but carries fewer");
        }
        return Arrays.copyOfRange(returnData, at + 32, at + 32 + len.intValue());
    }

    /** {@link #decodeAnswer(byte[])} of {@code 0x}-prefixed hex. */
    public static byte[] decodeAnswer(String returnDataHex) {
        return decodeAnswer(Hex.decode(returnDataHex));
    }

    private static byte[] rightPad(byte[] b) {
        return b.length == 0 ? new byte[0] : EvmPrecompiles.rightPad32(b);
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] out = new byte[n];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
