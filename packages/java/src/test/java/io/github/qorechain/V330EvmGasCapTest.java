package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.evm.EvmGasCapExceededException;
import io.github.qorechain.evm.EvmPrecompiles;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.JsonRpcClient;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Chain v3.3.0: an estimate above the EVM gas cap is a typed error naming the cap. */
class V330EvmGasCapTest {

    private HttpServer server;
    private JsonRpcClient client;
    private volatile String answer;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                ex -> {
                    ex.getRequestBody().readAllBytes();
                    byte[] b = answer.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                    ex.close();
                });
        server.start();
        Http.Options o = new Http.Options();
        o.retries = 0;
        client = new JsonRpcClient("http://127.0.0.1:" + server.getAddress().getPort(), o);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void estimateAboveTheCapIsTyped() {
        answer = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,"
                + "\"message\":\"gas required exceeds allowance (16777216)\"}}";
        EvmGasCapExceededException e =
                assertThrows(
                        EvmGasCapExceededException.class,
                        () -> client.ethEstimateGas("0x0000000000000000000000000000000000000001", "0x"));
        assertEquals("evm_gas_cap_exceeded", e.kind);
        assertEquals(16_777_216L, e.cap);
        assertTrue(e.getMessage().contains("16,777,216"), e.getMessage());
        assertTrue(e.getMessage().contains("balance"), e.getMessage());
        assertTrue(e.nodeMessage.contains("gas required exceeds allowance"));
    }

    @Test
    void preflightSurfacesTheTypedError() {
        answer = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32000,"
                + "\"message\":\"gas required exceeds allowance (16777216)\"}}";
        EvmPrecompiles.PreflightTx tx = new EvmPrecompiles.PreflightTx();
        tx.from = "0x0000000000000000000000000000000000000002";
        tx.to = "0x0000000000000000000000000000000000000001";
        tx.data = "0x01";
        tx.value = BigInteger.ZERO;
        assertThrows(EvmGasCapExceededException.class, () -> EvmPrecompiles.simulateWithRiskScore(client, tx));
    }

    @Test
    void otherErrorsPassThrough() {
        answer = "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":3,\"message\":\"execution reverted\"}}";
        JsonRpcClient.JsonRpcException e =
                assertThrows(
                        JsonRpcClient.JsonRpcException.class,
                        () -> client.ethEstimateGas("0x0000000000000000000000000000000000000001", "0x"));
        assertNull(EvmGasCapExceededException.from(e));
        answer = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"0x5208\"}";
        assertEquals("0x5208", client.ethEstimateGas("0x0000000000000000000000000000000000000001", "0x").asText());
    }
}
