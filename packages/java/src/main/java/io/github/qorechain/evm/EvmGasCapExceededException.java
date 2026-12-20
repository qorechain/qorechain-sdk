package io.github.qorechain.evm;

import io.github.qorechain.tx.GasLimits;

/**
 * The node answered {@code eth_estimateGas} with "gas required exceeds allowance": the call
 * needs more gas than one EVM transaction may ask for (16,777,216 from chain v3.3.0, {@link
 * GasLimits#DEFAULT_EVM_TX_MAX_GAS}), or more than the sender's balance can pay for. Split the
 * work into smaller transactions, or fund the sender.
 *
 * <p>It extends {@link IllegalArgumentException}, the type the local gas cap check throws.
 */
public class EvmGasCapExceededException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    /** {@code "evm_gas_cap_exceeded"}. */
    public static final String KIND = "evm_gas_cap_exceeded";

    /** The node's text this exception stands for. */
    public static final String NODE_TEXT = "gas required exceeds allowance";

    /** {@link #KIND}. */
    public final String kind = KIND;
    /** The EVM transaction gas cap named in the message. */
    public final long cap;
    /** The node's own message. */
    public final String nodeMessage;

    public EvmGasCapExceededException(String nodeMessage, Throwable cause) {
        super(
                "the call needs more gas than the network's EVM transaction cap of 16,777,216"
                        + " allows, or more than the sender's balance can pay for; split the work"
                        + " into smaller transactions (node: "
                        + nodeMessage
                        + ")",
                cause);
        this.cap = GasLimits.DEFAULT_EVM_TX_MAX_GAS;
        this.nodeMessage = nodeMessage;
    }

    /**
     * {@code e} as an {@link EvmGasCapExceededException} when it (or a cause) carries the
     * node's "gas required exceeds allowance" answer, else {@code null}.
     */
    public static EvmGasCapExceededException from(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof EvmGasCapExceededException) {
                return (EvmGasCapExceededException) t;
            }
            String text = t.getMessage() == null ? "" : t.getMessage();
            if (t instanceof io.github.qorechain.query.JsonRpcClient.JsonRpcException) {
                Object data = ((io.github.qorechain.query.JsonRpcClient.JsonRpcException) t).data;
                if (data != null) {
                    text = text + " " + data;
                }
            }
            if (text.toLowerCase(java.util.Locale.ROOT).contains(NODE_TEXT)) {
                return new EvmGasCapExceededException(text.trim(), e);
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }
}
