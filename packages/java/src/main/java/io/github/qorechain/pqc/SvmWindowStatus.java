package io.github.qorechain.pqc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * An account's SVM window as the chain reports it (chain v3.2.9): the decoded
 * answer of {@code GET {rest}/qorechain/pqc/v1/svm_window/{address}} or
 * {@code /qorechain/pqc/v1/svm_window_by_key/{base58 key}}.
 *
 * <p>The routes answer {@code found:false} when there is no window. All numbers
 * arrive as JSON strings; counters decode to {@code long}, uqor amounts and the
 * proof nonce (an unsigned 64-bit value) to {@link BigInteger}. Absent fields
 * decode to zero, false or empty.
 */
public final class SvmWindowStatus {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public final boolean found;
    public final String address;
    /** The bound Solana key, base58. */
    public final String svmPubkey;
    /** Whether the stored window still admits a transaction now. */
    public final boolean live;
    public final long openedHeight;
    public final long expiryHeight;
    public final long maxTxs;
    public final long usedTxs;
    /** Native outflow bound in uqor (fees included; token amounts not counted). */
    public final BigInteger maxValue;
    public final BigInteger usedValue;
    public final long remainingBlocks;
    public final long remainingTxs;
    public final BigInteger remainingValue;
    /** The programs the window is narrowed to; empty = any. */
    public final List<String> allowedPrograms;
    public final boolean keyProven;
    public final boolean keyProofRequired;
    /** Whether the bound key can sign through the window right now. */
    public final boolean keyUsable;
    /** The next proof nonce for the bound key (unsigned 64-bit). */
    public final BigInteger keyProofNonce;
    /** The EVM bridge budget (chain v3.2.10; zero when the window has none). */
    public final long bridgeMaxTxs;
    public final long bridgeUsedTxs;
    public final BigInteger bridgeMaxValue;
    public final BigInteger bridgeUsedValue;
    /** {@code bridgeMaxTxs - bridgeUsedTxs}, floored at 0. */
    public final long bridgeRemainingTxs;
    /** {@code bridgeMaxValue - bridgeUsedValue}, floored at 0. */
    public final BigInteger bridgeRemainingValue;

    public SvmWindowStatus(
            boolean found,
            String address,
            String svmPubkey,
            boolean live,
            long openedHeight,
            long expiryHeight,
            long maxTxs,
            long usedTxs,
            BigInteger maxValue,
            BigInteger usedValue,
            long remainingBlocks,
            long remainingTxs,
            BigInteger remainingValue,
            List<String> allowedPrograms,
            boolean keyProven,
            boolean keyProofRequired,
            boolean keyUsable,
            BigInteger keyProofNonce) {
        this(found, address, svmPubkey, live, openedHeight, expiryHeight, maxTxs, usedTxs, maxValue,
                usedValue, remainingBlocks, remainingTxs, remainingValue, allowedPrograms, keyProven,
                keyProofRequired, keyUsable, keyProofNonce, 0L, 0L, BigInteger.ZERO, BigInteger.ZERO);
    }

    /** With the chain v3.2.10 bridge budget. */
    public SvmWindowStatus(
            boolean found,
            String address,
            String svmPubkey,
            boolean live,
            long openedHeight,
            long expiryHeight,
            long maxTxs,
            long usedTxs,
            BigInteger maxValue,
            BigInteger usedValue,
            long remainingBlocks,
            long remainingTxs,
            BigInteger remainingValue,
            List<String> allowedPrograms,
            boolean keyProven,
            boolean keyProofRequired,
            boolean keyUsable,
            BigInteger keyProofNonce,
            long bridgeMaxTxs,
            long bridgeUsedTxs,
            BigInteger bridgeMaxValue,
            BigInteger bridgeUsedValue) {
        this.found = found;
        this.address = address;
        this.svmPubkey = svmPubkey;
        this.live = live;
        this.openedHeight = openedHeight;
        this.expiryHeight = expiryHeight;
        this.maxTxs = maxTxs;
        this.usedTxs = usedTxs;
        this.maxValue = maxValue;
        this.usedValue = usedValue;
        this.remainingBlocks = remainingBlocks;
        this.remainingTxs = remainingTxs;
        this.remainingValue = remainingValue;
        this.allowedPrograms = List.copyOf(allowedPrograms);
        this.keyProven = keyProven;
        this.keyProofRequired = keyProofRequired;
        this.keyUsable = keyUsable;
        this.keyProofNonce = keyProofNonce;
        this.bridgeMaxTxs = bridgeMaxTxs;
        this.bridgeUsedTxs = bridgeUsedTxs;
        this.bridgeMaxValue = bridgeMaxValue == null ? BigInteger.ZERO : bridgeMaxValue;
        this.bridgeUsedValue = bridgeUsedValue == null ? BigInteger.ZERO : bridgeUsedValue;
        this.bridgeRemainingTxs = Math.max(0L, bridgeMaxTxs - bridgeUsedTxs);
        BigInteger left = this.bridgeMaxValue.subtract(this.bridgeUsedValue);
        this.bridgeRemainingValue = left.signum() > 0 ? left : BigInteger.ZERO;
    }

    /** Whether a found window has run out of transactions, value or blocks. */
    public boolean exhausted() {
        return found && !live;
    }

    /** Decode the REST body. */
    public static SvmWindowStatus of(JsonNode b) {
        if (b == null || !b.isObject()) {
            throw new IllegalArgumentException("svm_window: empty response");
        }
        return new SvmWindowStatus(
                SvmWindow.bool(b, "found", "found"),
                SvmWindow.text(b, "address", "address", ""),
                SvmWindow.text(b, "svm_pubkey", "svmPubkey", ""),
                SvmWindow.bool(b, "live", "live"),
                number(b, "opened_height", "openedHeight"),
                number(b, "expiry_height", "expiryHeight"),
                number(b, "max_txs", "maxTxs"),
                number(b, "used_txs", "usedTxs"),
                SvmWindow.big(b, "max_value", "maxValue", "svm_window"),
                SvmWindow.big(b, "used_value", "usedValue", "svm_window"),
                number(b, "remaining_blocks", "remainingBlocks"),
                number(b, "remaining_txs", "remainingTxs"),
                SvmWindow.big(b, "remaining_value", "remainingValue", "svm_window"),
                strings(SvmWindow.field(b, "allowed_programs", "allowedPrograms")),
                SvmWindow.bool(b, "key_proven", "keyProven"),
                SvmWindow.bool(b, "key_proof_required", "keyProofRequired"),
                SvmWindow.bool(b, "key_usable", "keyUsable"),
                SvmWindow.big(b, "key_proof_nonce", "keyProofNonce", "svm_window"),
                number(b, "bridge_max_txs", "bridgeMaxTxs"),
                number(b, "bridge_used_txs", "bridgeUsedTxs"),
                SvmWindow.big(b, "bridge_max_value", "bridgeMaxValue", "svm_window"),
                SvmWindow.big(b, "bridge_used_value", "bridgeUsedValue", "svm_window"));
    }

    /** Decode a REST body supplied as a JSON string. */
    public static SvmWindowStatus parse(String json) {
        try {
            return of(MAPPER.readTree(json));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("svm_window: decoding response: " + e.getMessage(), e);
        }
    }

    private static long number(JsonNode b, String snake, String camel) {
        BigInteger v = SvmWindow.big(b, snake, camel, "svm_window");
        try {
            return v.longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("svm_window: field " + snake + " is out of range: " + v);
        }
    }

    private static List<String> strings(JsonNode a) {
        List<String> out = new ArrayList<>();
        if (a != null && a.isArray()) {
            for (JsonNode t : a) {
                if (t.isTextual()) {
                    out.add(t.asText());
                }
            }
        }
        return out;
    }

    @Override
    public String toString() {
        if (!found) {
            return "SvmWindowStatus{found=false}";
        }
        return "SvmWindowStatus{found=true, svmPubkey="
                + svmPubkey
                + ", live="
                + live
                + ", keyUsable="
                + keyUsable
                + ", remainingBlocks="
                + remainingBlocks
                + ", remainingTxs="
                + remainingTxs
                + ", remainingValue="
                + remainingValue
                + "uqor}";
    }
}
