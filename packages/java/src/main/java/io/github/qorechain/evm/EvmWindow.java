package io.github.qorechain.evm;

import io.github.qorechain.address.Address;
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import java.math.BigInteger;
import qorechain.pqc.v1.Tx;

/**
 * The EVM authorisation window (chain v3.2.0): message composers with the
 * chain's {@code ValidateBasic} bounds checked locally.
 *
 * <p>From chain v3.2.0 an EVM transaction is admitted only from an account that
 * has <strong>both</strong> a registered post-quantum key <strong>and</strong> an
 * open, unexhausted window. Opening one is an ordinary Cosmos-lane protobuf
 * message that travels the normal hybrid signing path - the classical key alone
 * can never open a window - so an EVM wallet keeps working unmodified
 * <em>inside</em> a window.
 *
 * <p>Three traps, all of which a wallet gets wrong by default:
 *
 * <ol>
 *   <li><strong>Ordering.</strong> QoreChain unifies the identity, so the Cosmos
 *       sequence <em>is</em> the EVM nonce, and opening a window advances it
 *       (measured: nonce 2 before, 3 after). Open the window, THEN read the
 *       nonce, THEN sign the EVM transaction; the other order gives "nonce too
 *       low".
 *   <li><strong>{@code maxValue} bounds value plus fees.</strong> It counts the
 *       transferred value AND the maximum fee each admitted transaction could
 *       pay (gas limit × gas fee cap), because the holder of the classical key
 *       sets the gas price. Measured on the testnet: a 1,000 uqor transfer with
 *       a 21,000 gas limit at 112.5 gwei consumed 3,363 uqor of the window.
 *       wei→uqor rounds UP.
 *   <li><strong>Never print "about 24 hours" for 17280 blocks.</strong> The chain
 *       constant says so at 5s blocks, but no QoreChain network runs at 5s: the
 *       testnet is at ~1.03 s (≈ 5 hours), mainnet at ~3.1 s (≈ 15 hours). Say
 *       "up to 17280 blocks", or compute from the chain's recent block time.
 * </ol>
 *
 * <p>There is deliberately <strong>no automatic opening</strong> here: a window
 * is an explicit authorisation the user makes.
 */
public final class EvmWindow {

    private EvmWindow() {}

    /**
     * The largest lifetime a window may be opened for ({@code MaxEVMWindowBlocks}).
     * See trap 3: do not present it to a user as "24 hours".
     */
    public static final long MAX_BLOCKS = 17280L;

    /**
     * The largest number of EVM transactions a window may admit
     * ({@code MaxEVMWindowTxs}). Zero is refused: a window that admits nothing is
     * a mistake, not a policy.
     */
    public static final long MAX_TXS = 1000L;

    /** The REST route for one account's window. */
    public static String restPath(String address) {
        return "/qorechain/pqc/v1/evm_window/" + address;
    }

    /**
     * The most {@code allowed_targets} one window may list ({@code MaxEVMWindowTargets},
     * chain v3.2.3).
     */
    public static final int MAX_TARGETS = 16;

    /**
     * Where a window's transactions may go, built step by step:
     * {@code EvmWindow.scope().nativeOnly()}, {@code EvmWindow.scope().allowedTargets(list)},
     * or {@code EvmWindow.scope().unscoped()}, optionally followed by the chain v3.2.8
     * grants ({@link #validators}, {@link #stakingValidators}, {@link #ibcReceivers}).
     *
     * <p>A window must carry a scope: {@code nativeOnly} or a non-empty
     * {@code allowedTargets}. A window without either lets the classical key call any
     * contract with any calldata (and deploy contracts) until it expires or is used up,
     * so it is built only when {@link #unscoped} is called. {@code unscoped} together
     * with a scope is refused. The v3.2.8 grants do not count as scope: they do not
     * narrow where transfers and calls go.
     */
    public static final class Scope {
        private boolean nativeOnly;
        private java.util.List<String> allowedTargets = java.util.List.of();
        private java.util.List<String> validators = java.util.List.of();
        private java.util.List<String> stakingValidators = java.util.List.of();
        private java.util.List<String> ibcReceivers = java.util.List.of();
        private boolean unscoped;

        private Scope() {}

        /** Narrow the window to plain native transfers (chain v3.2.3). */
        public Scope nativeOnly() {
            this.nativeOnly = true;
            return this;
        }

        /**
         * Narrow the window to these recipients: {@code 0x} 20-byte addresses, at most
         * {@value EvmWindow#MAX_TARGETS}, no duplicates (chain v3.2.3). Contract creation is
         * refused.
         */
        public Scope allowedTargets(java.util.List<String> targets) {
            this.allowedTargets = orEmpty(targets);
            return this;
        }

        /** Contracts whose check of the account's signature counts for it (chain v3.2.8). */
        public Scope validators(java.util.List<String> list) {
            this.validators = orEmpty(list);
            return this;
        }

        /** Validators ({@code qorvaloper...}) staking may delegate to through the window (chain v3.2.8). */
        public Scope stakingValidators(java.util.List<String> list) {
            this.stakingValidators = orEmpty(list);
            return this;
        }

        /** ICS-20 destinations, each {@code "<source channel>/<receiver>"} (chain v3.2.8). */
        public Scope ibcReceivers(java.util.List<String> list) {
            this.ibcReceivers = orEmpty(list);
            return this;
        }

        /**
         * Open the window without {@code nativeOnly} or {@code allowedTargets}, on
         * purpose: the classical key may use it for any EVM call until it expires or is
         * used up. Not sent; it only lifts the scope requirement.
         */
        public Scope unscoped() {
            this.unscoped = true;
            return this;
        }

        public boolean isNativeOnly() {
            return nativeOnly;
        }

        public java.util.List<String> getAllowedTargets() {
            return allowedTargets;
        }

        public boolean isUnscoped() {
            return unscoped;
        }
    }

    /** Start a {@link Scope}. */
    public static Scope scope() {
        return new Scope();
    }

    /**
     * Require a window to say where its transactions may go: {@code nativeOnly}, or a
     * non-empty {@code allowedTargets}, unless {@code unscoped} asks for a window
     * without a scope on purpose; refuse {@code unscoped} together with a scope.
     *
     * @throws IllegalArgumentException when the rule is not met.
     */
    public static void requireScope(boolean nativeOnly, java.util.List<String> allowedTargets, boolean unscoped) {
        boolean scoped = nativeOnly || (allowedTargets != null && !allowedTargets.isEmpty());
        if (scoped && unscoped) {
            throw new IllegalArgumentException(
                    "open evm window: unscoped together with a scope (nativeOnly or allowedTargets);"
                            + " pass one or the other");
        }
        if (!scoped && !unscoped) {
            throw new IllegalArgumentException(
                    "open evm window: the window has no scope: use EvmWindow.scope().nativeOnly() or"
                            + " .allowedTargets(...), or .unscoped() to open a window the classical key"
                            + " may use for any EVM call");
        }
    }

    /**
     * Build a validated {@code MsgOpenEVMWindow}. {@code maxValueUqor} is an
     * integer amount of uqor as a decimal string (a {@code cosmos.Int} on the
     * wire, so it never passes through a float).
     *
     * <p>Every field is required: the chain refuses a missing one rather than
     * defaulting it. Opening replaces any existing window. The window must carry a
     * scope (see {@link Scope}); {@code nativeOnly} and {@code allowedTargets} need
     * chain v3.2.3 and the grants v3.2.8: a node below a field's version refuses a
     * message that sets it.
     *
     * @throws IllegalArgumentException if any bound or the scope rule is broken; the
     *     message names it.
     */
    public static TypedMessage open(String sender, long blocks, long maxTxs, String maxValueUqor, Scope scope) {
        return QorechainMessages.pqc.openEvmWindow(openMessage(sender, blocks, maxTxs, maxValueUqor, scope));
    }

    /**
     * Build a validated {@code MsgOpenEVMWindow} narrowed to plain native transfers
     * ({@code nativeOnly}) and/or to the recipients in {@code allowedTargets} (at
     * most 16), chain v3.2.3. At least one of the two must be set; for a window
     * without a scope use {@link #open} with {@code EvmWindow.scope().unscoped()}.
     * Both are new fields: a node below v3.2.3 refuses the whole transaction when
     * either is set, so use this only once the network has applied v3.2.3
     * ({@code ChainUpgrades.requireApplied}).
     */
    public static TypedMessage openScoped(
            String sender,
            long blocks,
            long maxTxs,
            String maxValueUqor,
            boolean nativeOnly,
            java.util.List<String> allowedTargets) {
        Scope scope = scope().allowedTargets(allowedTargets);
        if (nativeOnly) {
            scope.nativeOnly();
        }
        return open(sender, blocks, maxTxs, maxValueUqor, scope);
    }

    /**
     * Build a validated {@code MsgOpenEVMWindow} with the chain v3.2.8 policy fields
     * (each list optional; {@code null} or empty leaves it unset):
     *
     * <ul>
     *   <li>{@code validators}: contracts ({@code 0x} 20-byte addresses) whose check of
     *       the account's signature counts for its own actions (a validator module or
     *       an ERC-4337 entry point).
     *   <li>{@code stakingValidators}: the validators ({@code qorvaloper...}) the
     *       account's stake may be delegated or redelegated to through the window.
     *   <li>{@code ibcReceivers}: the destinations native QOR may be sent to with the
     *       ICS-20 precompile, each {@code "<source channel>/<receiver>"}, e.g.
     *       {@code "channel-0/cosmos1..."}.
     * </ul>
     *
     * <p>Standard precompile methods are deny-by-default through a window: staking
     * delegate/redelegate need {@code stakingValidators}, ICS-20 transfers need
     * {@code ibcReceivers}, and undelegate, governance votes and withdraw-address
     * changes are refused through the window (send them as PQC-signed Cosmos
     * transactions). Rotating, migrating or re-registering the PQC key closes the
     * window. A node below v3.2.8 does not honour these fields.
     *
     * <p>{@code nativeOnly} or a non-empty {@code allowedTargets} is required; for a
     * window without a scope use {@link #open} with {@code EvmWindow.scope().unscoped()}.
     */
    public static TypedMessage openWithPolicy(
            String sender,
            long blocks,
            long maxTxs,
            String maxValueUqor,
            boolean nativeOnly,
            java.util.List<String> allowedTargets,
            java.util.List<String> validators,
            java.util.List<String> stakingValidators,
            java.util.List<String> ibcReceivers) {
        Scope scope =
                scope().allowedTargets(allowedTargets)
                        .validators(validators)
                        .stakingValidators(stakingValidators)
                        .ibcReceivers(ibcReceivers);
        if (nativeOnly) {
            scope.nativeOnly();
        }
        return open(sender, blocks, maxTxs, maxValueUqor, scope);
    }

    private static java.util.List<String> orEmpty(java.util.List<String> l) {
        return l == null ? java.util.List.of() : l;
    }

    /**
     * The same as {@link #open} , returning the bare protobuf message. The chain
     * compares the sender exactly, so an all upper-case sender is sent lower-cased
     * and a mixed-case one is refused.
     */
    public static Tx.MsgOpenEVMWindow openMessage(
            String sender, long blocks, long maxTxs, String maxValueUqor, Scope scope) {
        if (scope == null) {
            throw new IllegalArgumentException(
                    "open evm window: scope is required (EvmWindow.scope().nativeOnly(),"
                            + " .allowedTargets(...) or .unscoped())");
        }
        Tx.MsgOpenEVMWindow msg =
                Tx.MsgOpenEVMWindow.newBuilder()
                        .setSender(normalizeSender(sender))
                        .setBlocks(blocks)
                        .setMaxTxs(maxTxs)
                        .setMaxValue(maxValueUqor == null ? "" : maxValueUqor.trim())
                        .setNativeOnly(scope.nativeOnly)
                        .addAllAllowedTargets(scope.allowedTargets)
                        .addAllValidators(scope.validators)
                        .addAllStakingValidators(scope.stakingValidators)
                        .addAllIbcReceivers(scope.ibcReceivers)
                        .build();
        validateOpen(msg);
        requireScope(scope.nativeOnly, scope.allowedTargets, scope.unscoped);
        return msg;
    }

    /**
     * Build a validated {@code MsgCloseEVMWindow}. Closing takes effect in the
     * same block. An all upper-case sender is sent lower-cased and a mixed-case
     * one is refused.
     *
     * @throws IllegalArgumentException if the sender is not a {@code qor} address.
     */
    public static TypedMessage close(String sender) {
        return QorechainMessages.pqc.closeEvmWindow(closeMessage(sender));
    }

    /** The same as {@link #close} , returning the bare protobuf message. */
    public static Tx.MsgCloseEVMWindow closeMessage(String sender) {
        Tx.MsgCloseEVMWindow msg =
                Tx.MsgCloseEVMWindow.newBuilder().setSender(normalizeSender(sender)).build();
        validateClose(msg);
        return msg;
    }

    /**
     * Mirror the chain's {@code ValidateBasic} for {@code MsgOpenEVMWindow} so a
     * caller fails fast, locally, instead of paying for a refused transaction:
     * sender is a valid {@code qor} bech32 address, {@code blocks} is in
     * 1..{@value #MAX_BLOCKS}, {@code max_txs} is in 1..{@value #MAX_TXS}, and
     * {@code max_value} is a positive integer amount of uqor.
     */
    public static void validateOpen(Tx.MsgOpenEVMWindow msg) {
        if (msg == null) {
            throw new IllegalArgumentException("open evm window: message is null");
        }
        validateSender(msg.getSender());
        long blocks = msg.getBlocks();
        if (blocks < 1 || blocks > MAX_BLOCKS) {
            throw new IllegalArgumentException(
                    "open evm window: blocks must be between 1 and "
                            + MAX_BLOCKS
                            + " (MaxEVMWindowBlocks), got "
                            + blocks);
        }
        long maxTxs = msg.getMaxTxs();
        if (maxTxs < 1 || maxTxs > MAX_TXS) {
            throw new IllegalArgumentException(
                    "open evm window: max_txs must be between 1 and "
                            + MAX_TXS
                            + " (MaxEVMWindowTxs), got "
                            + maxTxs);
        }
        String raw = msg.getMaxValue();
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException(
                    "open evm window: max_value is required (an integer amount of uqor greater than 0)");
        }
        BigInteger value;
        try {
            value = new BigInteger(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "open evm window: max_value \"" + raw + "\" is not an integer amount of uqor");
        }
        if (value.signum() <= 0) {
            throw new IllegalArgumentException(
                    "open evm window: max_value must be greater than 0 uqor, got " + value);
        }
        if (msg.getAllowedTargetsCount() > MAX_TARGETS) {
            throw new IllegalArgumentException(
                    "open evm window: allowed_targets lists " + msg.getAllowedTargetsCount()
                            + " addresses, the maximum is " + MAX_TARGETS);
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String t : msg.getAllowedTargetsList()) {
            if (!t.matches("^0x[0-9a-fA-F]{40}$")) {
                throw new IllegalArgumentException(
                        "open evm window: allowed_targets: \"" + t + "\" is not a 0x-prefixed 20-byte address");
            }
            if (!seen.add(t.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException("open evm window: allowed_targets lists " + t + " more than once");
            }
        }
        java.util.Set<String> seenValidators = new java.util.HashSet<>();
        for (String v : msg.getValidatorsList()) {
            if (!v.matches("^0x[0-9a-fA-F]{40}$")) {
                throw new IllegalArgumentException(
                        "open evm window: validators: \"" + v + "\" is not a 0x-prefixed 20-byte address");
            }
            if (!seenValidators.add(v.toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException("open evm window: validators lists " + v + " more than once");
            }
        }
        java.util.Set<String> seenStaking = new java.util.HashSet<>();
        for (String v : msg.getStakingValidatorsList()) {
            if (!Address.isValidValidatorAddress(v)) {
                throw new IllegalArgumentException(
                        "open evm window: staking_validators: \"" + v + "\" is not a qorvaloper address");
            }
            if (!seenStaking.add(v)) {
                throw new IllegalArgumentException("open evm window: staking_validators lists " + v + " more than once");
            }
        }
        java.util.Set<String> seenIbc = new java.util.HashSet<>();
        for (String r : msg.getIbcReceiversList()) {
            int slash = r.indexOf('/');
            // The chain's ParseIBCReceiver: 1 to 256 characters, no whitespace or
            // comma, a "/" with text on both sides.
            if (r.isEmpty() || r.length() > 256 || slash <= 0 || slash == r.length() - 1
                    || r.chars().anyMatch(c -> Character.isWhitespace(c) || c == ',')) {
                throw new IllegalArgumentException("open evm window: ibc_receivers: \"" + r
                        + "\" is not \"<source channel>/<receiver>\" (e.g. \"channel-0/cosmos1...\")");
            }
            if (!seenIbc.add(r)) {
                throw new IllegalArgumentException("open evm window: ibc_receivers lists " + r + " more than once");
            }
        }
    }

    /** Mirror the chain's {@code ValidateBasic} for {@code MsgCloseEVMWindow}. */
    public static void validateClose(Tx.MsgCloseEVMWindow msg) {
        if (msg == null) {
            throw new IllegalArgumentException("close evm window: message is null");
        }
        validateSender(msg.getSender());
    }

    /**
     * The sender of an EVM window or delegation consent message in the form the
     * chain expects. The chain compares the sender string exactly, so an all
     * upper-case bech32 address is lower-cased; a mixed-case one is refused (bech32
     * does not allow mixed case, BIP-173). The result must be a valid {@code qor}
     * account address (20 or 32 bytes).
     *
     * @throws IllegalArgumentException if the sender is empty, mixed case or not a
     *     {@code qor} account address.
     */
    static String normalizeSender(String sender) {
        if (sender == null || sender.isEmpty()) {
            throw new IllegalArgumentException("evm window: sender is required");
        }
        String lower = sender.toLowerCase(java.util.Locale.ROOT);
        if (!sender.equals(lower) && !sender.equals(sender.toUpperCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException(
                    "evm window: sender \"" + sender
                            + "\" is mixed case: bech32 does not allow mixed case (BIP-173)");
        }
        try {
            Address.validateAccountAddress(lower);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "evm window: sender \"" + lower + "\" is not a valid qor bech32 address: "
                            + e.getMessage(),
                    e);
        }
        return lower;
    }

    private static void validateSender(String sender) {
        if (sender == null || sender.isEmpty()) {
            throw new IllegalArgumentException("evm window: sender is required");
        }
        if (!Address.isValidAccountAddress(sender)) {
            throw new IllegalArgumentException(
                    "evm window: sender \"" + sender + "\" is not a valid qor bech32 address");
        }
    }
}
