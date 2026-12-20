package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.query.ChainUpgrades;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.query.RestClient.SearchTooManyMatchesException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Chain v3.3.0: bounded tx search, height ranges and window paging. */
class V330SearchTest {

    private static final String REFUSAL =
            "{\"code\":2,\"message\":\"the query matches too many results: more than 100000"
                    + " transactions; narrow it (for example with a height range)\",\"details\":[]}";
    private static final Pattern RANGE = Pattern.compile("tx\\.height>=(\\d+) AND tx\\.height<=(\\d+)");

    private HttpServer server;
    private RestClient rest;
    private final List<String> queries = new ArrayList<>();
    /** Txs at these heights match; a range with more than `bound` matches is refused. */
    private final List<Long> heights = new ArrayList<>();
    private int bound = Integer.MAX_VALUE;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cosmos/tx/v1beta1/txs", this::search);
        server.start();
        Http.Options o = new Http.Options();
        o.retries = 0;
        rest = new RestClient("http://127.0.0.1:" + server.getAddress().getPort(), o);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static Map<String, String> params(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null) {
            return out;
        }
        for (String kv : raw.split("&")) {
            int eq = kv.indexOf('=');
            out.put(
                    URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private void search(HttpExchange ex) throws IOException {
        Map<String, String> p = params(ex.getRequestURI().getRawQuery());
        String q = p.get("query");
        queries.add(q);
        long from = 1;
        long to = Long.MAX_VALUE;
        Matcher m = RANGE.matcher(q);
        if (m.find()) {
            from = Long.parseLong(m.group(1));
            to = Long.parseLong(m.group(2));
        }
        List<Long> match = new ArrayList<>();
        for (long h : heights) {
            if (h >= from && h <= to) {
                match.add(h);
            }
        }
        if (match.size() > bound) {
            respond(ex, 500, REFUSAL);
            return;
        }
        int page = Integer.parseInt(p.getOrDefault("page", "1"));
        int limit = Integer.parseInt(p.getOrDefault("limit", "100"));
        StringBuilder sb = new StringBuilder("{\"tx_responses\":[");
        int first = (page - 1) * limit;
        for (int i = first; i < Math.min(match.size(), first + limit); i++) {
            if (i > first) {
                sb.append(',');
            }
            sb.append("{\"txhash\":\"H").append(i).append("\",\"height\":\"").append(match.get(i)).append("\"}");
        }
        sb.append("],\"total\":\"").append(match.size()).append("\"}");
        respond(ex, 200, sb.toString());
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @Test
    void planName() {
        assertEquals("v3.3.0", ChainUpgrades.V3_3_0);
    }

    @Test
    void heightRangeQueryIsAppended() {
        assertEquals(
                "message.sender='qor1x' AND tx.height>=10 AND tx.height<=20",
                RestClient.heightRangeQuery("message.sender='qor1x'", 10, 20));
        assertEquals("tx.height>=5 AND tx.height<=5", RestClient.heightRangeQuery("", 5, 5));
        assertThrows(IllegalArgumentException.class, () -> RestClient.heightRangeQuery("q", 0, 5));
        assertThrows(IllegalArgumentException.class, () -> RestClient.heightRangeQuery("q", 6, 5));
        assertEquals(100_000, RestClient.MAX_SEARCH_MATCHES);
    }

    @Test
    void searchByHeightRangeSendsTheRange() {
        heights.addAll(List.of(5L, 15L, 25L));
        JsonNode res = rest.searchTxsByHeightRange("message.sender='qor1x'", 10, 20, 1, 50, "asc");
        assertEquals(1, res.get("tx_responses").size());
        assertEquals("message.sender='qor1x' AND tx.height>=10 AND tx.height<=20", queries.get(0));
    }

    @Test
    void tooManyMatchesIsTyped() {
        heights.addAll(List.of(1L, 2L, 3L));
        bound = 2;
        SearchTooManyMatchesException e =
                assertThrows(
                        SearchTooManyMatchesException.class,
                        () -> rest.searchTxs("message.sender='qor1x'", 1, 10, null));
        assertEquals("search_too_many_matches", e.kind);
        assertTrue(e.getMessage().contains("height range"), e.getMessage());
        assertTrue(RestClient.isTooManyMatches(e));
    }

    @Test
    void windowsWalkTheRangeAndPage() {
        for (long h = 1; h <= 50; h++) {
            heights.add(h);
            heights.add(h); // two txs per block
        }
        List<JsonNode> all = rest.searchTxsInHeightWindows("q='1'", 1, 50, 20, 7);
        assertEquals(100, all.size());
        long last = 0;
        for (JsonNode t : all) {
            long h = t.get("height").asLong();
            assertTrue(h >= last);
            last = h;
        }
        assertTrue(queries.stream().allMatch(q -> q.startsWith("q='1' AND tx.height>=")));
    }

    @Test
    void windowsHalveOnTooManyMatches() {
        for (long h = 1; h <= 40; h++) {
            heights.add(h);
        }
        bound = 10;
        List<JsonNode> all = rest.searchTxsInHeightWindows("q='1'", 1, 40, 40, 100);
        assertEquals(40, all.size());
        assertTrue(queries.contains("q='1' AND tx.height>=1 AND tx.height<=40"));
        assertTrue(queries.contains("q='1' AND tx.height>=1 AND tx.height<=10"));
    }

    @Test
    void oneBlockOverTheBoundThrows() {
        heights.addAll(List.of(7L, 7L, 7L));
        bound = 2;
        assertThrows(
                SearchTooManyMatchesException.class,
                () -> rest.searchTxsInHeightWindows("q='1'", 1, 10, 10, 100));
    }
}
