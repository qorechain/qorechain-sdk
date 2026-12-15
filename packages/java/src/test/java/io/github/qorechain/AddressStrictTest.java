package io.github.qorechain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.qorechain.address.Address;
import io.github.qorechain.evm.EvmDelegation;
import io.github.qorechain.evm.EvmWindow;
import io.github.qorechain.pqc.ClassicalKey;
import io.github.qorechain.query.QorClient;
import io.github.qorechain.utils.Hashing;
import io.github.qorechain.utils.Hex;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Strict bech32 address helpers: prefix and payload length checks. */
class AddressStrictTest {

    static final String ACC20 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
    static final String ACC32 = "qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x";
    static final String ACC21 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5wh9dcc";
    static final String ACC19 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yych96wtu";
    static final String ACC33 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5tpwxqergd3c8g7ruszzpuh7xn";
    static final String VAL20 = "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws";
    static final String VAL32 = "qorvaloper1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0sqge8sq";
    static final String CONS20 = "qorvalcons1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5rlztz3";
    static final String COSMOS20 = "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu";
    static final String ACC20_M = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc574t3ku"; // bech32m checksum
    static final String ACC20_BAD_CK = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman8";
    static final String ACC20_MIXED = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
    static final String EVM20 = "0x0102030405060708090a0b0c0d0e0f1011121314";

    static byte[] seq(int n, int start) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) (start + i);
        }
        return b;
    }

    static String upper(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    @Test
    void prefixConstants() {
        assertEquals("qor", Address.ACCOUNT_PREFIX);
        assertEquals("qorvaloper", Address.VALIDATOR_PREFIX);
        assertEquals("qorvalcons", Address.CONSENSUS_PREFIX);
    }

    @Test
    void accountAddress() {
        assertArrayEquals(seq(20, 1), Address.validateAccountAddress(ACC20));
        assertArrayEquals(seq(32, 0), Address.validateAccountAddress(ACC32));
        assertArrayEquals(seq(20, 1), Address.validateAccountAddress(upper(ACC20)));
        assertTrue(Address.isValidAccountAddress(ACC20));
        assertTrue(Address.isValidAccountAddress(ACC32));
        for (String bad : new String[] {
            ACC19, ACC21, ACC33, VAL20, CONS20, COSMOS20, ACC20_M, ACC20_BAD_CK, ACC20_MIXED, "", "qor1", EVM20
        }) {
            assertThrows(IllegalArgumentException.class, () -> Address.validateAccountAddress(bad), bad);
            assertFalse(Address.isValidAccountAddress(bad), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> Address.validateAccountAddress(null));
        assertFalse(Address.isValidAccountAddress(null));
    }

    @Test
    void errorsNameAddressPrefixAndLength() {
        String msg = assertThrows(IllegalArgumentException.class, () -> Address.validateAccountAddress(ACC21))
                .getMessage();
        assertTrue(msg.contains(ACC21) && msg.contains("\"qor\"") && msg.contains("21"), msg);
        msg = assertThrows(IllegalArgumentException.class, () -> Address.validateValidatorAddress(ACC20))
                .getMessage();
        assertTrue(msg.contains(ACC20) && msg.contains("\"qorvaloper\"") && msg.contains("20"), msg);
    }

    @Test
    void validatorAddress() {
        assertArrayEquals(seq(20, 1), Address.validateValidatorAddress(VAL20));
        assertArrayEquals(seq(20, 1), Address.validateValidatorAddress(upper(VAL20)));
        assertTrue(Address.isValidValidatorAddress(VAL20));
        for (String bad : new String[] {VAL32, ACC20, CONS20, ACC32, ""}) {
            assertThrows(IllegalArgumentException.class, () -> Address.validateValidatorAddress(bad), bad);
            assertFalse(Address.isValidValidatorAddress(bad), bad);
        }
    }

    @Test
    void consensusAddress() {
        assertArrayEquals(seq(20, 1), Address.validateConsensusAddress(CONS20));
        assertTrue(Address.isValidConsensusAddress(CONS20));
        for (String bad : new String[] {VAL20, ACC20, ""}) {
            assertThrows(IllegalArgumentException.class, () -> Address.validateConsensusAddress(bad), bad);
            assertFalse(Address.isValidConsensusAddress(bad), bad);
        }
    }

    @Test
    void qorToEvmStrict() {
        assertEquals(EVM20, Address.qorToEvm(ACC20));
        assertEquals(EVM20, Address.qorToEvm(upper(ACC20)));
        for (String bad : new String[] {
            ACC32, ACC21, VAL20, COSMOS20, ACC20_M, ACC20_BAD_CK, ACC20_MIXED, EVM20, ""
        }) {
            assertThrows(IllegalArgumentException.class, () -> Address.qorToEvm(bad), bad);
        }
    }

    @Test
    void evmToQorStrict() {
        for (String good : new String[] {EVM20, EVM20.substring(2), "0X" + upper(EVM20.substring(2))}) {
            assertEquals(ACC20, Address.evmToQor(good), good);
        }
        for (String bad : new String[] {
            "0x0102", EVM20 + "15", "0x" + "00".repeat(32), "0xzz02030405060708090a0b0c0d0e0f1011121314", "", "0x", ACC20
        }) {
            assertThrows(IllegalArgumentException.class, () -> Address.evmToQor(bad), bad);
        }
    }

    @Test
    void qorClientToQorAddress() {
        assertEquals(ACC20, QorClient.toQorAddress(EVM20));
        assertEquals(ACC32, QorClient.toQorAddress(ACC32));
        assertThrows(IllegalArgumentException.class, () -> QorClient.toQorAddress("0x0102"));
    }

    @Test
    void genericPrimitivesUnchanged() {
        assertTrue(Address.isValidBech32(ACC21));
        assertTrue(Address.isValidBech32(COSMOS20, "cosmos"));
        assertTrue(Address.isValidBech32(VAL32, "qorvaloper"));
        assertEquals(2 + 66, Address.bech32ToHex(ACC33).length());
        assertTrue(Address.hexToBech32("0x0102", "cosmos").startsWith("cosmos1"));
        assertEquals(ACC32, Address.bytesToBech32(seq(32, 0)));
    }

    @Test
    void evmWindowStakingValidatorsNeed20Bytes() {
        assertDoesNotThrow(() -> EvmWindow.open(
                ACC20, 300, 5, "1", EvmWindow.scope().nativeOnly().stakingValidators(List.of(VAL20))));
        assertThrows(IllegalArgumentException.class, () -> EvmWindow.open(
                ACC20, 300, 5, "1", EvmWindow.scope().nativeOnly().stakingValidators(List.of(VAL32))));
        assertThrows(IllegalArgumentException.class, () -> EvmWindow.open(
                ACC21, 300, 5, "1", EvmWindow.scope().nativeOnly()));
    }

    @Test
    void evmDelegationSenderStrict() {
        String delegate = "0x63C0c19a282a1B52b07dD5a65b58948A07DAE32B";
        assertDoesNotThrow(() -> EvmDelegation.authorize(ACC20, delegate, 600));
        assertThrows(IllegalArgumentException.class, () -> EvmDelegation.authorize(ACC21, delegate, 600));
    }

    @Test
    void classicalKeySenderMustBeAccount() {
        byte[] pub = Hex.decode("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798");
        byte[] h = Hashing.ripemd160(Hashing.sha256(pub));
        assertEquals(ClassicalKey.Match.COSMOS, ClassicalKey.validateForSender(Address.bytesToBech32(h), pub));
        assertThrows(IllegalArgumentException.class,
                () -> ClassicalKey.validateForSender(Address.bytesToBech32(h, "qorvaloper"), pub));
    }
}
