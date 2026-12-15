package io.github.qorechain.address;

import io.github.qorechain.utils.Bech32;
import io.github.qorechain.utils.Hex;

/**
 * Conversion and validation for QoreChain bech32 addresses (e.g. {@code qor1...})
 * and their underlying byte payloads expressed as {@code 0x}-prefixed hex.
 */
public final class Address {

    private Address() {}

    /** Default bech32 human-readable prefix for QoreChain account addresses. */
    public static final String DEFAULT_PREFIX = "qor";

    /** Decode a bech32 address to a {@code 0x}-prefixed hex string of its byte payload. */
    public static String bech32ToHex(String addr) {
        return Hex.encodePrefixed(Bech32.decode(addr).data);
    }

    /** Encode raw bytes to a bech32 address with the given prefix. */
    public static String bytesToBech32(byte[] bytes, String prefix) {
        return Bech32.encode(prefix, bytes);
    }

    /** Encode raw bytes to a bech32 account address ({@code qor} prefix). */
    public static String bytesToBech32(byte[] bytes) {
        return bytesToBech32(bytes, DEFAULT_PREFIX);
    }

    /** Encode hex bytes (with or without {@code 0x}) to a bech32 address with the given prefix. */
    public static String hexToBech32(String hex, String prefix) {
        return bytesToBech32(Hex.decode(hex), prefix);
    }

    /** Encode hex bytes to a bech32 account address ({@code qor} prefix). */
    public static String hexToBech32(String hex) {
        return hexToBech32(hex, DEFAULT_PREFIX);
    }

    /** Validate a bech32 address. Never throws. */
    public static boolean isValidBech32(String addr) {
        return isValidBech32(addr, null);
    }

    /**
     * Validate a bech32 address, optionally requiring a specific prefix. Never throws.
     *
     * @param prefix if non-null, the decoded prefix must match exactly.
     */
    public static boolean isValidBech32(String addr, String prefix) {
        try {
            Bech32.Decoded d = Bech32.decode(addr);
            return prefix == null || d.prefix.equals(prefix);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** bech32 prefix of account addresses ({@code qor1...}). */
    public static final String ACCOUNT_PREFIX = "qor";

    /** bech32 prefix of validator operator addresses ({@code qorvaloper1...}). */
    public static final String VALIDATOR_PREFIX = "qorvaloper";

    /** bech32 prefix of validator consensus addresses ({@code qorvalcons1...}). */
    public static final String CONSENSUS_PREFIX = "qorvalcons";

    /**
     * Decode a BIP-173 bech32 string (bech32 checksum, not bech32m; all lower or all
     * upper case) and check its prefix and payload length.
     */
    private static byte[] decodeStrict(String addr, String kind, String prefix, int... lengths) {
        StringBuilder want = new StringBuilder();
        for (int i = 0; i < lengths.length; i++) {
            want.append(i == 0 ? "" : " or ").append(lengths[i]);
        }
        if (addr == null) {
            throw new IllegalArgumentException("invalid " + kind + " address: null (want prefix \"" + prefix + "\")");
        }
        Bech32.Decoded d;
        try {
            d = Bech32.decode(addr);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid " + kind + " address \"" + addr
                    + "\": want bech32 with prefix \"" + prefix + "\": " + e.getMessage(), e);
        }
        if (!d.prefix.equals(prefix)) {
            throw new IllegalArgumentException("invalid " + kind + " address \"" + addr + "\": want prefix \""
                    + prefix + "\", got prefix \"" + d.prefix + "\" (" + d.data.length + " bytes)");
        }
        for (int n : lengths) {
            if (d.data.length == n) {
                return d.data;
            }
        }
        throw new IllegalArgumentException("invalid " + kind + " address \"" + addr + "\": want prefix \""
                + prefix + "\" and " + want + " bytes, got " + d.data.length + " bytes");
    }

    /**
     * Check a {@code qor1...} account address and return its payload: 20 bytes (a
     * key-derived account) or 32 bytes (a CosmWasm contract or other module-derived
     * account). The string must be valid bech32 (correct checksum), all lower or all
     * upper case.
     *
     * @throws IllegalArgumentException naming the address, the expected prefix and the
     *     length found.
     */
    public static byte[] validateAccountAddress(String addr) {
        return decodeStrict(addr, "account", ACCOUNT_PREFIX, 20, 32);
    }

    /**
     * Check a {@code qorvaloper1...} validator operator address (20-byte payload) and
     * return its payload.
     *
     * @throws IllegalArgumentException naming the address, the expected prefix and the
     *     length found.
     */
    public static byte[] validateValidatorAddress(String addr) {
        return decodeStrict(addr, "validator", VALIDATOR_PREFIX, 20);
    }

    /**
     * Check a {@code qorvalcons1...} validator consensus address (20-byte payload) and
     * return its payload.
     *
     * @throws IllegalArgumentException naming the address, the expected prefix and the
     *     length found.
     */
    public static byte[] validateConsensusAddress(String addr) {
        return decodeStrict(addr, "consensus", CONSENSUS_PREFIX, 20);
    }

    /** Whether {@link #validateAccountAddress} accepts {@code addr}. Never throws. */
    public static boolean isValidAccountAddress(String addr) {
        try {
            validateAccountAddress(addr);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Whether {@link #validateValidatorAddress} accepts {@code addr}. Never throws. */
    public static boolean isValidValidatorAddress(String addr) {
        try {
            validateValidatorAddress(addr);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Whether {@link #validateConsensusAddress} accepts {@code addr}. Never throws. */
    public static boolean isValidConsensusAddress(String addr) {
        try {
            validateConsensusAddress(addr);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Convert a {@code qor1...} account address with a 20-byte payload to the matching
     * lower-case {@code 0x} EVM address (the same 20 bytes). A 32-byte account (such
     * as a CosmWasm contract) has no EVM form and is refused.
     *
     * @throws IllegalArgumentException unless {@code addr} is a {@code qor} address of
     *     exactly 20 bytes.
     */
    public static String qorToEvm(String addr) {
        return Hex.encodePrefixed(decodeStrict(addr, "account", ACCOUNT_PREFIX, 20));
    }

    /**
     * Convert a 20-byte EVM address (40 hex digits, {@code 0x} optional, any case) to
     * the matching {@code qor1...} account address.
     *
     * @throws IllegalArgumentException unless {@code hex} is exactly 20 bytes of hex.
     */
    public static String evmToQor(String hex) {
        if (hex == null) {
            throw new IllegalArgumentException("invalid EVM address: null");
        }
        byte[] b;
        try {
            b = Hex.decode(hex);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid EVM address \"" + hex + "\": not hex", e);
        }
        if (b.length != 20) {
            throw new IllegalArgumentException(
                    "invalid EVM address \"" + hex + "\": want 20 bytes, got " + b.length);
        }
        return bytesToBech32(b, ACCOUNT_PREFIX);
    }
}
