package io.github.qorechain.tx;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.JsonRpcClient;
import java.util.Base64;
import java.util.List;

/**
 * Broadcasts signed {@code TxRaw} bytes via the consensus RPC endpoint's
 * {@code broadcast_tx_*} JSON-RPC methods.
 *
 * <ul>
 *   <li>{@code sync} - submit and return after CheckTx (returns the tx hash).
 *   <li>{@code async} - submit and return immediately.
 *   <li>{@code commit} - submit and wait for the tx to land in a block; throws
 *       on a non-zero delivery code.
 * </ul>
 *
 * <p>A transaction is submitted once and never sent again: the submitting request is not
 * retried, because a request that failed on the way back may still have reached the node.
 * The hash is computed locally ({@link #txHash}), so a transaction whose submission ended
 * in a connection error, a 5xx answer or a timeout (a node pausing during an upgrade) is
 * looked up by that hash instead ({@link #submit}, {@link #broadcastAndWait}). A CheckTx
 * answer "tx already in mempool" (code 19) means the node holds it: it counts as accepted.
 * A wait that runs out throws {@link TxInclusionTimeoutException} with the hash.
 */
public final class Broadcaster {

    /** Broadcast mode. */
    public enum Mode {
        SYNC,
        ASYNC,
        COMMIT
    }

    /** The result of a broadcast. */
    public static final class Result {
        public final String transactionHash;
        public final int code;
        public Long height;
        public String rawLog;
        /**
         * The tx result's {@code data} field - a protobuf {@code TxMsgData} carrying the
         * per-message responses, or {@code null} when the node returned none.
         *
         * <p>Only a {@link Mode#COMMIT} broadcast waits long enough to have it: a
         * {@code sync}/{@code async} broadcast returns after CheckTx, before the messages
         * have run. Decoders for typed responses live with their module helper (e.g.
         * {@code CrossVMClient.decodeCallResponses}).
         */
        public byte[] data;
        /**
         * The events the tx result carried (a {@link Mode#COMMIT} broadcast's
         * in-block events; empty otherwise). Read failed authorised executions out of
         * them with {@link Authenticator#executionResults}.
         */
        public java.util.List<Event> events = java.util.List.of();
        /**
         * True when the submission ended in a connection error, a 5xx answer or a timeout
         * ({@link #submit}): the node may or may not hold the transaction. Look it up by
         * {@link #transactionHash} (as {@link #broadcastAndWait} does); never send it again.
         */
        public boolean unconfirmed;

        public Result(String transactionHash, int code) {
            this.transactionHash = transactionHash;
            this.code = code;
        }
    }

    /** One ABCI event of a tx result: its type and its attributes in order. */
    public static final class Event {
        public final String type;
        /** The attributes as {@code (key, value)} pairs, in the order the chain emitted them. */
        public final java.util.List<java.util.Map.Entry<String, String>> attributes;

        public Event(String type, java.util.List<java.util.Map.Entry<String, String>> attributes) {
            this.type = type;
            this.attributes = java.util.List.copyOf(attributes);
        }

        /** The value of the first attribute named {@code key}, or {@code null}. */
        public String attribute(String key) {
            for (java.util.Map.Entry<String, String> a : attributes) {
                if (a.getKey().equals(key)) {
                    return a.getValue();
                }
            }
            return null;
        }
    }

    /** Decode the {@code events} array of a tx result JSON (RPC or REST shape). */
    public static java.util.List<Event> eventsOf(JsonNode txResult) {
        JsonNode arr = txResult == null ? null : txResult.get("events");
        java.util.List<Event> out = new java.util.ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode e : arr) {
            java.util.List<java.util.Map.Entry<String, String>> attrs = new java.util.ArrayList<>();
            JsonNode as = e.get("attributes");
            if (as != null && as.isArray()) {
                for (JsonNode a : as) {
                    attrs.add(java.util.Map.entry(text(a, "key") == null ? "" : text(a, "key"),
                            text(a, "value") == null ? "" : text(a, "value")));
                }
            }
            String type = text(e, "type");
            out.add(new Event(type == null ? "" : type, attrs));
        }
        return out;
    }

    private final JsonRpcClient rpc;
    /** Submits transactions: never retried, so a transaction is never sent twice. */
    private final JsonRpcClient submitRpc;

    /** The wait of a {@link Mode#COMMIT} broadcast that has to fall back to polling, in ms. */
    public static final long DEFAULT_WAIT_TIMEOUT_MS = 60_000L;

    /** The poll interval of that wait, in ms. */
    public static final long DEFAULT_POLL_INTERVAL_MS = 2_000L;

    /** The CheckTx code of a transaction the node already holds ("tx already in mempool"). */
    public static final int CODE_TX_IN_MEMPOOL = 19;

    /** @param rpcUrl the consensus RPC endpoint (e.g. {@code http://localhost:26657}). */
    public Broadcaster(String rpcUrl) {
        this(rpcUrl, new Http.Options());
    }

    public Broadcaster(String rpcUrl, Http.Options options) {
        this.rpc = new JsonRpcClient(rpcUrl, options);
        Http.Options once = new Http.Options();
        once.timeoutMs = options.timeoutMs;
        once.retryDelayMs = options.retryDelayMs;
        once.retries = 0;
        this.submitRpc = new JsonRpcClient(rpcUrl, once);
    }

    /** The transaction hash of signed {@code TxRaw} bytes: upper-case hex SHA-256. */
    public static String txHash(byte[] txRawBytes) {
        return io.github.qorechain.utils.Hex.encode(io.github.qorechain.utils.Hashing.sha256(txRawBytes))
                .toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * Submit {@code txRawBytes} once ({@code broadcast_tx_sync}) and return after CheckTx.
     *
     * <p>A CheckTx refusal throws the decoded {@link TxError.QoreTxException}; "tx already in
     * mempool" (code 19) counts as accepted. When the request ends in a connection error, a
     * 5xx answer or a timeout, the result carries the locally computed hash with {@link
     * Result#unconfirmed} set instead of an error: the node may hold the transaction, so look
     * it up by hash ({@link #waitForTx}); never send it again.
     */
    public Result submit(byte[] txRawBytes) {
        String hash = txHash(txRawBytes);
        String txB64 = Base64.getEncoder().encodeToString(txRawBytes);
        JsonNode res;
        try {
            res = submitRpc.call("broadcast_tx_sync", List.of(txB64));
        } catch (RuntimeException e) {
            if (isAlreadyInCache(e)) {
                return new Result(hash, 0);
            }
            if (!TxTracker.isTransientError(e)) {
                throw decodedOr(e, hash);
            }
            Result r = new Result(hash, 0);
            r.unconfirmed = true;
            r.rawLog = e.getMessage();
            return r;
        }
        Result r = resultFromCheck(res);
        if (isInMempool(res)) {
            Result held = new Result(r.transactionHash == null ? hash : r.transactionHash, 0);
            held.rawLog = r.rawLog;
            return held;
        }
        if (r.code != 0) {
            throw TxError.decode(r.code, codespace(res), r.rawLog, r.transactionHash);
        }
        if (r.transactionHash == null || r.transactionHash.isEmpty()) {
            Result withHash = new Result(hash, 0);
            withHash.rawLog = r.rawLog;
            withHash.data = r.data;
            return withHash;
        }
        return r;
    }

    /**
     * Submit {@code txRawBytes} once ({@link #submit}) and wait for its block ({@link
     * #waitForTx}), riding through a node that pauses: a failed submission and failed polls
     * are looked up by hash until {@code timeoutMs}, never re-sent.
     *
     * @throws TxError.QoreTxException on a CheckTx refusal or a non-zero code in the block.
     * @throws TxInclusionTimeoutException with the hash when the tx is not seen in time.
     */
    public Result broadcastAndWait(byte[] txRawBytes, long timeoutMs, long pollIntervalMs) {
        Result submitted = submit(txRawBytes);
        return waitForTx(submitted.transactionHash, timeoutMs, pollIntervalMs);
    }

    /** Broadcast {@code txRawBytes} in the given mode. */
    public Result broadcast(byte[] txRawBytes, Mode mode) {
        String txB64 = Base64.getEncoder().encodeToString(txRawBytes);
        switch (mode) {
            case ASYNC: {
                JsonNode res = submitRpc.call("broadcast_tx_async", List.of(txB64));
                return resultFromCheck(res);
            }
            case COMMIT: {
                String hash = txHash(txRawBytes);
                JsonNode res;
                try {
                    res = submitRpc.call("broadcast_tx_commit", List.of(txB64));
                } catch (RuntimeException e) {
                    // The node may hold the tx (a pause, or its own commit timeout): look it
                    // up by hash, never send it again.
                    if (TxTracker.isTransientError(e) || isCommitTimeout(e) || isAlreadyInCache(e)) {
                        return waitForTx(hash, DEFAULT_WAIT_TIMEOUT_MS, DEFAULT_POLL_INTERVAL_MS);
                    }
                    throw decodedOr(e, hash);
                }
                JsonNode checkTx = res == null ? null : res.get("check_tx");
                if (isInMempool(checkTx)) {
                    return waitForTx(hash, DEFAULT_WAIT_TIMEOUT_MS, DEFAULT_POLL_INTERVAL_MS);
                }
                return resultFromCommit(res);
            }
            case SYNC:
            default: {
                JsonNode res;
                try {
                    res = submitRpc.call("broadcast_tx_sync", List.of(txB64));
                } catch (RuntimeException e) {
                    if (isAlreadyInCache(e)) {
                        return new Result(txHash(txRawBytes), 0);
                    }
                    throw decodedOr(e, txHash(txRawBytes));
                }
                Result r = resultFromCheck(res);
                if (isInMempool(res)) {
                    Result held = new Result(r.transactionHash == null ? txHash(txRawBytes) : r.transactionHash, 0);
                    held.rawLog = r.rawLog;
                    return held;
                }
                if (r.code != 0) {
                    throw TxError.decode(r.code, codespace(res), r.rawLog, r.transactionHash);
                }
                return r;
            }
        }
    }

    /** A JSON-RPC error saying the node already holds the tx ("tx already exists in cache"). */
    private static boolean isAlreadyInCache(RuntimeException e) {
        if (!(e instanceof JsonRpcClient.JsonRpcException)) {
            return false;
        }
        JsonRpcClient.JsonRpcException j = (JsonRpcClient.JsonRpcException) e;
        String detail = (j.getMessage() + " " + (j.data == null ? "" : j.data.toString()))
                .toLowerCase(java.util.Locale.ROOT);
        return detail.contains("tx already exists in cache");
    }

    /**
     * A JSON-RPC refusal of a broadcast as the decoded {@link TxError.QoreTxException} when its
     * text names a codespace and code or a registered error ({@link TxError#decodeText}),
     * else {@code e} itself.
     */
    private static RuntimeException decodedOr(RuntimeException e, String hash) {
        if (e instanceof JsonRpcClient.JsonRpcException) {
            JsonRpcClient.JsonRpcException j = (JsonRpcClient.JsonRpcException) e;
            String text = j.getMessage()
                    + (j.data == null || j.data.isNull() ? "" : ": " + (j.data.isTextual() ? j.data.asText() : j.data.toString()));
            TxError.QoreTxException decoded = TxError.decodeText(text, hash);
            if (decoded != null) {
                decoded.initCause(e);
                return decoded;
            }
        }
        return e;
    }

    /** A CheckTx answer "tx already in mempool" ({@code sdk} 19): the node holds the tx. */
    private static boolean isInMempool(JsonNode check) {
        if (intOf(check, "code") != CODE_TX_IN_MEMPOOL) {
            return false;
        }
        String cs = text(check, "codespace");
        return cs == null || cs.isEmpty() || "sdk".equals(cs);
    }

    /** The node's own {@code broadcast_tx_commit} wait ran out: the tx may still land. */
    private static boolean isCommitTimeout(RuntimeException e) {
        if (!(e instanceof JsonRpcClient.JsonRpcException)) {
            return false;
        }
        JsonRpcClient.JsonRpcException j = (JsonRpcClient.JsonRpcException) e;
        String detail = (j.getMessage() + " " + (j.data == null ? "" : j.data.toString()))
                .toLowerCase(java.util.Locale.ROOT);
        return detail.contains("timed out waiting for tx");
    }

    /**
     * Poll the RPC {@code tx} method until {@code txHash} (hex) is in a block, then return its
     * result. Throws the decoded {@link TxError.QoreTxException} when the block refused it
     * (non-zero code). Connection errors, 5xx answers and timeouts while waiting (a node
     * pausing during an upgrade) are read as "unknown" and polling goes on.
     *
     * @throws TxInclusionTimeoutException (an {@link IllegalStateException}, kind {@code
     *     tx_inclusion_timeout}, carrying the hash) when the tx is not seen within {@code
     *     timeoutMs}; look it up later, do not send it again.
     */
    public Result waitForTx(String txHash, long timeoutMs, long pollIntervalMs) {
        String hashB64 = Base64.getEncoder().encodeToString(io.github.qorechain.utils.Hex.decode(txHash));
        long deadline = System.currentTimeMillis() + timeoutMs;
        RuntimeException lastError = null;
        while (true) {
            JsonNode res = null;
            try {
                res = rpc.call("tx", List.of(hashB64, false));
            } catch (io.github.qorechain.query.JsonRpcClient.JsonRpcException e) {
                String detail = (e.getMessage() + " " + (e.data == null ? "" : e.data.toString()))
                        .toLowerCase(java.util.Locale.ROOT);
                if (!detail.contains("not found")) {
                    throw e;
                }
            } catch (RuntimeException e) {
                if (!TxTracker.isTransientError(e)) {
                    throw e;
                }
                lastError = e;
            }
            if (res != null && !res.isNull() && res.has("tx_result")) {
                JsonNode txResult = res.get("tx_result");
                int code = intOf(txResult, "code");
                if (code != 0) {
                    throw TxError.decode(code, text(txResult, "codespace"), text(txResult, "log"), txHash);
                }
                Result r = new Result(txHash, 0);
                JsonNode height = res.get("height");
                if (height != null && !height.isNull()) {
                    r.height = height.asLong();
                }
                r.rawLog = text(txResult, "log");
                r.data = dataOf(txResult);
                r.events = eventsOf(txResult);
                return r;
            }
            if (System.currentTimeMillis() + pollIntervalMs > deadline) {
                throw new TxInclusionTimeoutException(txHash, timeoutMs, lastError);
            }
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting for tx " + txHash, e);
            }
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = (n == null) ? null : n.get(field);
        return (v == null || v.isNull()) ? null : v.asText();
    }

    private static int intOf(JsonNode n, String field) {
        JsonNode v = (n == null) ? null : n.get(field);
        return (v == null || v.isNull()) ? 0 : v.asInt();
    }

    private Result resultFromCheck(JsonNode res) {
        Result r = new Result(text(res, "hash"), intOf(res, "code"));
        r.rawLog = text(res, "log");
        r.data = dataOf(res);
        return r;
    }

    /** Base64-decode a tx result's {@code data} field, or null when absent/unreadable. */
    private static byte[] dataOf(JsonNode n) {
        String b64 = text(n, "data");
        if (b64 == null || b64.isEmpty()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String codespace(JsonNode res) {
        return text(res, "codespace");
    }

    private Result resultFromCommit(JsonNode res) {
        String hash = text(res, "hash");
        JsonNode checkTx = res == null ? null : res.get("check_tx");
        // The in-block result is `tx_result` on current nodes; older nodes named it
        // `deliver_tx`. Reading only the old name made every in-block failure look like
        // code 0.
        JsonNode deliverTx = res == null ? null : res.get("tx_result");
        if (deliverTx == null || deliverTx.isNull()) {
            deliverTx = res == null ? null : res.get("deliver_tx");
        }
        int checkCode = intOf(checkTx, "code");
        if (checkCode != 0) {
            throw TxError.decode(checkCode, text(checkTx, "codespace"), text(checkTx, "log"), hash);
        }
        int deliverCode = intOf(deliverTx, "code");
        if (deliverCode != 0) {
            throw TxError.decode(
                    deliverCode, text(deliverTx, "codespace"), text(deliverTx, "log"), hash);
        }
        Result r = new Result(hash, 0);
        r.data = dataOf(deliverTx);
        JsonNode height = res == null ? null : res.get("height");
        if (height != null && !height.isNull()) {
            r.height = height.asLong();
        }
        r.rawLog = text(deliverTx, "log");
        r.events = eventsOf(deliverTx);
        return r;
    }
}
