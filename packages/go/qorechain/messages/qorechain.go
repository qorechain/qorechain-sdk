package messages

import (
	"fmt"

	"cosmossdk.io/math"
	sdk "github.com/cosmos/cosmos-sdk/types"

	abstractaccountv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/abstractaccount/v1"
	ammv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/amm/v1"
	bridgev1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/bridge/v1"
	crossvmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/crossvm/v1"
	licensev1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/license/v1"
	lightnodev1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/lightnode/v1"
	multilayerv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/multilayer/v1"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
	rdkv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/rdk/v1"
	rlconsensusv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/rlconsensus/v1"
	svmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/svm/v1"
)

// The composers below are thin, typed constructors that return the generated
// proto Msg ready to pass to tx.SendMessages or to pack with PackAny. They are
// grouped per module under package-level values (Amm, Bridge, …) so callers can
// write messages.Amm.SwapExactIn(...). Each returns a concrete *Msg type (which
// satisfies sdk.Msg) - no hidden defaults are applied.

// ---- amm ----

// AmmComposers builds amm module messages.
type AmmComposers struct{}

// Amm is the amm message composer group.
var Amm AmmComposers

// CreatePool builds MsgCreatePool.
func (AmmComposers) CreatePool(creator string, poolType ammv1.PoolType, depositA, depositB sdk.Coin, amplificationCoefficient uint32) *ammv1.MsgCreatePool {
	return &ammv1.MsgCreatePool{Creator: creator, PoolType: poolType, InitialDepositA: depositA, InitialDepositB: depositB, AmplificationCoefficient: amplificationCoefficient}
}

// AddLiquidity builds MsgAddLiquidity.
func (AmmComposers) AddLiquidity(sender string, poolID uint64, amountA, amountB sdk.Coin, minLPOut math.Int) *ammv1.MsgAddLiquidity {
	return &ammv1.MsgAddLiquidity{Sender: sender, PoolID: poolID, AmountA: amountA, AmountB: amountB, MinLPOut: minLPOut}
}

// RemoveLiquidity builds MsgRemoveLiquidity.
func (AmmComposers) RemoveLiquidity(sender string, poolID uint64, lpAmount, minAmountA, minAmountB math.Int) *ammv1.MsgRemoveLiquidity {
	return &ammv1.MsgRemoveLiquidity{Sender: sender, PoolID: poolID, LPAmount: lpAmount, MinAmountA: minAmountA, MinAmountB: minAmountB}
}

// SwapExactIn builds MsgSwapExactIn.
func (AmmComposers) SwapExactIn(sender string, poolID uint64, tokenIn sdk.Coin, denomOut string, minOut math.Int) *ammv1.MsgSwapExactIn {
	return &ammv1.MsgSwapExactIn{Sender: sender, PoolID: poolID, TokenIn: tokenIn, DenomOut: denomOut, MinOut: minOut}
}

// SwapExactOut builds MsgSwapExactOut.
func (AmmComposers) SwapExactOut(sender string, poolID uint64, denomIn string, tokenOut sdk.Coin, maxIn math.Int) *ammv1.MsgSwapExactOut {
	return &ammv1.MsgSwapExactOut{Sender: sender, PoolID: poolID, DenomIn: denomIn, TokenOut: tokenOut, MaxIn: maxIn}
}

// PausePool builds MsgPausePool.
func (AmmComposers) PausePool(authority string, poolID uint64, reason string) *ammv1.MsgPausePool {
	return &ammv1.MsgPausePool{Authority: authority, PoolID: poolID, Reason: reason}
}

// ResumePool builds MsgResumePool.
func (AmmComposers) ResumePool(authority string, poolID uint64) *ammv1.MsgResumePool {
	return &ammv1.MsgResumePool{Authority: authority, PoolID: poolID}
}

// ---- bridge ----

// BridgeComposers builds bridge module messages.
type BridgeComposers struct{}

// Bridge is the bridge message composer group.
var Bridge BridgeComposers

// Deposit builds MsgBridgeDeposit.
func (BridgeComposers) Deposit(sender, sourceChain, sourceTxHash, asset, amount string, validatorSigs, pqcCommitment []byte) *bridgev1.MsgBridgeDeposit {
	return &bridgev1.MsgBridgeDeposit{Sender: sender, SourceChain: sourceChain, SourceTxHash: sourceTxHash, Asset: asset, Amount: amount, BridgeValidatorSigs: validatorSigs, PQCCommitment: pqcCommitment}
}

// QCBWithdraw builds MsgQCBWithdraw (chain v3.2.9) without checks: it escrows
// amount plus the route fee and queues the release to recipient (hex32) on the
// counterparty chain. token is the asset's hex32 id from the route's asset
// list. Use NewQCBWithdraw, which checks the formats first.
func (BridgeComposers) QCBWithdraw(sender, route, token, recipient, amount string) *bridgev1.MsgQCBWithdraw {
	return &bridgev1.MsgQCBWithdraw{Sender: sender, Route: route, Token: token, Recipient: recipient, Amount: amount}
}

// QCBCancelWithdrawal builds MsgQCBCancelWithdrawal (chain v3.2.9) without
// checks; subject is the withdrawal's hex32 digest. Use
// NewQCBCancelWithdrawal.
func (BridgeComposers) QCBCancelWithdrawal(signer, subject string) *bridgev1.MsgQCBCancelWithdrawal {
	return &bridgev1.MsgQCBCancelWithdrawal{Signer: signer, Subject: subject}
}

// Withdraw builds MsgBridgeWithdraw.
func (BridgeComposers) Withdraw(sender, destinationChain, destinationAddress, asset, amount string) *bridgev1.MsgBridgeWithdraw {
	return &bridgev1.MsgBridgeWithdraw{Sender: sender, DestinationChain: destinationChain, DestinationAddress: destinationAddress, Asset: asset, Amount: amount}
}

// RegisterValidator builds MsgRegisterBridgeValidator.
func (BridgeComposers) RegisterValidator(validatorAddress string, pqcPubkey []byte, supportedChains []string) *bridgev1.MsgRegisterBridgeValidator {
	return &bridgev1.MsgRegisterBridgeValidator{ValidatorAddress: validatorAddress, PQCPubkey: pqcPubkey, SupportedChains: supportedChains}
}

// Attestation builds MsgBridgeAttestation.
func (BridgeComposers) Attestation(validator, chain, eventType, operationID, txHash string, amount math.Int, asset string, proof, pqcSignature []byte) *bridgev1.MsgBridgeAttestation {
	return &bridgev1.MsgBridgeAttestation{Validator: validator, Chain: chain, EventType: eventType, OperationID: operationID, TxHash: txHash, Amount: amount, Asset: asset, Proof: proof, PQCSignature: pqcSignature}
}

// UpdateEthLightClient builds MsgUpdateEthLightClient. update is the encoded
// Altair LightClientUpdate bundle the chain verifies before advancing the
// on-chain light client.
func (BridgeComposers) UpdateEthLightClient(relayer string, update []byte) *bridgev1.MsgUpdateEthLightClient {
	return &bridgev1.MsgUpdateEthLightClient{Relayer: relayer, Update: update}
}

// UpdateChainConfig builds MsgUpdateChainConfig. Empty string / zero fields fall
// back to the existing config (handler merge semantics), so a caller can flip
// just status plus one verifier flag to activate a chain post-deploy.
func (BridgeComposers) UpdateChainConfig(admin, chainID, bridgeContract string, confirmationsRequired uint32, architecture, status, verifier, lockEventSig string) *bridgev1.MsgUpdateChainConfig {
	return &bridgev1.MsgUpdateChainConfig{Admin: admin, ChainId: chainID, BridgeContract: bridgeContract, ConfirmationsRequired: confirmationsRequired, Architecture: architecture, Status: status, Verifier: verifier, LockEventSig: lockEventSig}
}

// SetVerifierBootstrap builds MsgSetVerifierBootstrap. Exactly one verifier
// trust root should be populated; the handler routes by which is non-nil. Pass
// nil for the unused roots and an empty slice for an unused starknetStateRoot.
func (BridgeComposers) SetVerifierBootstrap(admin, chainID string, wormhole *bridgev1.WormholeGuardianSet, ed25519, bls *bridgev1.ValidatorQuorum, bitcoin *bridgev1.BitcoinCheckpoint, starknetStateRoot []byte) *bridgev1.MsgSetVerifierBootstrap {
	return &bridgev1.MsgSetVerifierBootstrap{Admin: admin, ChainId: chainID, Wormhole: wormhole, Ed25519: ed25519, Bls: bls, Bitcoin: bitcoin, StarknetStateRoot: starknetStateRoot}
}

// UpdateCircuitBreakerLimits builds MsgUpdateCircuitBreakerLimits (chain
// v3.2.2): a chain's single-transfer and daily limits in its base unit, "0" =
// unlimited. Signed by the bridge admin, a qcb_bridge licence holder, or
// governance.
func (BridgeComposers) UpdateCircuitBreakerLimits(admin, chainID, maxSingleTransfer, dailyLimit string) *bridgev1.MsgUpdateCircuitBreakerLimits {
	return &bridgev1.MsgUpdateCircuitBreakerLimits{Admin: admin, ChainId: chainID, MaxSingleTransfer: maxSingleTransfer, DailyLimit: dailyLimit}
}

// ---- rdk ----

// RdkComposers builds rdk module messages.
type RdkComposers struct{}

// Rdk is the rdk message composer group.
var Rdk RdkComposers

// CreateRollup builds MsgCreateRollup.
func (RdkComposers) CreateRollup(creator, rollupID, profile, vmType string, stakeAmount int64) *rdkv1.MsgCreateRollup {
	return &rdkv1.MsgCreateRollup{Creator: creator, RollupID: rollupID, Profile: profile, VmType: vmType, StakeAmount: stakeAmount}
}

// SubmitBatch builds MsgSubmitBatch. withdrawalsRoot commits the batch's L2->L1
// messages (withdrawals) as a binary-Merkle root; pass nil when the batch
// carries no cross-layer messages.
//
// From chain v3.2.0 only the rollup's own sequencer may settle: the sender must
// be SequencerConfig.SequencerAddress, falling back to the rollup's Creator when
// no sequencer is configured. Anyone else is refused with the rdk codespace's
// ErrUnauthorized ("%s may not settle batches for rollup %s"). Batches must also
// extend the chain by index - an existing index cannot be overwritten.
func (RdkComposers) SubmitBatch(sequencer, rollupID string, batchIndex uint64, stateRoot, prevStateRoot []byte, txCount uint64, dataHash, proof, withdrawalsRoot []byte) *rdkv1.MsgSubmitBatch {
	return &rdkv1.MsgSubmitBatch{Sequencer: sequencer, RollupID: rollupID, BatchIndex: batchIndex, StateRoot: stateRoot, PrevStateRoot: prevStateRoot, TxCount: txCount, DataHash: dataHash, Proof: proof, WithdrawalsRoot: withdrawalsRoot}
}

// ChallengeBatch builds MsgChallengeBatch.
func (RdkComposers) ChallengeBatch(challenger, rollupID string, batchIndex uint64, proof []byte) *rdkv1.MsgChallengeBatch {
	return &rdkv1.MsgChallengeBatch{Challenger: challenger, RollupID: rollupID, BatchIndex: batchIndex, Proof: proof}
}

// ResolveChallenge builds MsgResolveChallenge.
func (RdkComposers) ResolveChallenge(resolver, rollupID string, batchIndex uint64, fraudUpheld bool) *rdkv1.MsgResolveChallenge {
	return &rdkv1.MsgResolveChallenge{Resolver: resolver, RollupID: rollupID, BatchIndex: batchIndex, FraudUpheld: fraudUpheld}
}

// PauseRollup builds MsgPauseRollup. From chain v3.2.0 the chain enforces what
// the field name always implied: only the rollup's creator may send it.
func (RdkComposers) PauseRollup(creator, rollupID, reason string) *rdkv1.MsgPauseRollup {
	return &rdkv1.MsgPauseRollup{Creator: creator, RollupID: rollupID, Reason: reason}
}

// ResumeRollup builds MsgResumeRollup. From chain v3.2.0 the chain enforces what
// the field name always implied: only the rollup's creator may send it.
func (RdkComposers) ResumeRollup(creator, rollupID string) *rdkv1.MsgResumeRollup {
	return &rdkv1.MsgResumeRollup{Creator: creator, RollupID: rollupID}
}

// StopRollup builds MsgStopRollup. From chain v3.2.0 the chain enforces what
// the field name always implied: only the rollup's creator may send it.
func (RdkComposers) StopRollup(creator, rollupID string) *rdkv1.MsgStopRollup {
	return &rdkv1.MsgStopRollup{Creator: creator, RollupID: rollupID}
}

// ExecuteWithdrawal builds MsgExecuteWithdrawal. proof is the binary-Merkle
// sibling-hash path from the withdrawal leaf to the batch's withdrawals_root.
func (RdkComposers) ExecuteWithdrawal(submitter, rollupID string, batchIndex, withdrawalIndex uint64, recipient, denom string, amount int64, proof [][]byte) *rdkv1.MsgExecuteWithdrawal {
	return &rdkv1.MsgExecuteWithdrawal{Submitter: submitter, RollupID: rollupID, BatchIndex: batchIndex, WithdrawalIndex: withdrawalIndex, Recipient: recipient, Denom: denom, Amount: amount, Proof: proof}
}

// ---- multilayer ----

// MultilayerComposers builds multilayer module messages.
type MultilayerComposers struct{}

// Multilayer is the multilayer message composer group.
var Multilayer MultilayerComposers

// RegisterSidechain builds MsgRegisterSidechain.
func (MultilayerComposers) RegisterSidechain(creator, layerID, description string, targetBlockTimeMs, maxTransactionsPerBlock uint64, minValidators uint32, settlementIntervalBlocks uint64, supportedVMTypes, supportedDomains []string) *multilayerv1.MsgRegisterSidechain {
	return &multilayerv1.MsgRegisterSidechain{Creator: creator, LayerID: layerID, Description: description, TargetBlockTimeMs: targetBlockTimeMs, MaxTransactionsPerBlock: maxTransactionsPerBlock, MinValidators: minValidators, SettlementIntervalBlocks: settlementIntervalBlocks, SupportedVMTypes: supportedVMTypes, SupportedDomains: supportedDomains}
}

// RegisterPaychain builds MsgRegisterPaychain.
func (MultilayerComposers) RegisterPaychain(creator, layerID, description string, maxTransactionsPerBlock, settlementIntervalBlocks uint64, baseFeeMultiplier string) *multilayerv1.MsgRegisterPaychain {
	return &multilayerv1.MsgRegisterPaychain{Creator: creator, LayerID: layerID, Description: description, MaxTransactionsPerBlock: maxTransactionsPerBlock, SettlementIntervalBlocks: settlementIntervalBlocks, BaseFeeMultiplier: baseFeeMultiplier}
}

// AnchorState builds MsgAnchorState.
func (MultilayerComposers) AnchorState(relayer, layerID string, layerHeight uint64, stateRoot, validatorSetHash, pqcAggregateSignature []byte, transactionCount uint64, compressedStateProof []byte) *multilayerv1.MsgAnchorState {
	return &multilayerv1.MsgAnchorState{Relayer: relayer, LayerID: layerID, LayerHeight: layerHeight, StateRoot: stateRoot, ValidatorSetHash: validatorSetHash, PQCAggregateSignature: pqcAggregateSignature, TransactionCount: transactionCount, CompressedStateProof: compressedStateProof}
}

// RouteTransaction builds MsgRouteTransaction.
func (MultilayerComposers) RouteTransaction(sender string, payload []byte, preferredLayer string, maxLatencyMs uint64, maxFee string) *multilayerv1.MsgRouteTransaction {
	return &multilayerv1.MsgRouteTransaction{Sender: sender, TransactionPayload: payload, PreferredLayer: preferredLayer, MaxLatencyMs: maxLatencyMs, MaxFee: maxFee}
}

// UpdateLayerStatus builds MsgUpdateLayerStatus.
func (MultilayerComposers) UpdateLayerStatus(authority, layerID string, newStatus multilayerv1.LayerStatus, reason string) *multilayerv1.MsgUpdateLayerStatus {
	return &multilayerv1.MsgUpdateLayerStatus{Authority: authority, LayerID: layerID, NewStatus: newStatus, Reason: reason}
}

// ChallengeAnchor builds MsgChallengeAnchor.
func (MultilayerComposers) ChallengeAnchor(challenger, layerID string, anchorHeight uint64, fraudProof []byte, challengeReason string) *multilayerv1.MsgChallengeAnchor {
	return &multilayerv1.MsgChallengeAnchor{Challenger: challenger, LayerID: layerID, AnchorHeight: anchorHeight, FraudProof: fraudProof, ChallengeReason: challengeReason}
}

// UpdateParams builds MsgUpdateParams (chain v3.2.2), which replaces the
// multilayer parameters wholesale. Governance only: params.Authority must be
// the gov module account.
func (MultilayerComposers) UpdateParams(params multilayerv1.MsgUpdateParams) *multilayerv1.MsgUpdateParams {
	return &params
}

// ---- pqc ----

// PqcComposers builds pqc module messages.
type PqcComposers struct{}

// Pqc is the pqc message composer group.
var Pqc PqcComposers

// RegisterKey builds MsgRegisterPQCKey (legacy v1).
func (PqcComposers) RegisterKey(sender string, dilithiumPubkey, ecdsaPubkey []byte, keyType string) *pqcv1.MsgRegisterPQCKey {
	return &pqcv1.MsgRegisterPQCKey{Sender: sender, DilithiumPubkey: dilithiumPubkey, ECDSAPubkey: ecdsaPubkey, KeyType: keyType}
}

// RegisterKeyV2 builds MsgRegisterPQCKeyV2.
func (PqcComposers) RegisterKeyV2(sender string, publicKey []byte, algorithmID pqcv1.AlgorithmID, ecdsaPubkey []byte, keyType string) *pqcv1.MsgRegisterPQCKeyV2 {
	return &pqcv1.MsgRegisterPQCKeyV2{Sender: sender, PublicKey: publicKey, AlgorithmID: algorithmID, ECDSAPubkey: ecdsaPubkey, KeyType: keyType}
}

// MigrateKey builds MsgMigratePQCKey.
func (PqcComposers) MigrateKey(sender string, oldPublicKey, newPublicKey []byte, newAlgorithmID pqcv1.AlgorithmID, oldSignature, newSignature []byte) *pqcv1.MsgMigratePQCKey {
	return &pqcv1.MsgMigratePQCKey{Sender: sender, OldPublicKey: oldPublicKey, NewPublicKey: newPublicKey, NewAlgorithmID: newAlgorithmID, OldSignature: oldSignature, NewSignature: newSignature}
}

// RotatePQCKey builds MsgRotatePQCKey. It replaces an account's PQC key with a
// NEW key of the SAME algorithm - the canonical use is migrating a legacy-derived
// key to the canonical address-bound derivation. Dual-signed: oldSignature proves
// ownership of the current key, newSignature proves control of the replacement;
// both sign the domain-separated rotation bytes (see
// qorechain/authenticator.RotationSignBytes). The message must be broadcast BY the
// account, hybrid-cosigned with the OLD key (still registered until it lands).
func (PqcComposers) RotatePQCKey(sender string, oldPublicKey, newPublicKey, oldSignature, newSignature []byte) *pqcv1.MsgRotatePQCKey {
	return &pqcv1.MsgRotatePQCKey{Sender: sender, OldPublicKey: oldPublicKey, NewPublicKey: newPublicKey, OldSignature: oldSignature, NewSignature: newSignature}
}

// OpenEVMWindow builds MsgOpenEVMWindow - the Cosmos-lane authorisation an
// account needs before the chain admits any EVM transaction from it (chain
// v3.2.0). It is an ordinary protobuf message travelling the normal hybrid
// signing path: the classical key alone can never open a window.
//
// blocks (1..MaxEVMWindowBlocks), maxTxs (1..MaxEVMWindowTxs) and maxValue
// (uqor, > 0) are all required. This plain composer checks nothing and sets no
// scope, so the message it returns is an unscoped window: the classical key may
// use it for any EVM call. Use NewOpenEVMWindow, which checks the chain's
// ValidateBasic bounds locally and requires a scope (NativeOnly or
// AllowedTargets) unless EVMWindowScope.Unscoped is set.
//
// Opening replaces any existing window and advances the account sequence, which
// on QoreChain is also the EVM nonce: open the window, THEN read the nonce,
// THEN sign the EVM transaction. An all upper-case sender is lower-cased (the
// chain compares the sender exactly); any other sender is used as given.
func (PqcComposers) OpenEVMWindow(sender string, blocks, maxTxs uint64, maxValue math.Int) *pqcv1.MsgOpenEVMWindow {
	return &pqcv1.MsgOpenEVMWindow{Sender: lowerUpperSender(sender), Blocks: blocks, MaxTxs: maxTxs, MaxValue: maxValue}
}

// CloseEVMWindow builds MsgCloseEVMWindow, which revokes the sender's EVM
// authorisation window in the same block. An all upper-case sender is
// lower-cased; any other sender is used as given.
func (PqcComposers) CloseEVMWindow(sender string) *pqcv1.MsgCloseEVMWindow {
	return &pqcv1.MsgCloseEVMWindow{Sender: lowerUpperSender(sender)}
}

// OpenSVMWindow builds MsgOpenSVMWindow (chain v3.2.9) without checks; the
// on-behalf budget (fields 8 and 9) is left unset. Use NewOpenSVMWindow, which
// checks the bounds and the key proof first.
func (PqcComposers) OpenSVMWindow(sender string, svmPubkey []byte, blocks, maxTxs uint64, maxValue math.Int, allowedPrograms []string, svmKeyProof []byte) *pqcv1.MsgOpenSVMWindow {
	return &pqcv1.MsgOpenSVMWindow{Sender: sender, SVMPubkey: svmPubkey, Blocks: blocks, MaxTxs: maxTxs, MaxValue: maxValue, AllowedPrograms: allowedPrograms, SVMKeyProof: svmKeyProof}
}

// CloseSVMWindow builds MsgCloseSVMWindow (chain v3.2.9), which revokes the
// sender's SVM window at once.
func (PqcComposers) CloseSVMWindow(sender string) *pqcv1.MsgCloseSVMWindow {
	return &pqcv1.MsgCloseSVMWindow{Sender: sender}
}

// ProvePQCKeyPossession builds MsgProvePQCKeyPossession without checks: the
// sender's REGISTERED key proves its owner holds the secret, and the chain
// marks the record possession_proven without registering the key again. The
// proof is the key's signature over the proof-of-possession sign bytes, the
// same proof MsgRegisterPQCKeyV2 carries. Use BuildProvePQCKeyPossessionMsg,
// which signs it, or pqcdx.Client.EnsurePQCPossessionProven, which also
// checks the account and sends it. Sent hybrid-signed by the account.
func (PqcComposers) ProvePQCKeyPossession(sender string, proofOfPossession []byte) *pqcv1.MsgProvePQCKeyPossession {
	return &pqcv1.MsgProvePQCKeyPossession{Sender: sender, ProofOfPossession: proofOfPossession}
}

// AuthorizeEVMDelegation builds MsgAuthorizeEVMDelegation (chain v3.2.2): the
// sender's post-quantum consent to one EIP-7702 delegation of its own account.
// Use NewAuthorizeEVMDelegation for the same message with the bounds checked.
// An all upper-case sender is lower-cased; any other sender is used as given.
func (PqcComposers) AuthorizeEVMDelegation(sender, delegate string, blocks uint64) *pqcv1.MsgAuthorizeEVMDelegation {
	return &pqcv1.MsgAuthorizeEVMDelegation{Sender: lowerUpperSender(sender), Delegate: delegate, Blocks: blocks}
}

// ClearEVMDelegation builds MsgClearEVMDelegation (chain v3.2.2), which removes
// the sender's installed EIP-7702 delegation on the Cosmos lane. An all
// upper-case sender is lower-cased; any other sender is used as given.
func (PqcComposers) ClearEVMDelegation(sender string) *pqcv1.MsgClearEVMDelegation {
	return &pqcv1.MsgClearEVMDelegation{Sender: lowerUpperSender(sender)}
}

// DeprecateAlgorithm builds MsgDeprecateAlgorithm.
func (PqcComposers) DeprecateAlgorithm(authority string, algorithmID pqcv1.AlgorithmID, migrationBlocks int64, replacementAlgID pqcv1.AlgorithmID) *pqcv1.MsgDeprecateAlgorithm {
	return &pqcv1.MsgDeprecateAlgorithm{Authority: authority, AlgorithmID: algorithmID, MigrationBlocks: migrationBlocks, ReplacementAlgID: replacementAlgID}
}

// DisableAlgorithm builds MsgDisableAlgorithm.
func (PqcComposers) DisableAlgorithm(authority string, algorithmID pqcv1.AlgorithmID, reason string) *pqcv1.MsgDisableAlgorithm {
	return &pqcv1.MsgDisableAlgorithm{Authority: authority, AlgorithmID: algorithmID, Reason: reason}
}

// ---- svm ----

// SvmComposers builds svm module messages.
type SvmComposers struct{}

// Svm is the svm message composer group.
var Svm SvmComposers

// DeployProgram builds MsgDeployProgram.
func (SvmComposers) DeployProgram(sender string, bytecode []byte) *svmv1.MsgDeployProgram {
	return &svmv1.MsgDeployProgram{Sender: sender, Bytecode: bytecode}
}

// CreateAccount builds MsgCreateAccount.
func (SvmComposers) CreateAccount(sender string, owner svmv1.Bytes32, space, lamports uint64, salt []byte) *svmv1.MsgCreateAccount {
	return &svmv1.MsgCreateAccount{Sender: sender, Owner: owner, Space: space, Lamports: lamports, Salt: salt}
}

// ExecuteProgram builds MsgExecuteProgram. auth optionally carries a
// foreign-scheme (e.g. Phantom ed25519) authorization: when set, any funded
// account may relay the action while the foreign key remains the authority. Pass
// nil for a directly-signed execution.
func (SvmComposers) ExecuteProgram(sender string, programID svmv1.Bytes32, accounts []svmv1.SvmAccountMeta, data []byte, auth *svmv1.SVMAuth) *svmv1.MsgExecuteProgram {
	return &svmv1.MsgExecuteProgram{Sender: sender, ProgramID: programID, Accounts: accounts, Data: data, Auth: auth}
}

// RegisterPQCKey builds MsgRegisterSVMPQCKey.
func (SvmComposers) RegisterPQCKey(sender string, svmAddr svmv1.Bytes32, pqcPubKey []byte) *svmv1.MsgRegisterSVMPQCKey {
	return &svmv1.MsgRegisterSVMPQCKey{Sender: sender, SVMAddr: svmAddr, PQCPubKey: pqcPubKey}
}

// SolanaTransaction builds MsgSolanaTransaction (chain v3.2.9): it carries one
// Solana wire-format transaction (legacy or v0, signed) through consensus. The
// relayer signs the Cosmos envelope and pays its gas; the ed25519 signatures
// inside authorise the transaction. Top-level only: refused under authz or
// from a contract.
func (SvmComposers) SolanaTransaction(relayer string, transaction []byte) *svmv1.MsgSolanaTransaction {
	return &svmv1.MsgSolanaTransaction{Relayer: relayer, Transaction: transaction}
}

// ---- lightnode ----

// LightnodeComposers builds lightnode module messages.
type LightnodeComposers struct{}

// Lightnode is the lightnode message composer group.
var Lightnode LightnodeComposers

// Register builds MsgRegisterLightNode.
func (LightnodeComposers) Register(operator, nodeType, version string, capabilities []string) *lightnodev1.MsgRegisterLightNode {
	return &lightnodev1.MsgRegisterLightNode{Operator: operator, NodeType: nodeType, Version: version, Capabilities: capabilities}
}

// Heartbeat builds MsgHeartbeat.
func (LightnodeComposers) Heartbeat(operator string) *lightnodev1.MsgHeartbeat {
	return &lightnodev1.MsgHeartbeat{Operator: operator}
}

// Deregister builds MsgDeregisterLightNode.
func (LightnodeComposers) Deregister(operator string) *lightnodev1.MsgDeregisterLightNode {
	return &lightnodev1.MsgDeregisterLightNode{Operator: operator}
}

// ClaimRewards builds MsgClaimLightNodeRewards.
func (LightnodeComposers) ClaimRewards(operator string) *lightnodev1.MsgClaimLightNodeRewards {
	return &lightnodev1.MsgClaimLightNodeRewards{Operator: operator}
}

// ---- license ----

// LicenseComposers builds license module messages.
type LicenseComposers struct{}

// License is the license message composer group.
var License LicenseComposers

// Grant builds MsgGrantLicense.
func (LicenseComposers) Grant(authority, grantee, featureID string, expiresAt int64, metadata string) *licensev1.MsgGrantLicense {
	return &licensev1.MsgGrantLicense{Authority: authority, Grantee: grantee, FeatureID: featureID, ExpiresAt: expiresAt, Metadata: metadata}
}

// Revoke builds MsgRevokeLicense.
func (LicenseComposers) Revoke(authority, grantee, featureID string) *licensev1.MsgRevokeLicense {
	return &licensev1.MsgRevokeLicense{Authority: authority, Grantee: grantee, FeatureID: featureID}
}

// Suspend builds MsgSuspendLicense.
func (LicenseComposers) Suspend(authority, grantee, featureID string) *licensev1.MsgSuspendLicense {
	return &licensev1.MsgSuspendLicense{Authority: authority, Grantee: grantee, FeatureID: featureID}
}

// Resume builds MsgResumeLicense.
func (LicenseComposers) Resume(authority, grantee, featureID string) *licensev1.MsgResumeLicense {
	return &licensev1.MsgResumeLicense{Authority: authority, Grantee: grantee, FeatureID: featureID}
}

// UpdateAuthority builds MsgUpdateAuthority (chain v3.2.3), which replaces the
// licence grant authority. authority must be the governance module account, so
// it only executes from a passed proposal.
func (LicenseComposers) UpdateAuthority(authority, newAuthority string) *licensev1.MsgUpdateAuthority {
	return &licensev1.MsgUpdateAuthority{Authority: authority, NewAuthority: newAuthority}
}

// ---- abstractaccount ----

// AbstractAccountComposers builds abstractaccount module messages.
type AbstractAccountComposers struct{}

// AbstractAccount is the abstractaccount message composer group.
var AbstractAccount AbstractAccountComposers

// Create builds MsgCreateAbstractAccount.
func (AbstractAccountComposers) Create(owner, accountType string) *abstractaccountv1.MsgCreateAbstractAccount {
	return &abstractaccountv1.MsgCreateAbstractAccount{Owner: owner, AccountType: accountType}
}

// UpdateSpendingRules builds MsgUpdateSpendingRules without checking the
// rules. Prefer NewUpdateSpendingRules, which refuses an enabled rule that
// bounds nothing and a denom limit that would remove the limit for its denom
// (see ValidateSpendingRules).
func (AbstractAccountComposers) UpdateSpendingRules(owner, accountAddress string, rules []abstractaccountv1.SpendingRule) *abstractaccountv1.MsgUpdateSpendingRules {
	return &abstractaccountv1.MsgUpdateSpendingRules{Owner: owner, AccountAddress: accountAddress, Rules: rules}
}

// RegisterAuthenticator builds MsgRegisterAuthenticator, adding a signing
// authenticator (scheme + pubkey) to an abstract account with optional
// permissions, an expiry (unix seconds; 0 = none), and a label.
//
// possessionProof is required from chain v3.2.8: a signature by the key being
// linked over AuthenticatorLinkMessage(chainID, accountAddress, scheme, pubkey)
// (see the authenticator package for SignLinkEd25519 / SignLinkSecp256k1 /
// SignLinkEIP191, or have the wallet sign the text). An empty proof is refused.
// A key with a value permission also needs a bounding spending rule on the
// account; authenticator.LinkAuthenticatorMsgs builds both messages.
func (AbstractAccountComposers) RegisterAuthenticator(owner, accountAddress, scheme string, pubkey []byte, permissions []string, expiryUnix int64, label string, possessionProof []byte) (*abstractaccountv1.MsgRegisterAuthenticator, error) {
	if len(possessionProof) == 0 {
		return nil, fmt.Errorf("register authenticator: possession proof is required from chain v3.2.8: sign " +
			"messages.AuthenticatorLinkMessage(chainID, accountAddress, scheme, pubkey) with the key being linked " +
			"(ed25519 over the text, secp256k1 over sha256(text), or EIP-191 personal_sign for a 20-byte address)")
	}
	return &abstractaccountv1.MsgRegisterAuthenticator{Owner: owner, AccountAddress: accountAddress, Scheme: scheme, Pubkey: pubkey, Permissions: permissions, ExpiryUnix: expiryUnix, Label: label, PossessionProof: possessionProof}, nil
}

// RevokeAuthenticator builds MsgRevokeAuthenticator, removing the authenticator
// identified by (scheme, pubkey) from an abstract account.
func (AbstractAccountComposers) RevokeAuthenticator(owner, accountAddress, scheme string, pubkey []byte) *abstractaccountv1.MsgRevokeAuthenticator {
	return &abstractaccountv1.MsgRevokeAuthenticator{Owner: owner, AccountAddress: accountAddress, Scheme: scheme, Pubkey: pubkey}
}

// ExecuteEVM builds MsgExecuteEVM (v3.1.85 EVM authenticator lane). The relayer
// submits + pays fees; the authenticator (scheme, pubkey) signature authorizes an
// EVM call/transfer FROM the canonical account's 0x address. signature is over the
// EVM auth sign-bytes (see qorechain/authenticator.EVMAuthSignBytes); nonce MUST
// equal the linked key's authenticator sequence (not the account's EVM nonce;
// read it with query.RestClient.GetAuthNonce). Empty to = contract create.
func (AbstractAccountComposers) ExecuteEVM(relayer, account, scheme string, pubkey, signature []byte, to, value string, data []byte, gasLimit, nonce uint64) *abstractaccountv1.MsgExecuteEVM {
	return &abstractaccountv1.MsgExecuteEVM{Relayer: relayer, Account: account, Scheme: scheme, Pubkey: pubkey, Signature: signature, To: to, Value: value, Data: data, GasLimit: gasLimit, Nonce: nonce}
}

// ExecuteCosmos builds MsgExecuteCosmos (v3.1.85 Native authenticator lane). The
// relayer submits + pays fees; the authenticator (scheme, pubkey) signature
// authorizes a bank send FROM the canonical account. signature is over the Cosmos
// auth sign-bytes (see qorechain/authenticator.CosmosAuthSignBytes); nonce MUST
// equal the account+key's current per-authenticator sequence.
func (AbstractAccountComposers) ExecuteCosmos(relayer, account, scheme string, pubkey, signature []byte, to string, amount sdk.Coins, nonce uint64) *abstractaccountv1.MsgExecuteCosmos {
	return &abstractaccountv1.MsgExecuteCosmos{Relayer: relayer, Account: account, Scheme: scheme, Pubkey: pubkey, Signature: signature, To: to, Amount: amount, Nonce: nonce}
}

// ---- crossvm ----

// CrossVMComposers builds crossvm module messages.
type CrossVMComposers struct{}

// CrossVM is the crossvm message composer group.
var CrossVM CrossVMComposers

// Call builds MsgCrossVMCall.
//
// sourceVM is IGNORED by the chain (chain v3.1.97+): the origin lane is derived
// from the execution context, since a caller naming its own lane is not evidence
// of it. The field is still accepted so older clients that set it are not
// rejected.
//
// async=false (the default behaviour) executes the call inside this transaction
// and returns the callee's answer in MsgCrossVMCallResponse; async=true queues
// the call for a later ProcessQueue dispatch, so the response carries only the
// message id (Executed=false, no Data).
func (CrossVMComposers) Call(sender string, sourceVM, targetVM crossvmv1.VMType, targetContract string, payload []byte, funds sdk.Coins, async bool) *crossvmv1.MsgCrossVMCall {
	return &crossvmv1.MsgCrossVMCall{Sender: sender, SourceVM: sourceVM, TargetVM: targetVM, TargetContract: targetContract, Payload: payload, Funds: funds, Async: async}
}

// Async cross-VM call budget (chain v3.2.8, MsgCrossVMCall fields 8 and 9).
const (
	// CrossVMDefaultAsyncGasLimit is the gas an async CosmWasm call gets when
	// async_gas_limit is 0.
	CrossVMDefaultAsyncGasLimit uint64 = 500_000
	// CrossVMMinAsyncGasLimit and CrossVMMaxAsyncGasLimit bound an explicit
	// async_gas_limit.
	CrossVMMinAsyncGasLimit uint64 = 250_000
	CrossVMMaxAsyncGasLimit uint64 = 10_000_000
	// CrossVMAsyncFactorUnit is async_max_factor 1x (millionths).
	CrossVMAsyncFactorUnit uint64 = 1_000_000
	// CrossVMMaxPendingPerSender is how many queued calls one sender may have.
	CrossVMMaxPendingPerSender = 100
)

// ValidateCrossVMCall checks the async budget fields of a MsgCrossVMCall:
// async_gas_limit and async_max_factor only apply to an async call into
// CosmWasm, and an explicit async_gas_limit must be 250,000..10,000,000.
func ValidateCrossVMCall(msg *crossvmv1.MsgCrossVMCall) error {
	if msg == nil {
		return fmt.Errorf("crossvm call: message is nil")
	}
	if msg.AsyncGasLimit == 0 && msg.AsyncMaxFactor == 0 {
		return nil
	}
	if !msg.Async {
		return fmt.Errorf("crossvm call: async_gas_limit and async_max_factor apply to async calls only; leave them 0 for a synchronous call")
	}
	if msg.TargetVM != "cosmwasm" {
		return fmt.Errorf("crossvm call: async_gas_limit and async_max_factor apply to calls into CosmWasm only, the target is %q", msg.TargetVM)
	}
	if msg.AsyncGasLimit != 0 && (msg.AsyncGasLimit < CrossVMMinAsyncGasLimit || msg.AsyncGasLimit > CrossVMMaxAsyncGasLimit) {
		return fmt.Errorf("crossvm call: async_gas_limit must be 0 (default %d) or %d..%d, got %d",
			CrossVMDefaultAsyncGasLimit, CrossVMMinAsyncGasLimit, CrossVMMaxAsyncGasLimit, msg.AsyncGasLimit)
	}
	return nil
}

// CallAsync builds an async MsgCrossVMCall with its execution budget (chain
// v3.2.8) and checks it (ValidateCrossVMCall).
//
// asyncGasLimit is the gas the queued CosmWasm call may use (0 = 500,000;
// otherwise 250,000..10,000,000). asyncMaxFactor caps the congestion factor
// the call accepts, in millionths (1,000,000 = 1x; 0 = four times the factor
// at submission). Both apply only to calls into CosmWasm; pass 0 for others.
//
// The call holds an escrow of async_gas_limit x factor x gas price (about 0.2
// QOR with the defaults), refunded when it finishes, and pays a queue-slot fee.
// A sender may have at most 100 pending calls.
func (CrossVMComposers) CallAsync(sender string, targetVM crossvmv1.VMType, targetContract string, payload []byte, funds sdk.Coins, asyncGasLimit, asyncMaxFactor uint64) (*crossvmv1.MsgCrossVMCall, error) {
	msg := &crossvmv1.MsgCrossVMCall{Sender: sender, SourceVM: "evm", TargetVM: targetVM, TargetContract: targetContract,
		Payload: payload, Funds: funds, Async: true, AsyncGasLimit: asyncGasLimit, AsyncMaxFactor: asyncMaxFactor}
	if err := ValidateCrossVMCall(msg); err != nil {
		return nil, err
	}
	return msg, nil
}

// ProcessQueue builds MsgProcessQueue.
func (CrossVMComposers) ProcessQueue(authority string) *crossvmv1.MsgProcessQueue {
	return &crossvmv1.MsgProcessQueue{Authority: authority}
}

// ---- rlconsensus ----

// RlConsensusComposers builds rlconsensus module messages.
type RlConsensusComposers struct{}

// RlConsensus is the rlconsensus message composer group.
var RlConsensus RlConsensusComposers

// SetAgentMode builds MsgSetAgentMode. The wire field is a plain uint32 from
// chain v3.2.3 (the chain range-checks the value as sent); the AgentMode
// parameter keeps this signature unchanged.
func (RlConsensusComposers) SetAgentMode(authority string, mode rlconsensusv1.AgentMode) *rlconsensusv1.MsgSetAgentMode {
	return &rlconsensusv1.MsgSetAgentMode{Authority: authority, Mode: uint32(mode)}
}

// ResumeAgent builds MsgResumeAgent.
func (RlConsensusComposers) ResumeAgent(authority string) *rlconsensusv1.MsgResumeAgent {
	return &rlconsensusv1.MsgResumeAgent{Authority: authority}
}

// UpdatePolicy builds MsgUpdatePolicy.
func (RlConsensusComposers) UpdatePolicy(authority, weightsJSON string) *rlconsensusv1.MsgUpdatePolicy {
	return &rlconsensusv1.MsgUpdatePolicy{Authority: authority, WeightsJson: weightsJSON}
}

// UpdateRewardWeights builds MsgUpdateRewardWeights.
func (RlConsensusComposers) UpdateRewardWeights(authority, throughput, finality, decentralization, mev, failedTxs string) *rlconsensusv1.MsgUpdateRewardWeights {
	return &rlconsensusv1.MsgUpdateRewardWeights{Authority: authority, Throughput: throughput, Finality: finality, Decentralization: decentralization, MEV: mev, FailedTxs: failedTxs}
}
