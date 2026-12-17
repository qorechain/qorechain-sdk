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

    /** @param rpcUrl the consensus RPC endpoint (e.g. {@code http://localhost:26657}). */
    public Broadcaster(String rpcUrl) {
        this.rpc = new JsonRpcClient(rpcUrl);
    }

    public Broadcaster(String rpcUrl, Http.Options options) {
        this.rpc = new JsonRpcClient(rpcUrl, options);
    }

    /** Broadcast {@code txRawBytes} in the given mode. */
    public Result broadcast(byte[] txRawBytes, Mode mode) {
        String txB64 = Base64.getEncoder().encodeToString(txRawBytes);
        switch (mode) {
            case ASYNC: {
                JsonNode res = rpc.call("broadcast_tx_async", List.of(txB64));
                return resultFromCheck(res);
            }
            case COMMIT: {
                JsonNode res = rpc.call("broadcast_tx_commit", List.of(txB64));
                return resultFromCommit(res);
            }
            case SYNC:
            default: {
                JsonNode res = rpc.call("broadcast_tx_sync", List.of(txB64));
                Result r = resultFromCheck(res);
                if (r.code != 0) {
                    throw TxError.decode(r.code, codespace(res), r.rawLog, r.transactionHash);
                }
                return r;
            }
        }
    }

    /**
     * Poll the RPC {@code tx} method until {@code txHash} (hex) is in a block, then return its
     * result. Throws the decoded {@link TxError.QoreTxException} when the block refused it
     * (non-zero code), and {@link IllegalStateException} when it is not included within {@code
     * timeoutMs}.
     */
    public Result waitForTx(String txHash, long timeoutMs, long pollIntervalMs) {
        String hashB64 = Base64.getEncoder().encodeToString(io.github.qorechain.utils.Hex.decode(txHash));
        long deadline = System.currentTimeMillis() + timeoutMs;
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
                throw new IllegalStateException(
                        "timed out waiting for tx " + txHash + " after " + timeoutMs + "ms");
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
