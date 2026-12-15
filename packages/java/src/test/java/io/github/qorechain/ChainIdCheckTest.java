package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.networks.ChainIdMismatchException;
import io.github.qorechain.networks.ChainIds;
import io.github.qorechain.networks.NetworkConfig;
import io.github.qorechain.networks.Networks;
import io.github.qorechain.query.RestClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The client-side chain id check: node_info read, typed mismatch, preset rule. */
class ChainIdCheckTest {

    private HttpServer server;
    private String baseUrl;
    private volatile String nodeInfoBody = "{\"default_node_info\":{\"network\":\"qorechain-diana\"}}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/cosmos/base/tendermint/v1beta1/node_info",
                ex -> {
                    byte[] b = nodeInfoBody.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("content-type", "application/json");
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                    ex.close();
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void nodeReports(String chainId) {
        nodeInfoBody = "{\"default_node_info\":{\"network\":\"" + chainId + "\"}}";
    }

    @Test
    void restClientReadsTheNodeChainId() {
        nodeReports("qorechain-vladi");
        assertEquals("qorechain-vladi", new RestClient(baseUrl).getChainId());
        assertEquals("qorechain-vladi", ChainIds.fetch(new RestClient(baseUrl)));
    }

    @Test
    void missingChainIdIsAClearError() {
        nodeInfoBody = "{\"default_node_info\":{}}";
        IllegalStateException e =
                assertThrows(IllegalStateException.class, () -> new RestClient(baseUrl).getChainId());
        assertTrue(e.getMessage().contains("no chain id"), e.getMessage());
        assertFalse(e instanceof ChainIdMismatchException);
    }

    @Test
    void checkPassesOnAMatch() {
        nodeReports("qorechain-diana");
        assertEquals("qorechain-diana", ChainIds.check(new RestClient(baseUrl), "qorechain-diana"));
    }

    @Test
    void checkThrowsTheTypedErrorOnAMismatch() {
        nodeReports("qorechain-other");
        ChainIdMismatchException e =
                assertThrows(
                        ChainIdMismatchException.class,
                        () -> ChainIds.check(new RestClient(baseUrl), "qorechain-diana"));
        assertEquals("qorechain-diana", e.expected());
        assertEquals("qorechain-other", e.reported());
        assertEquals(
                "node reports chain id \"qorechain-other\", client configured for \"qorechain-diana\"",
                e.getMessage());
        // Existing handlers that catch IllegalStateException still catch it.
        assertTrue(e instanceof IllegalStateException);
    }

    @Test
    void checkNeedsAnExpectedChainId() {
        assertThrows(IllegalArgumentException.class, () -> ChainIds.check(new RestClient(baseUrl), ""));
        assertThrows(IllegalArgumentException.class, () -> ChainIds.check(new RestClient(baseUrl), null));
    }

    @Test
    void presetChainIdForPublicRestEndpoints() {
        String mainRest = Networks.get("mainnet").endpoints.rest;
        String testRest = Networks.get("testnet").endpoints.rest;
        assertEquals("qorechain-vladi", ChainIds.presetChainIdForRest(mainRest));
        assertEquals("qorechain-diana", ChainIds.presetChainIdForRest(testRest));
        assertEquals("qorechain-vladi", ChainIds.presetChainIdForRest(mainRest + "/"));
        assertEquals("qorechain-diana", ChainIds.presetChainIdForRest(testRest.toUpperCase() + "//"));
        // The local preset and any other node carry no fixed chain id.
        assertNull(ChainIds.presetChainIdForRest(Networks.get("localnet").endpoints.rest));
        assertNull(ChainIds.presetChainIdForRest(baseUrl));
        assertNull(ChainIds.presetChainIdForRest(null));
    }

    @Test
    void reportedChainIdMustMatchThePresetOfAPublicEndpoint() {
        String mainRest = Networks.get("mainnet").endpoints.rest;
        ChainIds.checkReported(mainRest, "qorechain-vladi");
        ChainIdMismatchException e =
                assertThrows(
                        ChainIdMismatchException.class,
                        () -> ChainIds.checkReported(mainRest, "qorechain-diana"));
        assertEquals("qorechain-vladi", e.expected());
        assertEquals("qorechain-diana", e.reported());
        // Any other endpoint: whatever the node reports is accepted.
        ChainIds.checkReported(baseUrl, "anything-goes");
    }

    @Test
    void fetchForSigningAdoptsAnyChainIdFromANonPresetNode() {
        nodeReports("my-devnet-1");
        assertEquals("my-devnet-1", ChainIds.fetchForSigning(new RestClient(baseUrl)));
    }

    @Test
    void networkConfigCheckChainIdComparesWithThePreset() {
        NetworkConfig net =
                Networks.get(
                        "testnet", new NetworkConfig.NetworkEndpoints(baseUrl, null, null, null, null, null));
        nodeReports("qorechain-diana");
        assertEquals("qorechain-diana", net.checkChainId());
        nodeReports("qorechain-vladi");
        ChainIdMismatchException e = assertThrows(ChainIdMismatchException.class, net::checkChainId);
        assertEquals("qorechain-diana", e.expected());
        assertEquals("qorechain-vladi", e.reported());
        // The same check against a client the caller already has.
        assertThrows(ChainIdMismatchException.class, () -> net.checkChainId(new RestClient(baseUrl)));
    }
}
