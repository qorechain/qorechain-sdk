package io.github.qorechain.tx;

/**
 * A transaction was not seen in a block before the deadline. It may still be included (for
 * example after a short network pause during an upgrade): look it up later by {@link #txHash}
 * and do not send it again.
 *
 * <p>It extends {@link IllegalStateException}, the type the wait helpers threw before, so code
 * that catches that keeps working.
 */
public class TxInclusionTimeoutException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** {@code "tx_inclusion_timeout"}. */
    public static final String KIND = "tx_inclusion_timeout";

    /** {@link #KIND}. */
    public final String kind = KIND;
    /** The transaction hash (upper-case hex) to look up later. */
    public final String txHash;
    /** How long the helper waited, in milliseconds. */
    public final long timeoutMs;

    public TxInclusionTimeoutException(String txHash, long timeoutMs, Throwable lastError) {
        super(
                "timed out waiting for tx "
                        + txHash
                        + " after "
                        + timeoutMs
                        + "ms: it may still be included; look it up by hash later and do not send"
                        + " it again"
                        + (lastError == null ? "" : " (last error: " + lastError.getMessage() + ")"),
                lastError);
        this.txHash = txHash;
        this.timeoutMs = timeoutMs;
    }
}
