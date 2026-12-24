/**
 * Native transaction builder and broadcaster for QoreChain.
 *
 * {@link TxClient} wraps cosmjs's `SigningStargateClient` to simulate, sign, and
 * broadcast native (QoreChain Native) transactions, with a `bankSend` convenience for
 * the common transfer case. It is constructed in two ways:
 *
 *  - {@link TxClient.connect} - the production path: connect to the network's
 *    consensus RPC with an offline signer (see {@link directSignerFromPrivateKey})
 *    and an optional custom message {@link Registry}.
 *  - `new TxClient({ signingClient, senderAddress })` - the testable path: inject
 *    any object satisfying {@link SigningClientLike}, so unit tests never touch
 *    the network.
 *
 * By default {@link TxClient.connect} uses {@link qorechainRegistry} - cosmjs's
 * standard bank/staking/gov/etc. types plus every QoreChain custom-module
 * message - so any message built via the `msg.*` composers can be carried
 * without extra setup. Callers may still register additional protobuf types
 * (e.g. from a private module) by passing `registryTypes`, or supply a fully
 * custom `registry` to override the default entirely.
 */

import { SVM_DISABLED_CHAIN_IDS } from "../pqc/svm-window";
import {
  SigningStargateClient,
  AminoTypes,
  createDefaultAminoConverters,
  type AminoConverters,
  type SigningStargateClientOptions,
  type DeliverTxResponse,
} from "@cosmjs/stargate";
import {
  Registry,
  isOfflineDirectSigner,
  type EncodeObject,
  type OfflineDirectSigner,
  type OfflineSigner,
  type GeneratedType,
} from "@cosmjs/proto-signing";
import { SimulateRequest, SimulateResponse } from "cosmjs-types/cosmos/tx/v1beta1/service";
import { TxRaw } from "cosmjs-types/cosmos/tx/v1beta1/tx";
import { qorechainRegistry } from "../messages/registry";
import { MsgSend } from "cosmjs-types/cosmos/bank/v1beta1/tx";
import type { Coin } from "../query/rest";
import { lookupDeliverCodespace, type BroadcastMode, type BroadcastResult } from "./broadcast";
import { commitTxBytes, type CommitTransport } from "../track";
import { ChainIdMismatchError, toQoreTxError, txErrorFrom } from "../errors";
import { GasPrice, calculateFee } from "./gas";
import { carriesWasmExecution, checkCosmosGasLimit, WASM_GAS_MULTIPLIER_MIN, type StdFee } from "./fees";
import { buildHybridTx, signAndBroadcastHybrid, type HybridBroadcaster } from "./hybrid-tx";
import type { SignBytesVersionOption } from "./signbytes";
import type { PqcKeypair } from "../accounts/pqc";
import type { FetchLike } from "../query/http";
import { CHAIN_UPGRADE_V3_2_5, isUpgradeApplied } from "./upgrades";
import { lookupProtocolFeature } from "../pqc/protocol-features";
import { QueryAppliedPlanRequest, QueryAppliedPlanResponse } from "cosmjs-types/cosmos/upgrade/v1beta1/query";

/** The `/cosmos.bank.v1beta1.MsgSend` type URL. */
export const MSG_SEND_TYPE_URL = "/cosmos.bank.v1beta1.MsgSend";

/** Default gas-used safety multiplier applied to a simulation result. */
export const DEFAULT_GAS_MULTIPLIER = 1.4;

/**
 * Default gas price for the auto-fee path (matches `tx/fees`).
 *
 * The chain enforces a genesis min-gas-price (BaseFee) of `0.1uqor` per unit
 * of gas on both networks; the default sits above the floor for headroom.
 *
 * Should governance move the minimum, read it with `fetchMinGasPriceUqor({ rest })`
 * or take `recommendedGasPriceUqor({ rest })` (the minimum x 1.5, at least
 * 0.15) and pass it as `autoFee.gasPrice`. Both are opt-in network calls; this
 * default never changes on its own.
 */
export const DEFAULT_GAS_PRICE = "0.15uqor";

/**
 * A fee that is either an explicit {@link StdFee} or the literal `"auto"`, which
 * triggers simulation-based gas estimation and fee computation.
 */
export type FeeInput = StdFee | "auto";

/** Auto-fee tuning, used when a fee of `"auto"` is supplied. */
export interface AutoFeeOptions {
  /**
   * Multiplier applied to the simulated gas. When left out, a hybrid
   * transaction on a v3.2.5 network gets {@link exactHybridGas} and anything
   * else {@link DEFAULT_GAS_MULTIPLIER}.
   */
  gasMultiplier?: number;
  /**
   * Gas price (base denom per gas unit) used to price the fee. A
   * {@link GasPrice} or a parseable string. Defaults to {@link DEFAULT_GAS_PRICE}.
   */
  gasPrice?: GasPrice | string;
}

/**
 * Build the {@link AminoTypes} used for Amino-mode signing.
 *
 * Seeds cosmjs's `createDefaultAminoConverters()` (standard Native modules:
 * bank, staking, gov, distribution, IBC, etc.) and merges any `extra`
 * converters on top - e.g. for QoreChain custom modules to support Ledger.
 *
 * QoreChain custom messages sign via DIRECT mode today (Keplr/Leap support it);
 * full Amino converters for those modules are a follow-up. Use the `extra`
 * argument as the extension point.
 */
export function buildAminoTypes(extra?: AminoConverters): AminoTypes {
  return new AminoTypes({
    ...createDefaultAminoConverters(),
    ...(extra ?? {}),
  });
}

/**
 * The subset of `SigningStargateClient` that {@link TxClient} depends on.
 * Declaring it explicitly lets unit tests inject a lightweight fake.
 */
export interface SigningClientLike {
  simulate(
    signerAddress: string,
    messages: readonly EncodeObject[],
    memo: string | undefined,
  ): Promise<number>;
  signAndBroadcast(
    signerAddress: string,
    messages: readonly EncodeObject[],
    fee: StdFee,
    memo?: string,
  ): Promise<DeliverTxResponse>;
  signAndBroadcastSync(
    signerAddress: string,
    messages: readonly EncodeObject[],
    fee: StdFee,
    memo?: string,
  ): Promise<string>;
  disconnect?(): void;
  // Used by hybrid signing ({@link TxConnectOptions.pqcKeypair}); cosmjs's
  // SigningStargateClient provides all four.
  getChainId?(): Promise<string>;
  getSequence?(address: string): Promise<{ accountNumber: number | bigint; sequence: number | bigint }>;
  broadcastTx?: HybridBroadcaster["broadcastTx"];
  broadcastTxSync?: HybridBroadcaster["broadcastTxSync"];
  // With `sign`, `broadcastTxSync` and `getTx` (cosmjs provides all three),
  // commit mode sends once and waits by hash (see SignAndBroadcastOptions).
  sign?(
    signerAddress: string,
    messages: readonly EncodeObject[],
    fee: StdFee,
    memo: string,
  ): Promise<TxRaw>;
  getTx?: CommitTransport["getTx"];
}

/**
 * Hybrid (classical + ML-DSA-87) signing for a {@link TxClient}. Every
 * transaction is then signed the way the chain requires of an account with a
 * registered PQC key; a transaction that only registers the key is still
 * signed classically (the chain's bootstrap path).
 */
export interface HybridSigningOptions {
  /** The account's ML-DSA-87 keypair: the key registered on chain. */
  pqcKeypair: PqcKeypair;
  /** The classical DIRECT signer that signs the SignDoc. */
  signer: OfflineDirectSigner;
  /** The registry that encodes the body (the client's own). */
  registry: Registry;
  /**
   * The network's REST URL. Used to pick the sign-bytes form
   * (`signBytesVersion: "auto"`, required on qorechain-vladi / qorechain-diana),
   * to simulate the hybrid transaction for `fee: "auto"`, and to read a failed
   * transaction's codespace.
   */
  rest?: string;
  /** Injectable `fetch` for `rest`. */
  fetch?: FetchLike;
  /** Force a sign-bytes form instead of asking the network. */
  signBytesVersion?: SignBytesVersionOption;
}

/** Standard base64 of raw bytes (browser and Node). */
function toBase64(bytes: Uint8Array): string {
  let bin = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(bin);
}

/**
 * Gas a hybrid transaction spends in the block beyond what its simulation
 * reports, on a node below chain v3.2.5: there the ML-DSA-87 verification is
 * not charged in simulation. Measured on the chain (a hybrid MsgSend simulates
 * at about 129k and uses about 164k). Not added from v3.2.5, whose simulation
 * already charges it.
 */
export const HYBRID_VERIFY_GAS = 40_000;

/** Multiplier of the exact gas rule for hybrid transactions from chain v3.2.5. */
export const EXACT_GAS_MULTIPLIER = 1.02;

/** Gas added once by the exact gas rule for hybrid transactions from chain v3.2.5. */
export const EXACT_GAS_HEADROOM = 2_000;

/**
 * The gas limit for a hybrid transaction on a network that has applied chain
 * v3.2.5: `ceil(simulated × 1.02) + 2000`. From v3.2.5 the simulation already
 * charges the post-quantum verification (once per signer), so nothing is added
 * per signer. Computed in integers.
 */
export function exactHybridGas(simulated: number): number {
  if (!Number.isSafeInteger(simulated) || simulated < 0) {
    throw new Error(`simulated gas must be a non-negative integer, got ${simulated}`);
  }
  return Math.floor((simulated * 102 + 99) / 100) + EXACT_GAS_HEADROOM;
}

/** A gas estimate with the simulation it came from. */
export interface GasEstimate {
  /** Gas the simulation reported (plus {@link HYBRID_VERIFY_GAS} for a hybrid tx on a node below v3.2.5). */
  simulated: number;
  /** The gas limit to send. */
  gasWanted: number;
  /** Whether the v3.2.5 exact rule ({@link exactHybridGas}) set `gasWanted`. */
  exact: boolean;
}

/** Messages the chain accepts with a classical signature only: PQC key registration. */
const PQC_REGISTRATION_TYPE_URLS = new Set([
  "/qorechain.pqc.v1.MsgRegisterPQCKey",
  "/qorechain.pqc.v1.MsgRegisterPQCKeyV2",
]);

/** Options for constructing a {@link TxClient} directly (testing/advanced). */
export interface TxClientOptions {
  /** The underlying signing client (real or fake). */
  signingClient: SigningClientLike;
  /** The bech32 address transactions are signed and sent from. */
  senderAddress: string;
  /** Sign hybrid (see {@link HybridSigningOptions}). Omit for classical only. */
  hybrid?: HybridSigningOptions;
  /**
   * The chain id this client may sign for. When set, every signature is
   * preceded by a check that the node reports this chain id; on a mismatch a
   * {@link ChainIdMismatchError} is thrown and nothing is signed. Omit to sign
   * for whatever chain the node reports.
   */
  expectedChainId?: string;
}

/** Options for {@link TxClient.connect}. */
export interface TxConnectOptions {
  /** Consensus RPC endpoint (e.g. `endpoints.rpc`). */
  rpcEndpoint: string;
  /**
   * An offline signer. Either a DIRECT signer (see
   * {@link directSignerFromPrivateKey}) or an Amino signer - including the
   * `OfflineSigner` returned by a browser wallet's `getOfflineSignerAuto`
   * (Keplr/Leap), which picks DIRECT or Amino automatically. Custom QoreChain
   * messages sign via DIRECT mode; Amino mode covers standard Native messages
   * (see `aminoTypes`).
   */
  signer: OfflineSigner;
  /**
   * Extra protobuf message types to register, as `[typeUrl, GeneratedType]`
   * pairs. Added on top of the default {@link qorechainRegistry} (standard
   * Native types + all QoreChain custom-module messages). Use this for messages
   * the SDK does not ship, e.g. from a private module. Ignored if `registry`
   * is supplied.
   */
  registryTypes?: ReadonlyArray<[string, GeneratedType]>;
  /**
   * A fully custom message registry to use instead of the default
   * {@link qorechainRegistry}. When set, `registryTypes` is ignored.
   */
  registry?: Registry;
  /**
   * Amino converters for Amino-mode signing (Ledger and some hardware/mobile
   * wallets sign Amino). Defaults to cosmjs's `createDefaultAminoConverters()`,
   * which covers the standard Native modules (bank, staking, gov, distribution,
   * etc.). When set, this replaces the defaults entirely - to add converters on
   * top of the defaults use {@link extraAminoConverters} instead.
   *
   * Full Amino converters for QoreChain's custom modules are a follow-up; for
   * now those messages sign via DIRECT mode (supported by Keplr/Leap).
   */
  aminoTypes?: AminoTypes;
  /**
   * Extra Amino converters merged on top of the default converters. Use this to
   * register converters for custom modules (e.g. for Ledger support) without
   * losing the standard Native converters. Ignored if `aminoTypes` is supplied.
   */
  extraAminoConverters?: AminoConverters;
  /** Additional cosmjs `SigningStargateClientOptions` (gas price, etc.). */
  clientOptions?: SigningStargateClientOptions;
  /**
   * The account's registered ML-DSA-87 keypair. When set, every transaction
   * is signed hybrid (classical + post-quantum), as QoreChain requires of an
   * account with a PQC key; a transaction that only registers the key stays
   * classical. Needs a DIRECT `signer`. Register the key first with
   * `ensurePqcRegistered(tx, { pqcKeypair, rest })`.
   */
  pqcKeypair?: PqcKeypair;
  /**
   * The network's REST URL, for hybrid signing: picks the sign-bytes form,
   * simulates `fee: "auto"` and reads failed transactions' codespace.
   * Required with `pqcKeypair` on qorechain-vladi / qorechain-diana unless
   * `signBytesVersion` is forced.
   */
  rest?: string;
  /** Injectable `fetch` for `rest`. */
  fetch?: FetchLike;
  /** Force a hybrid sign-bytes form (`"v1"` / `"v2"`) instead of asking `rest`. */
  signBytesVersion?: SignBytesVersionOption;
  /**
   * The chain id this client may sign for (e.g. `network.chainId`). The node
   * is asked right after connecting and before every signature; when it
   * reports another chain id, {@link ChainIdMismatchError} is thrown and
   * nothing is signed. `createClient().connectTx` sets it from the network
   * config. Omit to sign for whatever chain the node reports.
   */
  expectedChainId?: string;
}

/** Options accepted when signing and broadcasting. */
export interface SignAndBroadcastOptions {
  /** Broadcast mode. Defaults to `"commit"`. */
  mode?: BroadcastMode;
  /**
   * Auto-fee tuning, used only when `fee` is `"auto"`. Multiplier and gas price
   * applied to the simulated gas to compute the fee.
   */
  autoFee?: AutoFeeOptions;
  /**
   * Skip the check that the network supports the `MsgCrossVMCall` async
   * fields set in the transaction (see {@link assertCrossVmAsyncFieldsSupported}).
   * Only for a network known to run chain v3.2.8 or later.
   */
  skipFeatureCheck?: boolean;
  /**
   * `commit` mode: how long to wait for the block, in ms. Defaults to 60000.
   * Used when the signing client can look transactions up (`getTx`, as
   * cosmjs's `SigningStargateClient` does): the transaction is sent once and
   * then looked up by hash through connection errors and 5xx answers; the
   * deadline throws {@link TxInclusionTimeoutError} with the hash.
   */
  commitTimeoutMs?: number;
  /** `commit` mode: delay between lookups, in ms. Defaults to 3000. */
  commitPollIntervalMs?: number;
}

/** The switch a node lists when it understands `MsgCrossVMCall.async_gas_limit` (field 8, chain v3.2.8). */
export const CROSSVM_ASYNC_GAS_PRICED_FEATURE = "crossvm-async-gas-priced";
/** The switch a node lists when it understands `MsgCrossVMCall.async_max_factor` (field 9, chain v3.2.8). */
export const CROSSVM_ASYNC_ESCROW_FEATURE = "crossvm-async-escrow";

const crossVmFeatureCache = new Map<string, number>();

/**
 * Messages that write to the SVM lane. On a network whose SVM lane is off
 * (mainnet, see {@link SVM_DISABLED_CHAIN_IDS}) `signAndBroadcast` refuses them
 * before signing.
 */
export const SVM_WRITE_TYPE_URLS: ReadonlySet<string> = new Set([
  "/qorechain.svm.v1.MsgSolanaTransaction",
  "/qorechain.svm.v1.MsgExecuteProgram",
  "/qorechain.svm.v1.MsgDeployProgram",
  "/qorechain.svm.v1.MsgCreateAccount",
  "/qorechain.pqc.v1.MsgOpenSVMWindow",
]);

/** Forget cached answers of {@link assertCrossVmAsyncFieldsSupported}. */
export function clearCrossVmFeatureCache(): void {
  crossVmFeatureCache.clear();
}

const isNonZero = (v: unknown): boolean => {
  if (v === undefined || v === null || v === "") return false;
  try {
    return BigInt(String(v)) !== 0n;
  } catch {
    return true;
  }
};

/**
 * Before signing: a node below chain v3.2.8 does not know the `MsgCrossVMCall`
 * fields `async_gas_limit` (8) and `async_max_factor` (9) and refuses the whole
 * transaction with an unclear decoding error. When a message sets one of them,
 * this reads the network's protocol feature switches and throws a clear error
 * unless the matching switch ({@link CROSSVM_ASYNC_GAS_PRICED_FEATURE},
 * {@link CROSSVM_ASYNC_ESCROW_FEATURE}) is on. A node that does not serve the
 * switches is older than v3.2.8, so it is refused too. Nothing is asked when
 * no message sets the fields. Answers are cached per REST URL for 60 s.
 *
 * @throws when a field is set and the network does not support it, when no
 *   `rest` is known, or when the network cannot be asked.
 */
export async function assertCrossVmAsyncFieldsSupported(
  messages: readonly EncodeObject[],
  opts: { rest?: string; fetch?: FetchLike },
): Promise<void> {
  const needed: Array<[string, string, number]> = [];
  for (const m of messages) {
    if (m.typeUrl !== "/qorechain.crossvm.v1.MsgCrossVMCall") continue;
    const v = (m.value ?? {}) as { asyncGasLimit?: unknown; asyncMaxFactor?: unknown };
    if (isNonZero(v.asyncGasLimit)) needed.push(["async_gas_limit", CROSSVM_ASYNC_GAS_PRICED_FEATURE, 8]);
    if (isNonZero(v.asyncMaxFactor)) needed.push(["async_max_factor", CROSSVM_ASYNC_ESCROW_FEATURE, 9]);
  }
  if (needed.length === 0) return;
  if (!opts.rest) {
    throw new Error(
      `MsgCrossVMCall ${needed[0]![0]} (field ${needed[0]![2]}) needs chain v3.2.8, and no REST URL is known to check ` +
        "the network: connect with the network's REST endpoint, leave the field 0, or pass skipFeatureCheck: true",
    );
  }
  const rest = opts.rest.replace(/\/+$/, "");
  for (const [field, feature, num] of needed) {
    const key = `${rest}|${feature}`;
    const at = crossVmFeatureCache.get(key);
    if (at !== undefined && Date.now() - at < 60_000) continue;
    const state = await lookupProtocolFeature({ rest, name: feature, fetch: opts.fetch });
    if (state !== "enabled") {
      throw new Error(
        `MsgCrossVMCall ${field} (field ${num}) requires chain v3.2.8 (switch ${feature} is not on at ${rest}); ` +
          "leave it 0 on this network",
      );
    }
    crossVmFeatureCache.set(key, Date.now());
  }
}

/** Options for {@link TxClient.simulate}. */
export interface SimulateOptions {
  /** Optional tx memo to include in the simulation. */
  memo?: string;
}

/** Options for {@link TxClient.bankSend}. */
export interface BankSendOptions extends SignAndBroadcastOptions {
  /**
   * The fee to pay: an explicit {@link StdFee} or `"auto"` to simulate and
   * compute it. Defaults to `"auto"` when omitted.
   */
  fee?: FeeInput;
  /** Optional memo. */
  memo?: string;
}

/**
 * Deep-copy a value: arrays, plain and class-instance objects (prototype kept,
 * so e.g. `Long` keeps its methods), `Uint8Array`, `Date`, `Map` and `Set`. Primitives
 * (including `bigint`) are returned as is.
 */
function cloneDeep<T>(value: T): T {
  if (value instanceof Uint8Array) return value.slice() as T;
  if (value instanceof Date) return new Date(value.getTime()) as T;
  if (Array.isArray(value)) return value.map((v: unknown) => cloneDeep(v)) as T;
  if (value instanceof Map) {
    return new Map([...value].map(([k, v]) => [k, cloneDeep(v)])) as T;
  }
  if (value instanceof Set) return new Set([...value].map((v) => cloneDeep(v))) as T;
  if (value !== null && typeof value === "object") {
    const out = Object.create(Object.getPrototypeOf(value)) as Record<string, unknown>;
    for (const key of Object.keys(value)) {
      out[key] = cloneDeep((value as Record<string, unknown>)[key]);
    }
    return out as T;
  }
  return value;
}

/** A private copy of a message list (each `{ typeUrl, value }` deep-copied). */
function cloneMessages(messages: readonly EncodeObject[]): EncodeObject[] {
  return messages.map((m) => ({ typeUrl: m.typeUrl, value: cloneDeep(m.value) }));
}

/**
 * A native-transaction client: simulate, sign, broadcast, and send tokens.
 */
export class TxClient {
  private readonly client: SigningClientLike;
  private readonly hybrid?: HybridSigningOptions;
  // Whether the node has applied v3.2.5, asked over the client's own connection
  // when no `rest` is known. An applied plan stays applied, so a yes is kept.
  private exactGasApplied?: boolean;
  /** The signing/sending bech32 address. */
  readonly senderAddress: string;
  /** The chain id this client may sign for, when one was configured. */
  readonly expectedChainId?: string;

  constructor(opts: TxClientOptions) {
    this.client = opts.signingClient;
    this.senderAddress = opts.senderAddress;
    this.hybrid = opts.hybrid;
    this.expectedChainId = opts.expectedChainId;
  }

  /**
   * Check that the node reports {@link expectedChainId}. Does nothing when no
   * chain id was configured.
   *
   * @throws {@link ChainIdMismatchError} when the node reports another chain id.
   */
  async assertChainId(): Promise<void> {
    const expected = this.expectedChainId;
    if (expected === undefined) return;
    if (!this.client.getChainId) {
      throw new Error(
        `the signing client cannot report the chain id, so it cannot be checked against "${expected}"; nothing was signed`,
      );
    }
    const reported = await this.client.getChainId();
    if (reported !== expected) throw new ChainIdMismatchError(expected, reported);
  }

  /** The connected chain's id, or `undefined` when the signing client cannot say. */
  async getChainId(): Promise<string | undefined> {
    return this.client.getChainId?.();
  }

  /**
   * Whether the exact gas rule applies: the network has applied chain v3.2.5.
   * Asked over `rest` (cached per endpoint) or, without one, over the client's
   * query connection. A failed lookup answers `false`, which keeps the older,
   * larger estimate.
   */
  private async exactGasApplies(): Promise<boolean> {
    const h = this.hybrid;
    try {
      if (h?.rest) {
        return await isUpgradeApplied({ rest: h.rest, upgrade: CHAIN_UPGRADE_V3_2_5, fetch: h.fetch });
      }
      if (this.exactGasApplied) return true;
      const query = (
        this.client as {
          forceGetQueryClient?: () => { queryAbci(path: string, data: Uint8Array): Promise<{ value: Uint8Array }> };
        }
      ).forceGetQueryClient?.();
      if (!query) return false;
      const res = await query.queryAbci(
        "/cosmos.upgrade.v1beta1.Query/AppliedPlan",
        QueryAppliedPlanRequest.encode(QueryAppliedPlanRequest.fromPartial({ name: CHAIN_UPGRADE_V3_2_5 })).finish(),
      );
      const applied = QueryAppliedPlanResponse.decode(res.value).height > 0n;
      if (applied) this.exactGasApplied = true;
      return applied;
    } catch {
      return false;
    }
  }

  /** The ML-DSA-87 keypair this client signs with, when it signs hybrid. */
  get pqcKeypair(): PqcKeypair | undefined {
    return this.hybrid?.pqcKeypair;
  }

  /** Whether `messages` go out hybrid-signed (everything but a bare key registration). */
  private signsHybrid(messages: readonly EncodeObject[]): boolean {
    if (!this.hybrid) return false;
    return !(messages.length > 0 && messages.every((m) => PQC_REGISTRATION_TYPE_URLS.has(m.typeUrl)));
  }

  /** Chain id, account number and sequence for building a hybrid tx. */
  private async accountContext(): Promise<{ chainId: string; accountNumber: bigint; sequence: bigint }> {
    if (!this.client.getChainId || !this.client.getSequence) {
      throw new Error("hybrid signing needs a signing client that reports the chain id and the account sequence");
    }
    const [chainId, { accountNumber, sequence }] = await Promise.all([
      this.client.getChainId(),
      this.client.getSequence(this.senderAddress),
    ]);
    if (this.expectedChainId !== undefined && chainId !== this.expectedChainId) {
      throw new ChainIdMismatchError(this.expectedChainId, chainId);
    }
    return { chainId, accountNumber: BigInt(accountNumber), sequence: BigInt(sequence) };
  }

  /**
   * Simulate a hybrid transaction as it will be sent: the extension's 4627-byte
   * signature and its verification cost gas that a signature-less simulation
   * does not see.
   */
  private async simulateHybrid(
    messages: readonly EncodeObject[],
    memo: string | undefined,
  ): Promise<{ gas: number; exact: boolean }> {
    const h = this.hybrid!;
    const ctx = await this.accountContext();
    const built = await buildHybridTx({
      registry: h.registry,
      signer: h.signer,
      pqcKeypair: h.pqcKeypair,
      messages,
      // Simulation runs without a gas limit or a fee check.
      fee: { amount: [], gas: "0" },
      memo,
      ...ctx,
      rest: h.rest,
      fetch: h.fetch,
      signBytesVersion: h.signBytesVersion,
    });
    const [gas, exact] = await Promise.all([this.simulateTxBytes(built.txRawBytes), this.exactGasApplies()]);
    return { gas: exact ? gas : gas + HYBRID_VERIFY_GAS, exact };
  }

  /**
   * Simulate signed tx bytes. Over the client's own connection first: the
   * node's REST gateway renders the result as JSON and fails for messages
   * whose response type it cannot resolve (e.g. MsgOpenEVMWindowResponse).
   */
  private async simulateTxBytes(txBytes: Uint8Array): Promise<number> {
    const query = (
      this.client as {
        forceGetQueryClient?: () => { queryAbci(path: string, data: Uint8Array): Promise<{ value: Uint8Array }> };
      }
    ).forceGetQueryClient?.();
    if (query) {
      const res = await query.queryAbci(
        "/cosmos.tx.v1beta1.Service/Simulate",
        SimulateRequest.encode(SimulateRequest.fromPartial({ txBytes })).finish(),
      );
      return Number(SimulateResponse.decode(res.value).gasInfo?.gasUsed ?? 0n);
    }
    const h = this.hybrid!;
    if (!h.rest) throw new Error('hybrid fee "auto" needs `rest` or a client with a query connection');
    const f = h.fetch ?? (globalThis.fetch as FetchLike);
    const url = `${h.rest.replace(/\/+$/, "")}/cosmos/tx/v1beta1/simulate`;
    const res = await f(url, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ tx_bytes: toBase64(txBytes) }),
    });
    const body = (await res.json()) as { gas_info?: { gas_used?: string }; message?: string };
    if (!res.ok || body.gas_info?.gas_used === undefined) {
      throw new Error(`simulation failed: ${body.message ?? `HTTP ${res.status} from ${url}`}`);
    }
    return Number(body.gas_info.gas_used);
  }

  /**
   * Connect to a network's consensus RPC and build a {@link TxClient}.
   *
   * Resolves the signer's first account as the sender address and merges any
   * `registryTypes` into cosmjs's default message registry.
   */
  static async connect(opts: TxConnectOptions): Promise<TxClient> {
    const registry =
      opts.registry ?? qorechainRegistry(opts.registryTypes ?? []);
    const aminoTypes =
      opts.aminoTypes ?? buildAminoTypes(opts.extraAminoConverters);
    const client = await SigningStargateClient.connectWithSigner(
      opts.rpcEndpoint,
      opts.signer,
      { registry, aminoTypes, ...opts.clientOptions },
    );
    const accounts = await opts.signer.getAccounts();
    if (accounts.length === 0) {
      throw new Error("signer exposes no accounts");
    }
    let hybrid: HybridSigningOptions | undefined;
    if (opts.pqcKeypair) {
      if (!isOfflineDirectSigner(opts.signer)) {
        throw new Error("hybrid signing (pqcKeypair) needs a DIRECT signer: the post-quantum signature covers the protobuf body");
      }
      hybrid = {
        pqcKeypair: opts.pqcKeypair,
        signer: opts.signer,
        registry,
        rest: opts.rest,
        fetch: opts.fetch,
        signBytesVersion: opts.signBytesVersion,
      };
    }
    const tx = new TxClient({
      signingClient: client,
      senderAddress: accounts[0].address,
      hybrid,
      expectedChainId: opts.expectedChainId,
    });
    try {
      await tx.assertChainId();
    } catch (e) {
      client.disconnect?.();
      throw e;
    }
    return tx;
  }

  /**
   * Simulate the given messages and return the estimated gas units.
   *
   * For a hybrid transaction on a node below chain v3.2.5 this includes
   * {@link HYBRID_VERIFY_GAS}, which such a node does not charge in simulation;
   * from v3.2.5 it is the node's own figure.
   *
   * Use the result (with a safety multiplier) as the `gas` for `estimateFee`,
   * or let {@link estimateGas}/the `"auto"` fee path apply the multiplier.
   */
  async simulate(
    messages: readonly EncodeObject[],
    opts: SimulateOptions = {},
  ): Promise<number> {
    try {
      if (this.signsHybrid(messages)) return (await this.simulateHybrid(messages, opts.memo)).gas;
      return await this.client.simulate(this.senderAddress, messages, opts.memo);
    } catch (e) {
      throw toQoreTxError(e) ?? e;
    }
  }

  /**
   * Estimate the gas limit for `messages` and report the simulation behind it.
   *
   * - A hybrid transaction on a network that has applied chain v3.2.5:
   *   {@link exactHybridGas}, `ceil(simulated × 1.02) + 2000`.
   * - Anything else (a classical transaction, an older node, or a node that
   *   could not be asked): `ceil(simulated × DEFAULT_GAS_MULTIPLIER)`, where a
   *   hybrid simulation includes {@link HYBRID_VERIFY_GAS}.
   * - A `gasMultiplier` passed by the caller replaces either rule:
   *   `ceil(simulated × gasMultiplier)`.
   * - A transaction that carries a CosmWasm execute / instantiate / migrate
   *   or a `MsgCrossVMCall` (chain v3.2.8) gets at least
   *   `ceil(simulated × 1.3)` whatever the rule above gives: the first call of
   *   a contract code in a block costs much more than a repeat.
   */
  async estimateGasDetails(
    messages: readonly EncodeObject[],
    memo?: string,
    gasMultiplier?: number,
  ): Promise<GasEstimate> {
    let est: GasEstimate;
    try {
      est = await this.estimateGasRule(messages, memo, gasMultiplier);
    } catch (e) {
      throw toQoreTxError(e) ?? e;
    }
    if (!carriesWasmExecution(messages)) return est;
    // CosmWasm / cross-VM: the first call of a contract code in a block costs
    // much more than its simulation may show, so never less than 1.3x.
    // ceil(simulated x 1.3) in integers (WASM_GAS_MULTIPLIER_MIN).
    const floor = Math.floor((est.simulated * Math.round(WASM_GAS_MULTIPLIER_MIN * 10) + 9) / 10);
    return floor > est.gasWanted ? { simulated: est.simulated, gasWanted: floor, exact: false } : est;
  }

  /** The gas rules of {@link estimateGasDetails} before the wasm floor. */
  private async estimateGasRule(
    messages: readonly EncodeObject[],
    memo?: string,
    gasMultiplier?: number,
  ): Promise<GasEstimate> {
    if (this.signsHybrid(messages)) {
      const { gas, exact } = await this.simulateHybrid(messages, memo);
      if (gasMultiplier !== undefined) {
        return { simulated: gas, gasWanted: Math.ceil(gas * gasMultiplier), exact: false };
      }
      if (exact) return { simulated: gas, gasWanted: exactHybridGas(gas), exact: true };
      return { simulated: gas, gasWanted: Math.ceil(gas * DEFAULT_GAS_MULTIPLIER), exact: false };
    }
    const gas = await this.client.simulate(this.senderAddress, messages, memo);
    return { simulated: gas, gasWanted: Math.ceil(gas * (gasMultiplier ?? DEFAULT_GAS_MULTIPLIER)), exact: false };
  }

  /**
   * Estimate the gas limit for `messages`; see {@link estimateGasDetails} for
   * the rule. Returns the gas units, rounded up.
   */
  async estimateGas(
    messages: readonly EncodeObject[],
    memo?: string,
    gasMultiplier?: number,
  ): Promise<number> {
    return (await this.estimateGasDetails(messages, memo, gasMultiplier)).gasWanted;
  }

  /**
   * Compute a {@link StdFee} for a gas limit at a gas price. Thin re-export of
   * {@link calculateFee} for callers who already have a gas estimate.
   */
  calculateFee(gas: number | string, gasPrice: GasPrice | string): StdFee {
    return calculateFee(gas, gasPrice);
  }

  /**
   * Resolve a {@link FeeInput} to a concrete {@link StdFee}. For `"auto"`,
   * estimates the gas with {@link estimateGasDetails} (the exact v3.2.5 rule
   * for a hybrid transaction unless `gasMultiplier` is set) and prices it with
   * `gasPrice` via {@link calculateFee}.
   */
  async resolveFee(
    messages: readonly EncodeObject[],
    fee: FeeInput,
    memo: string | undefined,
    autoFee: AutoFeeOptions = {},
  ): Promise<StdFee> {
    if (fee !== "auto") return fee;
    const gas = await this.estimateGas(messages, memo, autoFee.gasMultiplier);
    return calculateFee(gas, autoFee.gasPrice ?? DEFAULT_GAS_PRICE);
  }

  /**
   * Sign and broadcast the given messages.
   *
   * `fee` may be an explicit {@link StdFee} or the literal `"auto"`, which
   * simulates the tx to estimate gas and computes the fee from a gas
   * multiplier (default 1.4) and gas price (default `0.15uqor`); tune both via
   * `opts.autoFee`.
   *
   * Broadcast mode maps onto cosmjs transports:
   * - `commit` (default): polls until the tx lands in a block; returns the full
   *   result and throws a {@link QoreTxError} on a non-zero delivery code.
   * - `sync` / `async`: returns after mempool submission with just the tx hash.
   *
   * A refusal before any block (CheckTx, or the simulation of the `"auto"` fee)
   * also throws a {@link QoreTxError}, decoded from the node's text.
   */
  async signAndBroadcast(
    messages: readonly EncodeObject[],
    fee: FeeInput,
    memo = "",
    opts: SignAndBroadcastOptions = {},
  ): Promise<BroadcastResult> {
    try {
      return await this.signAndBroadcastInner(messages, fee, memo, opts);
    } catch (e) {
      throw toQoreTxError(e) ?? e;
    }
  }

  private async signAndBroadcastInner(
    messages: readonly EncodeObject[],
    fee: FeeInput,
    memo: string,
    opts: SignAndBroadcastOptions,
  ): Promise<BroadcastResult> {
    const mode: BroadcastMode = opts.mode ?? "commit";
    // One private copy, taken before the first await, feeds BOTH the "auto"
    // fee simulation and the signing - so the caller mutating its message
    // objects (or fee) mid-call cannot make the signed tx differ from the
    // simulated one, or from what it passed in.
    const msgs = cloneMessages(messages);
    const feeInput: FeeInput = fee === "auto" ? fee : cloneDeep(fee);
    if (!opts.skipFeatureCheck) {
      await assertCrossVmAsyncFieldsSupported(msgs, { rest: this.hybrid?.rest, fetch: this.hybrid?.fetch });
    }
    if (msgs.some((m) => SVM_WRITE_TYPE_URLS.has(m.typeUrl)) && this.client.getChainId) {
      const chainId = await this.client.getChainId();
      if (SVM_DISABLED_CHAIN_IDS.includes(chainId)) {
        throw new Error(
          `the SVM lane is not open on ${chainId}; SVM windows, programs and Solana transactions are refused there`,
        );
      }
    }
    const resolvedFee = await this.resolveFee(msgs, feeInput, memo, opts.autoFee);
    checkCosmosGasLimit(resolvedFee.gas);
    // The hybrid path checks inside accountContext; the classical path signs
    // through cosmjs, which asks the node for the chain id, so check first.
    if (!this.signsHybrid(msgs)) await this.assertChainId();

    if (this.signsHybrid(msgs)) {
      const h = this.hybrid!;
      return signAndBroadcastHybrid({
        registry: h.registry,
        signer: h.signer,
        pqcKeypair: h.pqcKeypair,
        messages: msgs,
        fee: resolvedFee,
        memo,
        ...(await this.accountContext()),
        rest: h.rest,
        fetch: h.fetch,
        signBytesVersion: h.signBytesVersion,
        transport: this.client as HybridBroadcaster,
        mode,
        commitTimeoutMs: opts.commitTimeoutMs,
        commitPollIntervalMs: opts.commitPollIntervalMs,
      });
    }

    if (mode === "commit") {
      const c = this.client;
      const res =
        c.sign && c.broadcastTxSync && c.getTx
          ? await commitTxBytes(
              { broadcastTxSync: (b) => c.broadcastTxSync!(b), getTx: (h) => c.getTx!(h) },
              TxRaw.encode(await c.sign(this.senderAddress, msgs, resolvedFee, memo)).finish(),
              { timeoutMs: opts.commitTimeoutMs, pollIntervalMs: opts.commitPollIntervalMs },
            )
          : await c.signAndBroadcast(this.senderAddress, msgs, resolvedFee, memo);
      if (res.code !== 0) {
        throw txErrorFrom({
          code: res.code,
          codespace:
            (res as { codespace?: string }).codespace ??
            (await lookupDeliverCodespace(res.transactionHash, { client: this.client })),
          rawLog: res.rawLog,
          txHash: res.transactionHash,
        });
      }
      return {
        transactionHash: res.transactionHash,
        code: res.code,
        height: res.height,
        // cosmjs reports gas as bigint; normalize to plain numbers so the
        // result is JSON-serializable (JSON.stringify throws on bigint).
        gasUsed: Number(res.gasUsed),
        gasWanted: Number(res.gasWanted),
        rawLog: res.rawLog,
        // Carried through so callers can read typed attributes / decode the
        // per-message responses (e.g. MsgCrossVMCallResponse) without a
        // second round-trip.
        events: res.events,
        msgResponses: res.msgResponses,
      };
    }

    // sync / async: both return after CheckTx without polling for a block.
    const hash = await this.client.signAndBroadcastSync(
      this.senderAddress,
      msgs,
      resolvedFee,
      memo,
    );
    return { transactionHash: hash, code: 0 };
  }

  /**
   * Send `amount` to `toAddress` via a bank `MsgSend`, then broadcast.
   *
   * Constructs `/cosmos.bank.v1beta1.MsgSend` from this client's sender address.
   * The fee defaults to `"auto"` (simulation-based) when not supplied.
   */
  bankSend(
    toAddress: string,
    amount: Coin[],
    opts: BankSendOptions = {},
  ): Promise<BroadcastResult> {
    const msg: EncodeObject = {
      typeUrl: MSG_SEND_TYPE_URL,
      value: MsgSend.fromPartial({
        fromAddress: this.senderAddress,
        toAddress,
        amount,
      }),
    };
    return this.signAndBroadcast([msg], opts.fee ?? "auto", opts.memo ?? "", {
      mode: opts.mode,
      autoFee: opts.autoFee,
    });
  }

  /** Disconnect the underlying client's transport, if it supports it. */
  disconnect(): void {
    this.client.disconnect?.();
  }
}
