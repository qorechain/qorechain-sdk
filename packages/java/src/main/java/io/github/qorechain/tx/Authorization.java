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
 *
 * <p>A MetaMask-style key (20-byte address) signs the text as EIP-191 {@code personal_sign}
 * or the same fields as EIP-712 typed data ({@link #typedDataHash}, {@link #typedDataJson});
 * the chain accepts either.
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
        return text("send", chainId, account, cosmosDetails(to, amount, nonce), digest);
    }

    private static String cosmosDetails(String to, String amount, long nonce) {
        return "to: " + to + "\namount: " + amount + "\nnonce: " + Long.toUnsignedString(nonce);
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
        return text(evmAction(to), chainId, account, evmDetails(to, value, data, gasLimit, nonce), digest);
    }

    private static String evmAction(String to) {
        return to == null || to.isEmpty() ? "evm deploy" : "evm call";
    }

    private static String evmDetails(String to, String value, byte[] data, long gasLimit, long nonce) {
        boolean deploy = to == null || to.isEmpty();
        int n = data == null ? 0 : data.length;
        String dataLine =
                n == 0 ? "none" : n + " bytes, starts 0x" + hex(java.util.Arrays.copyOf(data, Math.min(n, 4)));
        return "to: "
                        + (deploy ? "none (contract creation)" : to)
                        + "\nvalue: "
                        + formatWeiAsQor(value)
                        + "\ndata: "
                        + dataLine
                        + "\ngas limit: "
                        + Long.toUnsignedString(gasLimit)
                        + "\nnonce: "
                        + Long.toUnsignedString(nonce);
    }

    // ---- EIP-712 form (eth_signTypedData_v4) ----

    /** EIP-712 domain name. The domain has no chainId: the chain id is a field of the message. */
    public static final String TYPED_DOMAIN_NAME = "QoreChain";

    /** EIP-712 domain version. */
    public static final String TYPED_DOMAIN_VERSION = "1";

    /** EIP-712 primary type. */
    public static final String TYPED_PRIMARY_TYPE = "QoreChainAuthorization";

    /** The EIP-712 domain type string. */
    public static final String TYPED_DOMAIN_TYPE = "EIP712Domain(string name,string version)";

    /** The EIP-712 message type string. */
    public static final String TYPED_STRUCT_TYPE =
            "QoreChainAuthorization(string action,string chain,string account,string details,bytes32 digest)";

    /**
     * The EIP-712 hash {@code keccak256(0x19 0x01 || domainSeparator || hashStruct(message))}
     * that {@code eth_signTypedData_v4} signs for a readable authorization, as the chain
     * rebuilds it. A MetaMask-style linked key may sign this instead of the text (EIP-191);
     * either signature is accepted where the network asks for the readable form.
     *
     * @param details the detail lines joined by {@code "\n"} (the text between the account
     *     line and the digest line).
     * @param digest the 32-byte digest the text ends with.
     */
    public static byte[] typedDataHash(
            String action, String chainId, String account, String details, byte[] digest) {
        if (digest == null || digest.length != 32) {
            throw new IllegalArgumentException("digest must be 32 bytes");
        }
        byte[] domain =
                keccak(
                        keccak(utf8(TYPED_DOMAIN_TYPE)),
                        keccak(utf8(TYPED_DOMAIN_NAME)),
                        keccak(utf8(TYPED_DOMAIN_VERSION)));
        byte[] struct =
                keccak(
                        keccak(utf8(TYPED_STRUCT_TYPE)),
                        keccak(utf8(action)),
                        keccak(utf8(chainId)),
                        keccak(utf8(account)),
                        keccak(utf8(details == null ? "" : details)),
                        digest);
        return keccak(new byte[] {0x19, 0x01}, domain, struct);
    }

    /** {@link #typedDataHash} for a {@code MsgExecuteCosmos} (same fields as {@link #cosmosText}). */
    public static byte[] cosmosTypedDataHash(
            String chainId, String account, String to, String amount, long nonce, byte[] digest) {
        return typedDataHash("send", chainId, account, cosmosDetails(to, amount, nonce), digest);
    }

    /** {@link #typedDataHash} for a {@code MsgExecuteEVM} (same fields as {@link #evmText}). */
    public static byte[] evmTypedDataHash(
            String chainId,
            String account,
            String to,
            String value,
            byte[] data,
            long gasLimit,
            long nonce,
            byte[] digest) {
        return typedDataHash(
                evmAction(to), chainId, account, evmDetails(to, value, data, gasLimit, nonce), digest);
    }

    /**
     * The {@code eth_signTypedData_v4} JSON a wallet signs for {@link #typedDataHash}: domain
     * {@code {name:"QoreChain", version:"1"}}, primary type {@value #TYPED_PRIMARY_TYPE},
     * message {@code {action, chain, account, details, digest}} (digest as {@code 0x} hex).
     */
    public static String typedDataJson(
            String action, String chainId, String account, String details, byte[] digest) {
        if (digest == null || digest.length != 32) {
            throw new IllegalArgumentException("digest must be 32 bytes");
        }
        com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode root = m.createObjectNode();
        com.fasterxml.jackson.databind.node.ObjectNode types = root.putObject("types");
        com.fasterxml.jackson.databind.node.ArrayNode dom = types.putArray("EIP712Domain");
        dom.addObject().put("name", "name").put("type", "string");
        dom.addObject().put("name", "version").put("type", "string");
        com.fasterxml.jackson.databind.node.ArrayNode auth = types.putArray(TYPED_PRIMARY_TYPE);
        for (String[] f :
                new String[][] {
                    {"action", "string"}, {"chain", "string"}, {"account", "string"},
                    {"details", "string"}, {"digest", "bytes32"}
                }) {
            auth.addObject().put("name", f[0]).put("type", f[1]);
        }
        root.put("primaryType", TYPED_PRIMARY_TYPE);
        root.putObject("domain").put("name", TYPED_DOMAIN_NAME).put("version", TYPED_DOMAIN_VERSION);
        root.putObject("message")
                .put("action", action)
                .put("chain", chainId)
                .put("account", account)
                .put("details", details == null ? "" : details)
                .put("digest", "0x" + hex(digest));
        return root.toString();
    }

    /**
     * Sign an EIP-712 hash ({@link #typedDataHash}) with a secp256k1 private key, as {@code
     * eth_signTypedData_v4} does: 65 bytes {@code r || s || v}, {@code v} = 27 or 28.
     */
    public static byte[] signTypedDataHash(byte[] privateKey, byte[] typedDataHash) {
        if (typedDataHash == null || typedDataHash.length != 32) {
            throw new IllegalArgumentException("typed data hash must be 32 bytes");
        }
        byte[] sig = io.github.qorechain.accounts.Secp256k1.signHashRecoverable(privateKey, typedDataHash);
        sig[64] = (byte) (sig[64] + 27);
        return sig;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] keccak(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] all = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, all, at, p.length);
            at += p.length;
        }
        return io.github.qorechain.utils.Hashing.keccak256(all);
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
