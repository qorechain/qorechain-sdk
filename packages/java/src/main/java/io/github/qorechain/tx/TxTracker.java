package io.github.qorechain.tx;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.qorechain.query.RestClient;

/**
 * Polls for a broadcast transaction's inclusion in a block, with a timeout, and a
 * small generic retry helper.
 */
public final class TxTracker {

    private TxTracker() {}

    /** An included transaction. */
    public static final class IncludedTx {
        public final String txHash;
        public final long height;
        public final int code;
        public final String rawLog;

        public IncludedTx(String txHash, long height, int code, String rawLog) {
            this.txHash = txHash;
            this.height = height;
            this.code = code;
            this.rawLog = rawLog;
        }
    }

    /** Options for {@link #waitForTx}. */
    public static final class WaitOptions {
        public long timeoutMs = 60000;
        public long pollIntervalMs = 2000;
    }

    /**
     * Poll {@code GET /cosmos/tx/v1beta1/txs/{hash}} until the tx is found (and
     * has a delivery code), throwing on a non-zero code. A {@code null}
     * {@code opts} uses the defaults.
     *
     * <p>Connection errors, 5xx answers and timeouts while waiting (a node pausing during
     * an upgrade) are read as "unknown" and polling goes on until the deadline.
     *
     * @throws TxInclusionTimeoutException (kind {@code tx_inclusion_timeout}, carrying the
     *     hash) when the tx is not seen in time; look it up later, do not send it again.
     */
    public static IncludedTx waitForTx(RestClient rest, String txHash, WaitOptions opts) {
        if (opts == null) {
            opts = new WaitOptions();
        }
        long deadline = System.currentTimeMillis() + opts.timeoutMs;
        RuntimeException lastError = null;
        while (true) {
            JsonNode found = null;
            try {
                JsonNode res = rest.getTx(txHash);
                found = (res == null) ? null : res.get("tx_response");
            } catch (RuntimeException e) {
                // 404 / not-found: tx not in a block yet. A connection error, a 5xx or a
                // timeout (a node pausing during an upgrade) says nothing about the tx:
                // keep polling until the deadline.
                if (!isNotFound(e) && !isTransientError(e)) {
                    throw e;
                }
                lastError = isNotFound(e) ? null : e;
            }
            if (found != null && !found.isNull()
                    && !txHash.equalsIgnoreCase(found.path("txhash").asText(txHash))) {
                found = null; // an answer about another transaction is not an inclusion
            }
            if (found != null && !found.isNull()) {
                int code = found.has("code") ? found.get("code").asInt() : 0;
                String rawLog = found.has("raw_log") ? found.get("raw_log").asText() : null;
                long height = found.has("height") ? found.get("height").asLong() : 0L;
                if (code != 0) {
                    throw TxError.decode(code, found.path("codespace").asText(""), rawLog, txHash);
                }
                return new IncludedTx(txHash, height, code, rawLog);
            }
            if (System.currentTimeMillis() + opts.pollIntervalMs > deadline) {
                throw new TxInclusionTimeoutException(txHash, opts.timeoutMs, lastError);
            }
            sleep(opts.pollIntervalMs);
        }
    }

    /**
     * Whether {@code e} says nothing about a transaction's fate: a connection or transport
     * error, a timeout, or an HTTP 408, 429 or 5xx answer. A wait keeps polling through such
     * errors; a broadcast that failed this way may or may not have reached the node, so the
     * transaction is looked up by hash, never sent again.
     */
    public static boolean isTransientError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof io.github.qorechain.query.Http.QoreHttpException) {
                int status = ((io.github.qorechain.query.Http.QoreHttpException) t).status;
                return status >= 500 || status == 408 || status == 429;
            }
            if (t instanceof java.io.IOException || t instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            String m = t.getMessage();
            if (m != null && m.startsWith("transport error for ")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static boolean isNotFound(RuntimeException e) {
        if (e instanceof io.github.qorechain.query.Http.QoreHttpException) {
            io.github.qorechain.query.Http.QoreHttpException h =
                    (io.github.qorechain.query.Http.QoreHttpException) e;
            if (h.status == 404) {
                return true;
            }
            String body = h.body == null ? "" : h.body.toLowerCase(java.util.Locale.ROOT);
            if (h.status < 500 && body.contains("not found")) {
                return true;
            }
        }
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String l = msg.toLowerCase();
        return l.contains("404") || l.contains("not found") || l.contains("tx not found");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Run {@code action} with exponential-backoff retries. */
    public static <T> T withRetry(java.util.function.Supplier<T> action, int retries, long backoffMs) {
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                last = e;
                if (attempt < retries) {
                    sleep(Math.min(backoffMs * (1L << attempt), 5000));
                }
            }
        }
        throw last;
    }
}
