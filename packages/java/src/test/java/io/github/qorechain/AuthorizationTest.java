package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.query.ProtocolFeatures;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.tx.Authorization;
import java.net.InetSocketAddress;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The readable authorization against the chain's vectors, and the network's choice. */
class AuthorizationTest {

    private static final String TO = "0x00000000000000000000000000000000000000aa";

    @Test
    void textsMatchTheChainVectors() throws Exception {
        JsonNode vectors =
                new ObjectMapper().readTree(getClass().getResourceAsStream("/readable-authorization.json"));
        int checked = 0;
        for (JsonNode v : vectors) {
            String c = v.get("chain").asText();
            String a = v.get("account").asText();
            byte[] d = HexFormat.of().parseHex(v.get("digest").asText().substring(2));
            String got;
            switch (v.get("name").asText()) {
                case "cosmos send":
                    got = Authorization.cosmosText(c, a, "qor1recipient", "1500000uqor", 4, d);
                    break;
                case "evm call":
                    byte[] data = HexFormat.of().parseHex("a9059cbb0102");
                    got = Authorization.evmText(c, a, TO, "1500000000000000000", data, 50000, 2, d);
                    break;
                case "evm call, no value or data":
                    got = Authorization.evmText(c, a, TO, "", null, 21000, 0, d);
                    break;
                case "evm deploy":
                    got = Authorization.evmText(c, a, "", "0", new byte[] {0x60, (byte) 0x80}, 3000000, 1, d);
                    break;
                default:
                    continue;
            }
            assertEquals(v.get("text").asText(), got, c + " " + v.get("name").asText());
            checked++;
        }
        assertEquals(8, checked);
    }

    @Test
    void weiAmounts() {
        assertEquals("0.000000000000000001 QOR (1 wei)", Authorization.formatWeiAsQor("1"));
        assertEquals("10 QOR (10000000000000000000 wei)", Authorization.formatWeiAsQor("0010000000000000000000"));
        assertThrows(IllegalArgumentException.class, () -> Authorization.formatWeiAsQor("-1"));
    }

    @Test
    void theNetworkDecides() throws Exception {
        int[] status = {200};
        String[] body = {
            "{\"features\":[{\"name\":\"aa-eth-sign-typed\",\"enabled\":true},"
                    + "{\"name\":\"aa-ed25519-sign-readable\",\"enabled\":false}],\"height\":\"1\"}"
        };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                ProtocolFeatures.PATH,
                ex -> {
                    byte[] b = body[0].getBytes();
                    ex.sendResponseHeaders(status[0], b.length);
                    ex.getResponseBody().write(b);
                    ex.close();
                });
        server.start();
        try {
            RestClient rest = new RestClient("http://127.0.0.1:" + server.getAddress().getPort());
            assertTrue(Authorization.isReadable(rest, "secp256k1", new byte[20]));
            assertFalse(Authorization.isReadable(rest, "ed25519", new byte[32]));
            assertFalse(Authorization.isReadable(rest, "secp256k1", new byte[33]));
            assertThrows(IllegalArgumentException.class, () -> Authorization.isReadable(rest, "secp256k1", new byte[5]));
            body[0] = "{\"features\":[],\"height\":\"1\"}";
            assertFalse(Authorization.isReadable(rest, "secp256k1", new byte[20]));
            status[0] = 503;
            assertThrows(
                    ProtocolFeatures.FeatureQueryException.class,
                    () -> Authorization.isReadable(rest, "secp256k1", new byte[20]));
        } finally {
            server.stop(0);
        }
    }
}
