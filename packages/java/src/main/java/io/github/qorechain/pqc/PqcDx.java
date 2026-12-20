package io.github.qorechain.pqc;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.ByteString;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.query.ProtocolFeatures;
import io.github.qorechain.query.QorClient;
import io.github.qorechain.tx.AutoGas;
import io.github.qorechain.tx.Broadcaster;
import io.github.qorechain.tx.GasLimits;
import io.github.qorechain.tx.GasPrice;
import io.github.qorechain.tx.HybridTx;
import io.github.qorechain.tx.NativeTx;
import io.github.qorechain.tx.SignBytes;
import io.github.qorechain.tx.SignBytesResolver;
import io.github.qorechain.tx.StdFee;
import io.github.qorechain.tx.TxError;
import io.github.qorechain.tx.TxTracker;
import io.github.qorechain.utils.Hashing;
import io.github.qorechain.utils.Hex;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-level helpers for PQC (ML-DSA-87) key registration and hybrid signing.
 *
 * <p>QoreChain treats post-quantum cryptography (PQC) as a first-class signature
 * scheme: an account registers an ML-DSA-87 (Dilithium-5) key on-chain
 * ({@code MsgRegisterPQCKeyV2}), after which its transactions can carry a hybrid
 * (classical secp256k1 + ML-DSA-87) signature that the ante handler verifies in
 * full. The low-level primitives already exist - {@link Pqc#generatePqcKeypair()},
 * {@link HybridTx#buildHybridTx}, the {@code QorechainMessages.pqc.registerPqcKey}
 * composer, and the {@code qor_getPQCKeyStatus} read. This class wraps them into a
 * tiny, idempotent surface: one call registers the signer's ML-DSA-87 key, and
 * native-lane transactions are then <b>hybrid-signed by default</b>.
 *
 * <p>The headline calls:
 * <ul>
 *   <li>{@link #isPqcRegistered} / {@link #getPqcStatus} - read whether an address
 *       has a registered PQC key (via {@code qor_getPQCKeyStatus}).
 *   <li>{@link #ensurePqcRegistered} - register the signer's Dilithium key if (and
 *       only if) it is not already registered. Idempotent: safe to call on every
 *       app start. Throws {@link PqcKeyMismatchException} when the account holds a
 *       different key.
 *   <li>{@link #migrateToHybrid} - ensure registration, then hand back a hybrid
 *       send path wired to {@link HybridTx#buildHybridTx} and the broadcaster.
 *   <li>{@link #migratePqcKey} - rotate an account's PQC key ({@code MsgMigratePQCKey}).
 * </ul>
 *
 * <p>Reads take a {@link QorClient} directly; writes take a {@link Signer},
 * {@link Broadcaster}, and (for the idempotency pre-flight) an optional
 * {@link QorClient}. The {@link Signer} mirrors the one used by the cross-VM
 * client from the parallel round.
 *
 * <p><b>Precompile alternative:</b> the same status is readable on the EVM side via
 * the {@code pqcKeyStatus(address) returns (bool registered, uint8 algorithmId,
 * bytes pubkey)} precompile at {@link #PQC_KEY_STATUS_PRECOMPILE_ADDRESS} (exposed
 * by {@code io.github.qorechain.evm.EvmPrecompiles}). The helpers below prefer the
 * {@code qor_getPQCKeyStatus} JSON-RPC method; the precompile is the documented
 * alternative for callers already on the EVM side.
 */
public final class PqcDx {

    private PqcDx() {}

    /** EVM precompile address for the {@code pqcKeyStatus} read (documented alternative). */
    public static final String PQC_KEY_STATUS_PRECOMPILE_ADDRESS =
            "0x0000000000000000000000000000000000000A02";

    /** Default key-type tag forwarded to {@code MsgRegisterPQCKeyV2}. */
    public static final String DEFAULT_KEY_TYPE = "hybrid";

    /** Normalized PQC registration status for an address. */
    public static final class PqcStatus {
        /** Whether the address has a registered PQC key. */
        public final boolean registered;
        /**
         * The registered algorithm id, when known ({@link PqcAlgorithm#ALGORITHM_DILITHIUM5}),
         * or {@link PqcAlgorithm#ALGORITHM_UNSPECIFIED} when the chain did not report one.
         */
        public final int algorithmId;
        /** The registered PQC public key, when the chain returns it; otherwise {@code null}. */
        public final byte[] pubkey;
        /**
         * Whether the key was proven by a proof of possession (chain v3.2.4): a
         * registration carrying a valid proof, or a rotation or migration.
         * {@code FALSE} for a key registered without one; {@code null} on nodes
         * below v3.2.4.
         */
        public final Boolean possessionProven;

        public PqcStatus(boolean registered, int algorithmId, byte[] pubkey) {
            this(registered, algorithmId, pubkey, null);
        }

        public PqcStatus(boolean registered, int algorithmId, byte[] pubkey, Boolean possessionProven) {
            this.registered = registered;
            this.algorithmId = algorithmId;
            this.pubkey = pubkey;
            this.possessionProven = possessionProven;
        }
    }

    /**
     * The signing / broadcasting context shared across writes: secp256k1 keys, the
     * signer's ML-DSA-87 keypair, chain id, account identity, and fee. Mirrors the
     * cross-VM client's {@code Signer} plus the bound PQC keypair.
     */
    public static final class Signer {
        public String sender;
        public byte[] secp256k1PrivateKey;
        public byte[] secp256k1PublicKey;
        /** The signer's ML-DSA-87 (Dilithium-5) keypair (registered + used for hybrid signing). */
        public PqcKeypair pqcKeypair;
        public StdFee fee;
        public String memo = "";
        public String chainId;
        public long accountNumber;
        public long sequence;
        public long timeoutHeight = 0L;
        /**
         * Hybrid sign-bytes form: {@link SignBytes.Mode#AUTO} (default) asks the
         * network via {@link #restUrl}; {@code V1}/{@code V2} force a form with no
         * network call and disable the one-shot retry.
         */
        public SignBytes.Mode signBytesMode = SignBytes.Mode.AUTO;
        /**
         * The network's REST (LCD) endpoint, used by {@link SignBytes.Mode#AUTO} on
         * {@code qorechain-vladi}/{@code qorechain-diana} to read whether one of the
         * {@code SignBytes.SIGN_BYTES_V2_UPGRADES} plans is applied. Not needed for other chain ids or an explicit mode.
         */
        public String restUrl;
        /** The resolver (and its cache) to use; {@code null} = {@link SignBytesResolver#shared()}. */
        public SignBytesResolver signBytesResolver;
        /**
         * How long the ensure helpers wait for a sent transaction to be included, in ms. A
         * transaction CheckTx accepted can still be refused in the block (the fee is charged
         * then), so the helpers read it back by hash before they report success.
         */
        public long waitTimeoutMs = 60_000L;
        /** How often the ensure helpers ask whether the transaction is included, in ms. */
        public long waitPollIntervalMs = 2_000L;
    }

    /** Options for {@link #ensurePqcRegistered}. */
    public static final class EnsureOptions {
        /**
         * The account's classical ECDSA (secp256k1) public key, registered alongside
         * the Dilithium key. When {@code null}, the signer's {@code secp256k1PublicKey}
         * is used; pass an explicit value to override.
         */
        public byte[] ecdsaPubkey;
        /**
         * Key-type tag forwarded to {@code MsgRegisterPQCKeyV2} (default {@link #DEFAULT_KEY_TYPE}).
         * {@code "classical_only"} is refused: it registers no post-quantum key and
         * leaves the account unable to sign (the chain refuses it from v3.2.3).
         */
        public String keyType = DEFAULT_KEY_TYPE;
        /**
         * The key's proof of possession (chain v3.2.3), from
         * {@link KeyIntegrity#signProofOfPossession}. Optional on the chain today and
         * due to become mandatory. A node below v3.2.3 refuses the whole transaction
         * when it is set, so set it only once the network accepts it. When set, it is
         * attached as given and the network is not asked.
         */
        public byte[] proofOfPossession;
        /**
         * Whether {@link #ensurePqcRegistered} signs and attaches a proof of possession
         * when {@link #proofOfPossession} is not set. {@code null} (default) asks the
         * network (see {@link #ensurePqcRegistered}); {@code TRUE} always signs and
         * attaches it; {@code FALSE} never does. Either explicit value skips the network
         * call.
         */
        public Boolean attachProofOfPossession;
        /**
         * A pre-read status to avoid a redundant {@code qor_getPQCKeyStatus} round-trip.
         * When provided and {@code registered}, the registration is skipped.
         */
        public PqcStatus status;
        /**
         * Broadcast the registration without checking first. The chain refuses a
         * second registration AFTER charging the fee, so this is only for a caller
         * that already knows the account has no key.
         */
        public boolean force;
    }

    /** Result of {@link #ensurePqcRegistered}. */
    public static final class EnsureResult {
        /** {@code true} when the key was already registered (no transaction was sent). */
        public final boolean alreadyRegistered;
        /**
         * Whether the registered key was compared with {@code signer.pqcKeypair} and
         * matched. {@code FALSE} only when the account has a key and no answer
         * carried it (a pre-read {@code opts.status} or a {@code qor_*} source
         * without the key, and no {@code signer.restUrl} to read it from): the key
         * could not be checked, so do not assume it is the signer's. {@code null}
         * when a registration was sent.
         */
        public final Boolean keyVerified;
        /** The registration transaction hash, when a registration was broadcast; else {@code null}. */
        public final String txHash;
        /** The raw broadcast result, when a registration was broadcast; else {@code null}. */
        public final Broadcaster.Result result;

        public EnsureResult(boolean alreadyRegistered, String txHash, Broadcaster.Result result) {
            this(alreadyRegistered, null, txHash, result);
        }

        public EnsureResult(
                boolean alreadyRegistered, Boolean keyVerified, String txHash, Broadcaster.Result result) {
            this.alreadyRegistered = alreadyRegistered;
            this.keyVerified = keyVerified;
            this.txHash = txHash;
            this.result = result;
        }
    }

    // ---- Reads ----

    /**
     * Read the PQC registration status of an address via {@code qor_getPQCKeyStatus}.
     *
     * <p>Takes a {@code qor1...} address or a {@code 0x...} EVM address (converted to
     * the matching {@code qor1...} address, same 20 bytes, before the call).
     *
     * <p>The node answers {@code {"found": true, "account": {"public_key":
     * "<base64>", "algorithm_id": 1, "possession_proven": true, ...}}} for a
     * registered key, and {@code {}} (or {@code {"found": false}}) for an address
     * without one. Answers carrying a {@code registered} flag ({@code registered},
     * {@code isRegistered}, {@code is_registered} or {@code has_pqc_key}) are still
     * read. Anything else is unknown and throws, like {@link #fetchPqcStatus}: an
     * answer that is not an object, a {@code found} that is not a boolean,
     * {@code found: true} without a readable key, or an object with none of these
     * fields. It is never read as "not registered".
     *
     * @throws IllegalStateException when the answer cannot be read
     * @throws IllegalArgumentException when a {@code 0x} address is not valid hex
     */
    public static PqcStatus getPqcStatus(QorClient qor, String address) {
        String qorAddress = QorClient.toQorAddress(address);
        JsonNode raw = qor.getPqcKeyStatus(qorAddress);
        // No answer is not "not registered": reading it that way makes a client
        // re-register a key the chain already has, and pay the fee each time.
        if (raw == null || !raw.isObject()) {
            throw unreadable(qorAddress, "the answer is not an object");
        }
        if (raw.has("found")) {
            JsonNode found = raw.get("found");
            if (!found.isBoolean()) {
                throw unreadable(qorAddress, "\"found\" is not a boolean");
            }
            if (!found.asBoolean()) {
                return new PqcStatus(false, PqcAlgorithm.ALGORITHM_UNSPECIFIED, null);
            }
            JsonNode account = raw.get("account");
            if (account == null || !account.isObject()) {
                throw unreadable(qorAddress, "\"found\" is true but there is no account");
            }
            byte[] pubkey = base64Bytes(account.get("public_key"));
            if (pubkey == null) {
                throw unreadable(qorAddress, "\"found\" is true but there is no readable public_key");
            }
            JsonNode proven = account.get("possession_proven");
            return new PqcStatus(
                    true,
                    asInt(firstOf(account, "algorithm_id", "algorithmId", "algorithm")),
                    pubkey,
                    proven != null && proven.isBoolean() ? proven.asBoolean() : null);
        }
        JsonNode flag = firstOf(raw, "registered", "isRegistered", "is_registered", "has_pqc_key");
        if (flag == null) {
            // The node's answer for an address without a key is an empty object.
            if (raw.isEmpty()) {
                return new PqcStatus(false, PqcAlgorithm.ALGORITHM_UNSPECIFIED, null);
            }
            // A key without a flag is not an answer: only the flag says "registered".
            throw unreadable(qorAddress, "no \"found\" or registration field");
        }
        boolean registered = asBool(flag);
        int algorithmId = asInt(firstOf(raw, "algorithmId", "algorithm_id"));
        byte[] pubkey = asBytes(firstOf(raw, "pubkey", "publicKey", "public_key"));
        return new PqcStatus(registered, algorithmId, pubkey);
    }

    private static IllegalStateException unreadable(String address, String why) {
        return new IllegalStateException(
                "qor_getPQCKeyStatus gave no usable answer for " + address + " (" + why
                        + "); cannot tell whether a PQC key is registered");
    }

    /** A non-empty base64 string (std or URL-safe, padded or not) as bytes; null otherwise. */
    private static byte[] base64Bytes(JsonNode v) {
        if (v == null || !v.isTextual()) {
            return null;
        }
        String s = v.asText().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            byte[] out = java.util.Base64.getDecoder().decode(s.replace('-', '+').replace('_', '/'));
            return out.length == 0 ? null : out;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Positive answers per (restUrl, address), key included: a registered key stays registered. */
    private static final Map<String, PqcStatus> REGISTERED_CACHE = new ConcurrentHashMap<>();

    private static String cacheKey(String restUrl, String address) {
        return restUrl.replaceAll("/+$", "") + "|" + address;
    }

    private static PqcStatus copyOf(PqcStatus s) {
        return new PqcStatus(
                s.registered, s.algorithmId, s.pubkey == null ? null : s.pubkey.clone(), s.possessionProven);
    }

    /**
     * Read the PQC registration status over REST
     * ({@code GET {restUrl}/qorechain/pqc/v1/account/{address}}), the route every
     * public endpoint serves (the {@code qor_*} JSON-RPC namespace is not exposed
     * publicly).
     *
     * <p>The chain answers {@code {"found": false}} for an account without a key.
     * Anything that is not a readable {@code found} - an HTTP error, a missing
     * field, a transport failure - is UNKNOWN: retried once, then thrown. It is
     * never read as "not registered". A positive answer (with the registered key)
     * is cached per (restUrl, address). A {@code 0x...} EVM address is read as the
     * matching {@code qor1...} address (same 20 bytes).
     *
     * @throws IllegalStateException when the status cannot be read
     */
    public static PqcStatus fetchPqcStatus(String restUrl, String address) {
        address = QorClient.toQorAddress(address);
        String base = restUrl.replaceAll("/+$", "");
        String key = cacheKey(restUrl, address);
        PqcStatus cached = REGISTERED_CACHE.get(key);
        if (cached != null) {
            return copyOf(cached);
        }
        RuntimeException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JsonNode body = new io.github.qorechain.query.RestClient(base).getPqcAccount(address);
                JsonNode found = body == null ? null : body.get("found");
                if (found == null || !found.isBoolean()) {
                    throw new IllegalStateException("no \"found\" field in the answer for " + address);
                }
                if (!found.asBoolean()) {
                    return new PqcStatus(false, PqcAlgorithm.ALGORITHM_UNSPECIFIED, null);
                }
                JsonNode account = body.get("account");
                byte[] pubkey =
                        account == null ? null : asBytes(firstOf(account, "public_key", "publicKey"));
                int algorithmId =
                        account == null
                                ? PqcAlgorithm.ALGORITHM_UNSPECIFIED
                                : asInt(firstOf(account, "algorithm_id", "algorithmId", "algorithm"));
                JsonNode proven = account == null ? null : account.get("possession_proven");
                PqcStatus status =
                        new PqcStatus(
                                true,
                                algorithmId,
                                pubkey,
                                proven != null && proven.isBoolean() ? proven.asBoolean() : null);
                REGISTERED_CACHE.put(key, status);
                return copyOf(status);
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new IllegalStateException(
                "cannot tell whether " + address + " has a registered PQC key: " + last.getMessage(), last);
    }

    /** Forget cached registration answers (tests, network switches). */
    public static void clearPqcStatusCache() {
        REGISTERED_CACHE.clear();
    }

    /**
     * The registered public key carried by a {@link PqcStatus}, as bytes (both
     * readers decode the base64 key the REST route and {@code qor_getPQCKeyStatus}
     * send). {@code null} when the status carries no key.
     */
    public static byte[] pqcStatusPublicKey(PqcStatus status) {
        if (status == null || status.pubkey == null || status.pubkey.length == 0) {
            return null;
        }
        return status.pubkey;
    }

    /**
     * Whether the key a {@link PqcStatus} reports registered is {@code publicKey}:
     * {@code TRUE} / {@code FALSE}, or {@code null} when the status carries no key.
     */
    public static Boolean isRegisteredPqcKey(PqcStatus status, byte[] publicKey) {
        if (status == null || !status.registered) {
            return Boolean.FALSE;
        }
        byte[] registered = pqcStatusPublicKey(status);
        if (registered == null) {
            return null;
        }
        return Arrays.equals(registered, publicKey);
    }

    /**
     * Thrown by {@link #ensurePqcRegistered} (and {@link #migrateToHybrid}) when the
     * account already has a PQC key and it is NOT the signer's keypair. Nothing is
     * broadcast: the chain refuses a second registration after charging the fee,
     * and every hybrid transaction signed with the signer's key would be refused.
     * Sign with the keypair that registered the account, or rotate the key
     * ({@code MsgRotatePQCKey}).
     */
    public static final class PqcKeyMismatchException extends RuntimeException {
        /** A short stable identifier, like {@link TxError.QoreTxException#kind}. */
        public final String kind = PQC_KEY_MISMATCH;
        /** The account. */
        public final String address;
        /** The key registered on chain. */
        public final byte[] registeredPublicKey;
        /** The signer's key. */
        public final byte[] publicKey;

        public PqcKeyMismatchException(String address, byte[] registeredPublicKey, byte[] publicKey) {
            super(
                    address + " already has a different PQC key registered (registered "
                            + keyFingerprint(registeredPublicKey) + ", this keypair "
                            + keyFingerprint(publicKey) + "). Nothing was sent. Sign with the keypair"
                            + " that registered the account, or rotate its key with MsgRotatePQCKey."
                            + " If the account was created from a phrase typed with different case or"
                            + " spacing, Authenticator.detectPqcDerivation tells which key is registered"
                            + " and Authenticator.rotatePqcKeyMsgFromRawSpelling builds the rotation.");
            this.address = address;
            this.registeredPublicKey = registeredPublicKey;
            this.publicKey = publicKey;
        }
    }

    /** The {@link PqcKeyMismatchException#kind}. */
    public static final String PQC_KEY_MISMATCH = "pqc_key_mismatch";

    /** First 8 bytes of shake256(key), hex: enough to tell two keys apart in a message. */
    private static String keyFingerprint(byte[] key) {
        return Hex.encode(Hashing.shake256(key, 8));
    }

    /** The chain's refusal of a second registration ({@code pqc} 7). */
    private static boolean isAlreadyRegistered(int code, String codespace, String rawLog) {
        if (rawLog != null && rawLog.toLowerCase(java.util.Locale.ROOT).contains("pqc account already registered")) {
            return true;
        }
        return "pqc".equals(codespace) && code == 7;
    }

    /**
     * Whether {@code address} has a registered PQC key.
     *
     * <p>Thin boolean wrapper over {@link #getPqcStatus} using
     * {@code qor_getPQCKeyStatus} (preferred). The EVM {@code pqcKeyStatus}
     * precompile is the documented alternative.
     */
    public static boolean isPqcRegistered(QorClient qor, String address) {
        return getPqcStatus(qor, address).registered;
    }

    // ---- Writes ----

    /**
     * Build the {@code MsgRegisterPQCKeyV2} {@link TypedMessage} for a signer (no
     * broadcasting). Useful for packing registration into a larger transaction body.
     *
     * <p>Uses {@code /qorechain.pqc.v1.MsgRegisterPQCKeyV2} - the chain's current
     * (classical-exempt bootstrap) registration path - with an explicit
     * {@code algorithm_id} (ML-DSA-87 / Dilithium-5).
     */
    public static TypedMessage buildRegisterPqcKeyMsg(Signer signer, EnsureOptions opts) {
        EnsureOptions o = opts != null ? opts : new EnsureOptions();
        byte[] ecdsaPubkey = o.ecdsaPubkey != null ? o.ecdsaPubkey : signer.secp256k1PublicKey;
        String keyType = o.keyType != null ? o.keyType : DEFAULT_KEY_TYPE;
        // From chain v3.2.2 an ecdsa_pubkey that is not the sender's is refused
        // after the fee is charged; catch it here. Not network-gated: such a key
        // is wrong anywhere.
        ClassicalKey.validateForSender(signer.sender, ecdsaPubkey);
        KeyIntegrity.validateRegisteredKey(keyType, signer.pqcKeypair.publicKey);

        qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2.Builder msg =
                qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2.newBuilder()
                        .setSender(signer.sender == null ? "" : signer.sender)
                        .setPublicKey(
                                ByteString.copyFrom(signer.pqcKeypair.publicKey))
                        .setAlgorithmId(PqcAlgorithm.ALGORITHM_DILITHIUM5)
                        .setEcdsaPubkey(
                                ByteString.copyFrom(ecdsaPubkey == null ? new byte[0] : ecdsaPubkey))
                        .setKeyType(keyType);
        if (o.proofOfPossession != null && o.proofOfPossession.length > 0) {
            // A proof the block would refuse still costs the fee: with the chain id at hand,
            // check it the way the chain will (this sender, this key, the registration
            // bytes), whether the helper signed it or the caller passed it.
            if (signer.chainId == null || signer.chainId.isEmpty()) {
                throw new IllegalArgumentException(
                        "a proof of possession is checked against the chain id before it is sent, and"
                                + " signer.chainId is not set; set it (the chain the proof was signed for)."
                                + " Nothing was sent.");
            }
            KeyIntegrity.assertProofOfPossession(
                    signer.chainId, signer.sender, signer.pqcKeypair.publicKey, o.proofOfPossession);
            msg.setProofOfPossession(ByteString.copyFrom(o.proofOfPossession));
        }
        return QorechainMessages.pqc.registerPqcKeyV2(msg.build());
    }

    /**
     * Register the signer's PQC key if it is not already registered - idempotent.
     *
     * <p>It reads the account's status first ({@code signer.restUrl}, {@code qor} or
     * a pre-read {@code opts.status}). When the account already has a key, this
     * returns {@code EnsureResult{alreadyRegistered=true}} WITHOUT broadcasting,
     * provided the registered key is {@code signer.pqcKeypair}'s. When it is a
     * different key it throws a {@link PqcKeyMismatchException}: the signer's hybrid
     * transactions would all be refused. A status that carries no public key is
     * re-read over {@code signer.restUrl}; when there is no REST URL either, the
     * result says {@code keyVerified = FALSE} instead of claiming the key is the
     * signer's. Otherwise it builds, signs, and broadcasts {@code MsgRegisterPQCKeyV2}
     * with the signer's Dilithium public key plus the supplied (or signer's) ECDSA
     * public key.
     *
     * <p>Proof of possession: an {@code opts.proofOfPossession} is attached as given;
     * {@code opts.attachProofOfPossession} {@code TRUE} / {@code FALSE} signs one or
     * leaves it out, with no network call. Otherwise, with {@code signer.restUrl} set,
     * the network decides ({@link #proofOfPossessionAccepted}): the protocol feature
     * switch {@link KeyIntegrity#POSSESSION_FLAG_FEATURE} first (on: attach, off: do
     * not), the applied {@code v3.2.3} plan only when the node definitively does not
     * serve that switch, and a {@link ProtocolFeatures.FeatureQueryException} when the
     * node could not be asked. Without {@code signer.restUrl} no proof is attached.
     *
     * <p>This is the single call that registers the signer's ML-DSA-87 key: run it
     * once at startup (or before the first hybrid tx) and the account is
     * PQC-registered.
     *
     * @param signer the signing context (keys, chain id, account, fee).
     * @param bc the consensus-RPC broadcaster.
     * @param qor optional {@code qor_*} status source, used only when
     *     {@code signer.restUrl} is not set (public endpoints do not expose
     *     {@code qor_*}). With neither, nor {@code opts.status}, nor
     *     {@code opts.force}, the helper refuses rather than register blind: the
     *     chain charges the fee before refusing a second registration. A refusal
     *     as "already registered" ({@code pqc} 7) counts as already registered.
     * @param opts ECDSA pubkey / key-type / pre-read status (may be {@code null}).
     * @throws PqcKeyMismatchException when the account has a different PQC key.
     */
    public static EnsureResult ensurePqcRegistered(
            Signer signer, Broadcaster bc, QorClient qor, EnsureOptions opts) {
        EnsureOptions o = opts != null ? opts : new EnsureOptions();

        // Pre-flight: skip registration entirely when already registered.
        PqcStatus status = o.status;
        if (status == null && signer.restUrl != null && !signer.restUrl.isEmpty()) {
            status = fetchPqcStatus(signer.restUrl, signer.sender);
        } else if (status == null && qor != null) {
            status = getPqcStatus(qor, signer.sender);
        } else if (status == null && !o.force) {
            throw new IllegalStateException(
                    "ensurePqcRegistered: set signer.restUrl so the helper can check whether the key is"
                            + " already registered; registering blind charges a fee every time the key"
                            + " exists. Set opts.force only when the account is known to have no key.");
        }
        if (status != null && status.registered) {
            // Registered, but by whom? A different key means the signer's hybrid
            // transactions would all be refused; say so now rather than "done".
            Boolean match = isRegisteredPqcKey(status, signer.pqcKeypair.publicKey);
            if (Boolean.FALSE.equals(match)) {
                throwIfStillMismatched(signer, o, status);
                match = Boolean.TRUE;
            } else if (match == null && hasRest(signer)) {
                // The answer carried no key (a pre-read status, a qor_* source):
                // read it over REST rather than take "registered" for "the signer's".
                REGISTERED_CACHE.remove(cacheKey(signer.restUrl, signer.sender));
                PqcStatus fresh = fetchPqcStatus(signer.restUrl, signer.sender);
                match = isRegisteredPqcKey(fresh, signer.pqcKeypair.publicKey);
                if (fresh.registered && Boolean.FALSE.equals(match)) {
                    throw new PqcKeyMismatchException(
                            signer.sender, pqcStatusPublicKey(fresh), signer.pqcKeypair.publicKey);
                }
            }
            return new EnsureResult(true, Boolean.TRUE.equals(match), null, null);
        }

        // From chain v3.2.3 the registration carries a proof that the registrant
        // holds the key. Sign it once the network accepts it, never before: a node
        // below it refuses the whole transaction for the field.
        if ((o.proofOfPossession == null || o.proofOfPossession.length == 0)
                && shouldAttachProofOfPossession(signer, o)) {
            EnsureOptions withProof = new EnsureOptions();
            withProof.ecdsaPubkey = o.ecdsaPubkey;
            withProof.keyType = o.keyType;
            withProof.status = o.status;
            withProof.force = o.force;
            withProof.attachProofOfPossession = o.attachProofOfPossession;
            withProof.proofOfPossession =
                    KeyIntegrity.signProofOfPossession(signer.chainId, signer.sender, signer.pqcKeypair);
            o = withProof;
        }
        TypedMessage message = buildRegisterPqcKeyMsg(signer, o);

        NativeTx.Options txOpts = new NativeTx.Options();
        txOpts.messages = List.of(message);
        txOpts.secp256k1PrivateKey = signer.secp256k1PrivateKey;
        txOpts.secp256k1PublicKey = signer.secp256k1PublicKey;
        txOpts.fee = signer.fee;
        txOpts.memo = signer.memo;
        txOpts.chainId = signer.chainId;
        txOpts.accountNumber = signer.accountNumber;
        txOpts.sequence = signer.sequence;
        txOpts.timeoutHeight = signer.timeoutHeight;

        NativeTx.Built built = NativeTx.buildAndSign(txOpts);
        Broadcaster.Result result;
        try {
            // Submitted once; a submission that failed on the way (a node pausing during an
            // upgrade) is looked up by hash below, never sent again.
            result = bc.submit(built.txRawBytes);
            // CheckTx passed; the block may still refuse it (the fee is charged then).
            waitForInclusion(signer, bc, result.transactionHash);
        } catch (TxError.QoreTxException e) {
            // The key was registered after all: not an error for a helper whose
            // job is "make sure it is registered".
            if (isAlreadyRegistered(e.code, e.codespace, e.rawLog)) {
                return registeredMeanwhile(signer);
            }
            throw e;
        }
        if (hasRest(signer)) {
            REGISTERED_CACHE.remove(cacheKey(signer.restUrl, signer.sender));
        }
        return new EnsureResult(false, null, result.transactionHash, result);
    }

    /** The chain answered "already registered": fine when the key on chain is the signer's. */
    private static EnsureResult registeredMeanwhile(Signer signer) {
        if (hasRest(signer)) {
            REGISTERED_CACHE.remove(cacheKey(signer.restUrl, signer.sender));
            PqcStatus now = fetchPqcStatus(signer.restUrl, signer.sender);
            if (now.registered
                    && Boolean.FALSE.equals(isRegisteredPqcKey(now, signer.pqcKeypair.publicKey))) {
                throw new PqcKeyMismatchException(
                        signer.sender, pqcStatusPublicKey(now), signer.pqcKeypair.publicKey);
            }
            return new EnsureResult(
                    true,
                    Boolean.TRUE.equals(isRegisteredPqcKey(now, signer.pqcKeypair.publicKey)),
                    null,
                    null);
        }
        return new EnsureResult(true, false, null, null);
    }

    /**
     * Wait until {@code txHash} is in a block: over REST ({@code GET
     * /cosmos/tx/v1beta1/txs/{hash}}) when {@link Signer#restUrl} is set, else over the
     * broadcaster's RPC. Throws the decoded {@link TxError.QoreTxException} when the block
     * refused it, and {@link IllegalStateException} when it is not included within {@link
     * Signer#waitTimeoutMs}.
     */
    private static void waitForInclusion(Signer signer, Broadcaster bc, String txHash) {
        if (txHash == null || txHash.isEmpty()) {
            throw new IllegalStateException(
                    "the broadcast answer carries no transaction hash, so its inclusion cannot be checked");
        }
        if (hasRest(signer)) {
            TxTracker.WaitOptions w = new TxTracker.WaitOptions();
            w.timeoutMs = signer.waitTimeoutMs;
            w.pollIntervalMs = signer.waitPollIntervalMs;
            TxTracker.waitForTx(
                    new io.github.qorechain.query.RestClient(signer.restUrl.replaceAll("/+$", "")), txHash, w);
        } else {
            bc.waitForTx(txHash, signer.waitTimeoutMs, signer.waitPollIntervalMs);
        }
    }

    // ---- Proof of possession of a registered key ----

    /**
     * The protocol feature switch that opens {@code MsgProvePQCKeyPossession} on a
     * network.
     */
    public static final String POSSESSION_PROOF_FEATURE = "pqc-possession-proof";

    /**
     * Build a {@code MsgProvePQCKeyPossession} for {@code address}: {@code keypair}
     * (the key registered for the account) signs the same proof-of-possession bytes as
     * a registration ({@link KeyIntegrity#signProofOfPossession}: chain id, algorithm
     * 1, the account, the key). No broadcasting.
     *
     * @throws IllegalArgumentException when the address or chain id is empty, or the key
     *     is empty or degenerate.
     */
    public static TypedMessage buildProvePqcKeyPossessionMsg(
            String address, PqcKeypair keypair, String chainId) {
        if (address == null || address.isEmpty()) {
            throw new IllegalArgumentException("buildProvePqcKeyPossessionMsg: address is required");
        }
        if (chainId == null || chainId.isEmpty()) {
            throw new IllegalArgumentException(
                    "buildProvePqcKeyPossessionMsg: the proof names the chain; chainId is required");
        }
        if (keypair == null) {
            throw new IllegalArgumentException("buildProvePqcKeyPossessionMsg: keypair is required");
        }
        KeyIntegrity.validateRegisteredKey(null, keypair.publicKey);
        byte[] proof = KeyIntegrity.signProofOfPossession(chainId, address, keypair);
        // Checked as the chain will: a keypair whose secret key is not its public key's makes a
        // proof the block refuses after charging the fee.
        KeyIntegrity.assertProofOfPossession(chainId, address, keypair.publicKey, proof);
        return QorechainMessages.pqc.provePqcKeyPossession(
                qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession.newBuilder()
                        .setSender(address)
                        .setProofOfPossession(ByteString.copyFrom(proof))
                        .build());
    }

    /** Options for {@link #ensurePqcPossessionProven}. */
    public static final class ProveOptions {
        /**
         * The chain id the proof names. When {@code null}, {@code signer.chainId} is used,
         * else it is read from the node at {@code signer.restUrl}. When that URL is the
         * REST endpoint of the {@code mainnet} or {@code testnet} preset, the node must
         * report the preset's chain id, else {@link
         * io.github.qorechain.networks.ChainIdMismatchException} and nothing is sent.
         */
        public String chainId;
    }

    /** Result of {@link #ensurePqcPossessionProven}. */
    public static final class ProveResult {
        /** {@code true} when the registered key was already proven (no transaction was sent). */
        public final boolean alreadyProven;
        /** The proof transaction hash, when one was broadcast; else {@code null}. */
        public final String txHash;
        /** The raw broadcast result, when a proof was broadcast; else {@code null}. */
        public final Broadcaster.Result result;

        public ProveResult(boolean alreadyProven, String txHash, Broadcaster.Result result) {
            this.alreadyProven = alreadyProven;
            this.txHash = txHash;
            this.result = result;
        }
    }

    /**
     * Prove possession of the account's ALREADY registered PQC key, if it is not proven
     * yet - idempotent.
     *
     * <p>Keys registered before proofs were required carry {@code possession_proven =
     * false}; a network may later limit such a key to proving, rotating or migrating
     * itself. This reads the account over {@code signer.restUrl} (uncached) and:
     *
     * <ul>
     *   <li>proven: returns {@code alreadyProven = true}, nothing is sent;
     *   <li>registered but not proven: checks that the registered key is
     *       {@code signer.pqcKeypair}'s ({@link PqcKeyMismatchException} otherwise),
     *       that the network has the {@link #POSSESSION_PROOF_FEATURE} switch on, then
     *       sends {@code MsgProvePQCKeyPossession} as a hybrid transaction signed with
     *       that key;
     *   <li>not registered: refuses; register with {@link #ensurePqcRegistered} (its
     *       registration carries the proof).
     * </ul>
     *
     * @param signer the signing context; {@code restUrl} is required.
     * @param bc the consensus-RPC broadcaster.
     * @param opts optional chain id (may be {@code null}).
     * @throws PqcKeyMismatchException when the account has a different PQC key.
     * @throws io.github.qorechain.networks.ChainIdMismatchException when no chain id is
     *     configured and a public preset endpoint reports another chain than its preset.
     * @throws IllegalStateException when the account has no key, the answer cannot be
     *     read, or the network does not take the message.
     */
    public static ProveResult ensurePqcPossessionProven(Signer signer, Broadcaster bc, ProveOptions opts) {
        ProveOptions o = opts != null ? opts : new ProveOptions();
        if (!hasRest(signer)) {
            throw new IllegalStateException(
                    "ensurePqcPossessionProven: set signer.restUrl so the helper can read whether the"
                            + " registered key is proven");
        }
        String address = QorClient.toQorAddress(signer.sender);
        // possession_proven changes: never trust a cached answer for it.
        REGISTERED_CACHE.remove(cacheKey(signer.restUrl, address));
        PqcStatus status = fetchPqcStatus(signer.restUrl, address);
        REGISTERED_CACHE.remove(cacheKey(signer.restUrl, address));
        if (!status.registered) {
            throw new IllegalStateException(
                    address + " has no registered PQC key, so there is nothing to prove. Nothing was"
                            + " sent. Register it with PqcDx.ensurePqcRegistered: its registration"
                            + " carries the proof of possession.");
        }
        if (Boolean.TRUE.equals(status.possessionProven)) {
            return new ProveResult(true, null, null);
        }
        byte[] registered = pqcStatusPublicKey(status);
        if (registered == null) {
            throw new IllegalStateException(
                    "cannot read the PQC key registered for " + address
                            + ", so it cannot be checked against this keypair. Nothing was sent.");
        }
        if (!Arrays.equals(registered, signer.pqcKeypair.publicKey)) {
            throw new PqcKeyMismatchException(address, registered, signer.pqcKeypair.publicKey);
        }
        String rest = signer.restUrl.replaceAll("/+$", "");
        io.github.qorechain.query.RestClient client = new io.github.qorechain.query.RestClient(rest);
        ProtocolFeatures.Lookup l = ProtocolFeatures.lookup(client, POSSESSION_PROOF_FEATURE);
        switch (l.state) {
            case ENABLED:
                break;
            case DISABLED:
            case NOT_SERVED:
                throw new IllegalStateException(
                        "the network at " + rest + " does not take MsgProvePQCKeyPossession yet (protocol"
                                + " feature \"" + POSSESSION_PROOF_FEATURE + "\" is not on); nothing was sent");
            default:
                throw new ProtocolFeatures.FeatureQueryException(
                        "cannot ask " + rest + " for its protocol feature \"" + POSSESSION_PROOF_FEATURE
                                + "\" (" + l.reason() + "); nothing was sent",
                        l.error);
        }
        String chainId = o.chainId;
        if (chainId == null || chainId.isEmpty()) {
            chainId = signer.chainId;
        }
        if (chainId == null || chainId.isEmpty()) {
            // A public preset endpoint must report its preset chain id.
            chainId = io.github.qorechain.networks.ChainIds.fetchForSigning(client);
        }
        TypedMessage message = buildProvePqcKeyPossessionMsg(address, signer.pqcKeypair, chainId);
        Signer s = copySigner(signer);
        s.chainId = chainId;
        // The account is keyed with signer.pqcKeypair (checked above): skip the
        // registration pre-flight and send hybrid.
        EnsureOptions ensure = new EnsureOptions();
        ensure.status = new PqcStatus(true, PqcAlgorithm.ALGORITHM_DILITHIUM5, signer.pqcKeypair.publicKey);
        Broadcaster.Result result;
        try {
            result = migrateToHybrid(s, bc, null, ensure).send(List.of(message), true);
            REGISTERED_CACHE.remove(cacheKey(signer.restUrl, address));
            // CheckTx passed; the block may still refuse the proof (the fee is charged then).
            waitForInclusion(signer, bc, result.transactionHash);
        } catch (TxError.QoreTxException e) {
            // Proven meanwhile (another client, or an earlier attempt that landed): done.
            if (TxError.PQC_POSSESSION_ALREADY_PROVEN.equals(e.kind)) {
                REGISTERED_CACHE.remove(cacheKey(signer.restUrl, address));
                return new ProveResult(true, null, null);
            }
            throw e;
        }
        REGISTERED_CACHE.remove(cacheKey(signer.restUrl, address));
        return new ProveResult(false, result.transactionHash, result);
    }

    private static Signer copySigner(Signer from) {
        Signer s = new Signer();
        s.sender = from.sender;
        s.secp256k1PrivateKey = from.secp256k1PrivateKey;
        s.secp256k1PublicKey = from.secp256k1PublicKey;
        s.pqcKeypair = from.pqcKeypair;
        s.fee = from.fee;
        s.memo = from.memo;
        s.chainId = from.chainId;
        s.accountNumber = from.accountNumber;
        s.sequence = from.sequence;
        s.timeoutHeight = from.timeoutHeight;
        s.signBytesMode = from.signBytesMode;
        s.restUrl = from.restUrl;
        s.signBytesResolver = from.signBytesResolver;
        s.waitTimeoutMs = from.waitTimeoutMs;
        s.waitPollIntervalMs = from.waitPollIntervalMs;
        return s;
    }

    /** How long an answer of {@link #proofOfPossessionAccepted} is reused, in ms. */
    public static final long PROOF_OF_POSSESSION_TTL_MS = 60_000L;

    /** Successful answers only, per {@code (restUrl, chainId)}: {answer (0/1), expiresAt}. */
    private static final Map<String, long[]> POP_CACHE = new ConcurrentHashMap<>();

    /** Forget the cached proof-of-possession answers (tests, network switches). */
    public static void clearProofOfPossessionCache() {
        POP_CACHE.clear();
    }

    private static boolean shouldAttachProofOfPossession(Signer signer, EnsureOptions o) {
        if (o.attachProofOfPossession != null) {
            return o.attachProofOfPossession;
        }
        if (!hasRest(signer)) {
            // No switch to read: attach it. Every live network is past v3.2.3, and after
            // the next network upgrade a registration without the proof is refused (pqc code 231).
            return true;
        }
        return proofOfPossessionAccepted(signer.restUrl, signer.chainId);
    }

    /**
     * Whether the network behind {@code restUrl} accepts a {@code proof_of_possession}
     * on {@code MsgRegisterPQCKeyV2}.
     *
     * <ul>
     *   <li>HTTP 200 listing {@link KeyIntegrity#POSSESSION_FLAG_FEATURE}: its
     *       {@code enabled} value; no plan is asked.
     *   <li>The node definitively does not serve the switch (HTTP 404 or 501, an empty
     *       feature list, or a list without that name): whether the {@code v3.2.3} plan
     *       is applied ({@link io.github.qorechain.query.ChainUpgrades#isApplied}).
     *   <li>Anything else (transport failure, timeout, HTTP 429, HTTP 5xx other than
     *       501, an unreadable body): {@link ProtocolFeatures.FeatureQueryException}. The
     *       plan is not asked and "no proof" is never assumed.
     * </ul>
     *
     * <p>Answers are cached per {@code (restUrl, chainId)} for
     * {@link #PROOF_OF_POSSESSION_TTL_MS}; failures are not cached.
     *
     * @throws ProtocolFeatures.FeatureQueryException when the network could not be asked.
     */
    public static boolean proofOfPossessionAccepted(String restUrl, String chainId) {
        String rest = restUrl.replaceAll("/+$", "");
        String key = rest + "\u0000" + (chainId == null ? "" : chainId);
        long now = System.currentTimeMillis();
        long[] hit = POP_CACHE.get(key);
        if (hit != null && now < hit[1]) {
            return hit[0] == 1L;
        }
        io.github.qorechain.query.RestClient client = new io.github.qorechain.query.RestClient(rest);
        ProtocolFeatures.Lookup l = ProtocolFeatures.lookup(client, KeyIntegrity.POSSESSION_FLAG_FEATURE);
        boolean accepted;
        switch (l.state) {
            case ENABLED:
                accepted = true;
                break;
            case DISABLED:
                accepted = false;
                break;
            case NOT_SERVED:
                accepted =
                        io.github.qorechain.query.ChainUpgrades.isApplied(
                                client, io.github.qorechain.query.ChainUpgrades.V3_2_3, rest);
                break;
            default:
                throw new ProtocolFeatures.FeatureQueryException(
                        "cannot ask "
                                + rest
                                + " for its protocol feature \""
                                + KeyIntegrity.POSSESSION_FLAG_FEATURE
                                + "\" ("
                                + l.reason()
                                + "); the network could not be asked whether it accepts a PQC proof"
                                + " of possession, so it is not guessed: retry, or set"
                                + " EnsureOptions.proofOfPossession, or attachProofOfPossession"
                                + " (TRUE or FALSE)",
                        l.error);
        }
        POP_CACHE.put(key, new long[] {accepted ? 1L : 0L, now + PROOF_OF_POSSESSION_TTL_MS});
        return accepted;
    }

    private static boolean hasRest(Signer signer) {
        return signer.restUrl != null && !signer.restUrl.isEmpty();
    }

    /**
     * The status said "registered, with another key". When it came over REST, read
     * it once more uncached (a rotation may have just landed) before throwing.
     */
    private static void throwIfStillMismatched(Signer signer, EnsureOptions o, PqcStatus status) {
        PqcStatus current = status;
        if (hasRest(signer) && o.status == null) {
            REGISTERED_CACHE.remove(cacheKey(signer.restUrl, signer.sender));
            current = fetchPqcStatus(signer.restUrl, signer.sender);
        }
        if (current.registered
                && Boolean.FALSE.equals(isRegisteredPqcKey(current, signer.pqcKeypair.publicKey))) {
            throw new PqcKeyMismatchException(
                    signer.sender, pqcStatusPublicKey(current), signer.pqcKeypair.publicKey);
        }
    }

    /** Options for {@link #migratePqcKey} (PQC key rotation, {@code MsgMigratePQCKey}). */
    public static final class MigrateOptions {
        /** The current (old) PQC public key being rotated out. */
        public byte[] oldPublicKey;
        /** The new PQC public key to register. */
        public byte[] newPublicKey;
        /** The new key's algorithm id (default {@link PqcAlgorithm#ALGORITHM_DILITHIUM5}). */
        public int newAlgorithmId = PqcAlgorithm.ALGORITHM_DILITHIUM5;
        /** Signature by the OLD key proving ownership of the rotation request. */
        public byte[] oldSignature;
        /** Signature by the NEW key proving ownership of the new key. */
        public byte[] newSignature;
    }

    /**
     * Build the {@code MsgMigratePQCKey} {@link TypedMessage} for a signer (no broadcasting).
     *
     * @throws IllegalArgumentException if the new key is one the chain refuses (empty, or
     *     degenerate).
     */
    public static TypedMessage buildMigratePqcKeyMsg(Signer signer, MigrateOptions opts) {
        KeyIntegrity.validateRegisteredKey(
                null, opts.newPublicKey == null ? new byte[0] : opts.newPublicKey);
        qorechain.pqc.v1.Tx.MsgMigratePQCKey.Builder msg =
                qorechain.pqc.v1.Tx.MsgMigratePQCKey.newBuilder()
                        .setSender(signer.sender == null ? "" : signer.sender)
                        .setOldPublicKey(
                                ByteString.copyFrom(
                                        opts.oldPublicKey == null ? new byte[0] : opts.oldPublicKey))
                        .setNewPublicKey(
                                ByteString.copyFrom(
                                        opts.newPublicKey == null ? new byte[0] : opts.newPublicKey))
                        .setNewAlgorithmId(opts.newAlgorithmId)
                        .setOldSignature(
                                ByteString.copyFrom(
                                        opts.oldSignature == null ? new byte[0] : opts.oldSignature))
                        .setNewSignature(
                                ByteString.copyFrom(
                                        opts.newSignature == null ? new byte[0] : opts.newSignature));
        return QorechainMessages.pqc.migratePqcKey(msg.build());
    }

    /**
     * Rotate an account's PQC key via {@code MsgMigratePQCKey}, signed CLASSICALLY.
     *
     * <p>The chain proves ownership of BOTH the old and new keys (the caller
     * supplies {@code oldSignature} / {@code newSignature} per the chain's
     * migration contract), so key rotation never strands an account. Use this when
     * upgrading algorithms or rolling a compromised key.
     *
     * @deprecated From chain v3.2.3 (and in the mempool of every v3.2.3 node) an
     *     account that has a PQC key must send {@code MsgMigratePQCKey} with the
     *     hybrid signature; a classical one is refused (pqc 234). Use {@link
     *     #migratePqcKeyHybrid}.
     */
    @Deprecated
    public static Broadcaster.Result migratePqcKey(
            Signer signer, Broadcaster bc, MigrateOptions opts) {
        TypedMessage message = buildMigratePqcKeyMsg(signer, opts);

        NativeTx.Options txOpts = new NativeTx.Options();
        txOpts.messages = List.of(message);
        txOpts.secp256k1PrivateKey = signer.secp256k1PrivateKey;
        txOpts.secp256k1PublicKey = signer.secp256k1PublicKey;
        txOpts.fee = signer.fee;
        txOpts.memo = signer.memo;
        txOpts.chainId = signer.chainId;
        txOpts.accountNumber = signer.accountNumber;
        txOpts.sequence = signer.sequence;
        txOpts.timeoutHeight = signer.timeoutHeight;

        NativeTx.Built built = NativeTx.buildAndSign(txOpts);
        return bc.broadcast(built.txRawBytes, Broadcaster.Mode.SYNC);
    }

    /**
     * Rotate an account's PQC key with the hybrid signature the chain requires
     * from v3.2.3 for an account that has a key. {@code signer.pqcKeypair} must be
     * the CURRENTLY registered key (the one being rotated out): the transaction's
     * hybrid signature is verified against it. Works on every network, before and
     * after v3.2.3.
     */
    public static Broadcaster.Result migratePqcKeyHybrid(
            Signer signer, Broadcaster bc, MigrateOptions opts) {
        TypedMessage message = buildMigratePqcKeyMsg(signer, opts);
        // The account is keyed by definition, with signer.pqcKeypair (the chain
        // checks the hybrid signature against the registered key): skip the
        // registration pre-flight and its REST read.
        EnsureOptions ensure = new EnsureOptions();
        ensure.status =
                new PqcStatus(true, PqcAlgorithm.ALGORITHM_DILITHIUM5, signer.pqcKeypair.publicKey);
        return migrateToHybrid(signer, bc, null, ensure).send(List.of(message));
    }

    /**
     * A hybrid send path returned by {@link #migrateToHybrid}: the account has a
     * registered PQC key, and {@link #send(List)} builds and broadcasts a hybrid
     * (classical secp256k1 + ML-DSA-87) transaction via {@link HybridTx}. The
     * registered key is known to be {@link #pqcKeypair}'s only when
     * {@link #keyVerified} is {@code TRUE}.
     *
     * <p>The signer (incl. its bound {@code pqcKeypair}) is captured, so callers
     * just pass the messages to send.
     */
    public static final class HybridSendPath {
        /** Whether the PQC key was already registered before this call. */
        public final boolean alreadyRegistered;
        /**
         * Whether the registered key was compared with {@link #pqcKeypair} and
         * matched, as reported by {@link EnsureResult#keyVerified}. {@code FALSE}
         * when the account has a key that could not be checked (do not assume it is
         * the signer's); {@code null} when a registration was sent by this call.
         */
        public final Boolean keyVerified;
        /** The registration tx hash, when a registration was broadcast; else {@code null}. */
        public final String registrationTxHash;
        /** The bound ML-DSA-87 keypair used for the hybrid half. */
        public final PqcKeypair pqcKeypair;

        private final Signer signer;
        private final Broadcaster broadcaster;

        HybridSendPath(
                boolean alreadyRegistered,
                Boolean keyVerified,
                String registrationTxHash,
                Signer signer,
                Broadcaster broadcaster) {
            this.alreadyRegistered = alreadyRegistered;
            this.keyVerified = keyVerified;
            this.registrationTxHash = registrationTxHash;
            this.pqcKeypair = signer.pqcKeypair;
            this.signer = signer;
            this.broadcaster = broadcaster;
        }

        private SignBytesResolver resolver() {
            return signer.signBytesResolver != null
                    ? signer.signBytesResolver
                    : SignBytesResolver.shared();
        }

        /**
         * Resolve the hybrid sign-bytes form for the signer's chain (see
         * {@link Signer#signBytesMode}). May perform one cached REST query.
         */
        public SignBytes.Version resolveSignBytesVersion(boolean forceRefresh) {
            return resolver()
                    .resolve(signer.signBytesMode, signer.chainId, signer.restUrl, forceRefresh);
        }

        /**
         * Build a fully signed hybrid tx for {@code messages} (PQC keypair pre-bound),
         * resolving the sign-bytes form per {@link Signer#signBytesMode}.
         */
        public HybridTx.Built buildHybridTx(List<TypedMessage> messages) {
            return buildHybridTx(messages, resolveSignBytesVersion(false));
        }

        /** Build a fully signed hybrid tx for {@code messages} in an explicit sign-bytes form. */
        public HybridTx.Built buildHybridTx(
                List<TypedMessage> messages, SignBytes.Version signBytesVersion) {
            return buildHybridTx(messages, signBytesVersion, signer.fee);
        }

        private HybridTx.Built buildHybridTx(
                List<TypedMessage> messages, SignBytes.Version signBytesVersion, StdFee fee) {
            HybridTx.Options opts = new HybridTx.Options();
            opts.messages = messages;
            opts.secp256k1PrivateKey = signer.secp256k1PrivateKey;
            opts.secp256k1PublicKey = signer.secp256k1PublicKey;
            opts.pqcKeypair = signer.pqcKeypair;
            opts.fee = fee;
            opts.memo = signer.memo;
            opts.chainId = signer.chainId;
            opts.accountNumber = signer.accountNumber;
            opts.sequence = signer.sequence;
            opts.timeoutHeight = signer.timeoutHeight;
            opts.signBytesVersion = signBytesVersion;
            return HybridTx.buildHybridTx(opts);
        }

        /**
         * Build, sign, and broadcast a hybrid tx for {@code messages} (SYNC mode).
         *
         * <p>With {@link SignBytes.Mode#AUTO}, if the network refuses the tx because
         * the hybrid PQC signature does not verify ({@code pqc} code 21 - the network
         * may have upgraded since the version was cached), the version is re-resolved
         * with a forced refresh, the tx is rebuilt and re-signed ONCE, and broadcast
         * ONCE more; any error from that second attempt is surfaced. An explicit
         * {@code V1}/{@code V2} mode never retries.
         */
        public Broadcaster.Result send(List<TypedMessage> messages) {
            return send(messages, false);
        }

        /**
         * {@link #send(List)}; with {@code submitOnce} a submission that ends in a connection
         * error, a 5xx answer or a timeout returns {@link Broadcaster.Result#unconfirmed}
         * with the local hash (to be waited for by hash) instead of throwing.
         */
        Broadcaster.Result send(List<TypedMessage> messages, boolean submitOnce) {
            SignBytes.Version version = resolveSignBytesVersion(false);
            HybridTx.Built built = buildHybridTx(messages, version);
            try {
                return submitOnce
                        ? broadcaster.submit(built.txRawBytes)
                        : broadcaster.broadcast(built.txRawBytes, Broadcaster.Mode.SYNC);
            } catch (TxError.QoreTxException e) {
                boolean auto =
                        signer.signBytesMode == null || signer.signBytesMode == SignBytes.Mode.AUTO;
                if (!auto || !SignBytes.isHybridVerifyRejection(e)) {
                    throw e;
                }
                SignBytes.Version fresh = resolveSignBytesVersion(true);
                HybridTx.Built rebuilt = buildHybridTx(messages, fresh);
                return submitOnce
                        ? broadcaster.submit(rebuilt.txRawBytes)
                        : broadcaster.broadcast(rebuilt.txRawBytes, Broadcaster.Mode.SYNC);
            }
        }

        /**
         * Simulate the hybrid tx for {@code messages} as it will be sent (with its
         * ML-DSA-87 signature) and choose its gas limit ({@link AutoGas}): on a
         * network that has applied chain v3.2.5, {@code ceil(simulated * 1.02) + 2000};
         * otherwise {@code ceil(simulated * 1.4)}. Needs {@link Signer#restUrl}. A transaction
         * carrying CosmWasm or a cross-VM call gets at least {@code ceil(simulated * 1.3)}.
         *
         * @param multiplier an explicit multiplier, or {@code null} for the default rule.
         */
        public AutoGas.Estimate estimateGas(List<TypedMessage> messages, Double multiplier) {
            SignBytes.Version version = resolveSignBytesVersion(false);
            // Simulation runs without a gas limit or a fee check.
            HybridTx.Built built = buildHybridTx(messages, version, new StdFee(List.of(), "0"));
            return AutoGas.estimate(
                    signer.restUrl, built.txRawBytes, true, multiplier, null,
                    GasLimits.carriesWasmOrCrossVm(messages));
        }

        /** The result of {@link #sendAuto}. */
        public static final class AutoSendResult {
            /** The simulation and the gas limit signed. */
            public final AutoGas.Estimate estimate;
            /** The fee paid for that gas limit. */
            public final StdFee fee;
            /** The broadcast result (SYNC). */
            public final Broadcaster.Result result;

            AutoSendResult(AutoGas.Estimate estimate, StdFee fee, Broadcaster.Result result) {
                this.estimate = estimate;
                this.fee = fee;
                this.result = result;
            }
        }

        /**
         * Simulate, choose the gas limit ({@link #estimateGas}), price it at
         * {@code gasPrice} (default {@link GasPrice#DEFAULT_GAS_PRICE}), then sign and
         * broadcast as {@link #send(List)} does, including its one sign-bytes retry.
         *
         * @param gasPrice e.g. {@code "0.15uqor"}, or {@code null} for the default.
         * @param multiplier an explicit gas multiplier, or {@code null} for the default rule.
         */
        public AutoSendResult sendAuto(List<TypedMessage> messages, String gasPrice, Double multiplier) {
            AutoGas.Estimate est = estimateGas(messages, multiplier);
            StdFee fee = GasPrice.calculateFee(
                    est.gasWanted, gasPrice == null ? GasPrice.DEFAULT_GAS_PRICE : gasPrice);
            SignBytes.Version version = resolveSignBytesVersion(false);
            try {
                HybridTx.Built built = buildHybridTx(messages, version, fee);
                return new AutoSendResult(
                        est, fee, broadcaster.broadcast(built.txRawBytes, Broadcaster.Mode.SYNC));
            } catch (TxError.QoreTxException e) {
                boolean auto =
                        signer.signBytesMode == null || signer.signBytesMode == SignBytes.Mode.AUTO;
                if (!auto || !SignBytes.isHybridVerifyRejection(e)) {
                    throw e;
                }
                HybridTx.Built rebuilt = buildHybridTx(messages, resolveSignBytesVersion(true), fee);
                return new AutoSendResult(
                        est, fee, broadcaster.broadcast(rebuilt.txRawBytes, Broadcaster.Mode.SYNC));
            }
        }
    }

    /**
     * Register the account's PQC key and hand back a hybrid send path.
     *
     * <p>Ensures the signer's PQC key is registered (idempotent - see
     * {@link #ensurePqcRegistered}), then returns a {@link HybridSendPath} bound to
     * the signer's keypair and broadcaster. After this call, the dApp's
     * transactions can carry a hybrid signature via {@link HybridSendPath#send(List)}.
     * The registered key is verified to be the signer's only when
     * {@link HybridSendPath#keyVerified} is {@code TRUE}.
     *
     * @param signer the signing context (incl. the bound {@code pqcKeypair}).
     * @param bc the consensus-RPC broadcaster.
     * @param qor optional status source for the registration pre-flight.
     * @param opts registration options (may be {@code null}).
     * @throws PqcKeyMismatchException when the account has a different PQC key.
     */
    public static HybridSendPath migrateToHybrid(
            Signer signer, Broadcaster bc, QorClient qor, EnsureOptions opts) {
        EnsureResult ensured = ensurePqcRegistered(signer, bc, qor, opts);
        return new HybridSendPath(
                ensured.alreadyRegistered, ensured.keyVerified, ensured.txHash, signer, bc);
    }

    // ---- JSON normalization helpers ----

    private static JsonNode firstOf(JsonNode obj, String... fields) {
        for (String f : fields) {
            JsonNode v = obj.get(f);
            if (v != null && !v.isNull()) {
                return v;
            }
        }
        return null;
    }

    /** Truthy-coerce a JSON value the chain may return as bool/number/string. */
    private static boolean asBool(JsonNode v) {
        if (v == null || v.isNull()) {
            return false;
        }
        if (v.isBoolean()) {
            return v.asBoolean();
        }
        if (v.isNumber()) {
            return v.asLong() != 0L;
        }
        if (v.isTextual()) {
            String s = v.asText();
            return s.equals("true") || s.equals("1");
        }
        return false;
    }

    /** Parse a numeric field the chain may return as number or string. */
    private static int asInt(JsonNode v) {
        if (v == null || v.isNull()) {
            return PqcAlgorithm.ALGORITHM_UNSPECIFIED;
        }
        if (v.isNumber()) {
            return v.asInt();
        }
        if (v.isTextual()) {
            String s = v.asText().trim();
            if (!s.isEmpty()) {
                try {
                    return Integer.parseInt(s);
                } catch (NumberFormatException ignored) {
                    return PqcAlgorithm.ALGORITHM_UNSPECIFIED;
                }
            }
        }
        return PqcAlgorithm.ALGORITHM_UNSPECIFIED;
    }

    /**
     * Decode a public-key field the chain may return as a hex string (0x-optional)
     * or a base64 string (standard or URL-safe). Returns {@code null} when absent
     * or undecodable.
     */
    private static byte[] asBytes(JsonNode v) {
        if (v == null || v.isNull() || !v.isTextual()) {
            return null;
        }
        String s = v.asText().trim();
        if (s.isEmpty()) {
            return null;
        }
        String hex = s.startsWith("0x") || s.startsWith("0X") ? s.substring(2) : s;
        if (hex.length() % 2 == 0 && hex.matches("[0-9a-fA-F]+")) {
            byte[] out = new byte[hex.length() / 2];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        }
        try {
            return java.util.Base64.getDecoder().decode(s.replace('-', '+').replace('_', '/'));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
