package io.github.qorechain.tx;

import io.github.qorechain.query.ProtocolFeatures;
import io.github.qorechain.query.RestClient;
import java.math.BigInteger;

/**
 * The readable authorization a linked browser-wallet key signs.
 *
 * <p>Networks differ in what a linked key signs to authorise a {@code MsgExecuteCosmos}
 * or a {@code MsgExecuteEVM}: the 32-byte digest, or a text that names the action, the
 * chain, the account and the details and ends with that digest. Where the text is
 * required the bare digest is refused. A 33-byte secp256k1 key always signs the digest.
 */
public final class Authorization {

    private Authorization() {}

    /** The first line of every readable authorization. */
    public static final String TEXT_HEADER = "QoreChain authorization v1";

    /** The switch under which a 20-byte address key (MetaMask) signs the text. */
    public static final String ETH_SIGN_READABLE_FEATURE = "aa-eth-sign-typed";

    /** The switch under which an ed25519 key (Phantom) signs the text. */
    public static final String ED25519_SIGN_READABLE_FEATURE = "aa-ed25519-sign-readable";

    private static final BigInteger WEI_PER_QOR = BigInteger.TEN.pow(18);

    /**
     * A decimal wei string (null or empty is 0) as {@code <QOR> QOR (<wei> wei)}, e.g.
     * {@code 1.5 QOR (1500000000000000000 wei)}.
     */
    public static String formatWeiAsQor(String value) {
        String v = value == null || value.isEmpty() ? "0" : value;
        if (!v.matches("[0-9]+")) {
            throw new IllegalArgumentException("value \"" + value + "\" is not a decimal wei amount");
        }
        BigInteger wei = new BigInteger(v);
        BigInteger[] parts = wei.divideAndRemainder(WEI_PER_QOR);
        String out = parts[0].toString();
        if (parts[1].signum() != 0) {
            String digits = parts[1].toString();
            out += "." + ("0".repeat(18 - digits.length()) + digits).replaceAll("0+$", "");
        }
        return out + " QOR (" + wei + " wei)";
    }

    /**
     * The text for a {@code MsgExecuteCosmos}, byte for byte as the chain rebuilds it.
     *
     * @param account the account the key is linked to.
     * @param amount the canonical coins string, as in the digest ({@code 100uqor}).
     * @param digest {@link Authenticator#cosmosAuthSignBytes} of the same fields.
     */
    public static String cosmosText(
            String chainId, String account, String to, String amount, long nonce, byte[] digest) {
        return text(
                "send",
                chainId,
                account,
                "to: " + to + "\namount: " + amount + "\nnonce: " + Long.toUnsignedString(nonce),
                digest);
    }

    /**
     * The text for a {@code MsgExecuteEVM}, byte for byte as the chain rebuilds it.
     *
     * @param to the message's {@code to} string, null or empty for a contract creation.
     * @param value decimal wei; null or empty is 0.
     * @param digest the EVM digest of the same fields, in the version the network verifies
     *     ({@link Authenticator#evmAuthDigestVersion}).
     */
    public static String evmText(
            String chainId,
            String account,
            String to,
            String value,
            byte[] data,
            long gasLimit,
            long nonce,
            byte[] digest) {
        boolean deploy = to == null || to.isEmpty();
        int n = data == null ? 0 : data.length;
        String dataLine =
                n == 0 ? "none" : n + " bytes, starts 0x" + hex(java.util.Arrays.copyOf(data, Math.min(n, 4)));
        return text(
                deploy ? "evm deploy" : "evm call",
                chainId,
                account,
                "to: "
                        + (deploy ? "none (contract creation)" : to)
                        + "\nvalue: "
                        + formatWeiAsQor(value)
                        + "\ndata: "
                        + dataLine
                        + "\ngas limit: "
                        + Long.toUnsignedString(gasLimit)
                        + "\nnonce: "
                        + Long.toUnsignedString(nonce),
                digest);
    }

    /**
     * Whether the network asks this linked key to sign the text; {@code false} means the
     * bare 32-byte digest.
     *
     * @throws ProtocolFeatures.FeatureQueryException when the network could not be asked.
     *     Nothing is guessed: the other form is refused.
     */
    public static boolean isReadable(RestClient rest, String scheme, byte[] pubkey) {
        boolean secp = "secp256k1".equals(scheme);
        if (secp && pubkey.length == 33) {
            return false;
        }
        String name;
        if (secp && pubkey.length == 20) {
            name = ETH_SIGN_READABLE_FEATURE;
        } else if ("ed25519".equals(scheme) && pubkey.length == 32) {
            name = ED25519_SIGN_READABLE_FEATURE;
        } else {
            throw new IllegalArgumentException(
                    "unknown linked key: scheme " + scheme + ", " + pubkey.length + " bytes");
        }
        ProtocolFeatures.Lookup l = ProtocolFeatures.lookup(rest, name);
        if (!l.isDefinitive()) {
            throw new ProtocolFeatures.FeatureQueryException(
                    "the network could not be asked what a linked key must sign (" + l.reason() + "); retry",
                    l.error);
        }
        return l.state == ProtocolFeatures.State.ENABLED;
    }

    private static String text(String action, String chainId, String account, String details, byte[] digest) {
        if (digest == null || digest.length != 32) {
            throw new IllegalArgumentException("digest must be 32 bytes");
        }
        return TEXT_HEADER
                + "\naction: "
                + action
                + "\nchain: "
                + chainId
                + "\naccount: "
                + account
                + "\n"
                + details
                + "\ndigest: 0x"
                + hex(digest);
    }

    private static String hex(byte[] b) {
        return java.util.HexFormat.of().formatHex(b);
    }
}
