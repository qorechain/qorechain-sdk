package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.Message;
import io.github.qorechain.evm.EvmDelegation;
import io.github.qorechain.evm.EvmWindow;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * The EVM window and delegation consent builders send the sender lower-cased:
 * the chain compares the sender string exactly. An all upper-case bech32 sender
 * is lower-cased and a mixed-case one is refused (BIP-173).
 */
class EvmSenderCaseTest {

    private static final String LOWER = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
    private static final String UPPER = LOWER.toUpperCase(Locale.ROOT);
    private static final String MIXED = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
    private static final String DELEGATE = "0x00000000000000000000000000000000000000aa";

    private static Map<String, Function<String, Message>> builders() {
        Map<String, Function<String, Message>> m = new LinkedHashMap<>();
        m.put("open", s -> EvmWindow.open(s, 300, 5, "2000000", EvmWindow.scope().nativeOnly()).message);
        m.put("openMessage", s -> EvmWindow.openMessage(s, 300, 5, "2000000", EvmWindow.scope().nativeOnly()));
        m.put("openScoped", s -> EvmWindow.openScoped(s, 300, 5, "2000000", true, List.of()).message);
        m.put(
                "openWithPolicy",
                s -> EvmWindow.openWithPolicy(s, 300, 5, "2000000", true, null, null, null, null).message);
        m.put("close", s -> EvmWindow.close(s).message);
        m.put("closeMessage", EvmWindow::closeMessage);
        m.put("authorize", s -> EvmDelegation.authorize(s, DELEGATE, 100).message);
        m.put("clear", s -> EvmDelegation.clear(s).message);
        return m;
    }

    @Test
    void upperCaseSenderGivesTheSameBytes() {
        builders().forEach((name, build) -> {
            Message lower = build.apply(LOWER);
            Message upper = build.apply(UPPER);
            assertArrayEquals(lower.toByteArray(), upper.toByteArray(), name);
            assertEquals(LOWER, lower.getField(lower.getDescriptorForType().findFieldByName("sender")), name);
        });
    }

    @Test
    void mixedCaseSenderIsRefused() {
        builders().forEach((name, build) -> {
            IllegalArgumentException e =
                    assertThrows(IllegalArgumentException.class, () -> build.apply(MIXED), name);
            assertTrue(e.getMessage().contains("mixed case"), name + ": " + e.getMessage());
        });
    }

    @Test
    void senderMustBeAQorAccount() {
        String[] bad = {
            null,
            "",
            "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5ulgwxy",
            "QOR1QYPQXPQ9QCRSSZG2PVXQ6RS0ZQG3YYC5TFMAN8",
            "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu",
        };
        builders().forEach((name, build) -> {
            for (String s : bad) {
                assertThrows(IllegalArgumentException.class, () -> build.apply(s), name + ": " + s);
            }
        });
    }
}
