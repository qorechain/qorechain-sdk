package io.github.qorechain.pqc;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.ByteString;
import io.github.qorechain.address.Address;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.utils.Base58;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bouncycastle.math.ec.rfc8032.Ed25519;
import qorechain.pqc.v1.Tx;

/**
 * The SVM authorisation window (chain v3.2.9).
 *
 * <p>The SVM counterpart of the EVM window: a Cosmos-lane message, signed with the
 * account's hybrid (post-quantum) signature, lets ONE ed25519 (Solana) key sign
 * Solana-format transactions for the account, bounded by blocks, transaction count
 * and total native outflow, and optionally narrowed to listed programs.
 *
 * <p>Opening a window needs a proof that the account holds the Solana key
 * ({@code svm_key_proof}): the key's own ed25519 signature over
 * {@link #keyProofSignBytes}. The bytes name a per-key nonce, so read it first with
 * {@link #fetchKeyProof} (or let {@link #prepareKeyProof} do it). The SDK always
 * builds the bytes itself and only compares them with the node's copy; it never
 * signs bytes a node handed it.
 *
 * <p>Show {@link #limitsNotice} wherever a window is opened: token amounts are not
 * counted in {@code maxValue}.
 */
public final class SvmWindow {

    private SvmWindow() {}

    /** The fixed prefix of the key-proof sign bytes. */
    public static final String KEY_PROOF_PREFIX = "qorechain-svm-window-key-v1";

    /** The SPL Token program. Naming it in {@code allowedPrograms} lets the window make lasting token grants. */
    public static final String SPL_TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA";
    /** The Token-2022 program. */
    public static final String SPL_TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb";

    /** Mainnet chain id: the SVM lane is off there, so SVM writes are refused locally. */
    public static final List<String> SVM_DISABLED_CHAIN_IDS = List.of("qorechain-vladi");

    /**
     * Messages that write to the SVM lane. On a network whose SVM lane is off
     * ({@link #SVM_DISABLED_CHAIN_IDS}) the transaction builders refuse them before
     * signing ({@link #assertNoSvmWritesOnDisabledChain}).
     */
    public static final Set<String> SVM_WRITE_TYPE_URLS =
            Set.of(
                    "/qorechain.svm.v1.MsgSolanaTransaction",
                    "/qorechain.svm.v1.MsgExecuteProgram",
                    "/qorechain.svm.v1.MsgDeployProgram",
                    "/qorechain.svm.v1.MsgCreateAccount",
                    "/qorechain.pqc.v1.MsgOpenSVMWindow");

    /** The REST route of one account's SVM window. */
    public static final String WINDOW_PATH = "/qorechain/pqc/v1/svm_window/";
    /** The REST route of the SVM window bound to one Solana key. */
    public static final String WINDOW_BY_KEY_PATH = "/qorechain/pqc/v1/svm_window_by_key/";
    /** The REST route of a key's next window-proof nonce. */
    public static final String KEY_PROOF_PATH = "/qorechain/pqc/v1/svm_window_key_proof/";
    /** The REST route of the svm parameters. */
    public static final String SVM_PARAMS_PATH = "/qorechain/svm/v1/params";

    static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    // ---- keys ----

    /** Normalise a Solana public key (32 raw bytes) and check its length. */
    public static byte[] svmPubkeyBytes(byte[] key) {
        if (key == null || key.length != 32) {
            throw new IllegalArgumentException(
                    "svm pubkey must be 32 bytes, got " + (key == null ? 0 : key.length));
        }
        return key.clone();
    }

    /** Decode a base58 Solana public key to its 32 raw bytes. */
    public static byte[] svmPubkeyBytes(String base58) {
        if (base58 == null) {
            throw new IllegalArgumentException("svm pubkey must be 32 bytes, got 0");
        }
        return svmPubkeyBytes(Base58.decode(base58.trim()));
    }

    /** The base58 (Bitcoin alphabet) form Solana prints. */
    public static String svmPubkeyBase58(byte[] key) {
        return Base58.encode(svmPubkeyBytes(key));
    }

    /** Canonical base58 form of a base58 key (round-tripped through its 32 bytes). */
    public static String svmPubkeyBase58(String key) {
        return Base58.encode(svmPubkeyBytes(key));
    }

    /** The 32-byte ed25519 public key of a 32-byte seed. */
    public static byte[] ed25519PublicKey(byte[] seed) {
        if (seed == null || seed.length != 32) {
            throw new IllegalArgumentException(
                    "ed25519 seed must be 32 bytes, got " + (seed == null ? 0 : seed.length));
        }
        byte[] pub = new byte[Ed25519.PUBLIC_KEY_SIZE];
        Ed25519.generatePublicKey(seed, 0, pub, 0);
        return pub;
    }

    // ---- nonce ----

    /** A nonce as an unsigned 64-bit value; {@code null} is 0. */
    public static BigInteger toNonce(BigInteger n) {
        BigInteger v = n == null ? BigInteger.ZERO : n;
        if (v.signum() < 0 || v.compareTo(U64_MAX) > 0) {
            throw new IllegalArgumentException("key proof nonce out of range: " + v);
        }
        return v;
    }

    /** A nonce given as a {@code long} read as UNSIGNED ({@code -1L} is 18446744073709551615). */
    public static BigInteger unsignedNonce(long n) {
        return new BigInteger(Long.toUnsignedString(n));
    }

    // ---- key proof ----

    /** What the key proof binds. */
    public static final class KeyProofParams {
        /** The chain id exactly as in the transaction, e.g. {@code qorechain-diana}. */
        public final String chainId;
        /** The sender (bech32, lower case) exactly as in {@code MsgOpenSVMWindow.sender}. */
        public final String sender;
        /** The Solana key the window binds (32 raw bytes). */
        public final byte[] svmPubkey;
        /** The key's window-proof nonce N (0 for its first window), unsigned 64-bit. */
        public final BigInteger nonce;

        public KeyProofParams(String chainId, String sender, byte[] svmPubkey, BigInteger nonce) {
            this.chainId = chainId;
            this.sender = sender;
            this.svmPubkey = svmPubkeyBytes(svmPubkey);
            this.nonce = toNonce(nonce);
        }

        public KeyProofParams(String chainId, String sender, String svmPubkeyBase58, BigInteger nonce) {
            this(chainId, sender, svmPubkeyBytes(svmPubkeyBase58), nonce);
        }

        /** {@code nonce} read as an unsigned 64-bit value. */
        public KeyProofParams(String chainId, String sender, byte[] svmPubkey, long nonce) {
            this(chainId, sender, svmPubkey, unsignedNonce(nonce));
        }

        /** {@code nonce} read as an unsigned 64-bit value. */
        public KeyProofParams(String chainId, String sender, String svmPubkeyBase58, long nonce) {
            this(chainId, sender, svmPubkeyBytes(svmPubkeyBase58), unsignedNonce(nonce));
        }
    }

    /**
     * The exact UTF-8 bytes the Solana key signs:
     * {@code qorechain-svm-window-key-v1|<chain id>|<sender>|<base58 pubkey>} and, for
     * N greater than 0, {@code |<N>} in decimal.
     */
    public static byte[] keyProofSignBytes(KeyProofParams p) {
        if (p.chainId == null || p.chainId.isEmpty()) {
            throw new IllegalArgumentException("chainId is required");
        }
        requireCanonicalSender(p.sender, "sender");
        StringBuilder sb = new StringBuilder(KEY_PROOF_PREFIX)
                .append('|').append(p.chainId)
                .append('|').append(p.sender)
                .append('|').append(Base58.encode(p.svmPubkey));
        if (p.nonce.signum() > 0) {
            sb.append('|').append(p.nonce.toString(10));
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Sign the key proof with the Solana key's 32-byte ed25519 seed (pure Ed25519,
     * RFC 8032). A wallet produces the same thing with
     * {@code signMessage(keyProofSignBytes(...))}; pass that result as
     * {@code svmKeyProof} instead.
     *
     * @throws IllegalArgumentException when the seed does not belong to {@code svmPubkey}.
     */
    public static byte[] signKeyProof(byte[] seed, KeyProofParams p) {
        byte[] pub = ed25519PublicKey(seed);
        if (!MessageDigest.isEqual(pub, p.svmPubkey)) {
            throw new IllegalArgumentException("the ed25519 seed does not match svmPubkey");
        }
        byte[] msg = keyProofSignBytes(p);
        byte[] sig = new byte[Ed25519.SIGNATURE_SIZE];
        Ed25519.sign(seed, 0, msg, 0, msg.length, sig, 0);
        return sig;
    }

    /** Check a key proof locally before broadcasting. Never throws. */
    public static boolean verifyKeyProof(byte[] proof, KeyProofParams p) {
        if (proof == null || proof.length != 64 || p == null) {
            return false;
        }
        try {
            byte[] msg = keyProofSignBytes(p);
            return Ed25519.verify(proof, 0, p.svmPubkey, 0, msg, 0, msg.length);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The node's answer to the key-proof nonce query. */
    public static final class KeyProofInfo {
        public final String svmPubkey;
        /** The next nonce N the proof must sign (unsigned 64-bit). */
        public final BigInteger nonce;
        public final boolean keyProofRequired;
        /** The node's copy of the sign bytes (only with a sender); a cross-check only. */
        public final String signBytes;
        public final String chainId;

        public KeyProofInfo(
                String svmPubkey, BigInteger nonce, boolean keyProofRequired, String signBytes, String chainId) {
            this.svmPubkey = svmPubkey;
            this.nonce = nonce;
            this.keyProofRequired = keyProofRequired;
            this.signBytes = signBytes;
            this.chainId = chainId;
        }

        /** Decode the REST body of the key-proof route. */
        public static KeyProofInfo of(JsonNode b, String fallbackKey) {
            if (b == null || !b.isObject()) {
                throw new IllegalArgumentException("svm_window_key_proof query returned no JSON object");
            }
            return new KeyProofInfo(
                    text(b, "svm_pubkey", "svmPubkey", fallbackKey),
                    toNonce(big(b, "nonce", "nonce", "svm_window_key_proof")),
                    bool(b, "key_proof_required", "keyProofRequired"),
                    text(b, "sign_bytes", "signBytes", ""),
                    text(b, "chain_id", "chainId", ""));
        }
    }

    /**
     * Read a key's next proof nonce
     * ({@code GET /qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey}?sender=}).
     * {@code sender} may be {@code null}.
     */
    public static KeyProofInfo fetchKeyProof(RestClient rest, byte[] svmPubkey, String sender) {
        String key = svmPubkeyBase58(svmPubkey);
        Map<String, String> q = Http.query();
        if (sender != null && !sender.isEmpty()) {
            q.put("sender", sender);
        }
        return KeyProofInfo.of(rest.get(KEY_PROOF_PATH + key, q), key);
    }

    /** As {@link #fetchKeyProof(RestClient, byte[], String)} with a base58 key. */
    public static KeyProofInfo fetchKeyProof(RestClient rest, String svmPubkeyBase58, String sender) {
        return fetchKeyProof(rest, svmPubkeyBytes(svmPubkeyBase58), sender);
    }

    /** What {@link #prepareKeyProof} returns: the params to sign and their bytes. */
    public static final class PreparedKeyProof {
        public final KeyProofParams params;
        public final byte[] signBytes;
        public final KeyProofInfo info;

        PreparedKeyProof(KeyProofParams params, byte[] signBytes, KeyProofInfo info) {
            this.params = params;
            this.signBytes = signBytes;
            this.info = info;
        }
    }

    /**
     * Read the nonce, build the sign bytes locally and check them against the node's
     * copy (and the chain id against {@code chainId}). Returns the params to sign;
     * pair with {@link #signKeyProof} or a wallet's {@code signMessage}.
     *
     * @throws IllegalStateException when the node reports another chain id or other
     *     sign bytes.
     */
    public static PreparedKeyProof prepareKeyProof(
            RestClient rest, String chainId, String sender, byte[] svmPubkey) {
        KeyProofInfo info = fetchKeyProof(rest, svmPubkey, sender);
        if (!info.chainId.isEmpty() && !info.chainId.equals(chainId)) {
            throw new IllegalStateException(
                    "the node at " + rest.baseUrl() + " is on " + info.chainId + ", not " + chainId);
        }
        KeyProofParams params = new KeyProofParams(chainId, sender, svmPubkey, info.nonce);
        byte[] signBytes = keyProofSignBytes(params);
        if (!info.signBytes.isEmpty()
                && !info.signBytes.equals(new String(signBytes, StandardCharsets.UTF_8))) {
            throw new IllegalStateException(
                    "the node's key-proof sign bytes differ from the ones built locally; not signing");
        }
        return new PreparedKeyProof(params, signBytes, info);
    }

    /** As {@link #prepareKeyProof(RestClient, String, String, byte[])} with a base58 key. */
    public static PreparedKeyProof prepareKeyProof(
            RestClient rest, String chainId, String sender, String svmPubkeyBase58) {
        return prepareKeyProof(rest, chainId, sender, svmPubkeyBytes(svmPubkeyBase58));
    }

    // ---- open / close ----

    /** {@code MsgOpenSVMWindow} parameters. */
    public static final class OpenParams {
        public String sender;
        /** The Solana key the window binds, 32 raw bytes (or set {@link #svmPubkeyBase58}). */
        public byte[] svmPubkey;
        /** The Solana key in base58 (or set {@link #svmPubkey}). */
        public String svmPubkeyBase58;
        /** How many blocks the window stays open (at least 1). */
        public long blocks;
        /** How many Solana transactions it admits (at least 1). */
        public long maxTxs;
        /** Total native outflow, fees included, in uqor. Token amounts are NOT counted. */
        public BigInteger maxValue = BigInteger.ZERO;
        /** Base58 program ids; empty admits any program (see {@link #limitsNotice}). */
        public List<String> allowedPrograms = new ArrayList<>();
        /** The 64-byte ed25519 key proof (required from v3.2.9). */
        public byte[] svmKeyProof;
        /** Executions sent in the account's name under an authz grant (0 = none). */
        public long onBehalfMaxTxs = 0L;
        /** Their total outflow in uqor; {@code null} leaves field 9 unset. */
        public BigInteger onBehalfMaxValue;
        /**
         * The SVM flat fee in uqor ({@code max(1, compute_budget_max / 1000)}, see
         * {@link #fetchFlatFee}); when given, the on-behalf budget is checked.
         */
        public BigInteger svmFlatFee;
        /**
         * Calls into the SVM through the EVM bridge precompile {@code 0x0901} for this
         * account (its own EVM-lane key, or code it delegated to with EIP-7702) that the
         * window admits (chain v3.2.10, field 10). 0 (the default) admits none. A
         * separate budget from {@link #maxTxs} and the on-behalf budget. Refused by a
         * network below v3.2.10, even as 0 with {@link #bridgeMaxValue} set.
         */
        public long bridgeMaxTxs = 0L;
        /**
         * Total outflow in uqor those bridge calls may cause, the SVM flat fee each one
         * pays included (checked when {@link #svmFlatFee} is given; field 11).
         * {@code null} leaves the field unset. Token changes need
         * {@link #allowedPrograms} to name the token program.
         */
        public BigInteger bridgeMaxValue;
        /** When given, refused locally on networks where the SVM lane is off. */
        public String chainId;
    }

    /** Refuse SVM writes on a network whose SVM lane is off (mainnet). */
    public static void assertSvmWritesAllowed(String chainId) {
        if (chainId != null && SVM_DISABLED_CHAIN_IDS.contains(chainId)) {
            throw new IllegalArgumentException(
                    "the SVM lane is not open on "
                            + chainId
                            + "; SVM windows and Solana transactions are refused there");
        }
    }

    /**
     * Refuse a transaction carrying an SVM write message ({@link #SVM_WRITE_TYPE_URLS})
     * on a network whose SVM lane is off. Called by the transaction builders before
     * signing.
     */
    public static void assertNoSvmWritesOnDisabledChain(String chainId, List<TypedMessage> messages) {
        if (chainId == null || messages == null || !SVM_DISABLED_CHAIN_IDS.contains(chainId)) {
            return;
        }
        for (TypedMessage m : messages) {
            if (m != null && SVM_WRITE_TYPE_URLS.contains(m.typeUrl)) {
                throw new IllegalArgumentException(
                        "the SVM lane is not open on "
                                + chainId
                                + "; SVM windows, programs and Solana transactions are refused there");
            }
        }
    }

    private static BigInteger nonNeg(String name, BigInteger v) {
        BigInteger n = v == null ? BigInteger.ZERO : v;
        if (n.signum() < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return n;
    }

    private static BigInteger nonNeg(String name, long v) {
        if (v < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return BigInteger.valueOf(v);
    }

    /** Build {@code MsgOpenSVMWindow}, checking the bounds the chain enforces first. */
    public static TypedMessage open(OpenParams p) {
        return QorechainMessages.pqc.openSvmWindow(openMessage(p));
    }

    /** The same as {@link #open}, returning the bare protobuf message. */
    public static Tx.MsgOpenSVMWindow openMessage(OpenParams p) {
        if (p == null) {
            throw new IllegalArgumentException("open svm window: params are null");
        }
        if (p.chainId != null && !p.chainId.isEmpty()) {
            assertSvmWritesAllowed(p.chainId);
        }
        requireCanonicalSender(p.sender, "sender");
        byte[] svmPubkey;
        if (p.svmPubkey != null) {
            svmPubkey = svmPubkeyBytes(p.svmPubkey);
            if (p.svmPubkeyBase58 != null
                    && !MessageDigest.isEqual(svmPubkey, svmPubkeyBytes(p.svmPubkeyBase58))) {
                throw new IllegalArgumentException("svmPubkey and svmPubkeyBase58 name different keys");
            }
        } else {
            svmPubkey = svmPubkeyBytes(p.svmPubkeyBase58);
        }
        BigInteger blocks = nonNeg("blocks", p.blocks);
        BigInteger maxTxs = nonNeg("maxTxs", p.maxTxs);
        BigInteger maxValue = nonNeg("maxValue", p.maxValue);
        if (blocks.signum() == 0) {
            throw new IllegalArgumentException("blocks must be at least 1");
        }
        if (maxTxs.signum() == 0) {
            throw new IllegalArgumentException("maxTxs must be at least 1");
        }
        if (p.svmKeyProof == null || p.svmKeyProof.length != 64) {
            throw new IllegalArgumentException(
                    "svmKeyProof must be the 64-byte ed25519 signature (see signKeyProof)");
        }
        List<String> programs = p.allowedPrograms == null ? List.of() : p.allowedPrograms;
        for (String id : programs) {
            byte[] raw;
            try {
                raw = Base58.decode(id);
            } catch (RuntimeException e) {
                raw = null;
            }
            if (raw == null || raw.length != 32) {
                throw new IllegalArgumentException("allowedPrograms: " + id + " is not a 32-byte base58 id");
            }
        }
        BigInteger onBehalfMaxTxs = nonNeg("onBehalfMaxTxs", p.onBehalfMaxTxs);
        BigInteger onBehalfMaxValue =
                p.onBehalfMaxValue == null ? null : nonNeg("onBehalfMaxValue", p.onBehalfMaxValue);
        if (onBehalfMaxTxs.signum() > 0 && p.svmFlatFee != null) {
            BigInteger min = onBehalfMaxTxs.multiply(nonNeg("svmFlatFee", p.svmFlatFee));
            BigInteger have = onBehalfMaxValue == null ? BigInteger.ZERO : onBehalfMaxValue;
            if (have.compareTo(min) < 0) {
                throw new IllegalArgumentException(
                        "onBehalfMaxValue must be at least onBehalfMaxTxs x the SVM flat fee ("
                                + min
                                + " uqor), plus what the grantee is meant to move");
            }
        }
        BigInteger bridgeMaxTxs = nonNeg("bridgeMaxTxs", p.bridgeMaxTxs);
        BigInteger bridgeMaxValue =
                p.bridgeMaxValue == null ? null : nonNeg("bridgeMaxValue", p.bridgeMaxValue);
        if (bridgeMaxTxs.signum() > 0 && p.svmFlatFee != null) {
            BigInteger min = bridgeMaxTxs.multiply(nonNeg("svmFlatFee", p.svmFlatFee));
            BigInteger have = bridgeMaxValue == null ? BigInteger.ZERO : bridgeMaxValue;
            if (have.compareTo(min) < 0) {
                throw new IllegalArgumentException(
                        "bridgeMaxValue must be at least bridgeMaxTxs x the SVM flat fee ("
                                + min
                                + " uqor), plus what the bridge calls are meant to move");
            }
        }
        Tx.MsgOpenSVMWindow.Builder b =
                Tx.MsgOpenSVMWindow.newBuilder()
                        .setSender(p.sender)
                        .setSvmPubkey(ByteString.copyFrom(svmPubkey))
                        .setBlocks(p.blocks)
                        .setMaxTxs(p.maxTxs)
                        .setMaxValue(maxValue.toString())
                        .addAllAllowedPrograms(programs)
                        .setSvmKeyProof(ByteString.copyFrom(p.svmKeyProof))
                        .setOnBehalfMaxTxs(p.onBehalfMaxTxs);
        // Nullable on chain: left unset, the encoding equals a window without an
        // on-behalf budget.
        if (onBehalfMaxValue != null) {
            b.setOnBehalfMaxValue(onBehalfMaxValue.toString());
        }
        // Chain v3.2.10. Zero / unset encode as nothing, so a window without a bridge
        // budget is the same message an older network accepts.
        b.setBridgeMaxTxs(p.bridgeMaxTxs);
        if (bridgeMaxValue != null) {
            b.setBridgeMaxValue(bridgeMaxValue.toString());
        }
        return b.build();
    }

    /** Build {@code MsgCloseSVMWindow}; the revocation takes effect at once. */
    public static TypedMessage close(String sender) {
        return QorechainMessages.pqc.closeSvmWindow(closeMessage(sender));
    }

    /** The same as {@link #close}, returning the bare protobuf message. */
    public static Tx.MsgCloseSVMWindow closeMessage(String sender) {
        requireCanonicalSender(sender, "sender");
        return Tx.MsgCloseSVMWindow.newBuilder().setSender(sender).build();
    }

    // ---- notices ----

    /** The user-facing limits to show when opening a window (from the chain's SDK note). */
    public static List<String> limitsNotice(List<String> allowedPrograms) {
        List<String> programs = allowedPrograms == null ? List.of() : allowedPrograms;
        Set<String> names = new HashSet<>(programs);
        if (names.contains(SPL_TOKEN_PROGRAM_ID) || names.contains(SPL_TOKEN_2022_PROGRAM_ID)) {
            return List.of(
                    "Grants made under an explicit token scope outlive the window. Delegates and authority changes made through the window stay in place after it closes, expires, or the post-quantum key is rotated. Revoke them with the account's own signature.");
        }
        if (!programs.isEmpty()) {
            return List.of();
        }
        return List.of(
                "Token amounts are not counted in the window's value limit, which counts native QOR only. With the default scope the authorised Solana key can transfer and burn this account's SPL tokens, and mint with a mint authority the account holds, for the transaction fee alone.",
                "The default scope refuses lasting grants: approving a delegate, changing a token account's owner or close authority, or changing a mint or freeze authority. These need the account's own post-quantum signature, or a window whose allowed programs name the token program.");
    }

    /** {@link #limitsNotice(List)} for the default (empty) scope. */
    public static List<String> limitsNotice() {
        return limitsNotice(List.of());
    }

    private static final List<String> GRANT_REFUSALS =
            List.of(
                    "cannot approve a delegate",
                    "cannot hand over the ownership",
                    "cannot hand over the close authority",
                    "cannot change the mint or freeze authority",
                    "cannot change the extension authorities",
                    "cannot leave a delegate on new token account",
                    "cannot leave a close authority other than its owner on new token account",
                    "cannot leave a mint or freeze authority it does not hold on new mint",
                    "cannot leave extension authorities on new mint");

    /** The text to show for a lasting grant refused by a default-scope window. */
    public static final String GRANT_REFUSED_TEXT =
            "This action needs your own signature (or a window that allows the token program).";

    /**
     * Map a refused window-signed Solana transaction to user text. Returns
     * {@link #GRANT_REFUSED_TEXT} for a lasting token grant the window may not make,
     * otherwise {@code null}. Accepts a String, a
     * {@link io.github.qorechain.tx.TxError.QoreTxException}, a
     * {@link io.github.qorechain.tx.Broadcaster.Result} or any {@link Throwable}.
     */
    public static String classifyRefusal(Object err) {
        String text = errorText(err).toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return null;
        }
        if (text.contains("the grant would outlive the window")) {
            return GRANT_REFUSED_TEXT;
        }
        for (String r : GRANT_REFUSALS) {
            if (text.contains(r)) {
                return GRANT_REFUSED_TEXT;
            }
        }
        return null;
    }

    private static String errorText(Object err) {
        if (err instanceof String s) {
            return s;
        }
        if (err instanceof io.github.qorechain.tx.TxError.QoreTxException e && e.rawLog != null) {
            return e.rawLog;
        }
        if (err instanceof io.github.qorechain.tx.Broadcaster.Result r) {
            return r.rawLog == null ? "" : r.rawLog;
        }
        if (err instanceof Throwable t) {
            return t.getMessage() == null ? "" : t.getMessage();
        }
        return "";
    }

    // ---- reads ----

    /** Read an account's SVM window ({@code found=false} when there is none). */
    public static SvmWindowStatus fetchWindow(RestClient rest, String address) {
        return rest.svmWindow(address);
    }

    /** Read the SVM window bound to a Solana key ({@code found=false} when there is none). */
    public static SvmWindowStatus fetchWindowByKey(RestClient rest, byte[] svmPubkey) {
        return rest.svmWindowByKey(svmPubkeyBase58(svmPubkey));
    }

    /**
     * The SVM flat fee in uqor, {@code max(1, compute_budget_max / 1000)}, read from
     * {@code /qorechain/svm/v1/params}. Size {@code onBehalfMaxValue} with it.
     */
    public static BigInteger fetchFlatFee(RestClient rest) {
        return flatFee(rest.get(SVM_PARAMS_PATH));
    }

    /** {@link #fetchFlatFee} from a fetched params body. */
    public static BigInteger flatFee(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("svm params query returned no JSON object");
        }
        JsonNode params = body.has("params") && body.get("params").isObject() ? body.get("params") : body;
        BigInteger cbm = big(params, "compute_budget_max", "computeBudgetMax", "svm params");
        BigInteger fee = cbm.divide(BigInteger.valueOf(1000));
        return fee.compareTo(BigInteger.ONE) < 0 ? BigInteger.ONE : fee;
    }

    // ---- shared ----

    static void requireCanonicalSender(String addr, String what) {
        if (addr == null
                || addr.isEmpty()
                || !addr.equals(addr.toLowerCase(Locale.ROOT))
                || !Address.isValidBech32(addr)) {
            throw new IllegalArgumentException(what + " must be a canonical (lower-case) bech32 address");
        }
    }

    static JsonNode field(JsonNode b, String snake, String camel) {
        JsonNode v = b.get(snake);
        if (v == null || v.isNull()) {
            v = b.get(camel);
        }
        return v == null || v.isNull() ? null : v;
    }

    static String text(JsonNode b, String snake, String camel, String fallback) {
        JsonNode v = field(b, snake, camel);
        return v == null ? fallback : v.asText();
    }

    static boolean bool(JsonNode b, String snake, String camel) {
        JsonNode v = field(b, snake, camel);
        if (v == null) {
            return false;
        }
        return v.isBoolean() ? v.booleanValue() : "true".equals(v.asText().trim());
    }

    static BigInteger big(JsonNode b, String snake, String camel, String what) {
        JsonNode v = field(b, snake, camel);
        if (v == null) {
            return BigInteger.ZERO;
        }
        String s = v.asText().trim();
        if (s.isEmpty()) {
            return BigInteger.ZERO;
        }
        try {
            return new BigInteger(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(what + ": field " + snake + " is not an integer: \"" + s + "\"");
        }
    }
}
