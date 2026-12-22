package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.Authenticator;
import io.github.qorechain.tx.PqcRules;
import io.github.qorechain.tx.PqcRules.PqcAccountIndexMismatchException;
import io.github.qorechain.tx.PqcRules.PqcKeyNotFoundException;
import io.github.qorechain.tx.PqcRules.PqcKeyRule;
import io.github.qorechain.tx.PqcRules.PqcKeyRuleMatch;
import io.github.qorechain.tx.PqcRules.ResolveOptions;
import io.github.qorechain.tx.PqcRules.ResolvedPqcKey;
import io.github.qorechain.utils.Hashing;
import io.github.qorechain.utils.Hex;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The two ML-DSA-87 derivation rules and the resolver, against the shared vector file. */
class PqcRulesTest {

    private static JsonNode vectors;
    private static JsonNode spec;

    /** The shared vector file every SDK language reads, found from the build's project dir upwards. */
    private static Path vectorFile() {
        String override = System.getProperty("qorechain.testVectors");
        if (override != null) {
            return Paths.get(override, "pqc-derivation-rules.json");
        }
        Path dir = Paths.get("").toAbsolutePath();
        for (Path d = dir; d != null; d = d.getParent()) {
            Path p = d.resolve("test-vectors").resolve("pqc-derivation-rules.json");
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        // packages/java -> ../../test-vectors
        return dir.resolve("../../test-vectors/pqc-derivation-rules.json").normalize();
    }

    private static JsonNode caseNamed(String name) {
        for (JsonNode c : vectors.get("cases")) {
            if (c.get("name").asText().equals(name)) {
                return c;
            }
        }
        throw new AssertionError("no vector case " + name);
    }

    private static String sha(byte[] pk) {
        return Hex.encode(Hashing.sha256(pk));
    }

    private static String prefix(byte[] pk) {
        return Hex.encode(Arrays.copyOf(pk, 16));
    }

    private static PqcKeyRuleMatch m(PqcKeyRule rule, int generation) {
        return new PqcKeyRuleMatch(rule, generation);
    }

    @BeforeAll
    static void load() throws IOException {
        Path p = vectorFile();
        assertTrue(Files.isRegularFile(p), "missing shared vector file " + p);
        vectors = new ObjectMapper().readTree(Files.readString(p));
        spec = caseNamed("spec-24-word");
    }

    private static String specAddr() {
        return spec.get("address").asText();
    }

    private static String specPhrase() {
        return spec.get("phrase").asText();
    }

    // ---- spec vectors ----

    @Test
    void rule2Generation0And1MatchThePublishedValues() {
        PqcKeypair n0 = PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 0);
        assertEquals("cca02668df442156df6aefdc861adec2", prefix(n0.publicKey));
        assertEquals("6e3abda4323844c217a63c7a3893aa8e9ab3227b7c4bd32ef208cdd08599c722", sha(n0.publicKey));
        PqcKeypair n1 = PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 1);
        assertEquals("7966f79915e00c211cab80039c4b622c", prefix(n1.publicKey));
        assertEquals("0d68838756ea98e46a8f770d36b7a052836846325de131c2b12a5cee2896e102", sha(n1.publicKey));
        List<String> seeds = new ArrayList<>();
        for (JsonNode k : spec.get("keys")) {
            if (k.get("rule").asText().equals("path")) {
                seeds.add(k.get("seed").asText().substring(0, 32));
            }
        }
        assertEquals(
                List.of("f2d8ef6d4440d2378614b4b75a392d5c", "f406c8302b769a026436cbd6797f0c83"),
                seeds.subList(0, 2));
    }

    @Test
    void rule1Generation0IsTheExistingCanonicalVector() {
        JsonNode c = caseNamed("sdk-12-word");
        String addr = c.get("address").asText();
        String phrase = c.get("phrase").asText();
        PqcKeypair kp = PqcRules.derivePqcPhraseRule(addr, phrase, 0);
        assertEquals("3d7bd2b98be09288b43a2fa18049789782d35c408f93099724417249707d1585", sha(kp.publicKey));
        assertArrayEquals(Authenticator.derivePqcCanonical(addr, phrase).publicKey, kp.publicKey);
        assertArrayEquals(kp.publicKey, PqcRules.derivePqcPhraseRule(addr, phrase).publicKey);
    }

    @Test
    void pathRuleNodeIsTheHardenedBranch() {
        assertEquals("m/44'/118'/0'/20561'/0'", PqcRules.pqcPathRuleHdPath(0));
        assertEquals("m/44'/118'/0'/20561'/0'", PqcRules.pqcPathRuleHdPath());
        assertEquals("m/44'/118'/0'/20561'/7'", PqcRules.pqcPathRuleHdPath(7));
        assertThrows(IllegalArgumentException.class, () -> PqcRules.pqcPathRuleHdPath(-1));
        assertEquals(20561, PqcRules.PQC_PATH_RULE_BRANCH);
        assertEquals(32, PqcRules.PQC_MAX_GENERATION);
        assertEquals("phrase", PqcRules.PQC_RULE_PHRASE.id());
        assertEquals("path", PqcRules.PQC_RULE_PATH.id());
        assertEquals("legacy", PqcRules.PQC_RULE_LEGACY.id());
        assertEquals("raw-spelling", PqcRules.PQC_RULE_RAW_SPELLING.id());
        assertEquals(PqcKeyRule.RAW_SPELLING, PqcKeyRule.fromId("raw-spelling"));
        assertEquals(PqcKeyRule.PATH, PqcKeyRule.fromId("path"));
        assertThrows(IllegalArgumentException.class, () -> PqcKeyRule.fromId("other"));
    }

    // ---- shared vector file ----

    @Test
    void everyKeyOfEveryCaseForEveryAddressInput() {
        int checked = 0;
        for (JsonNode c : vectors.get("cases")) {
            String name = c.get("name").asText();
            String phrase = c.get("phrase").asText();
            int accountIndex = c.get("accountIndex").asInt();
            for (JsonNode k : c.get("keys")) {
                PqcKeyRuleMatch match =
                        m(PqcKeyRule.fromId(k.get("rule").asText()), k.get("generation").asInt());
                String label = name + ": " + match.rule() + " generation " + match.generation();
                PqcKeypair fromSeed = Pqc.generatePqcKeypair(Hex.decode(k.get("seed").asText()));
                assertEquals(k.get("publicKeyPrefix").asText(), prefix(fromSeed.publicKey), label);
                assertEquals(k.get("publicKeySha256").asText(), sha(fromSeed.publicKey), label);
                for (JsonNode input : c.get("addressInputs")) {
                    PqcKeypair kp =
                            PqcRules.derivePqcKeyByRule(input.asText(), phrase, match, accountIndex);
                    assertEquals(
                            k.get("publicKeySha256").asText(), sha(kp.publicKey), label + " via " + input);
                    assertArrayEquals(fromSeed.publicKey, kp.publicKey, label + " via " + input);
                    checked++;
                }
            }
        }
        assertEquals(9 * 3 + 4 * 2 + 4 * 2 + 4 * 2 + 4 + 6 * 2, checked);
    }

    @Test
    void pathRuleFromNodeKeyEqualsPathRuleFromPhrase() {
        byte[] node = PqcRules.pqcPathRuleNodeKey(specPhrase(), 0);
        assertEquals(32, node.length);
        assertArrayEquals(node, PqcRules.pqcPathRuleNodeKey(specPhrase()));
        assertArrayEquals(
                PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 1).publicKey,
                PqcRules.derivePqcPathRuleFromNodeKey(specAddr(), node, 1).publicKey);
        assertArrayEquals(
                PqcRules.derivePqcPathRule(specAddr(), specPhrase()).publicKey,
                PqcRules.derivePqcPathRuleFromNodeKey(specAddr(), node).publicKey);
    }

    @Test
    void phraseAndPathRulesUseTheCanonicalPhraseLegacyUsesItAsGiven() {
        String typed = "  " + specPhrase().toUpperCase().replace(" ", "   ") + " ";
        assertArrayEquals(
                PqcRules.derivePqcPhraseRule(specAddr(), specPhrase(), 3).publicKey,
                PqcRules.derivePqcPhraseRule(specAddr(), typed, 3).publicKey);
        assertArrayEquals(
                PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 2).publicKey,
                PqcRules.derivePqcPathRule(specAddr(), typed, 0, 2).publicKey);
        assertArrayEquals(
                Authenticator.derivePqcLegacy(typed).publicKey,
                PqcRules.derivePqcKeyByRule(specAddr(), typed, m(PqcKeyRule.LEGACY, 0)).publicKey);
    }

    @Test
    void refusesAGenerationOutsideTheRangeAndABadPhrase() {
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.derivePqcPhraseRule(specAddr(), specPhrase(), 33));
        assertTrue(e.getMessage().contains("generation"));
        e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.derivePqcPhraseRule(specAddr(), specPhrase(), -1));
        assertTrue(e.getMessage().contains("generation"));
        e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 33));
        assertTrue(e.getMessage().contains("generation"));
        assertThrows(
                IllegalArgumentException.class,
                () -> PqcRules.derivePqcKeyByRule(specAddr(), specPhrase(), m(PqcKeyRule.LEGACY, 1)));
        e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.derivePqcPathRule(specAddr(), "abandon abandon abandon"));
        assertTrue(e.getMessage().contains("invalid mnemonic"));
        e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.derivePqcPathRuleFromNodeKey(specAddr(), new byte[31]));
        assertTrue(e.getMessage().contains("32 bytes"));
    }

    @Test
    void searchOrderIsPhraseThenPathThenLegacy() {
        List<PqcKeyRuleMatch> order = PqcRules.pqcKeySearchOrder();
        assertEquals(3 * (PqcRules.PQC_MAX_GENERATION + 1) + 1, order.size());
        assertEquals(100, order.size());
        assertEquals(m(PqcKeyRule.PHRASE, 0), order.get(0));
        assertEquals(m(PqcKeyRule.PHRASE, 32), order.get(32));
        assertEquals(m(PqcKeyRule.PATH, 0), order.get(33));
        assertEquals(m(PqcKeyRule.PATH, 32), order.get(65));
        assertEquals(m(PqcKeyRule.LEGACY, 0), order.get(66));
        assertEquals(m(PqcKeyRule.RAW_SPELLING, 0), order.get(67));
        assertEquals(m(PqcKeyRule.RAW_SPELLING, 1), order.get(68));
        assertEquals(m(PqcKeyRule.RAW_SPELLING, 32), order.get(99));
    }

    @Test
    void everyVectorKeyIsFoundByTheResolver() {
        for (JsonNode c : vectors.get("cases")) {
            String name = c.get("name").asText();
            String kind = c.get("addressKind").asText();
            String phrase = c.get("phrase").asText();
            int accountIndex = c.get("accountIndex").asInt();
            for (JsonNode k : c.get("keys")) {
                PqcKeyRuleMatch match =
                        m(PqcKeyRule.fromId(k.get("rule").asText()), k.get("generation").asInt());
                if (match.rule() == PqcKeyRule.PATH) {
                    assertTrue(kind.equals("cosmos") || kind.equals("eth-style"), name);
                }
                byte[] registered = Pqc.generatePqcKeypair(Hex.decode(k.get("seed").asText())).publicKey;
                for (JsonNode input : c.get("addressInputs")) {
                    ResolvedPqcKey got = PqcRules.resolvePqcKeyOffline(
                            input.asText(), phrase, registered, new ResolveOptions().accountIndex(accountIndex));
                    assertEquals(match, got.match(), name + " via " + input);
                }
            }
        }
    }

    // ---- next rotation ----

    @Test
    void nextRotationContinuesWithinTheRuleOfTheCurrentKey() {
        assertEquals(m(PqcKeyRule.PHRASE, 1), PqcRules.nextPqcKeyRotation(m(PqcKeyRule.PHRASE, 0)));
        assertEquals(m(PqcKeyRule.PATH, 32), PqcRules.nextPqcKeyRotation(m(PqcKeyRule.PATH, 31)));
        assertEquals(m(PqcKeyRule.PHRASE, 0), PqcRules.nextPqcKeyRotation(m(PqcKeyRule.LEGACY, 0)));
        assertEquals(m(PqcKeyRule.PHRASE, 0), PqcRules.nextPqcKeyRotation(m(PqcKeyRule.RAW_SPELLING, 0)));
        // A raw-spelling key rotates to the canonical rule 1 key of the same generation.
        assertEquals(m(PqcKeyRule.PHRASE, 5), PqcRules.nextPqcKeyRotation(m(PqcKeyRule.RAW_SPELLING, 5)));
        assertEquals(m(PqcKeyRule.PHRASE, 32), PqcRules.nextPqcKeyRotation(m(PqcKeyRule.RAW_SPELLING, 32)));
        assertThrows(
                IllegalArgumentException.class,
                () -> PqcRules.nextPqcKeyRotation(m(PqcKeyRule.RAW_SPELLING, 33)));
        JsonNode raw = caseNamed("raw-spelling-24-word");
        ResolvedPqcKey fromRaw = PqcRules.derivePqcNextRotation(
                raw.get("address").asText(), raw.get("phrase").asText(), m(PqcKeyRule.RAW_SPELLING, 1));
        assertEquals(m(PqcKeyRule.PHRASE, 1), fromRaw.match());
        assertArrayEquals(
                PqcRules.derivePqcPhraseRule(raw.get("address").asText(), specPhrase(), 1).publicKey,
                fromRaw.keypair().publicKey);
        ResolvedPqcKey next = PqcRules.derivePqcNextRotation(specAddr(), specPhrase(), m(PqcKeyRule.PATH, 1));
        assertEquals(PqcKeyRule.PATH, next.rule());
        assertEquals(2, next.generation());
        assertArrayEquals(
                PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 2).publicKey, next.keypair().publicKey);
        ResolvedPqcKey fromLegacy =
                PqcRules.derivePqcNextRotation(specAddr(), specPhrase(), m(PqcKeyRule.LEGACY, 0), 0);
        assertArrayEquals(
                Authenticator.derivePqcCanonical(specAddr(), specPhrase()).publicKey,
                fromLegacy.keypair().publicKey);
    }

    @Test
    void nextRotationPastGeneration32ThrowsExhaustedNoWrapAround() {
        for (PqcKeyRule rule : List.of(PqcKeyRule.PHRASE, PqcKeyRule.PATH)) {
            PqcRules.PqcGenerationExhaustedException e =
                    assertThrows(
                            PqcRules.PqcGenerationExhaustedException.class,
                            () -> PqcRules.derivePqcNextRotation(specAddr(), specPhrase(), m(rule, 32)));
            assertEquals("pqc_generation_exhausted", e.kind);
            assertEquals(PqcRules.PQC_GENERATION_EXHAUSTED, e.kind);
            assertEquals(rule, e.rule);
            assertEquals(32, e.generation);
            assertTrue(
                    e.getMessage().toLowerCase().contains("move the funds to a new account"), e.getMessage());
            assertFalse(e.getMessage().contains("abandon"));
        }
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.nextPqcKeyRotation(m(PqcKeyRule.PHRASE, 33)));
        assertTrue(e.getMessage().contains("generation"));
    }

    // ---- resolver against a mocked REST route ----

    private HttpServer server;
    private String rest;
    private final List<String> calls = new ArrayList<>();
    /** The registered key the route reports; null = {"found":false}. */
    private volatile byte[] registered;
    /** When set, the route answers this status and body instead. */
    private volatile int brokenStatus;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/qorechain/pqc/v1/account/",
                ex -> {
                    synchronized (calls) {
                        calls.add(ex.getRequestURI().getPath());
                    }
                    if (brokenStatus != 0) {
                        respond(ex, brokenStatus, "{}");
                        return;
                    }
                    byte[] k = registered;
                    if (k == null) {
                        respond(ex, 200, "{\"found\":false}");
                    } else {
                        respond(
                                ex,
                                200,
                                "{\"found\":true,\"account\":{\"public_key\":\""
                                        + Base64.getEncoder().encodeToString(k)
                                        + "\",\"algorithm_id\":1}}");
                    }
                });
        server.start();
        rest = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String b) throws IOException {
        byte[] bytes = b.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("content-type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Test
    void findsEachRuleAndGeneration() {
        List<PqcKeyRuleMatch> targets =
                List.of(
                        m(PqcKeyRule.PHRASE, 0),
                        m(PqcKeyRule.PHRASE, 1),
                        m(PqcKeyRule.PHRASE, 32),
                        m(PqcKeyRule.PATH, 0),
                        m(PqcKeyRule.PATH, 1),
                        m(PqcKeyRule.PATH, 32),
                        m(PqcKeyRule.LEGACY, 0));
        for (PqcKeyRuleMatch t : targets) {
            registered = PqcRules.derivePqcKeyByRule(specAddr(), specPhrase(), t).publicKey;
            calls.clear();
            ResolvedPqcKey got = PqcRules.resolvePqcKey(rest + "/", specAddr(), specPhrase());
            assertEquals(t.rule(), got.rule(), t.toString());
            assertEquals(t.generation(), got.generation(), t.toString());
            assertEquals(t, got.match());
            assertArrayEquals(registered, got.keypair().publicKey);
            assertEquals(List.of("/qorechain/pqc/v1/account/" + specAddr()), calls);
        }
    }

    @Test
    void readsA0xAddressAsItsQor1Form() {
        registered = PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 2).publicKey;
        String hex = spec.get("addressInputs").get(2).asText();
        assertTrue(hex.startsWith("0x"));
        ResolvedPqcKey got = PqcRules.resolvePqcKey(rest, hex, specPhrase());
        assertEquals(m(PqcKeyRule.PATH, 2), got.match());
        assertEquals("/qorechain/pqc/v1/account/" + specAddr(), calls.get(0));
    }

    @Test
    void usesTheAccountIndexForThePathRule() {
        JsonNode c = caseNamed("spec-24-word-index-1");
        String addr = c.get("address").asText();
        String phrase = c.get("phrase").asText();
        String want = null;
        for (JsonNode k : c.get("keys")) {
            if (k.get("rule").asText().equals("path") && k.get("generation").asInt() == 5) {
                want = k.get("publicKeySha256").asText();
            }
        }
        assertNotNull(want);
        registered = PqcRules.derivePqcPathRule(addr, phrase, 1, 5).publicKey;
        assertEquals(want, sha(registered));
        ResolvedPqcKey got =
                PqcRules.resolvePqcKey(rest, addr, phrase, new ResolveOptions().accountIndex(1));
        assertEquals(m(PqcKeyRule.PATH, 5), got.match());
        PqcKeyNotFoundException e = assertThrows(
                PqcKeyNotFoundException.class,
                () -> PqcRules.resolvePqcKey(rest, addr, phrase, new ResolveOptions().accountIndex(0)));
        assertTrue(e instanceof PqcAccountIndexMismatchException);
    }

    @Test
    void pathRuleIsOnlyForM44118Addresses() {
        // sdk-12-word's address is the eth-native m/44'/60'/0'/0/0 address: rule 2 is not defined for it.
        JsonNode eth = caseNamed("sdk-12-word");
        assertEquals("eth-native", eth.get("addressKind").asText());
        String ethAddr = eth.get("address").asText();
        String ethPhrase = eth.get("phrase").asText();
        byte[] offSpec = PqcRules.derivePqcPathRule(ethAddr, ethPhrase, 0, 0).publicKey;
        PqcKeyNotFoundException e = assertThrows(
                PqcKeyNotFoundException.class, () -> PqcRules.resolvePqcKeyOffline(ethAddr, ethPhrase, offSpec));
        assertFalse(e instanceof PqcAccountIndexMismatchException);
        assertEquals("pqc_key_not_found", e.kind);
        // Both forms of the m/44'/118'/0'/0/0 address find the path rule, also from a 0x input.
        for (String name : List.of("sdk-12-word-cosmos", "sdk-12-word-eth-style")) {
            JsonNode c = caseNamed(name);
            String addr = c.get("address").asText();
            registered = PqcRules.derivePqcPathRule(addr, c.get("phrase").asText(), 0, 1).publicKey;
            for (JsonNode input : c.get("addressInputs")) {
                calls.clear();
                ResolvedPqcKey got = PqcRules.resolvePqcKey(rest, input.asText(), c.get("phrase").asText());
                assertEquals(m(PqcKeyRule.PATH, 1), got.match(), name + " via " + input);
                assertEquals(List.of("/qorechain/pqc/v1/account/" + addr), calls);
            }
        }
    }

    @Test
    void accountIndexMismatchIsATypedNotFound() {
        JsonNode c = caseNamed("spec-24-word-index-1");
        String addr = c.get("address").asText();
        String phrase = c.get("phrase").asText();
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 5);
        byte[] other = Pqc.generatePqcKeypair(seed).publicKey;
        registered = other;
        PqcAccountIndexMismatchException e = assertThrows(
                PqcAccountIndexMismatchException.class, () -> PqcRules.resolvePqcKey(rest, addr, phrase));
        assertTrue(e instanceof PqcKeyNotFoundException);
        assertEquals("pqc_account_index_mismatch", e.kind);
        assertEquals(PqcRules.PQC_ACCOUNT_INDEX_MISMATCH, e.kind);
        assertEquals("no-match", e.reason);
        assertEquals(0, e.accountIndex);
        assertEquals(addr, e.address);
        assertTrue(e.getMessage().contains("account index 0"));
        assertFalse(e.getMessage().contains("abandon"));
        // At the right index it is a plain no-match.
        PqcKeyNotFoundException right = assertThrows(
                PqcKeyNotFoundException.class,
                () -> PqcRules.resolvePqcKey(rest, addr, phrase, new ResolveOptions().accountIndex(1)));
        assertFalse(right instanceof PqcAccountIndexMismatchException);
        assertEquals("pqc_key_not_found", right.kind);
        // An eth-native m/44'/60'/0'/0/i address at its index is a plain no-match too.
        JsonNode eth = caseNamed("sdk-12-word");
        PqcKeyNotFoundException ethErr = assertThrows(
                PqcKeyNotFoundException.class,
                () -> PqcRules.resolvePqcKeyOffline(eth.get("address").asText(), eth.get("phrase").asText(), other));
        assertEquals("pqc_key_not_found", ethErr.kind);
        // The phrase rule does not depend on the index: its keys are still found.
        byte[] r1 = PqcRules.derivePqcPhraseRule(addr, phrase, 3).publicKey;
        assertEquals(m(PqcKeyRule.PHRASE, 3), PqcRules.resolvePqcKeyOffline(addr, phrase, r1).match());
    }

    @Test
    void noMatchThrowsPqcKeyNotFound() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 7);
        registered = Pqc.generatePqcKeypair(seed).publicKey;
        PqcKeyNotFoundException e =
                assertThrows(
                        PqcKeyNotFoundException.class,
                        () -> PqcRules.resolvePqcKey(rest, specAddr(), specPhrase()));
        assertEquals("no-match", e.reason);
        assertEquals(PqcRules.REASON_NO_MATCH, e.reason);
        assertEquals("pqc_key_not_found", e.kind);
        assertEquals(specAddr(), e.address);
        assertFalse(e.getMessage().contains("abandon"));
    }

    @Test
    void notRegisteredThrowsPqcKeyNotFound() {
        registered = null;
        PqcKeyNotFoundException e =
                assertThrows(
                        PqcKeyNotFoundException.class,
                        () -> PqcRules.resolvePqcKey(rest, specAddr(), specPhrase()));
        assertEquals("not-registered", e.reason);
        assertEquals("pqc_key_not_found", e.kind);
        assertFalse(e.getMessage().contains("abandon"));
        assertEquals(null, PqcRules.fetchRegisteredPqcPublicKey(rest, specAddr()));
    }

    @Test
    void unreadableAnswerIsRetriedOnceThenThrown() {
        brokenStatus = 502;
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> PqcRules.resolvePqcKey(rest, specAddr(), specPhrase()));
        assertTrue(e.getMessage().contains("cannot read the registered PQC key"), e.getMessage());
        assertEquals(IllegalStateException.class, e.getClass());
        assertEquals(2, calls.size());

        // A 200 without "found" is unreadable too, never "not registered".
        calls.clear();
        brokenStatus = 0;
        server.removeContext("/qorechain/pqc/v1/account/");
        server.createContext(
                "/qorechain/pqc/v1/account/",
                ex -> {
                    synchronized (calls) {
                        calls.add(ex.getRequestURI().getPath());
                    }
                    respond(ex, 200, "{\"account\":null}");
                });
        assertThrows(
                IllegalStateException.class,
                () -> PqcRules.fetchRegisteredPqcPublicKey(rest, specAddr()));
        assertEquals(2, calls.size());
    }

    @Test
    void cacheStoresUsesReplacesStaleAndIgnoresMalformed() {
        Map<String, PqcKeyRuleMatch> cache = new HashMap<>();
        registered = PqcRules.derivePqcPathRule(specAddr(), specPhrase(), 0, 4).publicKey;
        PqcRules.resolvePqcKey(rest, specAddr(), specPhrase(), new ResolveOptions().cache(cache));
        assertEquals(m(PqcKeyRule.PATH, 4), cache.get(specAddr()));

        // The cached entry is tried first: count derivations through a wrapping cache.
        AtomicInteger gets = new AtomicInteger();
        PqcRules.PqcKeyRuleCache counting =
                new PqcRules.PqcKeyRuleCache() {
                    @Override
                    public PqcKeyRuleMatch get(String address) {
                        gets.incrementAndGet();
                        return cache.get(address);
                    }

                    @Override
                    public void set(String address, PqcKeyRuleMatch match) {
                        cache.put(address, match);
                    }

                    @Override
                    public void remove(String address) {
                        cache.remove(address);
                    }
                };
        ResolvedPqcKey hit =
                PqcRules.resolvePqcKeyOffline(
                        specAddr(), specPhrase(), registered, new ResolveOptions().cache(counting));
        assertEquals(m(PqcKeyRule.PATH, 4), hit.match());
        assertEquals(1, gets.get());

        // A stale entry (the key was rotated) is replaced after the full search.
        byte[] rotated = PqcRules.derivePqcPhraseRule(specAddr(), specPhrase(), 1).publicKey;
        ResolvedPqcKey got =
                PqcRules.resolvePqcKeyOffline(
                        specAddr(), specPhrase(), rotated, new ResolveOptions().cache(cache));
        assertEquals(m(PqcKeyRule.PHRASE, 1), got.match());
        assertEquals(m(PqcKeyRule.PHRASE, 1), cache.get(specAddr()));

        // Malformed entries are ignored.
        for (PqcKeyRuleMatch bad :
                List.of(m(PqcKeyRule.PATH, 99), m(PqcKeyRule.LEGACY, 3), m(null, 0), m(PqcKeyRule.PHRASE, -1))) {
            cache.put(specAddr(), bad);
            assertEquals(
                    m(PqcKeyRule.PHRASE, 1),
                    PqcRules.resolvePqcKeyOffline(
                                    specAddr(), specPhrase(), rotated, new ResolveOptions().cache(cache))
                            .match(),
                    String.valueOf(bad));
            assertEquals(m(PqcKeyRule.PHRASE, 1), cache.get(specAddr()));
        }

        // The cache is keyed by the canonical qor1 form, whatever form was passed in.
        cache.clear();
        PqcRules.resolvePqcKeyOffline(
                spec.get("addressInputs").get(1).asText(),
                specPhrase(),
                rotated,
                new ResolveOptions().cache(cache));
        assertEquals(List.of(specAddr()), new ArrayList<>(cache.keySet()));
    }

    @Test
    void cacheDropsTheEntryWhenTheRegisteredKeyDiffers() {
        Map<String, PqcKeyRuleMatch> map = new HashMap<>();
        List<String> removed = new ArrayList<>();
        PqcRules.PqcKeyRuleCache recording =
                new PqcRules.PqcKeyRuleCache() {
                    @Override
                    public PqcKeyRuleMatch get(String address) {
                        return map.get(address);
                    }

                    @Override
                    public void set(String address, PqcKeyRuleMatch match) {
                        map.put(address, match);
                    }

                    @Override
                    public void remove(String address) {
                        removed.add(address);
                        map.remove(address);
                    }
                };
        ResolveOptions opts = new ResolveOptions().cache(recording);
        byte[] gen0 = PqcRules.derivePqcPhraseRule(specAddr(), specPhrase(), 0).publicKey;
        PqcRules.resolvePqcKeyOffline(specAddr(), specPhrase(), gen0, opts);
        // Same registered key: kept, nothing removed.
        PqcRules.resolvePqcKeyOffline(specAddr(), specPhrase(), gen0, opts);
        assertEquals(List.of(), removed);
        assertEquals(m(PqcKeyRule.PHRASE, 0), map.get(specAddr()));

        // The key on chain moved to generation 2: removed, then the new match stored.
        byte[] gen2 = PqcRules.derivePqcPhraseRule(specAddr(), specPhrase(), 2).publicKey;
        assertEquals(
                m(PqcKeyRule.PHRASE, 2),
                PqcRules.resolvePqcKeyOffline(specAddr(), specPhrase(), gen2, opts).match());
        assertEquals(List.of(specAddr()), removed);
        assertEquals(m(PqcKeyRule.PHRASE, 2), map.get(specAddr()));

        // No candidate matches: no entry is left.
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 9);
        byte[] other = Pqc.generatePqcKeypair(seed).publicKey;
        assertThrows(
                PqcKeyNotFoundException.class,
                () -> PqcRules.resolvePqcKeyOffline(specAddr(), specPhrase(), other, opts));
        assertFalse(map.containsKey(specAddr()));
    }

    @Test
    void cacheHasNoEntryAfterNotRegistered() {
        Map<String, PqcKeyRuleMatch> cache = new HashMap<>();
        cache.put(specAddr(), m(PqcKeyRule.PHRASE, 0));
        registered = null;
        PqcKeyNotFoundException e =
                assertThrows(
                        PqcKeyNotFoundException.class,
                        () ->
                                PqcRules.resolvePqcKey(
                                        rest, specAddr(), specPhrase(), new ResolveOptions().cache(cache)));
        assertEquals("not-registered", e.reason);
        assertFalse(cache.containsKey(specAddr()));
    }

    @Test
    void findsTheRawSpellingKeyLastFromThePhraseExactlyAsTyped() {
        JsonNode c = caseNamed("raw-spelling-24-word");
        String addr = c.get("address").asText();
        String typed = c.get("phrase").asText();
        String want = null;
        for (JsonNode k : c.get("keys")) {
            if (k.get("rule").asText().equals("raw-spelling") && k.get("generation").asInt() == 0) {
                want = k.get("publicKeySha256").asText();
            }
        }
        assertNotNull(want);
        registered = Authenticator.derivePqcRawSpelling(addr, typed).publicKey;
        assertEquals(want, sha(registered));
        ResolvedPqcKey got = PqcRules.resolvePqcKey(rest, addr, typed);
        assertEquals(m(PqcKeyRule.RAW_SPELLING, 0), got.match());
        assertArrayEquals(registered, got.keypair().publicKey);
        // The canonical spelling cannot reach it: it is recognised from the typed phrase only.
        byte[] raw = registered;
        PqcKeyNotFoundException e =
                assertThrows(
                        PqcKeyNotFoundException.class,
                        () -> PqcRules.resolvePqcKeyOffline(addr, specPhrase(), raw));
        assertEquals("no-match", e.reason);
        assertTrue(e.getMessage().contains("raw-spelling"));
        // For a typed phrase, the phrase rule still matches first when it is the registered key.
        byte[] canonical = Authenticator.derivePqcCanonical(addr, typed).publicKey;
        assertEquals(
                m(PqcKeyRule.PHRASE, 0), PqcRules.resolvePqcKeyOffline(addr, typed, canonical).match());
    }

    @Test
    void requiresAValidPhraseForTheLegacyAndRawSpellingKeys() {
        String junk = "not a valid phrase at all";
        byte[] legacy = Authenticator.derivePqcLegacy(junk).publicKey;
        IllegalArgumentException e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.resolvePqcKeyOffline(specAddr(), junk, legacy));
        assertTrue(e.getMessage().contains("invalid mnemonic"));
        e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> PqcRules.derivePqcKeyByRule(specAddr(), junk, m(PqcKeyRule.RAW_SPELLING, 0)));
        assertTrue(e.getMessage().contains("invalid mnemonic"));
        assertThrows(
                IllegalArgumentException.class,
                () -> PqcRules.derivePqcKeyByRule(specAddr(), specPhrase(), m(PqcKeyRule.RAW_SPELLING, 33)));
    }

    @Test
    void findsRawSpellingRotationsFromThePhraseAsStored() {
        JsonNode c = caseNamed("raw-spelling-24-word");
        String addr = c.get("address").asText();
        String typed = c.get("phrase").asText();
        for (JsonNode k : c.get("keys")) {
            int g = k.get("generation").asInt();
            if (!k.get("rule").asText().equals("raw-spelling") || g == 0) {
                continue;
            }
            byte[] expected = Hashing.shake256(
                    ("qorechain:pqc:rotate:v1|" + addr + "|" + g + "|" + typed).getBytes(StandardCharsets.UTF_8), 32);
            assertEquals(k.get("seed").asText(), Hex.encode(expected));
            registered = PqcRules.derivePqcKeyByRule(addr, typed, m(PqcKeyRule.RAW_SPELLING, g)).publicKey;
            assertEquals(k.get("publicKeySha256").asText(), sha(registered));
            assertEquals(m(PqcKeyRule.RAW_SPELLING, g), PqcRules.resolvePqcKey(rest, addr, typed).match());
            // Recognised from the phrase as stored only, never from the canonical spelling.
            byte[] raw = registered;
            assertThrows(
                    PqcKeyNotFoundException.class, () -> PqcRules.resolvePqcKeyOffline(addr, specPhrase(), raw));
        }
        // The cache keeps a raw-spelling generation like any other.
        Map<String, PqcKeyRuleMatch> cache = new HashMap<>();
        byte[] gen2 = PqcRules.derivePqcKeyByRule(addr, typed, m(PqcKeyRule.RAW_SPELLING, 2)).publicKey;
        PqcRules.resolvePqcKeyOffline(addr, typed, gen2, new ResolveOptions().cache(cache));
        assertEquals(m(PqcKeyRule.RAW_SPELLING, 2), cache.get(addr));
    }

    @Test
    void offlineVariantTakesTheRegisteredKeyDirectly() {
        byte[] legacy = Authenticator.derivePqcLegacy(specPhrase()).publicKey;
        ResolvedPqcKey got = PqcRules.resolvePqcKeyOffline(specAddr(), specPhrase(), legacy);
        assertEquals(m(PqcKeyRule.LEGACY, 0), got.match());
        assertArrayEquals(legacy, got.keypair().publicKey);
        PqcKeyNotFoundException e =
                assertThrows(
                        PqcKeyNotFoundException.class,
                        () -> PqcRules.resolvePqcKeyOffline(specAddr(), specPhrase(), new byte[2592]));
        assertEquals("no-match", e.reason);
        assertTrue(calls.isEmpty());
    }
}
