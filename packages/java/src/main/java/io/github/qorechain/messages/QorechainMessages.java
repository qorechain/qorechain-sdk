package io.github.qorechain.messages;

/**
 * Typed composers for every QoreChain custom-module {@code Msg}.
 *
 * <p>Each method wraps an already-built protobuf message in a {@link TypedMessage}
 * carrying the correct on-chain type URL, ready to feed into the tx builder. The
 * methods are grouped by module to mirror the other-language SDKs (e.g.
 * {@code QorechainMessages.amm.createPool(msg)}).
 */
public final class QorechainMessages {

    private QorechainMessages() {}

    /** AMM module composers. */
    public static final class amm {
        private amm() {}

        public static TypedMessage createPool(qorechain.amm.v1.Tx.MsgCreatePool m) {
            return new TypedMessage("/qorechain.amm.v1.MsgCreatePool", m);
        }

        public static TypedMessage addLiquidity(qorechain.amm.v1.Tx.MsgAddLiquidity m) {
            return new TypedMessage("/qorechain.amm.v1.MsgAddLiquidity", m);
        }

        public static TypedMessage removeLiquidity(qorechain.amm.v1.Tx.MsgRemoveLiquidity m) {
            return new TypedMessage("/qorechain.amm.v1.MsgRemoveLiquidity", m);
        }

        public static TypedMessage swapExactIn(qorechain.amm.v1.Tx.MsgSwapExactIn m) {
            return new TypedMessage("/qorechain.amm.v1.MsgSwapExactIn", m);
        }

        public static TypedMessage swapExactOut(qorechain.amm.v1.Tx.MsgSwapExactOut m) {
            return new TypedMessage("/qorechain.amm.v1.MsgSwapExactOut", m);
        }

        public static TypedMessage pausePool(qorechain.amm.v1.Tx.MsgPausePool m) {
            return new TypedMessage("/qorechain.amm.v1.MsgPausePool", m);
        }

        public static TypedMessage resumePool(qorechain.amm.v1.Tx.MsgResumePool m) {
            return new TypedMessage("/qorechain.amm.v1.MsgResumePool", m);
        }
    }

    /** Bridge module composers. */
    public static final class bridge {
        private bridge() {}

        public static TypedMessage bridgeDeposit(qorechain.bridge.v1.Tx.MsgBridgeDeposit m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgBridgeDeposit", m);
        }

        public static TypedMessage bridgeWithdraw(qorechain.bridge.v1.Tx.MsgBridgeWithdraw m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgBridgeWithdraw", m);
        }

        /**
         * Register a bridge validator. From chain v3.2.4 the registration carries
         * {@code proof_of_possession}: the PQC key's own signature in the x/pqc
         * format with the validator address as the account, from
         * {@code KeyIntegrity.signProofOfPossession(chainId, validatorAddress, keypair)}.
         */
        public static TypedMessage registerBridgeValidator(
                qorechain.bridge.v1.Tx.MsgRegisterBridgeValidator m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgRegisterBridgeValidator", m);
        }

        public static TypedMessage bridgeAttestation(qorechain.bridge.v1.Tx.MsgBridgeAttestation m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgBridgeAttestation", m);
        }

        public static TypedMessage updateEthLightClient(
                qorechain.bridge.v1.Tx.MsgUpdateEthLightClient m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgUpdateEthLightClient", m);
        }

        public static TypedMessage updateChainConfig(
                qorechain.bridge.v1.Tx.MsgUpdateChainConfig m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgUpdateChainConfig", m);
        }

        public static TypedMessage setVerifierBootstrap(
                qorechain.bridge.v1.Tx.MsgSetVerifierBootstrap m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgSetVerifierBootstrap", m);
        }

        /**
         * {@code MsgUpdateCircuitBreakerLimits} (chain v3.2.2) - a chain's
         * single-transfer and daily limits in its base unit, "0" = unlimited.
         * Bridge admin, qcb_bridge licence holder, or governance.
         */
        public static TypedMessage updateCircuitBreakerLimits(
                qorechain.bridge.v1.Tx.MsgUpdateCircuitBreakerLimits m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgUpdateCircuitBreakerLimits", m);
        }

        /**
         * {@code MsgQCBWithdraw} (chain v3.2.9): escrows {@code amount} plus the route
         * fee and queues the release to {@code recipient} (hex32) on the counterparty
         * chain. {@code token} is the asset's hex32 id from the route's asset list.
         * Needs the sender's hybrid signature and a canonical bech32 sender. Prefer
         * {@link io.github.qorechain.bridge.Qcb#withdraw}, which checks the formats.
         */
        public static TypedMessage qcbWithdraw(qorechain.bridge.v1.Qcb.MsgQCBWithdraw m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgQCBWithdraw", m);
        }

        /**
         * {@code MsgQCBCancelWithdrawal} (chain v3.2.9): cancel a QCB withdrawal that has
         * not been released; {@code subject} is the withdrawal's hex32 digest. The
         * escrow is refunded.
         */
        public static TypedMessage qcbCancelWithdrawal(qorechain.bridge.v1.Qcb.MsgQCBCancelWithdrawal m) {
            return new TypedMessage("/qorechain.bridge.v1.MsgQCBCancelWithdrawal", m);
        }
    }

    /** RDK (rollup development kit) module composers. */
    public static final class rdk {
        private rdk() {}

        public static TypedMessage createRollup(qorechain.rdk.v1.Tx.MsgCreateRollup m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgCreateRollup", m);
        }

        /**
         * {@code MsgSubmitBatch}. From chain v3.2.0 only the rollup's own sequencer may
         * settle: the sender must be {@code SequencerConfig.SequencerAddress}, falling
         * back to the rollup's {@code Creator} when no sequencer is configured. Anyone
         * else is refused with {@code ErrUnauthorized} ("%s may not settle batches for
         * rollup %s"). Batches must also extend the chain by index - an existing index
         * cannot be overwritten.
         */
        public static TypedMessage submitBatch(qorechain.rdk.v1.Tx.MsgSubmitBatch m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgSubmitBatch", m);
        }

        public static TypedMessage challengeBatch(qorechain.rdk.v1.Tx.MsgChallengeBatch m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgChallengeBatch", m);
        }

        public static TypedMessage resolveChallenge(qorechain.rdk.v1.Tx.MsgResolveChallenge m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgResolveChallenge", m);
        }

        /**
         * {@code MsgPauseRollup}. From chain v3.2.0 the chain enforces what the field name
         * always implied: only the rollup's creator may send it.
         */
        public static TypedMessage pauseRollup(qorechain.rdk.v1.Tx.MsgPauseRollup m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgPauseRollup", m);
        }

        /**
         * {@code MsgResumeRollup}. From chain v3.2.0 the chain enforces what the field name
         * always implied: only the rollup's creator may send it.
         */
        public static TypedMessage resumeRollup(qorechain.rdk.v1.Tx.MsgResumeRollup m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgResumeRollup", m);
        }

        /**
         * {@code MsgStopRollup}. From chain v3.2.0 the chain enforces what the field name
         * always implied: only the rollup's creator may send it.
         */
        public static TypedMessage stopRollup(qorechain.rdk.v1.Tx.MsgStopRollup m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgStopRollup", m);
        }

        public static TypedMessage executeWithdrawal(
                qorechain.rdk.v1.Tx.MsgExecuteWithdrawal m) {
            return new TypedMessage("/qorechain.rdk.v1.MsgExecuteWithdrawal", m);
        }

        /** The REST route of the rdk parameters in force. */
        public static final String PARAMS_PATH = "/qorechain/rdk/v1/params";

        /**
         * {@code MsgUpdateParams} (chain v3.2.5) - governance: replace the rdk
         * parameters wholesale. {@code rollup_creation_burn_rate} is a decimal in
         * [0, 1); {@code default_challenge_window} is in seconds.
         *
         * <p>Every field must be set: one at zero is refused as missing
         * ({@link ParamsUpdates}); use {@link #updateParams(qorechain.rdk.v1.Tx.MsgUpdateParams, java.util.Set)}
         * to send a zero on purpose. Build a proposal with
         * {@link #updateParamsFromCurrent}.
         *
         * @throws IllegalArgumentException naming the problem.
         */
        public static TypedMessage updateParams(qorechain.rdk.v1.Tx.MsgUpdateParams m) {
            return updateParams(m, java.util.Set.of());
        }

        /**
         * As {@link #updateParams(qorechain.rdk.v1.Tx.MsgUpdateParams)}, with the fields
         * (proto names, e.g. {@code "min_submitter_bond"}) meant to be zero listed in
         * {@code explicitZero}. Zero means the chain default for the v3.2.8 fields 9..14.
         */
        public static TypedMessage updateParams(
                qorechain.rdk.v1.Tx.MsgUpdateParams m, java.util.Set<String> explicitZero) {
            if (m.getAuthority().isEmpty()) {
                throw new IllegalArgumentException("authority (the governance module account) is required");
            }
            ParamsUpdates.requireAll("rdk MsgUpdateParams", m, java.util.Set.of("authority"), explicitZero,
                    "rdk.updateParamsFromCurrent");
            if (m.getMinStakeForRollup() < 0) {
                throw new IllegalArgumentException("min_stake_for_rollup must be non-negative");
            }
            java.math.BigDecimal rate;
            try {
                rate = new java.math.BigDecimal(m.getRollupCreationBurnRate());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "rollup_creation_burn_rate \"" + m.getRollupCreationBurnRate() + "\" is not a decimal");
            }
            if (rate.signum() < 0 || rate.compareTo(java.math.BigDecimal.ONE) >= 0) {
                throw new IllegalArgumentException("rollup_creation_burn_rate must be in [0, 1)");
            }
            return new TypedMessage("/qorechain.rdk.v1.MsgUpdateParams", m);
        }

        /**
         * The way to build an rdk params proposal: read the parameters in force from
         * {@value #PARAMS_PATH}, apply {@code changes} (proto field name to value, e.g.
         * {@code Map.of("max_rollups", 200)}) and compose the update. Every field not
         * changed keeps its current value.
         */
        public static TypedMessage updateParamsFromCurrent(
                io.github.qorechain.query.RestClient rest, String authority, java.util.Map<String, ?> changes) {
            return updateParamsFromCurrent(rest.get(PARAMS_PATH), authority, changes);
        }

        /** {@link #updateParamsFromCurrent(io.github.qorechain.query.RestClient, String, java.util.Map)} from a fetched body. */
        public static TypedMessage updateParamsFromCurrent(
                com.fasterxml.jackson.databind.JsonNode current, String authority, java.util.Map<String, ?> changes) {
            var b = qorechain.rdk.v1.Tx.MsgUpdateParams.newBuilder().setAuthority(authority == null ? "" : authority);
            com.fasterxml.jackson.databind.JsonNode p = current == null ? null : current.get("params");
            if (p == null || !p.isObject()) {
                throw new IllegalArgumentException("rdk params query: no params object in the answer");
            }
            ParamsUpdates.applyJson(b, p, java.util.Set.of("authority"));
            ParamsUpdates.applyChanges("rdk MsgUpdateParams", b, changes);
            return updateParams(b.build(), ParamsUpdates.allFieldNames(b));
        }
    }

    /** Multilayer module composers. */
    public static final class multilayer {
        private multilayer() {}

        public static TypedMessage registerSidechain(
                qorechain.multilayer.v1.Tx.MsgRegisterSidechain m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgRegisterSidechain", m);
        }

        public static TypedMessage registerPaychain(
                qorechain.multilayer.v1.Tx.MsgRegisterPaychain m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgRegisterPaychain", m);
        }

        public static TypedMessage anchorState(qorechain.multilayer.v1.Tx.MsgAnchorState m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgAnchorState", m);
        }

        public static TypedMessage routeTransaction(
                qorechain.multilayer.v1.Tx.MsgRouteTransaction m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgRouteTransaction", m);
        }

        public static TypedMessage updateLayerStatus(
                qorechain.multilayer.v1.Tx.MsgUpdateLayerStatus m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgUpdateLayerStatus", m);
        }

        public static TypedMessage challengeAnchor(
                qorechain.multilayer.v1.Tx.MsgChallengeAnchor m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgChallengeAnchor", m);
        }

        /** {@code MsgUpdateParams} (chain v3.2.2) - replaces the parameters wholesale. Governance only. */
        public static TypedMessage updateParams(qorechain.multilayer.v1.Tx.MsgUpdateParams m) {
            return new TypedMessage("/qorechain.multilayer.v1.MsgUpdateParams", m);
        }
    }

    /** PQC module composers. */
    public static final class pqc {
        private pqc() {}

        public static TypedMessage registerPqcKey(qorechain.pqc.v1.Tx.MsgRegisterPQCKey m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgRegisterPQCKey", m);
        }

        public static TypedMessage registerPqcKeyV2(qorechain.pqc.v1.Tx.MsgRegisterPQCKeyV2 m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgRegisterPQCKeyV2", m);
        }

        public static TypedMessage migratePqcKey(qorechain.pqc.v1.Tx.MsgMigratePQCKey m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgMigratePQCKey", m);
        }

        public static TypedMessage rotatePqcKey(qorechain.pqc.v1.Tx.MsgRotatePQCKey m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgRotatePQCKey", m);
        }

        public static TypedMessage deprecateAlgorithm(
                qorechain.pqc.v1.Tx.MsgDeprecateAlgorithm m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgDeprecateAlgorithm", m);
        }

        public static TypedMessage disableAlgorithm(qorechain.pqc.v1.Tx.MsgDisableAlgorithm m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgDisableAlgorithm", m);
        }

        /**
         * {@code MsgOpenEVMWindow} - the Cosmos-lane authorisation an account needs
         * before the chain admits any EVM transaction from it (chain v3.2.0). It is
         * an ordinary protobuf message travelling the normal hybrid signing path, so
         * the classical key alone can never open a window.
         *
         * <p>This plain wrapper checks nothing: a message without {@code native_only}
         * or {@code allowed_targets} is an unscoped window the classical key may use for
         * any EVM call. Prefer {@link io.github.qorechain.evm.EvmWindow#open} , which
         * checks the chain's {@code ValidateBasic} bounds locally and requires a scope
         * unless {@code EvmWindow.scope().unscoped()} asks for none. Opening replaces any existing
         * window and advances the account sequence - which on QoreChain is also the
         * EVM nonce: open the window, THEN read the nonce, THEN sign the EVM tx.
         */
        public static TypedMessage openEvmWindow(qorechain.pqc.v1.Tx.MsgOpenEVMWindow m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgOpenEVMWindow", m);
        }

        /** {@code MsgCloseEVMWindow} - revokes the sender's window in the same block. */
        public static TypedMessage closeEvmWindow(qorechain.pqc.v1.Tx.MsgCloseEVMWindow m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgCloseEVMWindow", m);
        }

        /**
         * {@code MsgOpenSVMWindow} (chain v3.2.9): let one ed25519 (Solana) key sign
         * Solana transactions for the account, bounded by blocks, count and native
         * outflow. Prefer {@link io.github.qorechain.pqc.SvmWindow#open}, which checks
         * the bounds and the key proof first.
         */
        public static TypedMessage openSvmWindow(qorechain.pqc.v1.Tx.MsgOpenSVMWindow m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgOpenSVMWindow", m);
        }

        /** {@code MsgCloseSVMWindow} (chain v3.2.9) - revokes the sender's SVM window at once. */
        public static TypedMessage closeSvmWindow(qorechain.pqc.v1.Tx.MsgCloseSVMWindow m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgCloseSVMWindow", m);
        }

        /**
         * {@code MsgProvePQCKeyPossession} - proves possession of the sender's already
         * registered key without registering it again; the record is marked
         * {@code possession_proven}. Sent hybrid-signed by that account. Use
         * {@link io.github.qorechain.pqc.PqcDx#buildProvePqcKeyPossessionMsg} to sign the
         * proof, or {@link io.github.qorechain.pqc.PqcDx#ensurePqcPossessionProven}.
         */
        public static TypedMessage provePqcKeyPossession(qorechain.pqc.v1.Tx.MsgProvePQCKeyPossession m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgProvePQCKeyPossession", m);
        }

        /**
         * {@code MsgAuthorizeEVMDelegation} (chain v3.2.2) - the sender's
         * post-quantum consent to one EIP-7702 delegation of its own account. Use
         * {@link io.github.qorechain.evm.EvmDelegation#authorize} to get the bounds
         * checked first.
         */
        public static TypedMessage authorizeEvmDelegation(
                qorechain.pqc.v1.Tx.MsgAuthorizeEVMDelegation m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgAuthorizeEVMDelegation", m);
        }

        /** {@code MsgClearEVMDelegation} (chain v3.2.2) - removes the sender's installed delegation. */
        public static TypedMessage clearEvmDelegation(qorechain.pqc.v1.Tx.MsgClearEVMDelegation m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgClearEVMDelegation", m);
        }

        /**
         * {@code MsgRegisterKEMKey} (chain v3.2.5) - publish or replace the sender's
         * KEM public key (ML-KEM-1024 is algorithm 2). Always needs the hybrid
         * signature. The key is checked first
         * ({@link io.github.qorechain.pqc.KemRegistry#validatePublicKey}).
         *
         * @throws IllegalArgumentException naming the problem.
         */
        public static TypedMessage registerKemKey(qorechain.pqc.v1.Tx.MsgRegisterKEMKey m) {
            io.github.qorechain.pqc.KemRegistry.validatePublicKey(
                    m.getAlgorithmId(), m.getPublicKey().toByteArray());
            return new TypedMessage("/qorechain.pqc.v1.MsgRegisterKEMKey", m);
        }

        /** {@code MsgRemoveKEMKey} (chain v3.2.5) - withdraw the sender's KEM key. Hybrid signature only. */
        public static TypedMessage removeKemKey(qorechain.pqc.v1.Tx.MsgRemoveKEMKey m) {
            return new TypedMessage("/qorechain.pqc.v1.MsgRemoveKEMKey", m);
        }
    }

    /** SVM module composers. */
    public static final class svm {
        private svm() {}

        public static TypedMessage deployProgram(qorechain.svm.v1.Tx.MsgDeployProgram m) {
            return new TypedMessage("/qorechain.svm.v1.MsgDeployProgram", m);
        }

        public static TypedMessage createAccount(qorechain.svm.v1.Tx.MsgCreateAccount m) {
            return new TypedMessage("/qorechain.svm.v1.MsgCreateAccount", m);
        }

        public static TypedMessage executeProgram(qorechain.svm.v1.Tx.MsgExecuteProgram m) {
            return new TypedMessage("/qorechain.svm.v1.MsgExecuteProgram", m);
        }

        public static TypedMessage registerSvmPqcKey(qorechain.svm.v1.Tx.MsgRegisterSVMPQCKey m) {
            return new TypedMessage("/qorechain.svm.v1.MsgRegisterSVMPQCKey", m);
        }

        /**
         * {@code MsgSolanaTransaction} (chain v3.2.9): carry one Solana wire-format
         * transaction (legacy or v0, signed) through consensus. The relayer signs the
         * Cosmos envelope and pays its gas; the ed25519 signatures inside authorise the
         * transaction. Top-level only: refused under authz or from a contract.
         */
        public static TypedMessage solanaTransaction(qorechain.svm.v1.Tx.MsgSolanaTransaction m) {
            return new TypedMessage("/qorechain.svm.v1.MsgSolanaTransaction", m);
        }

        /**
         * {@code MsgUpdateParams} - replace the SVM runtime parameters wholesale
         * (chain v3.1.97).
         *
         * <p>A GOVERNANCE message: {@code authority} must be the governance module
         * account, so it only lands through a passed proposal. It is the transaction that
         * can turn the SVM lane on or off ({@code params.enabled}) without a binary
         * release.
         *
         * <p>Every field of {@code params} must be set: one at zero (or {@code false})
         * is refused as missing ({@link ParamsUpdates}), because leaving out a v3.2.8
         * field ({@code max_custody_uqor}, {@code max_custody_hard_uqor},
         * {@code max_account_excess_uqor}) would remove that custody ceiling. Name the
         * fields meant to be zero in {@code explicitZero}. {@code enabled = true} with
         * {@code max_custody_hard_uqor == 0} is refused. The chain has no REST params
         * route for svm, so copy the current values from the chain's genesis export or
         * the last params proposal.
         *
         * @throws IllegalArgumentException naming the problem.
         */
        public static TypedMessage updateParams(qorechain.svm.v1.Tx.MsgUpdateParams m) {
            return updateParams(m, java.util.Set.of());
        }

        /** As {@link #updateParams(qorechain.svm.v1.Tx.MsgUpdateParams)}, with deliberate zeros named. */
        public static TypedMessage updateParams(
                qorechain.svm.v1.Tx.MsgUpdateParams m, java.util.Set<String> explicitZero) {
            if (m.getAuthority().isEmpty()) {
                throw new IllegalArgumentException("authority (the governance module account) is required");
            }
            if (!m.hasParams()) {
                throw new IllegalArgumentException("svm MsgUpdateParams: params is required");
            }
            ParamsUpdates.requireAll("svm MsgUpdateParams", m.getParams(), java.util.Set.of(), explicitZero,
                    "the current svm params");
            if (m.getParams().getEnabled() && m.getParams().getMaxCustodyHardUqor() == 0) {
                throw new IllegalArgumentException(
                        "governance must set a hard custody ceiling before opening the lane"
                                + " (enabled = true needs max_custody_hard_uqor > 0)");
            }
            return new TypedMessage("/qorechain.svm.v1.MsgUpdateParams", m);
        }

        /** REST path of the svm parameters (chain v3.2.8). */
        public static final String PARAMS_PATH = "/qorechain/svm/v1/params";

        /**
         * The way to build an svm params proposal: read the parameters from
         * {@value #PARAMS_PATH} (chain v3.2.8; {@code enabled} is reported as in force),
         * apply {@code changes} (proto field name to value) and compose the update.
         * Every field must be in the answer, or a missing one would become zero.
         */
        public static TypedMessage updateParamsFromCurrent(
                io.github.qorechain.query.RestClient rest, String authority, java.util.Map<String, ?> changes) {
            return updateParamsFromCurrent(rest.get(PARAMS_PATH), authority, changes);
        }

        /** {@link #updateParamsFromCurrent(io.github.qorechain.query.RestClient, String, java.util.Map)} from a fetched body. */
        public static TypedMessage updateParamsFromCurrent(
                com.fasterxml.jackson.databind.JsonNode current, String authority, java.util.Map<String, ?> changes) {
            com.fasterxml.jackson.databind.JsonNode p = current == null ? null : current.get("params");
            if (p == null || !p.isObject()) {
                throw new IllegalArgumentException("svm params query: no params object in the answer");
            }
            var pb = qorechain.svm.v1.Tx.SVMParams.newBuilder();
            java.util.Set<String> given = ParamsUpdates.applyJson(pb, p, java.util.Set.of());
            java.util.Set<String> missing = new java.util.TreeSet<>(ParamsUpdates.allFieldNames(pb));
            missing.removeAll(given);
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException("svm params query: the answer lacks " + String.join(", ", missing)
                        + " (a node before v3.2.8?)");
            }
            ParamsUpdates.applyChanges("svm MsgUpdateParams", pb, changes);
            var m = qorechain.svm.v1.Tx.MsgUpdateParams.newBuilder()
                    .setAuthority(authority == null ? "" : authority).setParams(pb).build();
            return updateParams(m, ParamsUpdates.allFieldNames(pb));
        }
    }

    /** Light-node module composers. */
    public static final class lightnode {
        private lightnode() {}

        public static TypedMessage registerLightNode(
                qorechain.lightnode.v1.Tx.MsgRegisterLightNode m) {
            return new TypedMessage("/qorechain.lightnode.v1.MsgRegisterLightNode", m);
        }

        public static TypedMessage heartbeat(qorechain.lightnode.v1.Tx.MsgHeartbeat m) {
            return new TypedMessage("/qorechain.lightnode.v1.MsgHeartbeat", m);
        }

        public static TypedMessage deregisterLightNode(
                qorechain.lightnode.v1.Tx.MsgDeregisterLightNode m) {
            return new TypedMessage("/qorechain.lightnode.v1.MsgDeregisterLightNode", m);
        }

        public static TypedMessage claimLightNodeRewards(
                qorechain.lightnode.v1.Tx.MsgClaimLightNodeRewards m) {
            return new TypedMessage("/qorechain.lightnode.v1.MsgClaimLightNodeRewards", m);
        }
    }

    /** License module composers. */
    public static final class license {
        private license() {}

        public static TypedMessage grantLicense(qorechain.license.v1.Tx.MsgGrantLicense m) {
            return new TypedMessage("/qorechain.license.v1.MsgGrantLicense", m);
        }

        public static TypedMessage revokeLicense(qorechain.license.v1.Tx.MsgRevokeLicense m) {
            return new TypedMessage("/qorechain.license.v1.MsgRevokeLicense", m);
        }

        public static TypedMessage suspendLicense(qorechain.license.v1.Tx.MsgSuspendLicense m) {
            return new TypedMessage("/qorechain.license.v1.MsgSuspendLicense", m);
        }

        public static TypedMessage resumeLicense(qorechain.license.v1.Tx.MsgResumeLicense m) {
            return new TypedMessage("/qorechain.license.v1.MsgResumeLicense", m);
        }

        /** {@code MsgUpdateAuthority} (chain v3.2.3) - replaces the licence grant authority. Governance only. */
        public static TypedMessage updateAuthority(qorechain.license.v1.Tx.MsgUpdateAuthority m) {
            return new TypedMessage("/qorechain.license.v1.MsgUpdateAuthority", m);
        }
    }

    /** Abstract-account module composers. */
    public static final class abstractaccount {
        private abstractaccount() {}

        public static TypedMessage createAbstractAccount(
                qorechain.abstractaccount.v1.Tx.MsgCreateAbstractAccount m) {
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgCreateAbstractAccount", m);
        }

        /**
         * Set an account's spending rules. Owner-signed. The rules are checked
         * first ({@link SpendingRules#validate}): an enabled rule that bounds
         * nothing, or a denom limit that sets no amount, is refused here rather
         * than stored as a limit that limits nothing.
         *
         * @throws IllegalArgumentException naming the rule and the problem.
         */
        public static TypedMessage updateSpendingRules(
                qorechain.abstractaccount.v1.Tx.MsgUpdateSpendingRules m) {
            SpendingRules.validate(m.getRulesList());
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgUpdateSpendingRules", m);
        }

        /**
         * Link a foreign-scheme key to an account. From chain v3.2.8
         * {@code possession_proof} is required: the key being linked signs
         * {@link io.github.qorechain.tx.Authenticator#authenticatorLinkMessage}
         * (helpers: {@code Authenticator.ed25519PossessionProof},
         * {@code secp256k1PossessionProof}, {@code eip191PossessionProof}). A key with a
         * value permission also needs a bounding spending rule on the account; build
         * both messages with {@link io.github.qorechain.tx.Authenticator#linkAuthenticatorMsgs}.
         *
         * @throws IllegalArgumentException when the proof is empty or the key is a
         *     65-byte uncompressed secp256k1 key (refused by the chain).
         */
        public static TypedMessage registerAuthenticator(
                qorechain.abstractaccount.v1.Tx.MsgRegisterAuthenticator m) {
            if (m.getPossessionProof().isEmpty()) {
                throw new IllegalArgumentException("possession_proof is required from chain v3.2.8: sign"
                        + " Authenticator.authenticatorLinkMessage(chainId, accountAddress, scheme, pubkey) with the"
                        + " key being linked (ed25519: over the text; secp256k1: over sha256(text); 20-byte"
                        + " address: EIP-191 personal_sign) and set the signature as possession_proof");
            }
            if ("secp256k1".equals(m.getScheme()) && m.getPubkey().size() == 65) {
                throw new IllegalArgumentException("a 65-byte uncompressed secp256k1 key is refused: link the"
                        + " 33-byte compressed key or the 20-byte Ethereum address");
            }
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgRegisterAuthenticator", m);
        }

        public static TypedMessage revokeAuthenticator(
                qorechain.abstractaccount.v1.Tx.MsgRevokeAuthenticator m) {
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgRevokeAuthenticator", m);
        }

        public static TypedMessage executeEvm(qorechain.abstractaccount.v1.Tx.MsgExecuteEVM m) {
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgExecuteEVM", m);
        }

        public static TypedMessage executeCosmos(
                qorechain.abstractaccount.v1.Tx.MsgExecuteCosmos m) {
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgExecuteCosmos", m);
        }

        /**
         * {@code MsgUpdateConfig} (chain v3.2.5) - governance: replace the module
         * configuration wholesale. {@code enabled} gates account creation,
         * authenticator registration and both execute lanes. Copy the current
         * values from {@code /qorechain/abstractaccount/v1/config} and change only
         * what is meant to change.
         *
         * @throws IllegalArgumentException when a limit is not positive.
         */
        public static TypedMessage updateConfig(qorechain.abstractaccount.v1.Tx.MsgUpdateConfig m) {
            if (m.getAuthority().isEmpty()) {
                throw new IllegalArgumentException("authority (the governance module account) is required");
            }
            if (m.getMaxSessionKeys() <= 0) {
                throw new IllegalArgumentException("max_session_keys must be positive");
            }
            if (m.getMaxSpendingRules() <= 0) {
                throw new IllegalArgumentException("max_spending_rules must be positive");
            }
            if (m.getDefaultSessionTtl() <= 0) {
                throw new IllegalArgumentException("default_session_ttl (seconds) must be positive");
            }
            return new TypedMessage("/qorechain.abstractaccount.v1.MsgUpdateConfig", m);
        }

        /** {@code MsgUpdateConfig} from its fields (see {@link #updateConfig(qorechain.abstractaccount.v1.Tx.MsgUpdateConfig)}). */
        public static TypedMessage updateConfig(
                String authority,
                boolean enabled,
                int maxSessionKeys,
                int maxSpendingRules,
                long defaultSessionTtlSeconds) {
            return updateConfig(
                    qorechain.abstractaccount.v1.Tx.MsgUpdateConfig.newBuilder()
                            .setAuthority(authority)
                            .setEnabled(enabled)
                            .setMaxSessionKeys(maxSessionKeys)
                            .setMaxSpendingRules(maxSpendingRules)
                            .setDefaultSessionTtl(defaultSessionTtlSeconds)
                            .build());
        }
    }

    /** Cross-VM module composers. */
    public static final class crossvm {
        private crossvm() {}

        public static TypedMessage crossVmCall(qorechain.crossvm.v1.Tx.MsgCrossVMCall m) {
            return new TypedMessage("/qorechain.crossvm.v1.MsgCrossVMCall", m);
        }

        public static TypedMessage processQueue(qorechain.crossvm.v1.Tx.MsgProcessQueue m) {
            return new TypedMessage("/qorechain.crossvm.v1.MsgProcessQueue", m);
        }

        /**
         * {@code MsgUpdateParams} (chain v3.2.5) - governance: replace every crossvm
         * parameter at once, among them the targets the EVM bridge precompile may
         * call. A field left out is set to zero, which the chain refuses for the
         * numeric limits; each target is {@code "<vm>:<contract>"}.
         *
         * <p>Every field must be set (fields 7..18 from chain v3.2.8, among them
         * {@code bridge_target_pins}, which a missing value would wipe): one at zero or
         * empty is refused as missing ({@link ParamsUpdates}). Name deliberate zeros in
         * {@code explicitZero}, or build the proposal with {@link #updateParamsFromCurrent}.
         * The chain v3.2.10 fields {@code bridge_svm_strict_cpi} and
         * {@code clear_bridge_svm_strict_cpi} are empty / false by default and never
         * count as missing.
         *
         * <p>{@code svm:} entries are refused here as on a network below chain v3.2.10;
         * on a v3.2.10 network use {@link #updateParams(qorechain.crossvm.v1.Tx.MsgUpdateParams,
         * java.util.Set, UpdateParamsOptions)} with {@link UpdateParamsOptions#svmBridge}.
         *
         * @throws IllegalArgumentException naming the problem.
         */
        public static TypedMessage updateParams(qorechain.crossvm.v1.Tx.MsgUpdateParams m) {
            return updateParams(m, java.util.Set.of());
        }

        /** The REST route of the crossvm parameters in force. */
        public static final String PARAMS_PATH = "/qorechain/crossvm/v1/params";

        /** The fields of {@code MsgUpdateParams} that may stay empty without being named (chain v3.2.10). */
        static final java.util.Set<String> OPTIONAL_FIELDS =
                java.util.Set.of("authority", "bridge_svm_strict_cpi", "clear_bridge_svm_strict_cpi");

        /** Options of the crossvm {@code MsgUpdateParams} checks (chain v3.2.10). */
        public static final class UpdateParamsOptions {
            /**
             * The network runs chain v3.2.10 ({@code crossvm-bridge-svm}):
             * {@code svm:<program>} entries, their pins and {@code bridge_svm_strict_cpi}
             * are admitted. Off (the default), they are refused as the chain below
             * v3.2.10 refuses them. See
             * {@link io.github.qorechain.crossvm.CrossVmSvm#isBridgeSvmEnabled}.
             */
            public boolean svmBridge;
            /**
             * {@code bridge_svm_strict_cpi} in force. When given, an update that keeps a
             * strict entry listed but drops it from strict mode is refused unless
             * {@code clear_bridge_svm_strict_cpi} is set, as the chain refuses it.
             */
            public java.util.List<String> currentStrictCpi;
            /**
             * {@code bridge_svm_strict_delisted} in force: entries taken off the
             * allowlist while strict. When given, relisting one without strict mode is
             * refused unless {@code clear_bridge_svm_strict_cpi} is set.
             */
            public java.util.List<String> currentStrictDelisted;

            public UpdateParamsOptions() {}

            /** Options with only {@link #svmBridge} set. */
            public static UpdateParamsOptions svmBridge(boolean on) {
                UpdateParamsOptions o = new UpdateParamsOptions();
                o.svmBridge = on;
                return o;
            }
        }

        /** As {@link #updateParams(qorechain.crossvm.v1.Tx.MsgUpdateParams)}, with deliberate zeros named. */
        public static TypedMessage updateParams(
                qorechain.crossvm.v1.Tx.MsgUpdateParams m, java.util.Set<String> explicitZero) {
            return updateParams(m, explicitZero, null);
        }

        /**
         * As {@link #updateParams(qorechain.crossvm.v1.Tx.MsgUpdateParams, java.util.Set)},
         * with the chain v3.2.10 bridge rules ({@code opts} {@code null} = svm bridge off).
         *
         * @throws IllegalArgumentException naming the problem.
         */
        public static TypedMessage updateParams(
                qorechain.crossvm.v1.Tx.MsgUpdateParams m,
                java.util.Set<String> explicitZero,
                UpdateParamsOptions opts) {
            if (m.getAuthority().isEmpty()) {
                throw new IllegalArgumentException("authority (the governance module account) is required");
            }
            ParamsUpdates.requireAll("crossvm MsgUpdateParams", m, OPTIONAL_FIELDS, explicitZero,
                    "crossvm.updateParamsFromCurrent");
            if (m.getMaxMessageSize() == 0 || m.getMaxQueueSize() == 0 || m.getQueueTimeoutBlocks() <= 0) {
                throw new IllegalArgumentException(
                        "max_message_size, max_queue_size and queue_timeout_blocks must be positive");
            }
            validateBridge(m, opts == null ? new UpdateParamsOptions() : opts);
            return new TypedMessage("/qorechain.crossvm.v1.MsgUpdateParams", m);
        }

        private static String quote(String s) {
            return "\"" + s + "\"";
        }

        private static void validateBridge(qorechain.crossvm.v1.Tx.MsgUpdateParams m, UpdateParamsOptions opts) {
            String what = "crossvm MsgUpdateParams";
            boolean svmBridge = opts.svmBridge;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String t : m.getBridgeAllowedTargetsList()) {
                int i = t.indexOf(':');
                if (i <= 0 || i == t.length() - 1) {
                    throw new IllegalArgumentException(
                            "bridge target " + quote(t) + " is not \"<vm>:<contract>\"");
                }
                if (!seen.add(t)) {
                    throw new IllegalArgumentException(what + ": bridge allowed target " + quote(t) + " is listed twice");
                }
                if (t.substring(0, i).equals("svm")) {
                    if (!svmBridge) {
                        throw new IllegalArgumentException(what + ": bridge allowed target " + quote(t)
                                + ": svm: entries need chain v3.2.10 (set UpdateParamsOptions.svmBridge on such a"
                                + " network)");
                    }
                    if (!io.github.qorechain.crossvm.CrossVmSvm.isCanonicalProgram(t.substring(i + 1))) {
                        throw new IllegalArgumentException(what + ": bridge allowed target " + quote(t)
                                + ": invalid program address (canonical base58 of 32 bytes)");
                    }
                }
            }
            java.util.Set<String> pinned = new java.util.HashSet<>();
            for (qorechain.crossvm.v1.Tx.BridgeTargetPin pin : m.getBridgeTargetPinsList()) {
                String target = pin.getTarget();
                if (!seen.contains(target)) {
                    throw new IllegalArgumentException(
                            what + ": bridge target pin " + quote(target) + " is not in bridge_allowed_targets");
                }
                if (!pinned.add(target)) {
                    throw new IllegalArgumentException(what + ": bridge target " + quote(target) + " is pinned twice");
                }
                String name = "bridge_target_pins[" + quote(target) + "]";
                if (target.startsWith("svm:")) {
                    if (pin.getCodeId() != 0 || pin.getHistoryLen() != 0) {
                        throw new IllegalArgumentException(
                                what + ": " + name + " names an SVM program and cannot carry a CosmWasm code");
                    }
                    if (pin.getSvmCodeHash().size() != 32) {
                        throw new IllegalArgumentException(what + ": " + name + " has no 32-byte SVM code hash");
                    }
                } else if (!pin.getSvmCodeHash().isEmpty() || pin.getSvmDeploySlot() != 0) {
                    throw new IllegalArgumentException(
                            what + ": " + name + " names no SVM program and cannot carry an SVM code hash");
                }
            }
            java.util.List<String> strict = m.getBridgeSvmStrictCpiList();
            if (!strict.isEmpty() && !svmBridge) {
                throw new IllegalArgumentException(what
                        + ": bridge_svm_strict_cpi needs chain v3.2.10 (set UpdateParamsOptions.svmBridge on such a"
                        + " network)");
            }
            boolean clear = m.getClearBridgeSvmStrictCpi();
            if (clear && !svmBridge) {
                throw new IllegalArgumentException(what + ": clear_bridge_svm_strict_cpi needs chain v3.2.10");
            }
            java.util.Set<String> strictSeen = new java.util.HashSet<>();
            for (String e : strict) {
                if (!e.startsWith("svm:") || !seen.contains(e)) {
                    throw new IllegalArgumentException(
                            what + ": bridge strict CPI entry " + quote(e) + " names no listed svm: entry");
                }
                if (strictSeen.contains(e)) {
                    throw new IllegalArgumentException(what + ": bridge strict CPI entry " + quote(e) + " is listed twice");
                }
                if (io.github.qorechain.crossvm.CrossVmSvm.BUILTIN_PROGRAMS.contains(e.substring(4))) {
                    throw new IllegalArgumentException(what + ": " + e
                            + " is a built-in program; strict CPI mode is refused for built-in programs");
                }
                strictSeen.add(e);
            }
            if (opts.currentStrictDelisted != null && !clear) {
                java.util.List<String> relisted = new java.util.ArrayList<>();
                for (String e : opts.currentStrictDelisted) {
                    if (seen.contains(e) && !strictSeen.contains(e)) relisted.add(e);
                }
                if (!relisted.isEmpty()) {
                    throw new IllegalArgumentException(what + ": " + String.join(", ", relisted)
                            + " was taken off the allowlist while in strict CPI mode; list it in"
                            + " bridge_svm_strict_cpi again, or set clear_bridge_svm_strict_cpi");
                }
            }
            if (opts.currentStrictCpi != null && !clear) {
                java.util.List<String> dropped = new java.util.ArrayList<>();
                for (String e : opts.currentStrictCpi) {
                    if (seen.contains(e) && !strictSeen.contains(e)) dropped.add(e);
                }
                if (!dropped.isEmpty()) {
                    throw new IllegalArgumentException(what + ": the update takes " + String.join(", ", dropped)
                            + " out of strict CPI mode while it stays listed; set clear_bridge_svm_strict_cpi"
                            + " if that is intended");
                }
            }
        }

        /**
         * The way to build a crossvm params proposal: read the values in force from
         * {@value #PARAMS_PATH} (the query lists them with defaults substituted for
         * zero, which is correct to copy), apply {@code changes} (proto field name to
         * value; {@code bridge_target_pins} takes a list of {@code BridgeTargetPin} or
         * maps with {@code target}, {@code code_id}, {@code history_len} and, for an
         * {@code svm:} entry, {@code svm_code_hash} (bytes, or base64 text) and
         * {@code svm_deploy_slot}) and compose the update.
         *
         * <p>Whether {@code svm:} entries are admitted (chain v3.2.10) is asked from the
         * network ({@link io.github.qorechain.crossvm.CrossVmSvm#isBridgeSvmEnabled}),
         * which throws when the network cannot be asked. The strict CPI entries in force
         * and those delisted while strict are checked against the update.
         */
        public static TypedMessage updateParamsFromCurrent(
                io.github.qorechain.query.RestClient rest, String authority, java.util.Map<String, ?> changes) {
            return updateParamsFromCurrent(rest, authority, changes, null);
        }

        /**
         * As {@link #updateParamsFromCurrent(io.github.qorechain.query.RestClient, String, java.util.Map)};
         * {@code svmBridge} {@code null} asks the network.
         */
        public static TypedMessage updateParamsFromCurrent(
                io.github.qorechain.query.RestClient rest,
                String authority,
                java.util.Map<String, ?> changes,
                Boolean svmBridge) {
            com.fasterxml.jackson.databind.JsonNode current = rest.get(PARAMS_PATH);
            boolean on = svmBridge != null
                    ? svmBridge
                    : io.github.qorechain.crossvm.CrossVmSvm.isBridgeSvmEnabled(rest);
            return updateParamsFromCurrent(current, authority, changes, on);
        }

        /**
         * {@link #updateParamsFromCurrent(io.github.qorechain.query.RestClient, String, java.util.Map)}
         * from a fetched body, with the svm bridge off (as below chain v3.2.10).
         */
        public static TypedMessage updateParamsFromCurrent(
                com.fasterxml.jackson.databind.JsonNode current, String authority, java.util.Map<String, ?> changes) {
            return updateParamsFromCurrent(current, authority, changes, false);
        }

        /**
         * From a fetched body: {@code svmBridge} says whether the network runs chain
         * v3.2.10. The strict CPI entries in force and those delisted while strict
         * ({@code bridge_svm_strict_delisted}) are read from the same body.
         */
        public static TypedMessage updateParamsFromCurrent(
                com.fasterxml.jackson.databind.JsonNode current,
                String authority,
                java.util.Map<String, ?> changes,
                boolean svmBridge) {
            if (current == null || !current.isObject()) {
                throw new IllegalArgumentException("crossvm params query: empty answer");
            }
            com.fasterxml.jackson.databind.JsonNode p = current.has("params") ? current.get("params") : current;
            var b = qorechain.crossvm.v1.Tx.MsgUpdateParams.newBuilder().setAuthority(authority == null ? "" : authority);
            // The clear flag is a one-shot decision of this proposal, never copied.
            ParamsUpdates.applyJson(b, p, java.util.Set.of("authority", "clear_bridge_svm_strict_cpi"));
            java.util.List<String> currentStrict = new java.util.ArrayList<>(b.getBridgeSvmStrictCpiList());
            ParamsUpdates.applyChanges("crossvm MsgUpdateParams", b, changes);
            UpdateParamsOptions opts = new UpdateParamsOptions();
            opts.svmBridge = svmBridge;
            opts.currentStrictCpi = currentStrict;
            opts.currentStrictDelisted =
                    svmBridge ? io.github.qorechain.crossvm.CrossVmSvm.strictDelisted(current) : java.util.List.of();
            return updateParams(b.build(), ParamsUpdates.allFieldNames(b), opts);
        }
    }

    /** RL-consensus module composers. */
    public static final class rlconsensus {
        private rlconsensus() {}

        public static TypedMessage setAgentMode(qorechain.rlconsensus.v1.Tx.MsgSetAgentMode m) {
            return new TypedMessage("/qorechain.rlconsensus.v1.MsgSetAgentMode", m);
        }

        public static TypedMessage resumeAgent(qorechain.rlconsensus.v1.Tx.MsgResumeAgent m) {
            return new TypedMessage("/qorechain.rlconsensus.v1.MsgResumeAgent", m);
        }

        public static TypedMessage updatePolicy(qorechain.rlconsensus.v1.Tx.MsgUpdatePolicy m) {
            return new TypedMessage("/qorechain.rlconsensus.v1.MsgUpdatePolicy", m);
        }

        public static TypedMessage updateRewardWeights(
                qorechain.rlconsensus.v1.Tx.MsgUpdateRewardWeights m) {
            return new TypedMessage("/qorechain.rlconsensus.v1.MsgUpdateRewardWeights", m);
        }
    }

    /**
     * Staking-tier composers (chain v3.2.4): lock part of a delegation for 3, 6
     * or 12 months for a bonus on top of the staking reward, leave a lock early
     * (a penalty is burned and the bonus forfeited), and claim the accrued bonus.
     * Reads and the checks are in {@link io.github.qorechain.stakingtier.StakingTier}.
     */
    public static final class stakingtier {
        private stakingtier() {}

        /**
         * Lock {@code amount} (base units) of the delegator's existing delegation
         * to {@code validator}. The chain's stateless checks run first
         * ({@link io.github.qorechain.stakingtier.StakingTier#validateLockDelegation}).
         *
         * @throws IllegalArgumentException naming the field.
         */
        public static TypedMessage lockDelegation(qorechain.stakingtier.v1.Tx.MsgLockDelegation m) {
            io.github.qorechain.stakingtier.StakingTier.validateLockDelegation(m);
            return new TypedMessage("/qorechain.stakingtier.v1.MsgLockDelegation", m);
        }

        /** Release lock {@code lock_id} before its term ends. */
        public static TypedMessage unlockEarly(qorechain.stakingtier.v1.Tx.MsgUnlockEarly m) {
            return new TypedMessage("/qorechain.stakingtier.v1.MsgUnlockEarly", m);
        }

        /** Claim the holder's accrued bonus. */
        public static TypedMessage claimBonus(qorechain.stakingtier.v1.Tx.MsgClaimBonus m) {
            return new TypedMessage("/qorechain.stakingtier.v1.MsgClaimBonus", m);
        }

        /** Governance: replace the module parameters. */
        public static TypedMessage updateParams(qorechain.stakingtier.v1.Tx.MsgUpdateParams m) {
            return new TypedMessage("/qorechain.stakingtier.v1.MsgUpdateParams", m);
        }
    }
}
