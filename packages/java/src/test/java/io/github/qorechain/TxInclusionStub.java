package io.github.qorechain;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.nio.charset.StandardCharsets;

/**
 * Test stub for the tx-by-hash reads the ensure helpers make after CheckTx: every tx is
 * included with code 0, over REST ({@code GET /cosmos/tx/v1beta1/txs/{hash}}) and over the RPC
 * {@code tx} method.
 */
final class TxInclusionStub {

    private TxInclusionStub() {}

    /** Serve the REST tx-by-hash route: included, code 0. */
    static void install(HttpServer server) {
        server.createContext(
                "/cosmos/tx/v1beta1/txs/",
                ex -> {
                    String hash = ex.getRequestURI().getPath().replaceAll(".*/", "");
                    byte[] b = restAnswer(hash).getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("content-type", "application/json");
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                    ex.close();
                });
    }

    /** The REST answer for an included tx. */
    static String restAnswer(String hash) {
        return "{\"tx_response\":{\"txhash\":\"" + hash + "\",\"height\":\"7\",\"code\":0}}";
    }

    /** The RPC answer to a {@code tx} call (included, code 0), or null for any other method. */
    static String rpcAnswer(JsonNode req) {
        if (req == null || !"tx".equals(req.path("method").asText())) {
            return null;
        }
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"hash\":\"00\",\"height\":\"7\","
                + "\"tx_result\":{\"code\":0,\"log\":\"\"}}}";
    }
}
