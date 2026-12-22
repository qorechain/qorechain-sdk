package io.github.qorechain.tx;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.qorechain.accounts.Bip39;
import io.github.qorechain.address.Address;
import io.github.qorechain.accounts.Hd;
import io.github.qorechain.pqc.Pqc;
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.utils.Hashing;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The two official rules that derive an account's ML-DSA-87 key from a recovery
 * phrase, and the resolver that finds which one an account uses.
 *
 * <p>Rule 1, the phrase rule ({@code qorechain:pqc:v1}), for wallets that hold the
 * phrase words:
 *
 * <pre>
 *     generation 0:      seed = SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)
 *     generation 1..32:  seed = SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)
 * </pre>
 *
 * <p>Rule 2, the path rule ({@code qorechain:pqc:path:v1}), for wallets that get
 * BIP-32 nodes but never the phrase:
 *
 * <pre>
 *     node = BIP-32 (secp256k1) from the BIP-39 seed (empty passphrase), path m/44'/118'/0'/20561'/i'
 *     seed = SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || privkey(node), 32)
 *            generation 0..32
 * </pre>
 *
 * <p>In both, {@code address} is the account's {@code qor1} address as lower-case
 * bech32 text (a {@code 0x} address is read as its {@code qor1} form), {@code
 * phrase} is the canonical BIP-39 spelling (NFKD, single spaces, lower case) and
 * {@code n} is written in decimal.
 *
 * <p>Rule 2 is defined only for the address of the classical key m/44'/118'/0'/0/i,
 * in Cosmos form (RIPEMD160(SHA256(compressed key))) or eth-style form (last 20 bytes
 * of Keccak-256 of the uncompressed key).
 *
 * <p>Two older kinds of key are recognised by the resolver but never created: the
 * legacy key, SHAKE-256(phrase as stored, 32), and the raw-spelling keys, rule 1
 * generations 0..32 over the phrase exactly as stored (before canonical form).
 *
 * <p>Every wallet that holds the phrase accepts both rules: {@link #resolvePqcKey}
 * derives the candidates in the official order (rule 1 generation 0, rule 1
 * generations 1..32, rule 2 generations 0..32, the legacy key, the raw-spelling
 * keys, generations 0..32) and returns the first whose public key equals the key registered on chain. If none matches, it
 * throws {@link PqcKeyNotFoundException}: never sign with a key that is not the
 * registered one.
 */
public final class PqcRules {

    private PqcRules() {}

    /**
     * The rule that produced a PQC key: phrase (rule 1), path (rule 2), or one of the
     * two older keys that are recognised but never created (legacy, raw-spelling).
     */
    public enum PqcKeyRule {
        /** Rule 1, the phrase rule ({@code qorechain:pqc:v1}). */
        PHRASE("phrase"),
        /** Rule 2, the path rule ({@code qorechain:pqc:path:v1}). */
        PATH("path"),
        /** The legacy key, SHAKE-256(phrase as stored): recognised, never created. */
        LEGACY("legacy"),
        /**
         * The raw-spelling key: rule 1 generation 0 over the phrase exactly as typed (not
         * put in canonical form). Recognised, never created.
         */
        RAW_SPELLING("raw-spelling");

        private final String id;

        PqcKeyRule(String id) {
            this.id = id;
        }

        /** The stable identifier: "phrase", "path", "legacy" or "raw-spelling". */
        public String id() {
            return id;
        }

        /**
         * The rule with identifier {@code id} ("phrase", "path", "legacy" or "raw-spelling").
         *
         * @throws IllegalArgumentException for any other value.
         */
        public static PqcKeyRule fromId(String id) {
            for (PqcKeyRule r : values()) {
                if (r.id.equals(id)) {
                    return r;
                }
            }
            throw new IllegalArgumentException(
                    "unknown PQC key rule \"" + id + "\" (use phrase|path|legacy|raw-spelling)");
        }

        @Override
        public String toString() {
            return id;
        }
    }

    /** Rule 1, the phrase rule ({@code qorechain:pqc:v1}). */
    public static final PqcKeyRule PQC_RULE_PHRASE = PqcKeyRule.PHRASE;
    /** Rule 2, the path rule ({@code qorechain:pqc:path:v1}). */
    public static final PqcKeyRule PQC_RULE_PATH = PqcKeyRule.PATH;
    /** The legacy key, SHAKE-256(phrase as stored): recognised, never created. */
    public static final PqcKeyRule PQC_RULE_LEGACY = PqcKeyRule.LEGACY;
    /**
     * The raw-spelling keys: rule 1 generations 0..32 over the phrase exactly as stored
     * (not put in canonical form). Recognised, never created.
     */
    public static final PqcKeyRule PQC_RULE_RAW_SPELLING = PqcKeyRule.RAW_SPELLING;

    /**
     * The highest generation of either rule and of the raw-spelling keys (generations are 0..32). Generation 32 is
     * the last one: a key there cannot be rotated again ({@link PqcGenerationExhaustedException}).
     */
    public static final int PQC_MAX_GENERATION = 32;

    /** The hardened BIP-32 branch of the path rule: 20561 = 0x5051. */
    public static final int PQC_PATH_RULE_BRANCH = 20561;

    /**
     * A rule and generation: what {@link #resolvePqcKey} matched, and what a cache
     * keeps. {@code generation} is 0..32 for the phrase rule, the path rule and the
     * raw-spelling keys, and always 0 for the legacy key. The values are checked when a key is derived, not here, so
     * a cache can hold (and the resolver skip) a malformed entry.
     */
    public record PqcKeyRuleMatch(PqcKeyRule rule, int generation) {}

    /** The key {@link #resolvePqcKey} found: the rule, the generation and the keypair. */
    public record ResolvedPqcKey(PqcKeyRule rule, int generation, PqcKeypair keypair) {
        /** The rule and generation alone. */
        public PqcKeyRuleMatch match() {
            return new PqcKeyRuleMatch(rule, generation);
        }
    }

    /**
     * A cache of the matched rule and generation per address (the lower-case {@code
     * qor1} form). It only holds the rule and generation, never key material.
     * {@link #of(Map)} wraps a {@link Map}.
     *
     * <p>A cached entry is tried first. When the key registered on chain for the
     * address differs from the key of the cached rule and generation (the key was
     * rotated, or replaced), or the entry cannot be derived, the entry is removed
     * before the full search runs; a new match is stored again. The entry is also
     * removed when the account no longer has a registered key, or when nothing
     * matches.
     */
    public interface PqcKeyRuleCache {
        /** The cached match for {@code address}, or {@code null}. */
        PqcKeyRuleMatch get(String address);

        /** Store the match for {@code address}. */
        void set(String address, PqcKeyRuleMatch match);

        /** Remove the entry for {@code address}, if any. */
        void remove(String address);

        /** A cache backed by {@code map} (use a concurrent map when shared across threads). */
        static PqcKeyRuleCache of(Map<String, PqcKeyRuleMatch> map) {
            Objects.requireNonNull(map, "map");
            return new PqcKeyRuleCache() {
                @Override
                public PqcKeyRuleMatch get(String address) {
                    return map.get(address);
                }

                @Override
                public void set(String address, PqcKeyRuleMatch match) {
                    map.put(address, match);
                }

                @Override
                public void remove(String address) {
                    map.remove(address);
                }
            };
        }
    }

    /** The {@link PqcKeyNotFoundException#kind}. */
    public static final String PQC_KEY_NOT_FOUND = "pqc_key_not_found";

    /** {@link PqcKeyNotFoundException#reason}: a key is registered but no candidate equals it. */
    public static final String REASON_NO_MATCH = "no-match";

    /** {@link PqcKeyNotFoundException#reason}: the account has no key on chain. */
    public static final String REASON_NOT_REGISTERED = "not-registered";

    /**
     * Thrown by {@link #resolvePqcKey} and {@link #resolvePqcKeyOffline} when no
     * candidate of either rule (nor the legacy or raw-spelling keys) is the registered key, or when the
     * account has no registered key. Do not sign: the network refuses a hybrid
     * signature from any other key. The message never contains the phrase.
     *
     * <p>When, in addition, the address is not derived from the phrase at the given
     * account index, the resolvers throw the subclass {@link
     * PqcAccountIndexMismatchException} (kind {@code "pqc_account_index_mismatch"}).
     */
    public static class PqcKeyNotFoundException extends RuntimeException {
        /**
         * A short stable identifier, like {@link TxError.QoreTxException#kind}: {@code
         * "pqc_key_not_found"}, or {@code "pqc_account_index_mismatch"} for {@link
         * PqcAccountIndexMismatchException}.
         */
        public final String kind;
        /** The account (lower-case {@code qor1} form). */
        public final String address;
        /** {@link #REASON_NO_MATCH} ("no-match") or {@link #REASON_NOT_REGISTERED} ("not-registered"). */
        public final String reason;

        public PqcKeyNotFoundException(String address, String reason) {
            this(
                    PQC_KEY_NOT_FOUND,
                    address,
                    reason,
                    REASON_NOT_REGISTERED.equals(reason)
                            ? address + " has no registered PQC key: there is nothing to match"
                            : "no PQC key derived from this phrase is the key registered for " + address
                                    + " (tried the phrase rule, generations 0..32, the path rule,"
                                    + " generations 0..32, the legacy key and the raw-spelling keys)."
                                    + " Do not sign with it.");
        }

        PqcKeyNotFoundException(String kind, String address, String reason, String message) {
            super(message);
            if (!REASON_NO_MATCH.equals(reason) && !REASON_NOT_REGISTERED.equals(reason)) {
                throw new IllegalArgumentException("reason must be no-match or not-registered");
            }
            this.kind = kind;
            this.address = address;
            this.reason = reason;
        }
    }

    /** The {@link PqcAccountIndexMismatchException} kind. */
    public static final String PQC_ACCOUNT_INDEX_MISMATCH = "pqc_account_index_mismatch";

    /**
     * Thrown by {@link #resolvePqcKey} and {@link #resolvePqcKeyOffline} when no candidate
     * is the registered key and the address is not derived from the phrase at the
     * account index given (default 0): it is neither the m/44'/118'/0'/0/i address
     * (Cosmos or eth-style form) nor the eth-native m/44'/60'/0'/0/i address. Usually the
     * account index is wrong (pass the index of this address), or the phrase is not the
     * one of this account. Do not sign. The message never contains the phrase.
     *
     * <p>It is a {@link PqcKeyNotFoundException} with reason {@code "no-match"}, so code
     * that catches that class keeps working; its {@code kind} is {@code
     * "pqc_account_index_mismatch"}.
     */
    public static final class PqcAccountIndexMismatchException extends PqcKeyNotFoundException {
        /** The account index that was tried. */
        public final int accountIndex;

        public PqcAccountIndexMismatchException(String address, int accountIndex) {
            super(
                    PQC_ACCOUNT_INDEX_MISMATCH,
                    address,
                    REASON_NO_MATCH,
                    "no PQC key derived from this phrase is the key registered for " + address + ", and "
                            + address + " is not derived from this phrase at account index " + accountIndex
                            + " (m/44'/118'/0'/0/i in Cosmos or eth-style form, or m/44'/60'/0'/0/i):"
                            + " pass the account index of this address, or check that the phrase is the"
                            + " one of this account. Do not sign with it.");
            this.accountIndex = accountIndex;
        }
    }

    /** The {@link PqcGenerationExhaustedException#kind}. */
    public static final String PQC_GENERATION_EXHAUSTED = "pqc_generation_exhausted";

    /**
     * Thrown by {@link #nextPqcKeyRotation} and {@link #derivePqcNextRotation} for a key
     * at generation 32, the last one of either rule. There is no generation 33 and no
     * wrap-around: move the funds to a new account (a new recovery phrase) instead of
     * rotating again.
     */
    public static final class PqcGenerationExhaustedException extends RuntimeException {
        /** A short stable identifier, like {@link TxError.QoreTxException#kind}: {@code "pqc_generation_exhausted"}. */
        public final String kind = PQC_GENERATION_EXHAUSTED;
        /** The rule of the current key. */
        public final PqcKeyRule rule;
        /** The current generation (32). */
        public final int generation;

        public PqcGenerationExhaustedException(PqcKeyRule rule, int generation) {
            super(
                    "the " + rule + " rule key is at generation " + generation + ", the last one ("
                            + PQC_MAX_GENERATION + "): it cannot be rotated again. Move the funds to a"
                            + " new account with a new recovery phrase.");
            this.rule = rule;
            this.generation = generation;
        }
    }

    private static int checkGeneration(int generation) {
        if (generation < 0 || generation > PQC_MAX_GENERATION) {
            throw new IllegalArgumentException(
                    "generation must be an integer in 0.." + PQC_MAX_GENERATION + ", got " + generation);
        }
        return generation;
    }

    private static int checkAccountIndex(int accountIndex) {
        if (accountIndex < 0) {
            throw new IllegalArgumentException(
                    "accountIndex must be between 0 and 2147483647, got " + accountIndex);
        }
        return accountIndex;
    }

    /** The BIP-32 path of the path rule's node: {@code m/44'/118'/0'/20561'/i'}. */
    public static String pqcPathRuleHdPath(int accountIndex) {
        checkAccountIndex(accountIndex);
        return "m/44'/118'/0'/" + PQC_PATH_RULE_BRANCH + "'/" + accountIndex + "'";
    }

    /** {@link #pqcPathRuleHdPath(int)} for account index 0. */
    public static String pqcPathRuleHdPath() {
        return pqcPathRuleHdPath(0);
    }

    /**
     * Rule 1, the phrase rule, at any generation. Generation 0 is {@link
     * Authenticator#derivePqcCanonical}; generation {@code n} (1..32) is {@code
     * SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)}.
     *
     * @throws IllegalArgumentException "invalid mnemonic" if the phrase is not a valid
     *     BIP-39 phrase once put in canonical form, if {@code account} is not a valid
     *     account address, or if {@code generation} is outside 0..32.
     */
    public static PqcKeypair derivePqcPhraseRule(String account, String mnemonic, int generation) {
        checkGeneration(generation);
        if (generation == 0) {
            return Authenticator.derivePqcCanonical(account, mnemonic);
        }
        String address = Authenticator.canonicalAccount(account);
        String phrase = Authenticator.canonicalMnemonic(mnemonic);
        byte[] seed =
                Hashing.shake256(
                        "qorechain:pqc:rotate:v1|" + address + "|" + generation + "|" + phrase, 32);
        try {
            return Pqc.generatePqcKeypair(seed);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    /** {@link #derivePqcPhraseRule(String, String, int)} at generation 0. */
    public static PqcKeypair derivePqcPhraseRule(String account, String mnemonic) {
        return derivePqcPhraseRule(account, mnemonic, 0);
    }

    /**
     * The 32-byte private key of the path rule's node, {@code m/44'/118'/0'/20561'/i'},
     * from the BIP-39 seed of the canonical phrase (empty passphrase). A wallet that
     * gets BIP-32 nodes but never the phrase asks its host for this node and passes
     * the key to {@link #derivePqcPathRuleFromNodeKey}.
     *
     * @throws IllegalArgumentException "invalid mnemonic", or an account index below 0.
     */
    public static byte[] pqcPathRuleNodeKey(String mnemonic, int accountIndex) {
        String phrase = Authenticator.canonicalMnemonic(mnemonic);
        String path = pqcPathRuleHdPath(accountIndex);
        byte[] bip39Seed = Bip39.toSeed(phrase, "");
        try {
            Hd.Secp256k1Key node = Hd.deriveSecp256k1(bip39Seed, path);
            if (node.privateKey == null || node.privateKey.length != 32) {
                throw new IllegalStateException("failed to derive the path rule node");
            }
            return node.privateKey;
        } finally {
            Arrays.fill(bip39Seed, (byte) 0);
        }
    }

    /** {@link #pqcPathRuleNodeKey(String, int)} for account index 0. */
    public static byte[] pqcPathRuleNodeKey(String mnemonic) {
        return pqcPathRuleNodeKey(mnemonic, 0);
    }

    /**
     * Rule 2, the path rule, from the node's private key: {@code
     * SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || nodeKey, 32)}.
     *
     * @throws IllegalArgumentException if {@code nodeKey} is not 32 bytes, {@code
     *     account} is not a valid account address, or {@code generation} is outside 0..32.
     */
    public static PqcKeypair derivePqcPathRuleFromNodeKey(String account, byte[] nodeKey, int generation) {
        checkGeneration(generation);
        int len = nodeKey == null ? 0 : nodeKey.length;
        if (len != 32) {
            throw new IllegalArgumentException("the path rule node key must be 32 bytes, got " + len);
        }
        String address = Authenticator.canonicalAccount(account);
        byte[] prefix =
                ("qorechain:pqc:path:v1|" + address + "|" + generation + "|")
                        .getBytes(StandardCharsets.UTF_8);
        byte[] input = new byte[prefix.length + 32];
        System.arraycopy(prefix, 0, input, 0, prefix.length);
        System.arraycopy(nodeKey, 0, input, prefix.length, 32);
        byte[] seed = Hashing.shake256(input, 32);
        try {
            return Pqc.generatePqcKeypair(seed);
        } finally {
            Arrays.fill(input, (byte) 0);
            Arrays.fill(seed, (byte) 0);
        }
    }

    /** {@link #derivePqcPathRuleFromNodeKey(String, byte[], int)} at generation 0. */
    public static PqcKeypair derivePqcPathRuleFromNodeKey(String account, byte[] nodeKey) {
        return derivePqcPathRuleFromNodeKey(account, nodeKey, 0);
    }

    /**
     * Rule 2, the path rule, from the phrase: the node {@code m/44'/118'/0'/20561'/i'}
     * ({@link #pqcPathRuleNodeKey}) fed to {@link #derivePqcPathRuleFromNodeKey}.
     *
     * @throws IllegalArgumentException "invalid mnemonic" if the phrase is not a valid
     *     BIP-39 phrase once put in canonical form, if {@code account} is not a valid
     *     account address, if the account index is below 0, or if the generation is
     *     outside 0..32.
     */
    public static PqcKeypair derivePqcPathRule(
            String account, String mnemonic, int accountIndex, int generation) {
        checkGeneration(generation);
        byte[] nodeKey = pqcPathRuleNodeKey(mnemonic, accountIndex);
        try {
            return derivePqcPathRuleFromNodeKey(account, nodeKey, generation);
        } finally {
            Arrays.fill(nodeKey, (byte) 0);
        }
    }

    /** {@link #derivePqcPathRule(String, String, int, int)} at account index 0, generation 0. */
    public static PqcKeypair derivePqcPathRule(String account, String mnemonic) {
        return derivePqcPathRule(account, mnemonic, 0, 0);
    }

    /**
     * A raw-spelling key: rule 1 at {@code generation} (0..32) over the phrase exactly as
     * given, not its canonical form. Recognised, never created.
     */
    private static PqcKeypair derivePqcRawSpellingRule(String account, String mnemonic, int generation) {
        checkGeneration(generation);
        if (generation == 0) {
            return Authenticator.derivePqcRawSpelling(account, mnemonic);
        }
        String address = Authenticator.canonicalAccount(account);
        Authenticator.canonicalMnemonic(mnemonic);
        byte[] seed = Hashing.shake256(
                ("qorechain:pqc:rotate:v1|" + address + "|" + generation + "|" + mnemonic)
                        .getBytes(StandardCharsets.UTF_8),
                32);
        try {
            return Pqc.generatePqcKeypair(seed);
        } finally {
            Arrays.fill(seed, (byte) 0);
        }
    }

    /**
     * The key of one rule and generation. For the legacy and raw-spelling keys the
     * phrase is used as given (it is never put in canonical form, though it must be a
     * valid BIP-39 phrase once it is). The legacy key has generation 0 only; the
     * raw-spelling keys have generations 0..32. {@code accountIndex} is used by the path rule only.
     */
    public static PqcKeypair derivePqcKeyByRule(
            String account, String mnemonic, PqcKeyRuleMatch match, int accountIndex) {
        Objects.requireNonNull(match, "match");
        if (match.rule() == null) {
            throw new IllegalArgumentException("unknown PQC key rule \"null\" (use phrase|path|legacy|raw-spelling)");
        }
        switch (match.rule()) {
            case PHRASE:
                return derivePqcPhraseRule(account, mnemonic, match.generation());
            case PATH:
                return derivePqcPathRule(account, mnemonic, accountIndex, match.generation());
            case LEGACY:
                if (match.generation() != 0) {
                    throw new IllegalArgumentException(
                            "the legacy key has generation 0 only, got " + match.generation());
                }
                Authenticator.canonicalMnemonic(mnemonic);
                return Authenticator.derivePqcLegacy(mnemonic);
            case RAW_SPELLING:
                return derivePqcRawSpellingRule(account, mnemonic, match.generation());
            default:
                throw new IllegalArgumentException(
                        "unknown PQC key rule \"" + match.rule() + "\" (use phrase|path|legacy|raw-spelling)");
        }
    }

    /** {@link #derivePqcKeyByRule(String, String, PqcKeyRuleMatch, int)} at account index 0. */
    public static PqcKeypair derivePqcKeyByRule(String account, String mnemonic, PqcKeyRuleMatch match) {
        return derivePqcKeyByRule(account, mnemonic, match, 0);
    }

    /**
     * The official search order: rule 1 generation 0, rule 1 generations 1..32, rule
     * 2 generations 0..32, the legacy key, the raw-spelling keys, generations 0..32 (100
     * candidates). The resolvers skip the rule 2 entries when the address is not the
     * m/44'/118'/0'/0/i address, and the raw-spelling entries when the phrase is already
     * in canonical form. The list is unmodifiable.
     */
    public static List<PqcKeyRuleMatch> pqcKeySearchOrder() {
        List<PqcKeyRuleMatch> order = new ArrayList<>(3 * (PQC_MAX_GENERATION + 1) + 1);
        for (int n = 0; n <= PQC_MAX_GENERATION; n++) {
            order.add(new PqcKeyRuleMatch(PqcKeyRule.PHRASE, n));
        }
        for (int n = 0; n <= PQC_MAX_GENERATION; n++) {
            order.add(new PqcKeyRuleMatch(PqcKeyRule.PATH, n));
        }
        order.add(new PqcKeyRuleMatch(PqcKeyRule.LEGACY, 0));
        for (int n = 0; n <= PQC_MAX_GENERATION; n++) {
            order.add(new PqcKeyRuleMatch(PqcKeyRule.RAW_SPELLING, n));
        }
        return Collections.unmodifiableList(order);
    }

    /**
     * The rule and generation the next rotation moves to. Rotation continues within the
     * rule of the current key: phrase {@code n} to phrase {@code n + 1}, path {@code n}
     * to path {@code n + 1}. A legacy or raw-spelling key (neither is ever created)
     * rotates to the canonical rule 1 key of the same generation: legacy to phrase 0,
     * raw-spelling {@code n} to phrase {@code n}.
     *
     * @throws PqcGenerationExhaustedException for a phrase or path key at generation 32,
     *     the last one: move the funds to a new account.
     * @throws IllegalArgumentException for a generation outside 0..32 or a null rule.
     */
    public static PqcKeyRuleMatch nextPqcKeyRotation(PqcKeyRuleMatch current) {
        Objects.requireNonNull(current, "current");
        if (current.rule() == null) {
            throw new IllegalArgumentException("unknown PQC key rule \"null\"");
        }
        switch (current.rule()) {
            case LEGACY:
                return new PqcKeyRuleMatch(PqcKeyRule.PHRASE, 0);
            case RAW_SPELLING:
                return new PqcKeyRuleMatch(PqcKeyRule.PHRASE, checkGeneration(current.generation()));
            case PHRASE:
            case PATH:
                checkGeneration(current.generation());
                if (current.generation() >= PQC_MAX_GENERATION) {
                    throw new PqcGenerationExhaustedException(current.rule(), current.generation());
                }
                return new PqcKeyRuleMatch(current.rule(), current.generation() + 1);
            default:
                throw new IllegalArgumentException("unknown PQC key rule \"" + current.rule() + "\"");
        }
    }

    /**
     * The keypair of the next rotation of the key {@code current} ({@link
     * #nextPqcKeyRotation}), with its rule and generation. {@code accountIndex} is used
     * by the path rule only.
     *
     * @throws PqcGenerationExhaustedException past generation 32.
     */
    public static ResolvedPqcKey derivePqcNextRotation(
            String account, String mnemonic, PqcKeyRuleMatch current, int accountIndex) {
        PqcKeyRuleMatch next = nextPqcKeyRotation(current);
        return new ResolvedPqcKey(
                next.rule(), next.generation(), derivePqcKeyByRule(account, mnemonic, next, accountIndex));
    }

    /** {@link #derivePqcNextRotation(String, String, PqcKeyRuleMatch, int)} at account index 0. */
    public static ResolvedPqcKey derivePqcNextRotation(
            String account, String mnemonic, PqcKeyRuleMatch current) {
        return derivePqcNextRotation(account, mnemonic, current, 0);
    }

    /** Options for {@link #resolvePqcKey} and {@link #resolvePqcKeyOffline}. */
    public static final class ResolveOptions {
        /**
         * The account index {@code i} of the address, 0 by default. It is not searched:
         * pass the index of the address. The path rule is tried only when the address is
         * the m/44'/118'/0'/0/i address (Cosmos or eth-style form) at this index; when
         * nothing matches and the address is not derived from the phrase at this index,
         * the resolvers throw {@link PqcAccountIndexMismatchException}.
         */
        public int accountIndex = 0;
        /** Optional cache of the matched rule and generation per address. */
        public PqcKeyRuleCache cache;
        /** HTTP timeout for the REST read ({@link #resolvePqcKey} only). Retries are the resolver's own. */
        public long timeoutMs = 30000;

        public ResolveOptions accountIndex(int accountIndex) {
            this.accountIndex = accountIndex;
            return this;
        }

        public ResolveOptions cache(PqcKeyRuleCache cache) {
            this.cache = cache;
            return this;
        }

        /** A cache backed by {@code map} ({@link PqcKeyRuleCache#of}). */
        public ResolveOptions cache(Map<String, PqcKeyRuleMatch> map) {
            this.cache = map == null ? null : PqcKeyRuleCache.of(map);
            return this;
        }

        public ResolveOptions timeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
            return this;
        }
    }

    /**
     * Find which rule and generation produced {@code registeredPublicKey}, without the
     * network. Search order: the cached match (if any), then rule 1 generation 0, rule
     * 1 generations 1..32, rule 2 generations 0..32, the legacy key, the raw-spelling
     * keys (rule 1 generations 0..32 over the phrase exactly as stored). Rule 2 is tried
     * only when {@code address} is the m/44'/118'/0'/0/i address, in Cosmos or eth-style
     * form, for the account index given; the raw-spelling keys only when the phrase as
     * given is not already in canonical form. A cached entry whose key is not {@code
     * registeredPublicKey}, or that cannot be derived, is removed before the search; the
     * match found is stored.
     *
     * @throws PqcAccountIndexMismatchException when nothing matches and the address is
     *     not derived from the phrase at the account index given.
     * @throws PqcKeyNotFoundException ({@code "no-match"}) when nothing else matches.
     * @throws IllegalArgumentException "invalid mnemonic" for a phrase that is not valid
     *     BIP-39 in canonical form, or for an invalid address or account index.
     */
    public static ResolvedPqcKey resolvePqcKeyOffline(
            String address, String phrase, byte[] registeredPublicKey, ResolveOptions opts) {
        ResolveOptions o = opts == null ? new ResolveOptions() : opts;
        String account = Authenticator.canonicalAccount(address);
        String canonical = Authenticator.canonicalMnemonic(phrase);
        int accountIndex = checkAccountIndex(o.accountIndex);
        PqcKeyRuleCache cache = o.cache;
        byte[] registered = registeredPublicKey == null ? new byte[0] : registeredPublicKey;

        Candidates c = new Candidates(account, phrase, canonical, accountIndex);
        try {
            PqcKeyRuleMatch cached = cache == null ? null : cache.get(account);
            if (cached != null) {
                PqcKeypair kp;
                try {
                    kp = c.candidate(cached);
                } catch (RuntimeException e) {
                    kp = null; // a malformed cache entry is removed below
                }
                if (kp != null && MessageDigest.isEqual(kp.publicKey, registered)) {
                    return found(cache, account, cached, kp);
                }
                // The registered key is not the cached one: remove the entry, then search.
                cache.remove(account);
            }
            for (PqcKeyRuleMatch m : pqcKeySearchOrder()) {
                PqcKeypair kp = c.candidate(m);
                if (kp != null && MessageDigest.isEqual(kp.publicKey, registered)) {
                    return found(cache, account, m, kp);
                }
            }
            if (!c.pathApplies() && !account.equals(c.addresses()[2])) {
                throw new PqcAccountIndexMismatchException(account, accountIndex);
            }
            throw new PqcKeyNotFoundException(account, REASON_NO_MATCH);
        } finally {
            c.wipe();
        }
    }

    /** {@link #resolvePqcKeyOffline(String, String, byte[], ResolveOptions)} with the defaults. */
    public static ResolvedPqcKey resolvePqcKeyOffline(
            String address, String phrase, byte[] registeredPublicKey) {
        return resolvePqcKeyOffline(address, phrase, registeredPublicKey, null);
    }

    /** The resolver's candidates for one address, phrase and account index. */
    private static final class Candidates {
        private final String account;
        private final String phrase;
        private final String canonical;
        private final int accountIndex;
        private final boolean rawDiffers;
        private String[] addresses;
        private byte[] nodeKey;

        Candidates(String account, String phrase, String canonical, int accountIndex) {
            this.account = account;
            this.phrase = phrase;
            this.canonical = canonical;
            this.accountIndex = accountIndex;
            this.rawDiffers = !phrase.equals(canonical);
        }

        /**
         * The m/44'/118'/0'/0/i address in Cosmos and eth-style form, then the eth-native
         * m/44'/60'/0'/0/i address (empty passphrase).
         */
        String[] addresses() {
            if (addresses == null) {
                byte[] seed = Bip39.toSeed(canonical, "");
                try {
                    byte[] pub118 = Hd.deriveSecp256k1(seed, "m/44'/118'/0'/0/" + accountIndex).publicKey;
                    byte[] pub60 = Hd.deriveSecp256k1(seed, "m/44'/60'/0'/0/" + accountIndex).publicKey;
                    addresses = new String[] {
                        Address.bytesToBech32(Hashing.ripemd160(Hashing.sha256(pub118)), "qor"),
                        ethAddress(pub118),
                        ethAddress(pub60),
                    };
                } finally {
                    Arrays.fill(seed, (byte) 0);
                }
            }
            return addresses;
        }

        boolean pathApplies() {
            String[] a = addresses();
            return account.equals(a[0]) || account.equals(a[1]);
        }

        /** The candidate key, or {@code null} for one the spec does not define here. */
        PqcKeypair candidate(PqcKeyRuleMatch m) {
            if (m.rule() == PqcKeyRule.PATH) {
                checkGeneration(m.generation());
                if (!pathApplies()) {
                    return null;
                }
                if (nodeKey == null) {
                    nodeKey = pqcPathRuleNodeKey(phrase, accountIndex);
                }
                return derivePqcPathRuleFromNodeKey(account, nodeKey, m.generation());
            }
            if (m.rule() == PqcKeyRule.RAW_SPELLING && !rawDiffers) {
                return null;
            }
            return derivePqcKeyByRule(account, phrase, m, accountIndex);
        }

        void wipe() {
            if (nodeKey != null) {
                Arrays.fill(nodeKey, (byte) 0);
            }
        }

        private static String ethAddress(byte[] compressed) {
            byte[] uncompressed = Hd.decompressPublicKey(compressed);
            byte[] hash = Hashing.keccak256(Arrays.copyOfRange(uncompressed, 1, uncompressed.length));
            return Address.bytesToBech32(Arrays.copyOfRange(hash, hash.length - 20, hash.length), "qor");
        }
    }

    private static ResolvedPqcKey found(
            PqcKeyRuleCache cache, String account, PqcKeyRuleMatch m, PqcKeypair kp) {
        if (cache != null) {
            cache.set(account, new PqcKeyRuleMatch(m.rule(), m.generation()));
        }
        return new ResolvedPqcKey(m.rule(), m.generation(), kp);
    }

    /**
     * Read the key registered for {@code address} ({@code GET
     * {restUrl}/qorechain/pqc/v1/account/{address}}) and find which rule and
     * generation of {@code phrase} produced it ({@link #resolvePqcKeyOffline}).
     *
     * <p>The REST answer is {@code {"found": false}} for an account without a key,
     * which throws {@link PqcKeyNotFoundException} ({@code "not-registered"}). Anything
     * else that is not readable (an HTTP error, no {@code found}, no key) is retried
     * once, then thrown: it is never read as "not registered".
     *
     * @throws PqcKeyNotFoundException when nothing matches or no key is registered.
     * @throws IllegalStateException when the registered key cannot be read.
     */
    public static ResolvedPqcKey resolvePqcKey(
            String restUrl, String address, String phrase, ResolveOptions opts) {
        ResolveOptions o = opts == null ? new ResolveOptions() : opts;
        String account = Authenticator.canonicalAccount(address);
        Authenticator.canonicalMnemonic(phrase);
        byte[] registered = fetchRegisteredPqcPublicKey(restUrl, account, o.timeoutMs);
        if (registered == null) {
            if (o.cache != null) {
                o.cache.remove(account);
            }
            throw new PqcKeyNotFoundException(account, REASON_NOT_REGISTERED);
        }
        return resolvePqcKeyOffline(account, phrase, registered, o);
    }

    /** {@link #resolvePqcKey(String, String, String, ResolveOptions)} with the defaults. */
    public static ResolvedPqcKey resolvePqcKey(String restUrl, String address, String phrase) {
        return resolvePqcKey(restUrl, address, phrase, null);
    }

    /**
     * The ML-DSA public key registered for {@code address} ({@code qor1} in either case,
     * or {@code 0x}, read as its {@code qor1} form), or {@code null} when the account
     * has none ({@code {"found": false}}). Unreadable answers are retried once, then
     * thrown. Not cached.
     *
     * @throws IllegalStateException "cannot read the registered PQC key of ..." when
     *     both attempts fail.
     */
    public static byte[] fetchRegisteredPqcPublicKey(String restUrl, String address, long timeoutMs) {
        Objects.requireNonNull(restUrl, "restUrl");
        String base = restUrl.replaceAll("/+$", "");
        String account = Authenticator.canonicalAccount(address);
        Http.Options http = new Http.Options();
        http.timeoutMs = timeoutMs;
        http.retries = 0; // the two attempts below are the only ones
        RestClient rest = new RestClient(base, http);
        RuntimeException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JsonNode body = rest.getPqcAccount(account);
                JsonNode found = body == null ? null : body.get("found");
                if (found == null || !found.isBoolean()) {
                    throw new IllegalStateException("no \"found\" field in the answer for " + account);
                }
                if (!found.asBoolean()) {
                    return null;
                }
                JsonNode acct = body.get("account");
                JsonNode pk = null;
                if (acct != null && acct.isObject()) {
                    pk = acct.get("public_key");
                    if (pk == null || pk.isNull()) {
                        pk = acct.get("publicKey");
                    }
                }
                if (pk == null || !pk.isTextual() || pk.asText().isEmpty()) {
                    throw new IllegalStateException("the answer for " + account + " carries no public key");
                }
                return Base64.getDecoder().decode(pk.asText().replace('-', '+').replace('_', '/'));
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new IllegalStateException(
                "cannot read the registered PQC key of " + account + ": " + last.getMessage(), last);
    }

    /** {@link #fetchRegisteredPqcPublicKey(String, String, long)} with a 30-second timeout. */
    public static byte[] fetchRegisteredPqcPublicKey(String restUrl, String address) {
        return fetchRegisteredPqcPublicKey(restUrl, address, 30000);
    }
}
