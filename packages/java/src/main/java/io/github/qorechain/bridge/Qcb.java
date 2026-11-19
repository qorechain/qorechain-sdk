package io.github.qorechain.bridge;

import io.github.qorechain.address.Address;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.utils.Hex;
import java.math.BigInteger;
import java.util.Locale;
import qorechain.bridge.v1.Qcb.MsgQCBCancelWithdrawal;
import qorechain.bridge.v1.Qcb.MsgQCBWithdraw;

/**
 * QCB bridge, user side (chain v3.2.9): start and cancel a withdrawal.
 *
 * <p>Attestor, committee, relayer and governance messages are not offered here.
 * Every bridge message needs the signer's hybrid (post-quantum) signature and a
 * canonical (lower-case) bech32 address. On mainnet in v3.2.9 the outbound path is
 * closed (deposits only); read the route with {@code RestClient.getQcbRoutes()} and
 * its assets with {@code getQcbAssets(route)} before withdrawing.
 */
public final class Qcb {

    private Qcb() {}

    /**
     * Normalise a 32-byte value to the form QoreChain messages carry: 64 lower-case
     * hex characters, no {@code 0x}. A 20-byte EVM address is left-padded with 12
     * zero bytes ({@code bytes32(uint256(uint160(addr)))}).
     */
    public static String toQcbHex32(String value) {
        if (value == null) {
            throw new IllegalArgumentException("not hex: null");
        }
        String hex = value.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) {
            hex = hex.substring(2);
        }
        hex = hex.toLowerCase(Locale.ROOT);
        if (!hex.matches("^[0-9a-f]*$")) {
            throw new IllegalArgumentException("not hex: " + value);
        }
        return normalise(hex);
    }

    /** {@link #toQcbHex32(String)} for raw bytes (32 bytes, or a 20-byte EVM address). */
    public static String toQcbHex32(byte[] value) {
        if (value == null) {
            throw new IllegalArgumentException("not hex: null");
        }
        return normalise(Hex.encode(value).toLowerCase(Locale.ROOT));
    }

    private static String normalise(String hex) {
        if (hex.length() == 40) {
            hex = "0".repeat(24) + hex;
        }
        if (hex.length() != 64) {
            String bytes = hex.length() % 2 == 0
                    ? String.valueOf(hex.length() / 2)
                    : (hex.length() / 2) + ".5";
            throw new IllegalArgumentException(
                    "expected 32 bytes (or a 20-byte EVM address), got " + bytes + " bytes");
        }
        return hex;
    }

    private static String canonicalSender(String addr, String what) {
        if (addr == null
                || addr.isEmpty()
                || !addr.equals(addr.toLowerCase(Locale.ROOT))
                || !Address.isValidBech32(addr)) {
            throw new IllegalArgumentException(what + " must be a canonical (lower-case) bech32 address");
        }
        return addr;
    }

    /**
     * Build {@code MsgQCBWithdraw}, checking the formats the chain enforces.
     *
     * @param sender canonical bech32 sender.
     * @param route the route name, e.g. {@code ethereum}, {@code base}, {@code bsc}, {@code solana}.
     * @param token the asset's token id on the counterparty chain (hex32 or a 20-byte EVM address).
     * @param recipient the receiving account on the counterparty chain (hex32 or a 20-byte EVM address).
     * @param amount the released amount in the asset's base units, fee excluded (greater than 0).
     */
    public static TypedMessage withdraw(
            String sender, String route, String token, String recipient, BigInteger amount) {
        return QorechainMessages.bridge.qcbWithdraw(
                withdrawMessage(sender, route, toQcbHex32(token), toQcbHex32(recipient), amount));
    }

    /** As {@link #withdraw(String, String, String, String, BigInteger)} with raw-byte token and recipient. */
    public static TypedMessage withdraw(
            String sender, String route, byte[] token, byte[] recipient, BigInteger amount) {
        return QorechainMessages.bridge.qcbWithdraw(
                withdrawMessage(sender, route, toQcbHex32(token), toQcbHex32(recipient), amount));
    }

    private static MsgQCBWithdraw withdrawMessage(
            String sender, String route, String tokenHex, String recipientHex, BigInteger amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (route == null || route.isEmpty()) {
            throw new IllegalArgumentException("route is required");
        }
        return MsgQCBWithdraw.newBuilder()
                .setSender(canonicalSender(sender, "sender"))
                .setRoute(route)
                .setToken(tokenHex)
                .setRecipient(recipientHex)
                .setAmount(amount.toString())
                .build();
    }

    /**
     * Build {@code MsgQCBCancelWithdrawal}. The withdrawal's sender may cancel only
     * while it is {@code pending}; the escrow is then refunded.
     */
    public static TypedMessage cancelWithdrawal(String signer, String subject) {
        return QorechainMessages.bridge.qcbCancelWithdrawal(
                MsgQCBCancelWithdrawal.newBuilder()
                        .setSigner(canonicalSender(signer, "signer"))
                        .setSubject(toQcbHex32(subject))
                        .build());
    }

    /** As {@link #cancelWithdrawal(String, String)} with a raw 32-byte subject. */
    public static TypedMessage cancelWithdrawal(String signer, byte[] subject) {
        return QorechainMessages.bridge.qcbCancelWithdrawal(
                MsgQCBCancelWithdrawal.newBuilder()
                        .setSigner(canonicalSender(signer, "signer"))
                        .setSubject(toQcbHex32(subject))
                        .build());
    }
}
