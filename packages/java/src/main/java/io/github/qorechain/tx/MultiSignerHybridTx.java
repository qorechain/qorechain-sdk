package io.github.qorechain.tx;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.github.qorechain.accounts.Secp256k1;
import io.github.qorechain.messages.Messages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.pqc.KeyIntegrity;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcAlgorithm;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.query.RestClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * Several hybrid signers in one transaction.
 *
 * <p><b>Chain v3.3.0:</b> a transaction carries at most one post-quantum hybrid signature
 * extension. A transaction whose signers hold two or more DIFFERENT post-quantum keys cannot
 * execute, so {@link #build}, {@link #signBytes} and {@link #attachSignatures} refuse it with
 * {@link PqcSingleHybridExtensionException} (kind {@link
 * TxError#PQC_SINGLE_HYBRID_EXTENSION}) before anything is signed. Send one transaction per
 * post-quantum signer, or use a post-quantum multisig account for joint control. Signers that
 * share one key (and keyless signers on a network in the optional mode) still build as below.
 *
 * <p>The rule the builders follow for the one extension (the multi-key form described next
 * was accepted only below v3.3.0):
 *
 * <p>A network with the multi-signer support switched on (protocol feature
 * {@link #PQC_HYBRID_MULTI_SIGNER_FEATURE}) accepts a transaction whose signers hold
 * DIFFERENT registered ML-DSA-87 keys. Such a transaction carries one {@code
 * PQCHybridSignature} extension per distinct key:
 *
 * <ul>
 *   <li>the extensions follow the order in which each key is first seen among the signers
 *       (the transaction's signer order: the messages' signers, deduplicated);
 *   <li>every extension signs the SAME bytes, the hybrid sign-bytes of the single-signer
 *       path ({@link SignBytes#hybrid}, in the form the network verifies) over the body with
 *       every hybrid extension removed and the full {@code AuthInfo} (all signer infos and
 *       the fee);
 *   <li>with two or more extensions, no extension carries a public key;
 *   <li>signers that share a key share one extension;
 *   <li>each classical SIGN_MODE_DIRECT signature (one per signer, with its own account
 *       number and sequence) covers the final body WITH all the extensions.
 * </ul>
 *
 * <p>With one distinct key the result is exactly today's single-signer hybrid transaction
 * ({@link HybridTx#buildHybridTx}). A signer with no post-quantum key takes no extension; a
 * network in the required hybrid mode refuses it, so the builders refuse such a signer
 * unless {@code allowKeylessSigners} is set for a network in the optional mode.
 *
 * <p>All keys local: {@link #build}. Distributed signing: {@link #signBytes} gives the bytes
 * to sign and the ordered distinct keys, each holder signs with {@link Pqc#pqcSign}, {@link
 * #attachSignatures} checks the signatures and returns the final body, then every signer
 * signs it with {@link #signDirect}.
 *
 * <p>Before signing, {@link #build} compares each signer's key with the key the network has
 * registered for it whenever {@link Options#restUrl} is set (opt out with {@link
 * Options#checkRegisteredKeys} {@code = false}). The distributed flow runs the same check with
 * {@link #checkRegisteredKeys}.
 */
public final class MultiSignerHybridTx {

    private MultiSignerHybridTx() {}

    /** The protocol feature switch a network needs for several post-quantum keys. */
    public static final String PQC_HYBRID_MULTI_SIGNER_FEATURE = "pqc-hybrid-multi-signer";

    private static final String SECP256K1_PUBKEY_TYPE_URL = "/cosmos.crypto.secp256k1.PubKey";

    /** A multi-signer hybrid transaction the network would refuse. */
    public static class MultiSignerHybridException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        public MultiSignerHybridException(String message) {
            super(message);
        }
    }

    /**
     * Two or more DIFFERENT post-quantum keys among a transaction's signers (kind {@link
     * TxError#PQC_SINGLE_HYBRID_EXTENSION}). From chain v3.3.0 a transaction carries at most
     * one hybrid signature extension, so such a transaction cannot execute: send one
     * transaction per post-quantum signer, or use a post-quantum multisig account for joint
     * control. Nothing was signed.
     */
    public static final class PqcSingleHybridExtensionException extends MultiSignerHybridException {
        private static final long serialVersionUID = 1L;

        /** {@link TxError#PQC_SINGLE_HYBRID_EXTENSION}. */
        public final String kind = TxError.PQC_SINGLE_HYBRID_EXTENSION;
        /** How many distinct post-quantum keys the signers hold. */
        public final int distinctKeys;

        public PqcSingleHybridExtensionException(int distinctKeys) {
            super(TxError.PQC_SINGLE_HYBRID_EXTENSION_MESSAGE);
            this.distinctKeys = distinctKeys;
        }
    }

    /** Refuse two or more distinct keys (null entries are keyless signers). */
    private static void requireOneDistinctKey(List<byte[]> keys) {
        List<byte[]> seen = new ArrayList<>();
        for (byte[] k : keys) {
            if (k != null && indexOf(seen, k) < 0) {
                seen.add(k);
            }
        }
        if (seen.size() > 1) {
            throw new PqcSingleHybridExtensionException(seen.size());
        }
    }

    /** One signer with local keys. {@code pqcKeypair} is null for a keyless signer. */
    public static final class Signer {
        /** The signer's {@code qor1...} address; needed for the registered key check. */
        public String address;
        public byte[] secp256k1PrivateKey;
        public byte[] secp256k1PublicKey; // 33-byte compressed
        public long accountNumber;
        public long sequence;
        public PqcKeypair pqcKeypair;

        public Signer() {}

        public Signer(
                byte[] secp256k1PrivateKey,
                byte[] secp256k1PublicKey,
                long accountNumber,
                long sequence,
                PqcKeypair pqcKeypair) {
            this.secp256k1PrivateKey = secp256k1PrivateKey;
            this.secp256k1PublicKey = secp256k1PublicKey;
            this.accountNumber = accountNumber;
            this.sequence = sequence;
            this.pqcKeypair = pqcKeypair;
        }

        public Signer(
                String address,
                byte[] secp256k1PrivateKey,
                byte[] secp256k1PublicKey,
                long accountNumber,
                long sequence,
                PqcKeypair pqcKeypair) {
            this(secp256k1PrivateKey, secp256k1PublicKey, accountNumber, sequence, pqcKeypair);
            this.address = address;
        }
    }

    /** Options for {@link #build}. */
    public static final class Options {
        /** The signers, in the transaction's signer order. */
        public List<Signer> signers;
        public List<TypedMessage> messages;
        public StdFee fee;
        public String memo = "";
        public String chainId;
        public long timeoutHeight = 0L;
        /**
         * See {@link HybridTx.Options#signBytesVersion}. {@code null} with {@link #restUrl} set
         * asks the network which form it verifies ({@link SignBytesResolver#shared()}), as the
         * TypeScript SDK does; without {@link #restUrl}, a chain whose form depends on an
         * upgrade is refused with a {@link MultiSignerHybridException}.
         */
        public SignBytes.Version signBytesVersion;
        /** Accept a signer with no post-quantum key (a network in the optional mode only). */
        public boolean allowKeylessSigners = false;
        /**
         * The network's REST base URL. When set, each signer's key is compared with the key
         * registered for its {@link Signer#address} before signing ({@link
         * #checkRegisteredKeys}).
         */
        public String restUrl;
        /**
         * Whether to run the registered key check; {@code null} (the default) runs it when
         * {@link #restUrl} is set, {@code false} skips it.
         */
        public Boolean checkRegisteredKeys;
    }

    /** One signer of {@link #checkRegisteredKeys}. */
    public static final class RegisteredKey {
        /** The signer's {@code qor1...} address. */
        public final String address;
        /** The ML-DSA-87 public key the signer will sign with, null for none. */
        public final byte[] pqcPublicKey;

        public RegisteredKey(String address, byte[] pqcPublicKey) {
            this.address = address;
            this.pqcPublicKey = pqcPublicKey;
        }
    }

    /**
     * The key registered for {@code address}, null when it has none. An answer that cannot be
     * read is retried once, then thrown; it is never read as "no key".
     */
    private static byte[] fetchRegisteredKey(RestClient rest, String address) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JsonNode body = rest.getPqcAccount(address);
                JsonNode found = body == null ? null : body.get("found");
                if (found == null || !found.isBoolean()) {
                    throw new IllegalStateException("no \"found\" field in the answer");
                }
                if (!found.asBoolean()) {
                    return null;
                }
                JsonNode account = body.get("account");
                JsonNode key = account == null ? null : account.get("public_key");
                if (key == null || !key.isTextual() || key.asText().isEmpty()) {
                    throw new IllegalStateException("the answer carries no public key");
                }
                return Base64.getDecoder().decode(key.asText());
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new IllegalStateException(
                "cannot read the registered post-quantum key of " + address + ": " + last.getMessage(),
                last);
    }

    /**
     * Compare each signer's post-quantum key with the key the network has registered for its
     * address ({@code GET {restUrl}/qorechain/pqc/v1/account/{address}}). Run it before
     * signing: the network refuses a transaction whose hybrid signatures do not come from the
     * registered keys.
     *
     * @throws MultiSignerHybridException naming the signer's address, when its key differs
     *     from the registered one, when it supplies a key but has none registered, or when it
     *     supplies no key but has one registered
     * @throws IllegalStateException when a registration cannot be read
     */
    public static void checkRegisteredKeys(String restUrl, List<RegisteredKey> signers) {
        RestClient rest = new RestClient(restUrl.replaceAll("/+$", ""));
        for (RegisteredKey s : signers) {
            if (s.address == null || s.address.isEmpty()) {
                throw new MultiSignerHybridException(
                        "the registered key check needs each signer's address");
            }
            byte[] registered = fetchRegisteredKey(rest, s.address);
            byte[] supplied =
                    s.pqcPublicKey == null || s.pqcPublicKey.length == 0 ? null : s.pqcPublicKey;
            if (supplied != null && registered == null) {
                throw new MultiSignerHybridException(
                        "signer "
                                + s.address
                                + " has no registered post-quantum key: register it first, or"
                                + " sign without one");
            }
            if (supplied == null && registered != null) {
                throw new MultiSignerHybridException(
                        "signer "
                                + s.address
                                + " has a registered post-quantum key but none was supplied: the"
                                + " network expects its signature");
            }
            if (supplied != null && !Arrays.equals(supplied, registered)) {
                throw new MultiSignerHybridException(
                        "signer "
                                + s.address
                                + "'s post-quantum key differs from the key registered on the"
                                + " network");
            }
        }
    }

    /** What every key holder signs, from {@link #signBytes}. */
    public static final class SignRequest {
        /** The hybrid sign-bytes every post-quantum key signs (the same for all). */
        public final byte[] signBytes;
        public final SignBytes.Version signBytesVersion;
        /** The body with every hybrid extension removed (B0). */
        public final byte[] bodyWithoutPqcExt;
        public final byte[] authInfoBytes;
        /** The distinct public keys in first-seen signer order: one signature per key, in order. */
        public final List<byte[]> pqcPublicKeys;
        /** For each signer, the index of its key in {@link #pqcPublicKeys}, null if keyless. */
        public final List<Integer> signerKeyIndex;

        SignRequest(
                byte[] signBytes,
                SignBytes.Version signBytesVersion,
                byte[] bodyWithoutPqcExt,
                byte[] authInfoBytes,
                List<byte[]> pqcPublicKeys,
                List<Integer> signerKeyIndex) {
            this.signBytes = signBytes;
            this.signBytesVersion = signBytesVersion;
            this.bodyWithoutPqcExt = bodyWithoutPqcExt;
            this.authInfoBytes = authInfoBytes;
            this.pqcPublicKeys = Collections.unmodifiableList(pqcPublicKeys);
            this.signerKeyIndex = Collections.unmodifiableList(signerKeyIndex);
        }
    }

    /** A signed multi-signer hybrid transaction and the bytes behind it. */
    public static final class Built {
        public final cosmos.tx.v1beta1.TxOuterClass.TxRaw txRaw;
        /** Encoded {@code TxRaw}, ready to broadcast. */
        public final byte[] txRawBytes;
        /** The final body bytes (with every hybrid extension). */
        public final byte[] bodyBytes;
        public final byte[] authInfoBytes;
        /** The bytes every post-quantum signature covers. */
        public final byte[] pqcSignedMessage;
        /** One ML-DSA-87 signature per distinct key, in extension order. */
        public final List<byte[]> pqcSignatures;
        /** The distinct post-quantum public keys, in extension order. */
        public final List<byte[]> pqcPublicKeys;
        public final SignBytes.Version signBytesVersion;

        Built(
                cosmos.tx.v1beta1.TxOuterClass.TxRaw txRaw,
                byte[] bodyBytes,
                byte[] authInfoBytes,
                SignRequest request,
                List<byte[]> pqcSignatures) {
            this.txRaw = txRaw;
            this.txRawBytes = txRaw.toByteArray();
            this.bodyBytes = bodyBytes;
            this.authInfoBytes = authInfoBytes;
            this.pqcSignedMessage = request.signBytes;
            this.pqcSignatures = Collections.unmodifiableList(pqcSignatures);
            this.pqcPublicKeys = request.pqcPublicKeys;
            this.signBytesVersion = request.signBytesVersion;
        }
    }

    /** One signer's classical half of the {@code AuthInfo}. */
    public static final class SignerKey {
        public final byte[] secp256k1PublicKey;
        public final long sequence;

        public SignerKey(byte[] secp256k1PublicKey, long sequence) {
            this.secp256k1PublicKey = secp256k1PublicKey;
            this.sequence = sequence;
        }
    }

    /** The {@code AuthInfo} bytes for several SIGN_MODE_DIRECT signers, in signer order. */
    public static byte[] authInfo(List<SignerKey> signers, StdFee fee) {
        if (signers == null || signers.isEmpty()) {
            throw new MultiSignerHybridException("a transaction needs at least one signer");
        }
        cosmos.tx.v1beta1.TxOuterClass.AuthInfo.Builder auth =
                cosmos.tx.v1beta1.TxOuterClass.AuthInfo.newBuilder();
        for (int i = 0; i < signers.size(); i++) {
            SignerKey s = signers.get(i);
            for (int j = 0; j < i; j++) {
                if (Arrays.equals(signers.get(j).secp256k1PublicKey, s.secp256k1PublicKey)) {
                    throw new MultiSignerHybridException(
                            "the same classical key appears twice; list each signer once, in"
                                    + " signer order");
                }
            }
            Any pubkey =
                    Any.newBuilder()
                            .setTypeUrl(SECP256K1_PUBKEY_TYPE_URL)
                            .setValue(
                                    cosmos.crypto.secp256k1.Keys.PubKey.newBuilder()
                                            .setKey(ByteString.copyFrom(s.secp256k1PublicKey))
                                            .build()
                                            .toByteString())
                            .build();
            auth.addSignerInfos(
                    cosmos.tx.v1beta1.TxOuterClass.SignerInfo.newBuilder()
                            .setPublicKey(pubkey)
                            .setModeInfo(
                                    cosmos.tx.v1beta1.TxOuterClass.ModeInfo.newBuilder()
                                            .setSingle(
                                                    cosmos.tx.v1beta1.TxOuterClass.ModeInfo.Single
                                                            .newBuilder()
                                                            .setMode(
                                                                    cosmos.tx.signing.v1beta1
                                                                            .Signing.SignMode
                                                                            .SIGN_MODE_DIRECT)))
                            .setSequence(s.sequence));
        }
        cosmos.tx.v1beta1.TxOuterClass.Fee.Builder f =
                cosmos.tx.v1beta1.TxOuterClass.Fee.newBuilder()
                        .setGasLimit(GasLimits.checkCosmosTxGas(fee.gas));
        for (StdFee.Coin c : fee.amount) {
            f.addAmount(
                    cosmos.base.v1beta1.CoinOuterClass.Coin.newBuilder()
                            .setDenom(c.denom)
                            .setAmount(c.amount)
                            .build());
        }
        if (fee.payer != null && !fee.payer.isEmpty()) {
            f.setPayer(fee.payer);
        }
        if (fee.granter != null && !fee.granter.isEmpty()) {
            f.setGranter(fee.granter);
        }
        return auth.setFee(f).build().toByteArray();
    }

    private static cosmos.tx.v1beta1.TxOuterClass.TxBody parseBody(byte[] bodyBytes) {
        try {
            return cosmos.tx.v1beta1.TxOuterClass.TxBody.parseFrom(bodyBytes);
        } catch (InvalidProtocolBufferException e) {
            throw new MultiSignerHybridException(
                    "cannot decode the transaction body: " + e.getMessage());
        }
    }

    private static int indexOf(List<byte[]> keys, byte[] key) {
        for (int i = 0; i < keys.size(); i++) {
            if (Arrays.equals(keys.get(i), key)) {
                return i;
            }
        }
        return -1;
    }

    private static void checkPqcPublicKey(byte[] key, int signer) {
        if (key.length != Pqc.ML_DSA_87_PUBLIC_KEY_LENGTH) {
            throw new MultiSignerHybridException(
                    "signer "
                            + signer
                            + ": an ML-DSA-87 public key is "
                            + Pqc.ML_DSA_87_PUBLIC_KEY_LENGTH
                            + " bytes, got "
                            + key.length);
        }
        if (KeyIntegrity.isDegeneratePublicKey(key)) {
            throw new MultiSignerHybridException(
                    "signer "
                            + signer
                            + ": the key's t1 part is all zero, so anyone can forge its"
                            + " signatures");
        }
    }

    /**
     * Step one of distributed signing: the bytes every post-quantum key signs and the
     * ordered distinct keys.
     *
     * @param bodyBytes the unsigned body (any hybrid extension in it is ignored, as the
     *     network does)
     * @param authInfoBytes the full {@code AuthInfo} (see {@link #authInfo})
     * @param signerPqcPublicKeys each signer's registered ML-DSA-87 key in signer order
     *     (null for a keyless signer, refused unless {@code allowKeylessSigners})
     */
    public static SignRequest signBytes(
            byte[] bodyBytes,
            byte[] authInfoBytes,
            String chainId,
            List<byte[]> signerPqcPublicKeys,
            SignBytes.Version signBytesVersion,
            boolean allowKeylessSigners) {
        if (signerPqcPublicKeys == null || signerPqcPublicKeys.isEmpty()) {
            throw new MultiSignerHybridException("a transaction needs at least one signer");
        }
        SignBytes.Version version;
        try {
            version = SignBytes.requireVersion(chainId, signBytesVersion);
        } catch (IllegalStateException e) {
            throw new MultiSignerHybridException(e.getMessage());
        }
        List<byte[]> keys = new ArrayList<>();
        List<Integer> index = new ArrayList<>();
        for (int i = 0; i < signerPqcPublicKeys.size(); i++) {
            byte[] key = signerPqcPublicKeys.get(i);
            if (key == null) {
                if (!allowKeylessSigners) {
                    throw new MultiSignerHybridException(
                            "signer "
                                    + i
                                    + " has no post-quantum key; a network in the required"
                                    + " hybrid mode refuses the transaction. Register its key"
                                    + " first, or set allowKeylessSigners for a network in the"
                                    + " optional mode");
                }
                index.add(null);
                continue;
            }
            int j = indexOf(keys, key);
            if (j < 0) {
                checkPqcPublicKey(key, i);
                keys.add(key.clone());
                j = keys.size() - 1;
            }
            index.add(j);
        }
        if (keys.isEmpty()) {
            throw new MultiSignerHybridException(
                    "no signer holds a post-quantum key; build a classical transaction instead");
        }
        if (keys.size() > 1) {
            throw new PqcSingleHybridExtensionException(keys.size());
        }
        cosmos.tx.v1beta1.TxOuterClass.TxBody.Builder body = parseBody(bodyBytes).toBuilder();
        List<Any> keep = new ArrayList<>();
        for (Any o : body.getExtensionOptionsList()) {
            if (!Pqc.HYBRID_SIG_TYPE_URL.equals(o.getTypeUrl())) {
                keep.add(o);
            }
        }
        byte[] b0 = body.clearExtensionOptions().addAllExtensionOptions(keep).build().toByteArray();
        return new SignRequest(
                SignBytes.hybrid(version, chainId, b0, authInfoBytes),
                version,
                b0,
                authInfoBytes.clone(),
                keys,
                index);
    }

    /**
     * Step two of distributed signing: checks one signature per key of {@link
     * SignRequest#pqcPublicKeys}, in that order (each must verify against its key over
     * {@link SignRequest#signBytes}), and returns the final body with one extension per key
     * and no public key in any. Every signer then signs that body ({@link #signDirect}).
     *
     * @throws MultiSignerHybridException on a missing or extra signature, or one that does
     *     not verify (which also catches a swapped order or the same signature twice)
     */
    public static byte[] attachSignatures(SignRequest request, List<byte[]> signatures) {
        List<byte[]> keys = request.pqcPublicKeys;
        if (keys.size() > 1) {
            throw new PqcSingleHybridExtensionException(keys.size());
        }
        if (signatures == null || signatures.size() != keys.size()) {
            throw new MultiSignerHybridException(
                    "expected "
                            + keys.size()
                            + " post-quantum signature(s), one per distinct key in first-seen"
                            + " signer order, got "
                            + (signatures == null ? 0 : signatures.size()));
        }
        cosmos.tx.v1beta1.TxOuterClass.TxBody.Builder body =
                parseBody(request.bodyWithoutPqcExt).toBuilder();
        for (int i = 0; i < keys.size(); i++) {
            byte[] sig = signatures.get(i);
            if (sig == null || !Pqc.pqcVerify(keys.get(i), request.signBytes, sig)) {
                throw new MultiSignerHybridException(
                        "post-quantum signature "
                                + i
                                + " does not verify against key "
                                + i
                                + " over the transaction's hybrid sign-bytes (wrong key, wrong"
                                + " order, or other bytes)");
            }
            body.addExtensionOptions(
                    HybridTx.encodeHybridExtension(
                            Pqc.buildHybridSignatureExtension(
                                    PqcAlgorithm.ALGORITHM_DILITHIUM5, sig, null)));
        }
        return body.build().toByteArray();
    }

    /** One signer's classical SIGN_MODE_DIRECT signature (64 bytes) over the final body. */
    public static byte[] signDirect(
            byte[] secp256k1PrivateKey,
            byte[] bodyBytes,
            byte[] authInfoBytes,
            String chainId,
            long accountNumber) {
        byte[] doc =
                cosmos.tx.v1beta1.TxOuterClass.SignDoc.newBuilder()
                        .setBodyBytes(ByteString.copyFrom(bodyBytes))
                        .setAuthInfoBytes(ByteString.copyFrom(authInfoBytes))
                        .setChainId(chainId)
                        .setAccountNumber(accountNumber)
                        .build()
                        .toByteArray();
        return Secp256k1.signCosmos(secp256k1PrivateKey, doc);
    }

    /**
     * Build and sign a hybrid transaction for several local signers, in signer order. With
     * one distinct post-quantum key the result is byte for byte what {@link
     * HybridTx#buildHybridTx} builds. Two or more distinct keys need a network with {@link
     * #PQC_HYBRID_MULTI_SIGNER_FEATURE} switched on.
     *
     * <p>With {@link Options#restUrl} set, each signer's key is first compared with its
     * registered key ({@link #checkRegisteredKeys}) unless {@link Options#checkRegisteredKeys}
     * is {@code false}.
     */
    public static Built build(Options opts) {
        if (opts.messages == null || opts.messages.isEmpty()) {
            throw new MultiSignerHybridException("a transaction needs at least one message");
        }
        if (opts.signers == null || opts.signers.isEmpty()) {
            throw new MultiSignerHybridException("a transaction needs at least one signer");
        }
        io.github.qorechain.pqc.SvmWindow.assertNoSvmWritesOnDisabledChain(
                opts.chainId, opts.messages);
        cosmos.tx.v1beta1.TxOuterClass.TxBody.Builder body =
                cosmos.tx.v1beta1.TxOuterClass.TxBody.newBuilder().setMemo(opts.memo);
        if (opts.timeoutHeight != 0L) {
            body.setTimeoutHeight(opts.timeoutHeight);
        }
        for (TypedMessage m : opts.messages) {
            body.addMessages(Messages.pack(m));
        }
        List<SignerKey> classical = new ArrayList<>();
        List<byte[]> pqcKeys = new ArrayList<>();
        for (Signer s : opts.signers) {
            classical.add(new SignerKey(s.secp256k1PublicKey, s.sequence));
            pqcKeys.add(s.pqcKeypair == null ? null : s.pqcKeypair.publicKey);
        }
        // Refused before any network read: the transaction could not execute.
        requireOneDistinctKey(pqcKeys);
        byte[] authInfoBytes = authInfo(classical, opts.fee);
        boolean check =
                opts.checkRegisteredKeys == null ? opts.restUrl != null : opts.checkRegisteredKeys;
        if (check) {
            if (opts.restUrl == null) {
                throw new MultiSignerHybridException(
                        "checkRegisteredKeys needs restUrl, the network's REST URL");
            }
            List<RegisteredKey> keys = new ArrayList<>();
            for (Signer s : opts.signers) {
                keys.add(
                        new RegisteredKey(
                                s.address, s.pqcKeypair == null ? null : s.pqcKeypair.publicKey));
            }
            checkRegisteredKeys(opts.restUrl, keys);
        }
        SignBytes.Version version = opts.signBytesVersion;
        if (version == null
                && opts.restUrl != null
                && !opts.restUrl.isBlank()
                && SignBytes.isLegacyChain(opts.chainId)) {
            // No explicit form: ask the network which one it verifies, as the TypeScript SDK
            // does (cached by the shared resolver).
            try {
                version = SignBytesResolver.shared().resolve(SignBytes.Mode.AUTO, opts.chainId, opts.restUrl);
            } catch (RuntimeException e) {
                throw new MultiSignerHybridException(
                        "cannot decide the hybrid sign-bytes version: " + e.getMessage());
            }
        }
        SignRequest request =
                signBytes(
                        body.build().toByteArray(),
                        authInfoBytes,
                        opts.chainId,
                        pqcKeys,
                        version,
                        opts.allowKeylessSigners);
        List<byte[]> pqcSignatures = new ArrayList<>();
        for (byte[] key : request.pqcPublicKeys) {
            for (Signer s : opts.signers) {
                if (s.pqcKeypair != null && Arrays.equals(s.pqcKeypair.publicKey, key)) {
                    pqcSignatures.add(Pqc.pqcSign(s.pqcKeypair.secretKey, request.signBytes));
                    break;
                }
            }
        }
        byte[] finalBody = attachSignatures(request, pqcSignatures);
        cosmos.tx.v1beta1.TxOuterClass.TxRaw.Builder raw =
                cosmos.tx.v1beta1.TxOuterClass.TxRaw.newBuilder()
                        .setBodyBytes(ByteString.copyFrom(finalBody))
                        .setAuthInfoBytes(ByteString.copyFrom(authInfoBytes));
        for (Signer s : opts.signers) {
            raw.addSignatures(
                    ByteString.copyFrom(
                            signDirect(
                                    s.secp256k1PrivateKey,
                                    finalBody,
                                    authInfoBytes,
                                    opts.chainId,
                                    s.accountNumber)));
        }
        return new Built(raw.build(), finalBody, authInfoBytes, request, pqcSignatures);
    }
}
