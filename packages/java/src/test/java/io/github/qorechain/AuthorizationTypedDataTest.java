package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.qorechain.accounts.Secp256k1;
import io.github.qorechain.tx.Authorization;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The EIP-712 form of the readable authorization against the chain's vectors. */
class AuthorizationTypedDataTest {

    private static final HexFormat HEX = HexFormat.of();
    private static final String TO = "0x00000000000000000000000000000000000000aa";

    private static JsonNode vectors() throws Exception {
        return new ObjectMapper()
                .readTree(AuthorizationTypedDataTest.class.getResourceAsStream("/readable-authorization.json"));
    }

    private static byte[] hex(JsonNode v, String field) {
        return HEX.parseHex(v.get(field).asText().substring(2));
    }

    @Test
    void genericHashMatchesEveryVector() throws Exception {
        int n = 0;
        for (JsonNode v : vectors()) {
            byte[] got =
                    Authorization.typedDataHash(
                            v.get("action").asText(),
                            v.get("chain").asText(),
                            v.get("account").asText(),
                            v.get("details").asText(),
                            hex(v, "digest"));
            assertArrayEquals(hex(v, "typed_data_hash"), got, v.get("name").asText());
            n++;
        }
        assertEquals(10, n);
    }

    @Test
    void cosmosAndEvmHashesMatchTheVectors() throws Exception {
        int checked = 0;
        for (JsonNode v : vectors()) {
            String c = v.get("chain").asText();
            String a = v.get("account").asText();
            byte[] d = hex(v, "digest");
            byte[] got;
            switch (v.get("name").asText()) {
                case "cosmos send":
                    got = Authorization.cosmosTypedDataHash(c, a, "qor1recipient", "1500000uqor", 4, d);
                    break;
                case "evm call":
                    got = Authorization.evmTypedDataHash(
                            c, a, TO, "1500000000000000000", HEX.parseHex("a9059cbb0102"), 50000, 2, d);
                    break;
                case "evm call, no value or data":
                    got = Authorization.evmTypedDataHash(c, a, TO, "", null, 21000, 0, d);
                    break;
                case "evm deploy":
                    got = Authorization.evmTypedDataHash(c, a, "", "0", new byte[] {0x60, (byte) 0x80}, 3000000, 1, d);
                    break;
                default:
                    continue;
            }
            assertArrayEquals(hex(v, "typed_data_hash"), got, c + " " + v.get("name").asText());
            checked++;
        }
        assertEquals(8, checked);
    }

    @Test
    void typedDataJsonCarriesTheWalletFields() throws Exception {
        JsonNode v = vectors().get(0);
        JsonNode j =
                new ObjectMapper()
                        .readTree(
                                Authorization.typedDataJson(
                                        v.get("action").asText(),
                                        v.get("chain").asText(),
                                        v.get("account").asText(),
                                        v.get("details").asText(),
                                        hex(v, "digest")));
        assertEquals("QoreChainAuthorization", j.get("primaryType").asText());
        assertEquals("QoreChain", j.at("/domain/name").asText());
        assertEquals("1", j.at("/domain/version").asText());
        assertTrue(j.at("/domain/chainId").isMissingNode());
        assertEquals("bytes32", j.at("/types/QoreChainAuthorization/4/type").asText());
        assertEquals("digest", j.at("/types/QoreChainAuthorization/4/name").asText());
        assertEquals(v.get("digest").asText(), j.at("/message/digest").asText());
        assertEquals(v.get("details").asText(), j.at("/message/details").asText());
    }

    @Test
    void signatureRecoversToTheSigner() throws Exception {
        byte[] priv = new byte[32];
        Arrays.fill(priv, (byte) 7);
        byte[] hash = hex(vectors().get(0), "typed_data_hash");
        byte[] sig = Authorization.signTypedDataHash(priv, hash);
        assertEquals(65, sig.length);
        int v = sig[64] & 0xff;
        assertTrue(v == 27 || v == 28);
        byte[] pub =
                Secp256k1.recoverPublicKey(
                        v - 27,
                        new BigInteger(1, Arrays.copyOfRange(sig, 0, 32)),
                        new BigInteger(1, Arrays.copyOfRange(sig, 32, 64)),
                        hash);
        assertArrayEquals(Secp256k1.publicKey(priv, false), pub);
    }

    @Test
    void digestMustBe32Bytes() {
        assertThrows(
                IllegalArgumentException.class,
                () -> Authorization.typedDataHash("send", "c", "a", "", new byte[31]));
    }
}
