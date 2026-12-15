/**
 * Message registry for QoreChain transactions.
 *
 * {@link qorechainRegistry} returns a cosmjs {@link Registry} seeded with the
 * standard Native message types ({@link defaultRegistryTypes}: bank,
 * staking, distribution, gov, authz, feegrant, IBC transfer, …) plus every
 * QoreChain custom module message, keyed by its on-chain `typeUrl`. This is the
 * registry {@link TxClient} uses by default, so `signAndBroadcast` - and the
 * hybrid PQC tx path - can carry any supported message without extra setup.
 *
 * The generated message types are cosmjs-compatible: each exposes
 * `encode`/`decode`/`fromPartial`, which is all {@link Registry} requires.
 */

import {
  Registry,
  type GeneratedType,
} from "@cosmjs/proto-signing";
import { defaultRegistryTypes } from "@cosmjs/stargate";

import * as amm from "../codegen/qorechain/amm/v1/tx";
import * as bridge from "../codegen/qorechain/bridge/v1/tx";
import * as qcb from "../codegen/qorechain/bridge/v1/qcb";
import * as rdk from "../codegen/qorechain/rdk/v1/tx";
import * as multilayer from "../codegen/qorechain/multilayer/v1/tx";
import * as pqc from "../codegen/qorechain/pqc/v1/tx";
import * as svm from "../codegen/qorechain/svm/v1/tx";
import * as lightnode from "../codegen/qorechain/lightnode/v1/tx";
import * as license from "../codegen/qorechain/license/v1/tx";
import * as abstractaccount from "../codegen/qorechain/abstractaccount/v1/tx";
import * as crossvm from "../codegen/qorechain/crossvm/v1/tx";
import * as rlconsensus from "../codegen/qorechain/rlconsensus/v1/tx";
import * as stakingtier from "../codegen/qorechain/stakingtier/v1/tx";

/**
 * Every QoreChain custom-module message type, as `[typeUrl, GeneratedType]`
 * pairs ready to register. The `typeUrl` strings are the canonical on-chain
 * identifiers (`/qorechain.<module>.v1.Msg<Name>`).
 *
 * Generated `Msg*` objects satisfy cosmjs's structural `GeneratedType`
 * (encode/decode/fromPartial); the cast bridges the slightly wider ts-proto
 * `MessageFns` shape to that interface.
 */
export const qorechainRegistryTypes: ReadonlyArray<[string, GeneratedType]> = [
  // amm
  ["/qorechain.amm.v1.MsgCreatePool", amm.MsgCreatePool],
  ["/qorechain.amm.v1.MsgAddLiquidity", amm.MsgAddLiquidity],
  ["/qorechain.amm.v1.MsgRemoveLiquidity", amm.MsgRemoveLiquidity],
  ["/qorechain.amm.v1.MsgSwapExactIn", amm.MsgSwapExactIn],
  ["/qorechain.amm.v1.MsgSwapExactOut", amm.MsgSwapExactOut],
  ["/qorechain.amm.v1.MsgPausePool", amm.MsgPausePool],
  ["/qorechain.amm.v1.MsgResumePool", amm.MsgResumePool],
  // bridge
  ["/qorechain.bridge.v1.MsgBridgeDeposit", bridge.MsgBridgeDeposit],
  ["/qorechain.bridge.v1.MsgQCBWithdraw", qcb.MsgQCBWithdraw],
  ["/qorechain.bridge.v1.MsgQCBCancelWithdrawal", qcb.MsgQCBCancelWithdrawal],
  ["/qorechain.bridge.v1.MsgBridgeWithdraw", bridge.MsgBridgeWithdraw],
  [
    "/qorechain.bridge.v1.MsgRegisterBridgeValidator",
    bridge.MsgRegisterBridgeValidator,
  ],
  ["/qorechain.bridge.v1.MsgBridgeAttestation", bridge.MsgBridgeAttestation],
  ["/qorechain.bridge.v1.MsgUpdateEthLightClient", bridge.MsgUpdateEthLightClient],
  ["/qorechain.bridge.v1.MsgUpdateChainConfig", bridge.MsgUpdateChainConfig],
  ["/qorechain.bridge.v1.MsgSetVerifierBootstrap", bridge.MsgSetVerifierBootstrap],
  [
    "/qorechain.bridge.v1.MsgUpdateCircuitBreakerLimits",
    bridge.MsgUpdateCircuitBreakerLimits,
  ],
  // rdk
  ["/qorechain.rdk.v1.MsgCreateRollup", rdk.MsgCreateRollup],
  ["/qorechain.rdk.v1.MsgSubmitBatch", rdk.MsgSubmitBatch],
  ["/qorechain.rdk.v1.MsgChallengeBatch", rdk.MsgChallengeBatch],
  ["/qorechain.rdk.v1.MsgResolveChallenge", rdk.MsgResolveChallenge],
  ["/qorechain.rdk.v1.MsgPauseRollup", rdk.MsgPauseRollup],
  ["/qorechain.rdk.v1.MsgResumeRollup", rdk.MsgResumeRollup],
  ["/qorechain.rdk.v1.MsgStopRollup", rdk.MsgStopRollup],
  ["/qorechain.rdk.v1.MsgExecuteWithdrawal", rdk.MsgExecuteWithdrawal],
  ["/qorechain.rdk.v1.MsgUpdateParams", rdk.MsgUpdateParams],
  // multilayer
  [
    "/qorechain.multilayer.v1.MsgRegisterSidechain",
    multilayer.MsgRegisterSidechain,
  ],
  [
    "/qorechain.multilayer.v1.MsgRegisterPaychain",
    multilayer.MsgRegisterPaychain,
  ],
  ["/qorechain.multilayer.v1.MsgAnchorState", multilayer.MsgAnchorState],
  [
    "/qorechain.multilayer.v1.MsgRouteTransaction",
    multilayer.MsgRouteTransaction,
  ],
  [
    "/qorechain.multilayer.v1.MsgUpdateLayerStatus",
    multilayer.MsgUpdateLayerStatus,
  ],
  ["/qorechain.multilayer.v1.MsgChallengeAnchor", multilayer.MsgChallengeAnchor],
  ["/qorechain.multilayer.v1.MsgUpdateParams", multilayer.MsgUpdateParams],
  // pqc
  ["/qorechain.pqc.v1.MsgRegisterPQCKey", pqc.MsgRegisterPQCKey],
  ["/qorechain.pqc.v1.MsgRegisterPQCKeyV2", pqc.MsgRegisterPQCKeyV2],
  ["/qorechain.pqc.v1.MsgMigratePQCKey", pqc.MsgMigratePQCKey],
  ["/qorechain.pqc.v1.MsgRotatePQCKey", pqc.MsgRotatePQCKey],
  ["/qorechain.pqc.v1.MsgRegisterKEMKey", pqc.MsgRegisterKEMKey],
  ["/qorechain.pqc.v1.MsgRemoveKEMKey", pqc.MsgRemoveKEMKey],
  ["/qorechain.pqc.v1.MsgOpenEVMWindow", pqc.MsgOpenEVMWindow],
  ["/qorechain.pqc.v1.MsgCloseEVMWindow", pqc.MsgCloseEVMWindow],
  ["/qorechain.pqc.v1.MsgOpenSVMWindow", pqc.MsgOpenSVMWindow],
  ["/qorechain.pqc.v1.MsgCloseSVMWindow", pqc.MsgCloseSVMWindow],
  ["/qorechain.pqc.v1.MsgProvePQCKeyPossession", pqc.MsgProvePQCKeyPossession],
  [
    "/qorechain.pqc.v1.MsgAuthorizeEVMDelegation",
    pqc.MsgAuthorizeEVMDelegation,
  ],
  ["/qorechain.pqc.v1.MsgClearEVMDelegation", pqc.MsgClearEVMDelegation],
  ["/qorechain.pqc.v1.MsgDeprecateAlgorithm", pqc.MsgDeprecateAlgorithm],
  ["/qorechain.pqc.v1.MsgDisableAlgorithm", pqc.MsgDisableAlgorithm],
  // svm
  ["/qorechain.svm.v1.MsgDeployProgram", svm.MsgDeployProgram],
  ["/qorechain.svm.v1.MsgCreateAccount", svm.MsgCreateAccount],
  ["/qorechain.svm.v1.MsgExecuteProgram", svm.MsgExecuteProgram],
  ["/qorechain.svm.v1.MsgRegisterSVMPQCKey", svm.MsgRegisterSVMPQCKey],
  ["/qorechain.svm.v1.MsgSolanaTransaction", svm.MsgSolanaTransaction],
  ["/qorechain.svm.v1.MsgUpdateParams", svm.MsgUpdateParams],
  // lightnode
  ["/qorechain.lightnode.v1.MsgRegisterLightNode", lightnode.MsgRegisterLightNode],
  ["/qorechain.lightnode.v1.MsgHeartbeat", lightnode.MsgHeartbeat],
  [
    "/qorechain.lightnode.v1.MsgDeregisterLightNode",
    lightnode.MsgDeregisterLightNode,
  ],
  [
    "/qorechain.lightnode.v1.MsgClaimLightNodeRewards",
    lightnode.MsgClaimLightNodeRewards,
  ],
  // license
  ["/qorechain.license.v1.MsgGrantLicense", license.MsgGrantLicense],
  ["/qorechain.license.v1.MsgRevokeLicense", license.MsgRevokeLicense],
  ["/qorechain.license.v1.MsgSuspendLicense", license.MsgSuspendLicense],
  ["/qorechain.license.v1.MsgResumeLicense", license.MsgResumeLicense],
  ["/qorechain.license.v1.MsgUpdateAuthority", license.MsgUpdateAuthority],
  // abstractaccount
  [
    "/qorechain.abstractaccount.v1.MsgCreateAbstractAccount",
    abstractaccount.MsgCreateAbstractAccount,
  ],
  [
    "/qorechain.abstractaccount.v1.MsgUpdateSpendingRules",
    abstractaccount.MsgUpdateSpendingRules,
  ],
  [
    "/qorechain.abstractaccount.v1.MsgRegisterAuthenticator",
    abstractaccount.MsgRegisterAuthenticator,
  ],
  [
    "/qorechain.abstractaccount.v1.MsgRevokeAuthenticator",
    abstractaccount.MsgRevokeAuthenticator,
  ],
  ["/qorechain.abstractaccount.v1.MsgExecuteEVM", abstractaccount.MsgExecuteEVM],
  [
    "/qorechain.abstractaccount.v1.MsgExecuteCosmos",
    abstractaccount.MsgExecuteCosmos,
  ],
  ["/qorechain.abstractaccount.v1.MsgUpdateConfig", abstractaccount.MsgUpdateConfig],
  // crossvm
  ["/qorechain.crossvm.v1.MsgCrossVMCall", crossvm.MsgCrossVMCall],
  ["/qorechain.crossvm.v1.MsgProcessQueue", crossvm.MsgProcessQueue],
  ["/qorechain.crossvm.v1.MsgUpdateParams", crossvm.MsgUpdateParams],
  // stakingtier (chain v3.2.4)
  ["/qorechain.stakingtier.v1.MsgLockDelegation", stakingtier.MsgLockDelegation],
  ["/qorechain.stakingtier.v1.MsgUnlockEarly", stakingtier.MsgUnlockEarly],
  ["/qorechain.stakingtier.v1.MsgClaimBonus", stakingtier.MsgClaimBonus],
  ["/qorechain.stakingtier.v1.MsgUpdateParams", stakingtier.MsgUpdateParams],
  // rlconsensus
  ["/qorechain.rlconsensus.v1.MsgSetAgentMode", rlconsensus.MsgSetAgentMode],
  ["/qorechain.rlconsensus.v1.MsgResumeAgent", rlconsensus.MsgResumeAgent],
  ["/qorechain.rlconsensus.v1.MsgUpdatePolicy", rlconsensus.MsgUpdatePolicy],
  [
    "/qorechain.rlconsensus.v1.MsgUpdateRewardWeights",
    rlconsensus.MsgUpdateRewardWeights,
  ],
].map(([typeUrl, type]) => [typeUrl as string, type as unknown as GeneratedType]);

/**
 * Build a cosmjs {@link Registry} covering the standard Native messages plus
 * every QoreChain custom-module message.
 *
 * @param extraTypes - Optional additional `[typeUrl, GeneratedType]` pairs to
 *   register on top (e.g. messages from a private module). Registered last, so
 *   they override any colliding built-in `typeUrl`.
 */
export function qorechainRegistry(
  extraTypes: ReadonlyArray<[string, GeneratedType]> = [],
): Registry {
  const registry = new Registry(defaultRegistryTypes);
  for (const [typeUrl, type] of qorechainRegistryTypes) {
    registry.register(typeUrl, type);
  }
  for (const [typeUrl, type] of extraTypes) {
    registry.register(typeUrl, type);
  }
  return registry;
}
