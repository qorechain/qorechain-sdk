/**
 * `@qorechain/sdk` public API.
 *
 * The exports below are the deliberate, supported surface of the SDK. Start with
 * {@link createClient} for the high-level composed client; the individual
 * networks, accounts, query clients, and tx primitives are also exported for
 * callers who want to compose them directly. Internal helpers are not exported.
 */

/** SDK version. */
export const VERSION = "0.17.1";

// Top-level factory: the recommended entrypoint that resolves a network and
// composes the read clients, fee helper, and a lazy signing entrypoint.
export { createClient } from "./client";
export type {
  QoreChainClient,
  CreateClientOptions,
  ConnectTxOptions,
  ClientFees,
} from "./client";

// Networks: presets, lookup/list helpers, and config types.
export * from "./config/networks";

// Explorer + faucet helpers (config-driven; no hostnames baked in). The
// explorer URL builders and faucet request require the network's
// `explorerUrl` / `faucetUrl` (both `undefined` by default) and throw a clear
// error otherwise.
export {
  explorerTxUrl,
  explorerAddressUrl,
  explorerBlockUrl,
  type ExplorerConfig,
} from "./explorer";
export {
  requestFaucet,
  type FaucetConfig,
  type RequestFaucetOptions,
} from "./faucet";

// Utilities: denom conversion and address encoding/validation.
export * from "./utils/denom";
export * from "./utils/address";
// Generic integer-exact unit math (EVM 18-decimals etc.), hash helpers, and
// cross-VM address validation + EIP-55 checksum.
export { parseUnits, formatUnits } from "./utils/units";
export {
  sha256,
  sha256Hex,
  keccak256,
  keccak256Hex,
  ripemd160,
  ripemd160Hex,
  toHex,
} from "./utils/hash";
export type { HashInput } from "./utils/hash";
export {
  isValidEvmAddress,
  toChecksumAddress,
  isChecksumAddress,
  isValidSvmAddress,
} from "./utils/validation";

// Accounts & keys. Re-export the documented derivation functions and types only.
// The derive functions return key material deliberately (callers need it for
// signing); nothing here leaks secrets implicitly.
export {
  generateMnemonic,
  validateMnemonic,
  deriveNativeAccount,
  deriveEvmAccount,
  deriveSvmAccount,
} from "./accounts/wallet";
export type {
  KeyType,
  Account,
  DerivationOptions,
  Secp256k1Account,
  Ed25519Account,
} from "./accounts/types";

// Unified eth-native accounts: ONE eth_secp256k1 key = ONE 20-byte identity
// rendered as all three QoreChain encodings (qor1… / 0x… / base58) sharing one
// balance, plus a deterministic ML-DSA-87 PQC key for the hybrid ante. Additive
// to the legacy coin-118 `deriveNativeAccount` (still supported).
export {
  deriveUnifiedAccount,
  unifiedAccountFromSeed,
  addressesFrom20,
  qoreAddresses,
} from "./accounts/unified";
export type {
  UnifiedAccount,
  UnifiedAddresses,
  SeedPqcOptions,
} from "./accounts/unified";
// PQC recovery codes (QRC1): a second secret, independent of the classical key,
// that the account's ML-DSA-87 key is derived from (same format as the
// wallet-adapter).
export {
  generatePqcRecoveryCode,
  isValidRecoveryCode,
  normalizeRecoveryCode,
  pqcKeyFromRecoveryCode,
  pqcRecoveryCodeFromSecret,
  PQC_RECOVERY_CODE_PREFIX,
  PQC_RECOVERY_SECRET_LENGTH,
} from "./accounts/recovery";
// REMOVED in v0.8.0: deriving a spend key from a wallet signature is unsafe.
// Both functions are retained as throwing stubs so existing imports fail loudly.
// Link an external wallet key through the authenticator lanes instead.
export {
  unifiedAccountFromPhantomSignature,
  connectPhantomUnified,
} from "./accounts/phantom";
export type {
  PhantomProvider,
  ConnectPhantomUnifiedOptions,
} from "./accounts/phantom";

// Post-quantum (PQC) signing: ML-DSA-87 (Dilithium-5) primitives, the pluggable
// Signer abstraction, and the on-chain hybrid-signature extension builder.
export {
  AlgorithmUnspecified,
  AlgorithmDilithium5,
  AlgorithmMLKEM1024,
  algorithmName,
  isSignatureAlgorithm,
  ML_DSA_87_PUBLIC_KEY_LENGTH,
  ML_DSA_87_SECRET_KEY_LENGTH,
  ML_DSA_87_SIGNATURE_LENGTH,
  ML_DSA_87_SEED_LENGTH,
  HYBRID_SIG_TYPE_URL,
  generatePqcKeypair,
  pqcSign,
  pqcVerify,
  buildHybridSignatureExtension,
  PqcSigner,
  HybridSigner,
} from "./accounts/pqc";
export type {
  AlgorithmID,
  PqcKeypair,
  PQCHybridSignature,
  Signer,
  SignOutput,
  SignatureMode,
  PqcSignaturePart,
} from "./accounts/pqc";

// Read/query clients: shared HTTP transport, Native+custom REST, the generic
// JSON-RPC 2.0 client (with thin EVM helpers), and the typed `qor_` namespace.
export {
  getJson,
  postJsonRpc,
  buildUrl,
  joinUrl,
  QoreHttpError,
} from "./query/http";
export type {
  FetchLike,
  QueryValue,
  HttpOptions,
  GetJsonOptions,
} from "./query/http";
export { JsonRpcClient, JsonRpcError } from "./query/jsonrpc";
export type {
  JsonRpcClientOptions,
  JsonRpcResponse,
  JsonRpcErrorObject,
} from "./query/jsonrpc";
export { RestClient } from "./query/rest";
export type {
  RestClientOptions,
  Coin,
  PageResponse,
  AllBalancesResponse,
  BalanceResponse,
  Pagination,
  PaginatedOptions,
  FeeUrgency,
  PermissionSchemaResponse,
  AbstractAccountView,
  AbstractAccountConfigView,
} from "./query/rest";
export { QorClient } from "./query/qor";

// Cross-VM reads: typed REST wrappers over `x/crossvm`. EVM→native routing
// itself runs on-chain via the cross-VM bridge precompile in `@qorechain/evm`;
// these helpers (and `QorClient.getCrossVmMessage`) track message state.
export {
  getCrossVmMessage,
  getPendingCrossVmMessages,
  getPendingCrossVmMessagesPage,
  getCrossVmParams,
  CROSSVM_PENDING_PAGE_LIMIT,
  CROSSVM_PENDING_MAX_PAGES,
} from "./query/crossvm";
export type {
  CrossVmMessage,
  CrossVmMessageResponse,
  PendingCrossVmMessagesResponse,
  PendingCrossVmMessagesOptions,
  CrossVmParamsResponse,
} from "./query/crossvm";

// AI pre-flight risk scoring - on-chain AI risk/anomaly scoring
// over the EVM precompiles. The implementation lives in `@qorechain/evm` (which
// owns viem); it is re-exported here for discovery. `@qorechain/evm` is an
// OPTIONAL peer dependency - install it (and viem) to use these helpers.
export {
  ai,
  aiRiskScore,
  aiAnomalyCheck,
  simulateWithRiskScore,
  RISK_LEVEL_UNSAFE_THRESHOLD,
  AI_RISK_SCORE_ADDRESS,
  AI_ANOMALY_CHECK_ADDRESS,
} from "./evm/ai-preflight";
export type {
  AiRiskScore,
  AiAnomalyCheck,
  PreflightTx,
  PreflightResult,
} from "./evm/ai-preflight";

// CosmWasm: read/signing client constructors plus thin typed wrappers over
// `@cosmjs/cosmwasm-stargate` (query/instantiate/execute/upload).
export {
  createCosmWasmClient,
  connectCosmWasmSigner,
  queryContractSmart,
  getContractInfo,
  instantiate,
  execute,
  uploadCode,
  instantiate2,
  migrate,
  updateAdmin,
  clearAdmin,
  getCodes,
  getContracts,
  getCodeDetails,
  wasmFee,
  COSMWASM_MIN_GAS_MULTIPLIER,
} from "./cosmwasm";
export type {
  ContractMsg,
  FeeInput,
  CosmWasmReadClient,
  CosmWasmSigningClient,
  InstantiateOpts,
} from "./cosmwasm";

// Native transactions: fee estimation, the signer adapter, the tx builder /
// broadcaster, the low-level PQC hybrid extension encode/attach helpers, and the
// end-to-end hybrid (classical + PQC) signing/broadcast builder. See each module
// for details.
export {
  estimateFee,
  STATIC_FALLBACK,
  COSMOS_TX_MAX_GAS,
  EVM_TX_MAX_GAS_DEFAULT,
  WASM_GAS_MULTIPLIER_MIN,
  WASM_EXECUTION_TYPE_URLS,
  carriesWasmExecution,
  checkCosmosGasLimit,
  checkEvmGasLimit,
  estimateEvmGas,
  EvmGasCapExceededError,
  fetchEvmLimits,
  MIN_GAS_PRICE_FLOOR_UQOR,
  fetchMinGasPriceUqor,
  recommendedGasPriceUqor,
} from "./tx/fees";
export type { StdFee, EstimateFeeOptions, EvmLimits } from "./tx/fees";
export { directSignerFromPrivateKey } from "./tx/signer-adapter";
export type { BroadcastMode, BroadcastResult } from "./tx/broadcast";
export {
  TxClient,
  MSG_SEND_TYPE_URL,
  buildAminoTypes,
  DEFAULT_GAS_MULTIPLIER,
  DEFAULT_GAS_PRICE,
  HYBRID_VERIFY_GAS,
  EXACT_GAS_MULTIPLIER,
  EXACT_GAS_HEADROOM,
  exactHybridGas,
  assertCrossVmAsyncFieldsSupported,
  clearCrossVmFeatureCache,
  CROSSVM_ASYNC_GAS_PRICED_FEATURE,
  CROSSVM_ASYNC_ESCROW_FEATURE,
  SVM_WRITE_TYPE_URLS,
} from "./tx/builder";
export type {
  GasEstimate,
  SigningClientLike,
  HybridSigningOptions,
  TxClientOptions,
  TxConnectOptions,
  SignAndBroadcastOptions,
  SimulateOptions,
  BankSendOptions,
  AutoFeeOptions,
  FeeInput as TxFeeInput,
} from "./tx/builder";
// Auto-gas fee math: gas-price parsing and ceil(gas * price) fee computation.
export { GasPrice, calculateFee } from "./tx/gas";

// Transaction error decoding: structured, human-readable errors with a typed
// QoreTxError thrown on non-zero ABCI codes.
export {
  decodeTxError,
  isTxFailure,
  QoreTxError,
  ChainIdMismatchError,
  PqcSingleHybridExtensionError,
  PQC_SINGLE_HYBRID_EXTENSION_MESSAGE,
  toQoreTxError,
  txErrorFrom,
} from "./errors";
export type {
  TxErrorInput,
  DecodedTxError,
  TxResultLike,
} from "./errors";

// Event subscriptions over the consensus RPC websocket: new blocks and Tx
// events, each returning an unsubscribe function.
export {
  createSubscriptionClient,
  toWebsocketUrl,
  subscribeNewBlocks,
  subscribeTx,
  buildTxQuery,
} from "./subscribe";
export type {
  Handler,
  Unsubscribe,
  EventStream,
  NewBlockEventLike,
  TxEventLike,
  SubscriptionClient,
  TxQueryFilters,
} from "./subscribe";

// Tx tracking + retry: poll for inclusion, broadcast-and-wait, and a transient
// error retry helper.
export {
  waitForTx,
  broadcastAndWait,
  withRetry,
  parseTxCode,
  txHashOf,
  isTransientNetworkError,
  TxInclusionTimeoutError,
  broadcastTxBytesAndWait,
  commitTxBytes,
} from "./track";
export type {
  GetTxFn,
  WaitForTxOptions,
  BroadcastAndWaitOptions,
  BroadcastTxBytesOptions,
  CommitTransport,
  CommittedTx,
  IndexedTxLike,
  IncludedTx,
  SyncBroadcaster,
  RetryOptions,
} from "./track";

// Block/tx lookup + search over REST, with an events query builder.
export {
  getTx,
  getBlock,
  getLatestBlock,
  searchTxs,
  buildEventsQuery,
  searchTxsByHeightRange,
  heightRangeQuery,
  iterateTxsByHeightWindows,
  SearchTooManyMatchesError,
  isSearchTooManyMatches,
  MAX_SEARCH_MATCHES,
} from "./search";
export type {
  GetTxResponse,
  GetBlockResponse,
  SearchTxsResponse,
  TxOrderBy,
  SearchTxsOptions,
  EventFilters,
  SearchTxsByHeightRangeOptions,
  IterateTxsByHeightWindowsOptions,
} from "./search";
// Authenticator lanes (v3.1.85): byte-exact sign-bytes builders for the EVM
// and Native (Cosmos) spend lanes and the PQC key-rotation payload. Pure byte
// math - no wallet, no network. The DX builders that sign them are exported
// below from ./wallet/authenticator.
export {
  evmAuthSignBytes,
  evmAuthSignBytesV2,
  resolveEvmAuthDigestVersion,
  AA_HARDENING_FEATURE,
  clearEvmAuthDigestCache,
  fetchAuthNonce,
  cosmosAuthSignBytes,
  rotationSignBytes,
  be64,
  lengthPrefixed,
  AUTHENTICATOR_LINK_HEADER,
  authenticatorLinkMessage,
  authenticatorLinkMessageBytes,
  validateAuthenticatorKey,
} from "./tx/authenticator";
export type {
  AuthNonce,
  AuthenticatorScheme,
  EvmAuthSignBytesInput,
  EvmAuthSignBytesV2Input,
  EvmAuthDigestVersion,
  CosmosAuthSignBytesInput,
} from "./tx/authenticator";
export { encodeHybridExtension, attachHybridExtension } from "./tx/hybrid";
export type { HybridPlacement, AttachHybridOptions } from "./tx/hybrid";
// The EVM-lane post-quantum authorisation window (chain v3.2.0): an EVM tx is
// admitted only from an account with a registered PQC key AND a live window,
// opened by a Cosmos-lane message. Opening one ADVANCES the EVM nonce.
export {
  MAX_EVM_WINDOW_BLOCKS,
  MAX_EVM_WINDOW_TXS,
  MAX_EVM_WINDOW_TARGETS,
  openEvmWindowMsg,
  checkOpenEvmWindowScope,
  requireEvmWindowScope,
  closeEvmWindowMsg,
  fetchEvmWindow,
  classifyEvmWindowRejection,
  isEvmWindowRejection,
} from "./pqc/evm-window";
export type {
  OpenEvmWindowParams,
  OpenEvmWindowScope,
  EvmWindow,
  EvmWindowRejection,
} from "./pqc/evm-window";

// SVM authorisation window + key proof (chain v3.2.9).
export {
  SVM_WINDOW_KEY_PROOF_PREFIX,
  SPL_TOKEN_PROGRAM_ID,
  SPL_TOKEN_2022_PROGRAM_ID,
  SVM_DISABLED_CHAIN_IDS,
  SVM_WINDOW_GRANT_REFUSED_TEXT,
  svmPubkeyBytes,
  svmPubkeyBase58,
  svmWindowKeyProofSignBytes,
  signSvmWindowKeyProof,
  verifySvmWindowKeyProof,
  fetchSvmWindowKeyProof,
  prepareSvmWindowKeyProof,
  openSvmWindowMsg,
  closeSvmWindowMsg,
  assertSvmWritesAllowed,
  svmWindowLimitsNotice,
  classifySvmWindowRefusal,
  parseSvmWindow,
  fetchSvmWindow,
  fetchSvmFlatFee,
} from "./pqc/svm-window";
export type {
  SvmPubkeyInput,
  SvmWindowKeyProofParams,
  SvmWindowKeyProofInfo,
  OpenSvmWindowParams,
  SvmWindow,
} from "./pqc/svm-window";

// Cross-VM calls into SVM programs: the payload format, and the EVM bridge
// allowlist entries for SVM programs (chain v3.2.10).
export {
  CROSSVM_BRIDGE_TARGET_VM_SVM,
  encodeCrossVmSvmInstruction,
  encodeCrossVmSvmInstructionHex,
  decodeCrossVmSvmInstruction,
  isCanonicalSvmProgram,
  bridgeSvmTarget,
  parseBridgeSvmProgram,
  fetchBridgeSvmProgram,
  bridgeSvmAllowlistEntry,
} from "./helpers/crossvm-svm";
export type {
  SvmAccountMetaInput,
  SvmAccountMeta,
  BridgeSvmProgram,
  BridgeSvmPin,
} from "./helpers/crossvm-svm";

// QCB bridge, user side (chain v3.2.9).
export { toQcbHex32, qcbWithdrawMsg, qcbCancelWithdrawalMsg } from "./helpers/qcb";
export type { QcbWithdrawParams } from "./helpers/qcb";

// EIP-7702 delegation consent (chain v3.2.2).
export {
  MAX_EVM_DELEGATION_CONSENT_BLOCKS,
  MAX_EVM_AUTHORIZATIONS_PER_TX,
  EVM_DELEGATION_CLEAR,
  authorizeEvmDelegationMsg,
  clearEvmDelegationMsg,
  fetchEvmDelegationConsent,
  evmDelegationTupleNonce,
  classifyEvmDelegationRejection,
} from "./pqc/evm-delegation";
export type {
  AuthorizeEvmDelegationParams,
  EvmDelegationConsent,
  EvmDelegationRejection,
} from "./pqc/evm-delegation";

// The chain's key structure rule (versions 1 and 2): applied by registration,
// rotation, hybrid signature embedding, verification and KEM key checks.
export {
  WEAK_KEY_STRUCTURE_MESSAGE,
  KEY_STRUCTURE_PROBE_MESSAGE,
  hasWeakKeyStructure,
  hasWeakKeyStructureV2,
  structureProbeSignatureMlDsa87,
  structureProbeVerifiesMlDsa87,
  // Aliases (same functions) under the names @qorechain/qoresign and @qorechain/pqc use.
  keyStructureProbeSignature,
  keyStructureProbeVerifies,
  keyStructureProbeMlDsa87,
  keyStructureProbeVerifiesMlDsa87,
} from "./pqc/key-structure";

// PQC registration integrity and proof of possession (chain v3.2.3).
export {
  KEY_TYPE_CLASSICAL_ONLY,
  PROOF_OF_POSSESSION_DOMAIN,
  isDegeneratePqcPublicKey,
  validateRegisteredPqcKey,
  proofOfPossessionSignBytes,
  signProofOfPossession,
  verifyProofOfPossession,
  assertProofOfPossession,
  ProofOfPossessionMismatchError,
} from "./pqc/key-integrity";
export type { ProofOfPossessionInput } from "./pqc/key-integrity";

// The ecdsa_pubkey rule of PQC registration (chain v3.2.2).
export {
  COMPRESSED_SECP256K1_LENGTH,
  validateClassicalKeyForSender,
} from "./pqc/classical-key";

// Which chain releases a network has applied: set a release's new optional
// fields only after it, or a node below it refuses the whole transaction.
export {
  CHAIN_UPGRADE_V3_2_2,
  CHAIN_UPGRADE_V3_2_3,
  CHAIN_UPGRADE_V3_2_4,
  CHAIN_UPGRADE_V3_2_5,
  CHAIN_UPGRADE_V3_2_10,
  CHAIN_UPGRADE_V3_3_0,
  fetchUpgradeAppliedHeight,
  isUpgradeApplied,
  requireUpgradeApplied,
  clearUpgradeCache,
} from "./tx/upgrades";
export type { UpgradeQueryOptions } from "./tx/upgrades";

// Protocol feature switches (chain v3.2.4): which consensus rules a network
// enforces today, by name.
export {
  fetchProtocolFeatures,
  isProtocolFeatureEnabled,
  lookupProtocolFeature,
  isProofOfPossessionExpected,
  ProtocolFeaturesUnavailableError,
  PQC_POSSESSION_FLAG_FEATURE,
  PQC_POSSESSION_PROOF_FEATURE,
} from "./pqc/protocol-features";
export type { ProtocolFeature, ProtocolFeatures, ProtocolFeatureState } from "./pqc/protocol-features";

// Staking tiers (chain v3.2.4): reads and the composers' checks. The messages
// are in `msg.stakingtier`.
export {
  STAKING_LOCK_MONTHS,
  validateLockDelegation,
  fetchStakingTierParams,
  fetchStakingLocks,
  fetchStakingTierPool,
} from "./stakingtier";
export type { StakingTierParams, StakingLock, StakingLocks, StakingTierPool } from "./stakingtier";

// KEM key registry (chain v3.2.5): publish, read and withdraw an account's
// ML-KEM-1024 encapsulation key. The messages are `msg.pqc.registerKemKey` and
// `msg.pqc.removeKemKey`.
export {
  KEM_ALGORITHM_ML_KEM_1024,
  ML_KEM_1024_PUBLIC_KEY_SIZE,
  REGISTER_KEM_KEY_TYPE_URL,
  REMOVE_KEM_KEY_TYPE_URL,
  validateKemPublicKey,
  parseKemKey,
  fetchKemKey,
} from "./pqc/kem";
export type { KemKey, KemKeyResult } from "./pqc/kem";

// Abstract-account reads and the MsgUpdateConfig checks (chain v3.2.5).
export {
  fetchSpendingRules,
  fetchAuthenticators,
  parseSpendingRules,
  parseAuthenticators,
  validateUpdateConfig,
} from "./abstractaccount";
export type { SpendingRules, SpendingRuleView, AuthenticatorRuleView, AuthenticatorView } from "./abstractaccount";

// Checks for the crossvm and rdk governance MsgUpdateParams (chain v3.2.5).
export {
  validateCrossVmUpdateParams,
  validateRdkUpdateParams,
  validateSvmUpdateParams,
  CROSSVM_UPDATE_PARAMS_FIELDS,
  RDK_UPDATE_PARAMS_FIELDS,
  SVM_PARAMS_FIELDS,
  fetchCrossVmUpdateParams,
  fetchRdkUpdateParams,
  fetchSvmUpdateParams,
  crossvmUpdateParamsFromCurrent,
  isCrossVmBridgeSvmEnabled,
  fetchCrossVmStrictDelisted,
  SVM_BRIDGE_BUILTIN_PROGRAMS,
  CROSSVM_BRIDGE_SVM_FEATURE,
  rdkUpdateParamsFromCurrent,
  svmUpdateParamsFromCurrent,
  CROSSVM_MAX_MESSAGE_SIZE,
  CROSSVM_MAX_QUEUE_SIZE,
  CROSSVM_MAX_QUEUE_TIMEOUT_BLOCKS,
  CROSSVM_MAX_BRIDGE_ALLOWED_TARGETS,
  CROSSVM_MAX_BRIDGE_ALLOWED_TARGET_SIZE,
  RDK_MIN_CHALLENGE_WINDOW_SEC,
  RDK_MAX_CHALLENGE_WINDOW_SEC,
  RDK_MAX_DA_BLOB_SIZE,
} from "./governance";
export type { CrossVmParamsInput, RdkParamsInput, CrossVmValidateOptions } from "./governance";

export { buildHybridTx, signAndBroadcastHybrid } from "./tx/hybrid-tx";

// Several hybrid signers with different post-quantum keys in one transaction
// (network feature pqc-hybrid-multi-signer): one-shot builder and the two
// distributed steps.
export {
  PQC_HYBRID_MULTI_SIGNER_FEATURE,
  buildMultiSignerHybridTx,
  multiSignerHybridSignBytes,
  attachMultiSignerHybridSignatures,
  checkMultiSignerRegisteredKeys,
} from "./tx/hybrid-multi";
export type {
  MultiSignerHybridSigner,
  BuildMultiSignerHybridTxOptions,
  BuiltMultiSignerHybridTx,
  MultiSignerHybridSignBytesInput,
  MultiSignerHybridSignBytes,
  AttachMultiSignerHybridSignaturesInput,
  CheckMultiSignerRegisteredKeysInput,
  MultiSignerRegisteredKeySigner,
} from "./tx/hybrid-multi";

// Hybrid / key-migration / bridge-attestation sign-bytes in both forms, and the
// per-network choice between them (chain v3.1.98 switches legacy networks from
// v1 to v2 at their own upgrade heights).
export {
  SIGN_BYTES_V2_UPGRADE,
  SIGN_BYTES_V2_UPGRADES,
  LEGACY_SIGN_BYTES_CHAINS,
  HYBRID_SIGN_BYTES_V2_DOMAIN,
  MIGRATION_SIGN_BYTES_V2_DOMAIN,
  BRIDGE_ATTESTATION_V2_DOMAIN,
  HYBRID_SIGN_BYTES_REJECTION_LOG,
  hybridSignBytes,
  hybridSignBytesV1,
  hybridSignBytesV2,
  migrationSignBytes,
  migrationSignBytesV1,
  migrationSignBytesV2,
  bridgeAttestationSignBytes,
  bridgeAttestationSignBytesV1,
  bridgeAttestationSignBytesV2,
  isLegacySignBytesChain,
  signBytesVersionFor,
  fetchSignBytesV2AppliedHeight,
  fetchSignBytesV2AppliedHeightAny,
  fetchSignBytesVersionFromProtocolFeatures,
  PQC_SIGN_BYTES_V2_FEATURE,
  resolveSignBytesVersion,
  clearSignBytesCache,
  isHybridSignBytesRejection,
} from "./tx/signbytes";
export type {
  SignBytesVersion,
  SignBytesVersionOption,
  MigrationSignBytesInput,
  BridgeAttestationSignBytesInput,
  ResolveSignBytesVersionOptions,
} from "./tx/signbytes";
export type {
  BuildHybridTxOptions,
  BuiltHybridTx,
  HybridBroadcaster,
  SignAndBroadcastHybridOptions,
} from "./tx/hybrid-tx";

// Eth-native (eth_secp256k1) signing: sign QoreChain native txs from a unified
// account with keccak256 hashing + the ethsecp256k1 pubkey type URL, classical or
// ML-DSA-87 hybrid. Plus the `EthNativeSigner` tx lane and the account parser that
// reads account_number/sequence from an eth_secp256k1 on-chain pubkey.
export {
  signClassicalEth,
  signHybridEth,
  ETHSECP256K1_PUBKEY_TYPE,
} from "./tx/sign-eth";
export type {
  EthSigningKey,
  EthSignParams,
  SignedEthTx,
} from "./tx/sign-eth";
export {
  EthNativeSigner,
  parseEthPubkeyAny,
  accountAuthInfo,
} from "./tx/eth-native";
export type {
  EthBroadcaster,
  EthNativeSignerOptions,
  EthTxParams,
  AccountSequence,
  ParsedAccountAuth,
} from "./tx/eth-native";

// Messages: typed composers for every transaction the chain supports, plus the
// message registry that resolves them. `msg.<module>.<message>(value)` returns a
// cosmjs `{ typeUrl, value }` ready for `TxClient.signAndBroadcast` or the hybrid
// tx path; `qorechainRegistry()` seeds a cosmjs Registry with the standard Native
// types and all QoreChain custom-module messages (the default for `TxClient`).
export {
  msg,
  qorechainRegistry,
  qorechainRegistryTypes,
} from "./messages";
// The cosmjs `{ typeUrl, value }` message shape returned by the composers and
// accepted by `TxClient.signAndBroadcast`. Re-exported so callers (and the React
// kit) can type message arrays without importing from `@cosmjs/proto-signing`.
export type { EncodeObject } from "@cosmjs/proto-signing";
// Per-module composer groups, also re-exported for tree-shakeable named imports.
export {
  bank,
  staking,
  distribution,
  gov,
  authz,
  feegrant,
  ibc,
  ibcTimeoutTimestamp,
  amm,
  bridge,
  rdk,
  multilayer,
  pqc as pqcMsg,
  svm,
  lightnode,
  license,
  abstractaccount,
  crossvm,
  rlconsensus,
  stakingtier,
  validateSpendingRules,
  validateEvmDenom,
  MAX_DENOM_LIMITS,
  MAX_ALLOWED_EVM_CALLS,
  VALUE_PERMISSIONS,
  hasValuePermission,
  ruleBoundsEveryDenom,
  checkValuePermissionRules,
  requirePossessionProof,
  validateCrossVmAsyncGas,
  CROSSVM_ASYNC_GAS_LIMIT_DEFAULT,
  CROSSVM_ASYNC_GAS_LIMIT_MIN,
  CROSSVM_ASYNC_GAS_LIMIT_MAX,
  CROSSVM_ASYNC_FACTOR_ONE,
  CROSSVM_MAX_PENDING_PER_SENDER_DEFAULT,
} from "./messages";
// Generated message types, namespaced by module, for callers who want the raw
// encode/decode/interface types (e.g. to decode a message read back from chain).
export * as qorechainTypes from "./codegen";

// What a linked key signs: the readable authorization, or the bare digest.
export {
  AUTHORIZATION_TEXT_HEADER,
  AA_ETH_SIGN_READABLE_FEATURE,
  AA_ED25519_SIGN_READABLE_FEATURE,
  formatWeiAsQor,
  cosmosAuthorizationView,
  evmAuthorizationView,
  authorizationText,
  authorizationTypedData,
  authorizationTypedDataHash,
  AUTHORIZATION_TYPED_DATA_DOMAIN,
  resolveAuthorizationForm,
} from "./tx/authorization";
export type {
  AuthorizationForm,
  AuthorizationView,
  AuthorizationTypedData,
  AuthorizationTypedDataInput,
} from "./tx/authorization";

// Authenticator-lane wallet DX (v3.1.85): mirror the reference wallet-adapter -
// link a Phantom (ed25519) or MetaMask (secp256k1) key and build a relayer-ready
// MsgExecuteEVM / MsgExecuteCosmos, plus the low-level composers, the ETH
// authenticator registration, revoke, and mnemonic-based PQC key rotation
// (legacy→canonical migration).
export {
  executeEvmMsg,
  executeCosmosMsg,
  revokeAuthenticatorMsg,
  registerEthAuthenticatorMsg,
  registerAuthenticatorMsg,
  signAuthenticatorLinkEd25519,
  signAuthenticatorLinkSecp256k1,
  signAuthenticatorLinkEip191,
  signAuthenticatorLinkPhantom,
  signAuthenticatorLinkMetaMask,
  verifyAuthenticatorLinkProof,
  linkAuthenticatorMsgs,
  decodeAuthenticatorExecutions,
  assertAuthenticatorExecutionsSucceeded,
  AuthenticatorExecutionError,
  EXECUTION_FAILED_EVENT,
  rotatePqcKeyMsg,
  buildPhantomExecuteEvm,
  buildPhantomExecuteCosmos,
  buildMetaMaskExecuteEvm,
  buildMetaMaskExecuteCosmos,
  rotatePqcKeyMsgFromMnemonic,
  derivePqcLegacy,
  derivePqcCanonical,
  derivePqcRawSpelling,
  detectPqcDerivation,
  rotatePqcKeyMsgFromRawSpelling,
  canonicalMnemonic,
  canonicalAccount,
  CANONICAL_DERIVATION,
  LEGACY_DERIVATION,
  RAW_SPELLING_DERIVATION,
} from "./wallet/authenticator";
export type {
  AuthenticatorWallet,
  AuthorizationFormOptions,
  Eip1193Provider,
  ExecuteEvmMsgInput,
  ExecuteCosmosMsgInput,
  RevokeAuthenticatorMsgInput,
  RegisterEthAuthenticatorMsgInput,
  RegisterAuthenticatorMsgInput,
  AuthenticatorLinkProof,
  AuthenticatorLinkTarget,
  LinkAuthenticatorMsgsInput,
  SpendingRuleInput,
  AuthenticatorExecutionResult,
  RotatePqcKeyMsgInput,
  BuildPhantomExecuteEvmOptions,
  BuildPhantomExecuteCosmosOptions,
  BuildMetaMaskExecuteEvmOptions,
  BuildMetaMaskExecuteCosmosOptions,
  RotatePqcKeyMsgFromMnemonicOptions,
  RotatePqcKeyMsgFromMnemonicResult,
  RotatePqcKeyMsgFromRawSpellingOptions,
  PqcDerivationKind,
} from "./wallet/authenticator";

// The two official ML-DSA-87 derivation rules (phrase rule, path rule) and the
// resolver that finds which rule and generation produced the registered key.
export {
  derivePqcPhraseRule,
  derivePqcPathRule,
  derivePqcPathRuleFromNodeKey,
  derivePqcKeyByRule,
  nextPqcKeyRotation,
  derivePqcNextRotation,
  pqcPathRuleNodeKey,
  pqcPathRuleHdPath,
  pqcKeySearchOrder,
  resolvePqcKey,
  resolvePqcKeyOffline,
  fetchRegisteredPqcPublicKey,
  PqcKeyNotFoundError,
  PqcGenerationExhaustedError,
  PqcAccountIndexMismatchError,
  PQC_RULE_PHRASE,
  PQC_RULE_PATH,
  PQC_RULE_LEGACY,
  PQC_RULE_RAW_SPELLING,
  PQC_MAX_GENERATION,
  PQC_PATH_RULE_BRANCH,
} from "./wallet/pqc-rules";
export type {
  PqcKeyRule,
  PqcKeyRuleMatch,
  PqcKeyRuleCache,
  ResolvedPqcKey,
  DerivePqcPathRuleOptions,
  ResolvePqcKeyOptions,
  ResolvePqcKeyOfflineOptions,
} from "./wallet/pqc-rules";

// Browser wallets: Keplr/Leap connection + chain-suggestion helper. The
// returned signer plugs straight into `TxClient.connect` and can carry standard
// and custom messages via DIRECT signing.
export { getCosmosWallet, suggestChainInfo } from "./wallet/cosmos";
export type {
  CosmosWalletName,
  GetCosmosWalletOptions,
  CosmosWalletConnection,
  InjectedCosmosWallet,
  KeplrChainInfo,
  KeplrCurrency,
  KeplrFeeCurrency,
  Bech32Config,
} from "./wallet/cosmos";

// Typed gRPC query clients for the modules with a query service (bridge,
// crossvm, lightnode, multilayer, pqc, qca, rdk, reputation, rlconsensus, svm)
// over a cosmjs QueryClient.
export { createQueryClients, connectQueryClients } from "./query/grpc";
export type {
  QoreChainQueryClients,
  AbstractAccountQueryClient,
  AmmQueryClient,
  BridgeQueryClient,
  CrossVmQueryClient,
  LicenseQueryClient,
  LightNodeQueryClient,
  MultilayerQueryClient,
  PqcQueryClient,
  QcaQueryClient,
  RdkQueryClient,
  ReputationQueryClient,
  RlConsensusQueryClient,
  SvmQueryClient,
} from "./query/grpc";

// High-level developer-experience helpers: ergonomic, strongly-typed clients for
// building sidechains/paychains (multilayer) and rollups (rdk) - register →
// anchor → route, and create → batch → withdraw - without hand-building Any
// payloads. See ./helpers for the full option-object docs.
export {
  createMultilayerClient,
  createRollupClient,
  createCrossVMClient,
  resolveSourceVm,
  VM_TYPES,
} from "./helpers";
export type {
  MultilayerClient,
  CreateMultilayerClientOptions,
  MultilayerWriteOptions,
  RegisterSidechainOptions,
  RegisterPaychainOptions,
  AnchorStateOptions,
  RouteTransactionOptions,
  RollupClient,
  CreateRollupClientOptions,
  RollupWriteOptions,
  CreateRollupOptions,
  SubmitBatchOptions,
  ChallengeBatchOptions,
  ResolveChallengeOptions,
  RollupLifecycleOptions,
  ExecuteWithdrawalOptions,
  VMType,
  CrossVMClient,
  CreateCrossVMClientOptions,
  CrossVMWriteOptions,
  CrossVMCallBase,
  CrossVMCallOptions,
  CallOptions,
  CrossVMCallResult,
  CrossVMAtomicResult,
  PayloadInput,
  RawPayload,
  EvmPayload,
  CosmWasmPayload,
  SvmPayload,
} from "./helpers";
// PQC key helpers: register a dApp's PQC key (register the signer's Dilithium
// key, then sign hybrid) in one idempotent call. See ./helpers/pqc for the full
// docs, including the EVM `pqcKeyStatus` precompile alternative.
export {
  isPqcRegistered,
  getPqcStatus,
  fetchPqcStatus,
  clearPqcStatusCache,
  pqcStatusPublicKey,
  isRegisteredPqcKey,
  PqcKeyMismatchError,
  ensurePqcRegistered,
  buildRegisterPqcKeyMsg,
  ensurePqcPossessionProven,
  buildProvePqcKeyPossessionMsg,
  migratePqcKey,
  migratePqcKeyHybrid,
  migrateToHybrid,
  PQC_KEY_STATUS_PRECOMPILE_ADDRESS,
} from "./helpers";
export type {
  PqcStatus,
  PqcStatusSource,
  EnsurePqcRegisteredOptions,
  EnsurePqcRegisteredResult,
  EnsurePqcPossessionProvenOptions,
  EnsurePqcPossessionProvenResult,
  ProvePqcKeyPossessionMsgOptions,
  MigratePqcKeyOptions,
  MigratePqcKeyHybridOptions,
  MigrateToHybridOptions,
  HybridSendPath,
} from "./helpers";
