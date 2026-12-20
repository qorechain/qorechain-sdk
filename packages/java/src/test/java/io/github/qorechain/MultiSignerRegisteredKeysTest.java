package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.qorechain.accounts.Account;
import io.github.qorechain.accounts.Accounts;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.MultiSignerHybridTx;
import io.github.qorechain.tx.MultiSignerHybridTx.MultiSignerHybridException;
import io.github.qorechain.tx.MultiSignerHybridTx.RegisteredKey;
import io.github.qorechain.tx.NativeTx;
import io.github.qorechain.tx.SignBytes;
import io.github.qorechain.tx.StdFee;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The multi-signer builder compares each signer's key with its registered key. */
class MultiSignerRegisteredKeysTest {

    private static final String MNEMONIC =
            "test test test test test test test test test test test junk";
    private static final Account[] ACCS = {
        Accounts.deriveNativeAccount(MNEMONIC, 0),
        Accounts.deriveNativeAccount(MNEMONIC, 1),
        Accounts.deriveNativeAccount(MNEMONIC, 2)
    };
    private static final PqcKeypair K0 = key(1);
    private static final PqcKeypair K1 = key(2);

    private HttpServer server;
    private String baseUrl;
    /** address -> registered key; an address that is absent has none. */
    private final Map<String, byte[]> registered = new ConcurrentHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private volatile boolean broken;

    private static PqcKeypair key(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return Pqc.generatePqcKeypair(seed);
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String prefix = "/qorechain/pqc/v1/account/";
        server.createContext(
                prefix,
                ex -> {
                    reads.incrementAndGet();
                    if (broken) {
                        respond(ex, 500, "{}");
                        return;
                    }
                    byte[] k = registered.get(ex.getRequestURI().getPath().substring(prefix.length()));
                    respond(
                            ex,
                            200,
                            k == null
                                    ? "{\"found\":false,\"account\":null}"
                                    : "{\"found\":true,\"account\":{\"public_key\":\""
                                            + Base64.getEncoder().encodeToString(k)
                                            + "\"}}");
                });
        // The network verifies the v2 sign-bytes form.
        server.createContext(
                "/qorechain/pqc/v1/protocol_features",
                ex ->
                        respond(
                                ex,
                                200,
                                "{\"features\":[{\"name\":\"pqc-sign-bytes-v2\",\"enabled\":true,"
                                        + "\"known\":true}],\"height\":\"9\"}"));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private void register(PqcKeypair... keys) {
        registered.clear();
        for (int i = 0; i < keys.length; i++) {
            if (keys[i] != null) {
                registered.put(ACCS[i].address, keys[i].publicKey);
            }
        }
    }

    private MultiSignerHybridTx.Options options(PqcKeypair... keys) {
        MultiSignerHybridTx.Options o = new MultiSignerHybridTx.Options();
        o.signers = new ArrayList<>();
        o.messages = new ArrayList<>();
        for (int i = 0; i < keys.length; i++) {
            o.signers.add(
                    new MultiSignerHybridTx.Signer(
                            ACCS[i].address, ACCS[i].privateKey, ACCS[i].publicKey, i, i, keys[i]));
            o.messages.add(
                    NativeTx.bankSend(
                            ACCS[i].address, ACCS[i].address, List.of(new StdFee.Coin("uqor", "1"))));
        }
        o.fee = StdFee.of("uqor", "5000", "400000");
        o.chainId = "qorechain-diana";
        o.signBytesVersion = SignBytes.Version.V2;
        o.restUrl = baseUrl + "/";
        return o;
    }

    private static void refused(Runnable r, String want, String address) {
        MultiSignerHybridException e = assertThrows(MultiSignerHybridException.class, r::run);
        assertTrue(e.getMessage().contains(want), e.getMessage());
        assertTrue(e.getMessage().contains(address), e.getMessage());
    }

    @Test
    void theSignBytesFormIsAskedOfTheNetworkWhenNotGiven() {
        // No explicit version on a chain whose form depends on an upgrade: with restUrl
        // set, the builder asks the network, as the TypeScript SDK does.
        io.github.qorechain.tx.SignBytesResolver.shared().clearCache();
        register(K0, K0);
        MultiSignerHybridTx.Options o = options(K0, K0);
        o.signBytesVersion = null;
        MultiSignerHybridTx.Built built = MultiSignerHybridTx.build(o);
        assertEquals(SignBytes.Version.V2, built.signBytesVersion);

        // Without restUrl the form cannot be decided: a MultiSignerHybridException.
        MultiSignerHybridTx.Options offline = options(K0, K0);
        offline.signBytesVersion = null;
        offline.restUrl = null;
        assertThrows(MultiSignerHybridException.class, () -> MultiSignerHybridTx.build(offline));
    }

    @Test
    void matchingRegisteredKeysPass() {
        register(K0, K0, K0);
        MultiSignerHybridTx.Built built = MultiSignerHybridTx.build(options(K0, K0, K0));
        assertEquals(1, built.pqcSignatures.size());
        assertEquals(3, reads.get());

        register(K0, null);
        MultiSignerHybridTx.Options o = options(K0, null);
        o.allowKeylessSigners = true;
        assertDoesNotThrow(() -> MultiSignerHybridTx.build(o));
    }

    @Test
    void suppliedKeyDiffersFromRegistered() {
        register(K0, K1);
        refused(
                () -> MultiSignerHybridTx.build(options(K0, K0)),
                "differs from the key registered",
                ACCS[1].address);
    }

    @Test
    void suppliedKeyWithNothingRegistered() {
        register(K0, null);
        refused(
                () -> MultiSignerHybridTx.build(options(K0, K0)),
                "has no registered post-quantum key",
                ACCS[1].address);
    }

    @Test
    void noSuppliedKeyButOneRegistered() {
        register(K0, K1);
        MultiSignerHybridTx.Options o = options(K0, null);
        o.allowKeylessSigners = true;
        refused(() -> MultiSignerHybridTx.build(o), "has a registered post-quantum key", ACCS[1].address);
    }

    @Test
    void checkCanBeSkipped() {
        register(K1, K1);
        MultiSignerHybridTx.Options o = options(K0, K0);
        o.checkRegisteredKeys = false;
        assertEquals(1, MultiSignerHybridTx.build(o).pqcSignatures.size());
        assertEquals(0, reads.get());
    }

    @Test
    void distributedCheck() {
        register(K0, K1);
        List<RegisteredKey> ok =
                List.of(
                        new RegisteredKey(ACCS[0].address, K0.publicKey),
                        new RegisteredKey(ACCS[1].address, K1.publicKey));
        assertDoesNotThrow(() -> MultiSignerHybridTx.checkRegisteredKeys(baseUrl, ok));
        refused(
                () ->
                        MultiSignerHybridTx.checkRegisteredKeys(
                                baseUrl,
                                List.of(ok.get(0), new RegisteredKey(ACCS[1].address, K0.publicKey))),
                "differs",
                ACCS[1].address);
    }

    @Test
    void unreadableRegistrationIsAnError() {
        broken = true;
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                MultiSignerHybridTx.checkRegisteredKeys(
                                        baseUrl, List.of(new RegisteredKey(ACCS[0].address, K0.publicKey))));
        assertTrue(
                e.getMessage().contains("cannot read the registered post-quantum key of " + ACCS[0].address),
                e.getMessage());
    }

    @Test
    void twoDistinctKeysAreRefusedBeforeAnyRead() {
        register(K0, K1);
        assertThrows(
                MultiSignerHybridTx.PqcSingleHybridExtensionException.class,
                () -> MultiSignerHybridTx.build(options(K0, K1)));
        assertEquals(0, reads.get());
    }
}
