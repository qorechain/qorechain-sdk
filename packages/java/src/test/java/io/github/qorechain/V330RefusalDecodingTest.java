package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.query.Http;
import io.github.qorechain.tx.AutoGas;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.TxError;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Refusals at CheckTx, at simulation and of an already proven key decode to typed errors. */
class V330RefusalDecodingTest {

    private static final String PROVEN_LOG =
            "failed to execute message; message index: 0: the key of qor18vakp9we35c40q7xz9llvsy04z3p2c7k5fsqju"
                    + " is already proven: PQC proof of possession does not verify";

    private HttpServer server;
    private String url;
    private volatile int status = 200;
    private volatile String body = "{}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void answer(HttpExchange ex) throws IOException {
        ex.getRequestBody().readAllBytes();
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private static Http.Options once() {
        Http.Options o = new Http.Options();
        o.retries = 0;
        return o;
    }

    private static String json(String s) throws Exception {
        return new ObjectMapper().writeValueAsString(s);
    }

    // ---- already proven ----

    @Test
    void alreadyProvenHasItsOwnKind() {
        TxError.QoreTxException e = TxError.decode(231, "pqc", PROVEN_LOG, "AB");
        assertEquals("pqc_possession_already_proven", e.kind);
        assertEquals(231, e.code);
        assertTrue(e.getMessage().startsWith("this key's possession is already proven; nothing to send"), e.getMessage());
        assertEquals("pqc_possession_already_proven", TxError.decode(0, null, PROVEN_LOG, null).kind);
        // A plain 231 keeps the proof hint.
        assertEquals("pqc_proof_of_possession_invalid",
                TxError.decode(231, "pqc", "PQC proof of possession does not verify", null).kind);
        // The bridge's duplicate deposit is another refusal.
        assertTrue(!"pqc_possession_already_proven".equals(
                TxError.decode(5, "bridge", "deposit 0xab is already proven", null).kind));
    }

    // ---- text-only refusals ----

    @Test
    void decodeTextReadsTheCodespaceAndCode() {
        TxError.QoreTxException a = TxError.decodeText(
                "Broadcasting transaction failed with code 231 (codespace: pqc). Log: a proof of possession is"
                        + " required (no fee charged): PQC proof of possession does not verify", null);
        assertEquals(231, a.code);
        assertEquals("pqc", a.codespace);
        assertEquals("pqc_proof_of_possession_invalid", a.kind);
        TxError.QoreTxException b = TxError.decodeText("rpc error: codespace: pqc code: 231: proof missing", null);
        assertEquals("pqc_proof_of_possession_invalid", b.kind);
        TxError.QoreTxException c = TxError.decodeText("{\"codespace\":\"pqc\",\"code\":20,\"log\":\"x\"}", null);
        assertEquals(20, c.code);
        TxError.QoreTxException d = TxError.decodeText(
                "Query failed with (6): rpc error: code = Unknown desc = dilithium pubkey required for hybrid or"
                        + " pqc_only key type: invalid PQC key length [errors.go:151] with gas used: '1159': unknown"
                        + " request", null);
        assertEquals("pqc", d.codespace);
        assertEquals(3, d.code);
        assertEquals("pqc_key_invalid_length", d.kind);
        TxError.QoreTxException q = TxError.decodeText("Query failed with (6): something else", null);
        assertEquals("sdk", q.codespace);
        assertEquals(6, q.code);
        assertNull(TxError.decodeText("connection reset", null));
    }

    // ---- simulation ----

    @Test
    void simulationRefusalNamingACodeIsDecoded() throws Exception {
        status = 500;
        body = "{\"code\":2,\"message\":" + json("rpc error: codespace: pqc code: 231: a proof of possession is"
                + " required (no fee charged)") + ",\"details\":[]}";
        TxError.QoreTxException e = assertThrows(
                TxError.QoreTxException.class, () -> AutoGas.simulate(url, new byte[] {1}, once()));
        assertEquals(231, e.code);
        assertEquals("pqc", e.codespace);
    }

    @Test
    void simulationRefusalNamingNoCodeIsTyped() throws Exception {
        status = 400;
        body = "{\"code\":3,\"message\":" + json("rpc error: code = Unknown desc = something new went wrong"
                + " with gas used: '10'") + "}";
        TxError.QoreTxException e = assertThrows(
                TxError.QoreTxException.class, () -> AutoGas.simulate(url, new byte[] {1}, once()));
        assertEquals("simulation_refused", e.kind);
    }

    @Test
    void gatewayFailureStaysAnHttpError() {
        status = 502;
        body = "bad gateway";
        assertThrows(Http.QoreHttpException.class, () -> AutoGas.simulate(url, new byte[] {1}, once()));
    }

    // ---- broadcast ----

    @Test
    void checkTxRefusalIsDecoded() {
        body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"code\":231,\"codespace\":\"pqc\","
                + "\"log\":\"a proof of possession is required (no fee charged): PQC proof of possession does not"
                + " verify\",\"hash\":\"AA\"}}";
        Broadcaster bc = new Broadcaster(url, once());
        TxError.QoreTxException e = assertThrows(
                TxError.QoreTxException.class, () -> bc.broadcast(new byte[] {1}, Broadcaster.Mode.SYNC));
        assertEquals("pqc_proof_of_possession_invalid", e.kind);
        TxError.QoreTxException f = assertThrows(TxError.QoreTxException.class, () -> bc.submit(new byte[] {1}));
        assertEquals(231, f.code);
    }

    @Test
    void jsonRpcRefusalNamingAnErrorIsDecoded() {
        body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,\"message\":\"Internal error\","
                + "\"data\":\"mempool is full: tx already in mempool\"}}";
        Broadcaster bc = new Broadcaster(url, once());
        TxError.QoreTxException e = assertThrows(
                TxError.QoreTxException.class, () -> bc.broadcast(new byte[] {1}, Broadcaster.Mode.SYNC));
        assertEquals("sdk", e.codespace);
        assertEquals(19, e.code);
    }

    @Test
    void txAlreadyInCacheCountsAsAccepted() {
        body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,\"message\":\"Internal error\","
                + "\"data\":\"tx already exists in cache\"}}";
        Broadcaster bc = new Broadcaster(url, once());
        Broadcaster.Result r = bc.broadcast(new byte[] {1}, Broadcaster.Mode.SYNC);
        assertEquals(0, r.code);
        assertEquals(Broadcaster.txHash(new byte[] {1}), r.transactionHash);
        assertEquals(0, bc.submit(new byte[] {1}).code);
    }
}
