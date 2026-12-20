package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.TxError;
import io.github.qorechain.tx.TxInclusionTimeoutException;
import io.github.qorechain.tx.TxTracker;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Riding through the short pause of a chain upgrade: a transaction is submitted once and then
 * looked up by hash; connection errors, 5xx answers and timeouts while waiting are "unknown".
 */
class V330HaltRideThroughTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] TX = "signed-tx-bytes".getBytes(StandardCharsets.UTF_8);

    private HttpServer server;
    private String url;
    private final AtomicInteger broadcasts = new AtomicInteger();
    private final AtomicInteger polls = new AtomicInteger();
    /** The node answers broadcasts with this status (200 = the body below). */
    private volatile int broadcastStatus = 200;
    private volatile String broadcastBody;
    /** The first `failingPolls` tx lookups answer 503, the next `missingPolls` not found. */
    private volatile int failingPolls = 0;
    private volatile int missingPolls = 0;
    private volatile boolean neverIncluded = false;
    private volatile int deliverCode = 0;

    private static String hash(byte[] b) throws Exception {
        return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @BeforeEach
    void start() throws Exception {
        broadcastBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"code\":0,\"log\":\"\",\"hash\":\"" + hash(TX) + "\"}}";
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::rpc);
        server.createContext("/cosmos/tx/v1beta1/txs/", this::rest);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private boolean nextPollAnswers(HttpExchange ex, boolean restShape) throws IOException {
        int n = polls.incrementAndGet();
        if (n <= failingPolls) {
            respond(ex, 503, "service unavailable");
            return true;
        }
        if (neverIncluded || n <= failingPolls + missingPolls) {
            if (restShape) {
                respond(ex, 404, "{\"code\":5,\"message\":\"tx not found\"}");
            } else {
                respond(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,"
                        + "\"message\":\"Internal error\",\"data\":\"tx (X) not found\"}}");
            }
            return true;
        }
        return false;
    }

    private void rpc(HttpExchange ex) throws IOException {
        JsonNode req = MAPPER.readTree(ex.getRequestBody());
        String method = req.path("method").asText();
        if (method.startsWith("broadcast_tx")) {
            broadcasts.incrementAndGet();
            if (broadcastStatus != 200) {
                respond(ex, broadcastStatus, "bad gateway");
            } else {
                respond(ex, 200, broadcastBody);
            }
            return;
        }
        if ("tx".equals(method)) {
            if (nextPollAnswers(ex, false)) {
                return;
            }
            respond(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"height\":\"42\","
                    + "\"tx_result\":{\"code\":" + deliverCode + ",\"codespace\":\"sdk\",\"log\":\"ok\"}}}");
            return;
        }
        respond(ex, 404, "{}");
    }

    private void rest(HttpExchange ex) throws IOException {
        String h = ex.getRequestURI().getPath().replaceAll(".*/", "");
        if (nextPollAnswers(ex, true)) {
            return;
        }
        respond(ex, 200, "{\"tx_response\":{\"txhash\":\"" + h + "\",\"height\":\"42\",\"code\":0}}");
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private static Http.Options fast() {
        Http.Options o = new Http.Options();
        o.retries = 2;
        o.retryDelayMs = 1;
        o.timeoutMs = 2000;
        return o;
    }

    @Test
    void txHashIsUpperHexSha256() throws Exception {
        assertEquals(hash(TX), Broadcaster.txHash(TX));
    }

    @Test
    void failedSubmissionIsNotSentAgainAndIsLookedUpByHash() throws Exception {
        broadcastStatus = 502;
        failingPolls = 2;
        missingPolls = 2;
        Broadcaster bc = new Broadcaster(url, fast());
        Broadcaster.Result r = bc.broadcastAndWait(TX, 5_000, 5);
        assertEquals(1, broadcasts.get(), "the transaction must be sent exactly once");
        assertEquals(hash(TX), r.transactionHash);
        assertEquals(42L, r.height);
        assertTrue(polls.get() >= 5);
    }

    @Test
    void submitReportsAnUnconfirmedSubmissionWithTheHash() throws Exception {
        broadcastStatus = 503;
        Broadcaster.Result r = new Broadcaster(url, fast()).submit(TX);
        assertTrue(r.unconfirmed);
        assertEquals(hash(TX), r.transactionHash);
        assertEquals(1, broadcasts.get());
    }

    @Test
    void syncBroadcastIsNotRetried() {
        broadcastStatus = 503;
        assertThrows(RuntimeException.class, () -> new Broadcaster(url, fast()).broadcast(TX, Broadcaster.Mode.SYNC));
        assertEquals(1, broadcasts.get());
    }

    @Test
    void alreadyInMempoolCountsAsAccepted() throws Exception {
        broadcastBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"code\":19,\"codespace\":\"sdk\","
                + "\"log\":\"tx already exists in cache\",\"hash\":\"" + hash(TX) + "\"}}";
        Broadcaster bc = new Broadcaster(url, fast());
        Broadcaster.Result r = bc.broadcast(TX, Broadcaster.Mode.SYNC);
        assertEquals(0, r.code);
        assertFalse(r.unconfirmed);
        assertEquals(42L, bc.broadcastAndWait(TX, 2_000, 5).height);
    }

    @Test
    void commitFallsBackToPollingWhenTheNodeErrors() {
        broadcastStatus = 500;
        missingPolls = 1;
        Broadcaster.Result r = new Broadcaster(url, fast()).broadcast(TX, Broadcaster.Mode.COMMIT);
        assertEquals(42L, r.height);
        assertEquals(1, broadcasts.get());
    }

    @Test
    void blockRefusalStillThrowsTheDecodedError() {
        deliverCode = 5;
        TxError.QoreTxException e =
                assertThrows(
                        TxError.QoreTxException.class,
                        () -> new Broadcaster(url, fast()).broadcastAndWait(TX, 2_000, 5));
        assertEquals("insufficient_funds", e.kind);
    }

    @Test
    void timeoutIsTypedAndCarriesTheHash() throws Exception {
        neverIncluded = true;
        TxInclusionTimeoutException e =
                assertThrows(
                        TxInclusionTimeoutException.class,
                        () -> new Broadcaster(url, fast()).broadcastAndWait(TX, 200, 20));
        assertEquals("tx_inclusion_timeout", e.kind);
        assertEquals(hash(TX), e.txHash);
        assertTrue(e.getMessage().contains(hash(TX)));
        assertTrue(e.getMessage().contains("do not send it again"), e.getMessage());
        assertInstanceOf(IllegalStateException.class, e);
    }

    @Test
    void unreachableNodeWhileWaitingTimesOutWithTheHash() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Http.Options o = fast();
        o.retries = 0;
        Broadcaster dead = new Broadcaster("http://127.0.0.1:" + port, o);
        TxInclusionTimeoutException e =
                assertThrows(TxInclusionTimeoutException.class, () -> dead.waitForTx(hash(TX), 200, 20));
        assertEquals(hash(TX), e.txHash);
        // A submission to it is unconfirmed, not an error.
        assertTrue(dead.submit(TX).unconfirmed);
        assertTrue(TxTracker.isTransientError(new RuntimeException("transport error for x: refused")));
    }

    @Test
    void restWaitRidesThroughFailures() throws Exception {
        failingPolls = 2;
        missingPolls = 2;
        TxTracker.WaitOptions w = new TxTracker.WaitOptions();
        w.timeoutMs = 5_000;
        w.pollIntervalMs = 5;
        TxTracker.IncludedTx t = TxTracker.waitForTx(new RestClient(url, fast()), hash(TX), w);
        assertEquals(42L, t.height);
    }

    @Test
    void restWaitTimeoutIsTyped() throws Exception {
        failingPolls = 1_000;
        TxTracker.WaitOptions w = new TxTracker.WaitOptions();
        w.timeoutMs = 200;
        w.pollIntervalMs = 20;
        TxInclusionTimeoutException e =
                assertThrows(
                        TxInclusionTimeoutException.class,
                        () -> TxTracker.waitForTx(new RestClient(url, fast()), hash(TX), w));
        assertEquals(hash(TX), e.txHash);
    }
}
