/**
 * `@qorechain/evm` - a thin, type-safe adapter over [viem](https://viem.sh) for
 * the QoreChain EVM Engine.
 *
 * It does not reimplement an EVM client; viem is a peer dependency. This package
 * adds QoreChain-specific conveniences: a chain-aware client factory with EVM
 * chain-id auto-detection, ERC-20 helpers, contract deploy/call wrappers, and
 * typed bindings for QoreChain's EVM precompiles.
 */

/** Package version. */
export const VERSION = "0.8.0";

export {
  createEvmClient,
  type CreateEvmClientOptions,
  type EvmClient,
  type EvmEndpoints,
} from "./client";

export {
  qorechain,
  qorechainTestnet,
  QORECHAIN_CHAINS,
  QORECHAIN_REST_ENDPOINTS,
} from "./chains";

// The EVM authorisation window: read it, compose the native-lane message that
// opens it, size it, and classify a refusal.
export {
  evmWindowStatus,
  parseEvmWindow,
  openEvmWindowMessage,
  checkOpenEvmWindowParams,
  requireEvmWindowScope,
  classifyEvmWindowRejection,
  isEvmWindowRejection,
  evmWindowCost,
  weiToUqorCeil,
  toQorAddress,
  toEvmAddress,
  normalizeEvmSender,
  OPEN_EVM_WINDOW_TYPE_URL,
  CLOSE_EVM_WINDOW_TYPE_URL,
  MAX_EVM_WINDOW_BLOCKS,
  MAX_EVM_WINDOW_TXS,
  MAX_EVM_WINDOW_TARGETS,
  type EvmWindow,
  type EvmWindowRejection,
  type EvmWindowStatusOptions,
  type OpenEvmWindowParams,
  type OpenEvmWindowValue,
  type OpenEvmWindowMessage,
  type WindowFetchLike,
} from "./window";

export { evmAccountFromPrivateKey } from "./accounts";

export {
  erc20,
  balanceOf,
  allowance,
  metadata,
  transfer,
  approve,
  type Erc20Metadata,
} from "./erc20";

export {
  erc721,
  type Erc721Metadata,
} from "./erc721";

export { erc1155 } from "./erc1155";

export {
  fees,
  estimateEip1559Fees,
  gasPrice,
  type Eip1559Fees,
} from "./fees";

export {
  deployContract,
  readContract,
  writeContract,
  type DeployContractArgs,
} from "./contracts";

export {
  precompiles,
  pqcVerify,
  pqcKeyStatus,
  rlConsensusParams,
  PRECOMPILE_ADDRESSES,
  AI_RISK_SCORE_ADDRESS,
  AI_ANOMALY_CHECK_ADDRESS,
  type PqcVerifyArgs,
  type PqcKeyStatus,
  type AiRiskScore,
  type AiAnomalyCheckArgs,
  type AiAnomalyCheck,
  type ConsensusParams,
} from "./precompiles";

// AI pre-flight risk scoring - the high-level, positional-argument surface for
// QoreChain's on-chain AI precompiles (score + anomaly + a bundled simulate).
export {
  ai,
  aiRiskScore,
  aiAnomalyCheck,
  simulateWithRiskScore,
  RISK_LEVEL_UNSAFE_THRESHOLD,
  type PreflightTx,
  type PreflightResult,
} from "./ai";

export {
  ERC20_ABI,
  ERC721_ABI,
  ERC1155_ABI,
  IQORE_PQC_ABI,
  IQORE_AI_ABI,
  IQORE_CONSENSUS_ABI,
} from "./abi";

export {
  getEvmWalletClient,
  requestAccounts,
  addQoreChainNetwork,
  switchChain,
  ensureEvmChain,
  EvmChainMismatchError,
  QORECHAIN_EVM_CHAIN_IDS,
  discoverEvmProviders,
  toHexChainId,
  type EnsureEvmChainOptions,
  type Eip1193Provider,
  type EvmNetworkInfo,
  type GetEvmWalletClientOptions,
  type EvmWalletConnection,
  type Eip6963ProviderDetail,
} from "./wallet";

export {
  decodeEvmError,
  EVM_TX_GAS_CAP,
  EvmGasCapExceededError,
  isEvmGasCapAnswer,
  type DecodedEvmError,
} from "./errors";

// Cross-VM bridge precompile 0x0901; target VM 2 (SVM) from chain v3.2.10;
// executeCrossVMCallWithCallback from chain v3.3.0.
export {
  IQORE_CROSSVM_ABI,
  BRIDGE_TARGET_VM,
  CROSSVM_SELECTORS,
  CROSSVM_CALLBACK_BIT,
  CrossVmTargetVmError,
  crossVmCallData,
  crossVmCallWithCallbackData,
  encodeSvmInstruction,
  bridgeSvmCallData,
  bridgeSvmCallRequest,
  decodeBridgeAnswer,
  type SvmInstructionAccount,
  type CrossVmCallArgs,
  type BridgeSvmCallOptions,
} from "./crossvm-bridge";

export {
  createEvmSubscriptionClient,
  watchBlocks,
  watchEvent,
  watchContractEvent,
  watchPendingTransactions,
  type CreateEvmSubscriptionClientOptions,
  type EvmWsEndpoints,
  type Unwatch,
} from "./subscribe";
