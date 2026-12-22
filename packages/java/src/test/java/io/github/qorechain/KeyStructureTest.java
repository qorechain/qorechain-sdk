package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.qorechain.pqc.KemRegistry;
import io.github.qorechain.pqc.KeyIntegrity;
import io.github.qorechain.pqc.KeyStructure;
import io.github.qorechain.pqc.Pqc;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** Key structure rule version 2: the SDK's verdicts equal the shared vectors. */
class KeyStructureTest {
    private static JsonNode fixture() throws Exception {
        try (InputStream in = KeyStructureTest.class.getResourceAsStream("/key-structure-v2-vectors.json")) {
            return new ObjectMapper().readTree(in);
        }
    }

    private static byte[] key(String name) throws Exception {
        for (JsonNode v : fixture().get("vectors")) {
            if (v.get("Name").asText().equals(name)) {
                return HexFormat.of().parseHex(v.get("PublicKey").asText());
            }
        }
        throw new IllegalStateException(name);
    }

    @Test
    void everyVectorMatchesTheChain() throws Exception {
        JsonNode f = fixture();
        assertEquals(KeyStructure.KEY_STRUCTURE_PROBE_MESSAGE, f.get("probeMessage").asText());
        byte[] probe = KeyStructure.KEY_STRUCTURE_PROBE_MESSAGE.getBytes(StandardCharsets.US_ASCII);
        int n = 0;
        for (JsonNode v : f.get("vectors")) {
            String name = v.get("Name").asText();
            byte[] pk = HexFormat.of().parseHex(v.get("PublicKey").asText());
            int alg = v.get("AlgorithmID").asInt();
            assertEquals(v.get("WeakV2").asBoolean(), KeyStructure.hasWeakKeyStructure(alg, pk), name + ": v2");
            assertEquals(v.get("WeakV1").asBoolean(), KeyStructure.hasWeakKeyStructureV1(alg, pk), name + ": v1");
            if (v.get("Algorithm").asText().equals("ML-DSA-87")) {
                byte[] sig = KeyStructure.structureProbeSignatureMlDsa87(pk, probe);
                assertEquals(4627, sig.length, name);
                assertEquals(
                        v.get("ProbeSignatureSha256").asText(),
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sig)),
                        name + ": probe bytes");
                assertEquals(
                        v.get("ProbeVerifies").asBoolean(),
                        KeyStructure.structureProbeVerifiesMlDsa87(pk),
                        name + ": probe verdict");
            }
            n++;
        }
        assertTrue(n >= 31);
    }

    @Test
    void all31VectorsForTheStandaloneProbeAndItsAliases() throws Exception {
        JsonNode vectors = fixture().get("vectors");
        assertEquals(31, vectors.size());
        byte[] probe = KeyStructure.KEY_STRUCTURE_PROBE_MESSAGE.getBytes(StandardCharsets.US_ASCII);
        for (JsonNode v : vectors) {
            String name = v.get("Name").asText();
            byte[] pk = HexFormat.of().parseHex(v.get("PublicKey").asText());
            boolean want = v.has("ProbeVerifies") && v.get("ProbeVerifies").asBoolean();
            assertEquals(want, KeyStructure.structureProbeVerifiesMlDsa87(pk), name);
            assertEquals(want, KeyStructure.keyStructureProbeVerifies(pk), name);
            assertEquals(want, KeyStructure.keyStructureProbeVerifiesMlDsa87(pk), name);
            byte[] sig = KeyStructure.structureProbeSignatureMlDsa87(pk, probe);
            assertTrue(MessageDigest.isEqual(sig, KeyStructure.keyStructureProbeSignature(pk, probe)), name);
            assertTrue(MessageDigest.isEqual(sig, KeyStructure.keyStructureProbeMlDsa87(pk, probe)), name);
        }
        // The all-zero key: the probe verifies, though pqcVerify refuses the key.
        byte[] zero = new byte[2592];
        assertTrue(KeyStructure.structureProbeVerifiesMlDsa87(zero));
        assertFalse(Pqc.pqcVerify(zero, probe, KeyStructure.structureProbeSignatureMlDsa87(zero, probe)));
    }

    @Test
    void otherSizesAndAlgorithmsAreNotJudged() {
        assertFalse(KeyStructure.hasWeakKeyStructure(1, new byte[100]));
        assertFalse(KeyStructure.hasWeakKeyStructure(9, new byte[2592]));
        assertFalse(KeyStructure.structureProbeVerifiesMlDsa87(new byte[100]));
    }

    @Test
    void registrationRefusesAWeakShape() throws Exception {
        byte[] weak = key("mldsa87 all 512");
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> KeyIntegrity.validateRegisteredKey(null, weak));
        assertEquals(KeyStructure.WEAK_KEY_STRUCTURE_MESSAGE, e.getMessage());
        KeyIntegrity.validateRegisteredKey(null, Pqc.generatePqcKeypair().publicKey);
    }

    @Test
    void verifiersRefuseAKeyTheProbeVerifiesFor() throws Exception {
        byte[] weak = key("mldsa87 all 512");
        byte[] msg = "any message".getBytes(StandardCharsets.UTF_8);
        assertFalse(Pqc.pqcVerify(weak, msg, KeyStructure.structureProbeSignatureMlDsa87(weak, msg)));
        byte[] proof = KeyStructure.structureProbeSignatureMlDsa87(
                weak, KeyStructure.KEY_STRUCTURE_PROBE_MESSAGE.getBytes(StandardCharsets.US_ASCII));
        assertFalse(KeyIntegrity.verifyProofOfPossession("c", "qor1x", weak, proof));
    }

    @Test
    void kemRegistrationRefusesAWeakShape() throws Exception {
        byte[] weak = key("mlkem1024 monomials X^5 X^77 X^130 X^200");
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, () -> KemRegistry.validatePublicKey(2, weak));
        assertEquals(KeyStructure.WEAK_KEY_STRUCTURE_MESSAGE, e.getMessage());
        KemRegistry.validatePublicKey(2, key("mlkem1024 honest 0"));
    }
}
