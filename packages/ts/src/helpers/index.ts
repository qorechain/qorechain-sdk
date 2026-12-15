/**
 * High-level developer-experience helpers.
 *
 * These wrap the typed message composers and query clients into ergonomic,
 * strongly-typed clients so an app developer can build sidechains, paychains, and
 * rollups without reading chain source or hand-building protobuf `Any` payloads:
 *
 *  - {@link createMultilayerClient} - register sidechains/paychains, anchor state,
 *    route transactions, and read layers + routing stats.
 *  - {@link createRollupClient} - create rollups, submit batches, run the
 *    challenge game, manage lifecycle, execute withdrawals, and read rollup/batch
 *    state (plus the `qor_*` conveniences).
 *  - {@link createCrossVMClient} - unified, atomic calls across the EVM, SVM, and
 *    CosmWasm VMs.
 *  - PQC key helpers ({@link ensurePqcRegistered} / {@link migrateToHybrid} /
 *    {@link isPqcRegistered}) - register the signer's ML-DSA-87 key and sign
 *    hybrid in one call.
 */

export {
  createMultilayerClient,
  type MultilayerClient,
  type CreateMultilayerClientOptions,
  type MultilayerWriteOptions,
  type RegisterSidechainOptions,
  type RegisterPaychainOptions,
  type AnchorStateOptions,
  type RouteTransactionOptions,
} from "./multilayer";

export {
  createRollupClient,
  type RollupClient,
  type CreateRollupClientOptions,
  type RollupWriteOptions,
  type CreateRollupOptions,
  type SubmitBatchOptions,
  type ChallengeBatchOptions,
  type ResolveChallengeOptions,
  type RollupLifecycleOptions,
  type ExecuteWithdrawalOptions,
} from "./rollup";

export {
  createCrossVMClient,
  resolveSourceVm,
  VM_TYPES,
  type VMType,
  type CrossVMClient,
  type CreateCrossVMClientOptions,
  type CrossVMWriteOptions,
  type CrossVMCallBase,
  type CrossVMCallOptions,
  type CallOptions,
  type CrossVMCallResult,
  type CrossVMAtomicResult,
  type PayloadInput,
  type RawPayload,
  type EvmPayload,
  type CosmWasmPayload,
  type SvmPayload,
} from "./crossvm";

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
  generatePqcKeypair,
  PQC_KEY_STATUS_PRECOMPILE_ADDRESS,
  type PqcStatus,
  type PqcStatusSource,
  type EnsurePqcRegisteredOptions,
  type EnsurePqcRegisteredResult,
  type EnsurePqcPossessionProvenOptions,
  type EnsurePqcPossessionProvenResult,
  type ProvePqcKeyPossessionMsgOptions,
  type MigratePqcKeyOptions,
  type MigratePqcKeyHybridOptions,
  type MigrateToHybridOptions,
  type HybridSendPath,
  type PqcKeypair,
} from "./pqc";
