/**
 * High-level helpers for PQC (ML-DSA-87) key registration and hybrid signing.
 *
 * QoreChain treats post-quantum cryptography (PQC) as a first-class signature
 * scheme: an account registers an ML-DSA-87 (Dilithium-5) key on-chain
 * (`MsgRegisterPQCKeyV2`), after which its transactions can carry a hybrid
 * (classical secp256k1 + ML-DSA-87) signature that the ante handler verifies in
 * full. The low-level primitives already exist - {@link generatePqcKeypair},
 * {@link buildHybridTx}, {@link signAndBroadcastHybrid}, the
 * `msg.pqc.registerPqcKey` composer, and the `qor_getPQCKeyStatus` read. This
 * module wraps them into a tiny, idempotent surface: one call registers the
 * signer's ML-DSA-87 key, and native-lane transactions are then
 * **hybrid-signed by default**.
 *
 * The headline calls:
 *  - {@link isPqcRegistered} / {@link getPqcStatus} - read whether an address has
 *    a registered PQC key (via `qor_getPQCKeyStatus`).
 *  - {@link ensurePqcRegistered} - register the signer's Dilithium key if (and
 *    only if) it is not already registered. Idempotent: safe to call on every
 *    app start.
 *  - {@link migrateToHybrid} - ensure registration, then hand back a hybrid send
 *    path wired to {@link buildHybridTx} / {@link signAndBroadcastHybrid}.
 *  - {@link migratePqcKey} - rotate an account's PQC key (`MsgMigratePQCKey`).
 *
 * Reads accept either a {@link QorClient} or anything exposing a `qor`
 * sub-client (e.g. the composed `QoreChainClient` from `createClient`). Writes
 * take a connected {@link TxClient}.
 *
 * Precompile alternative: the same status is readable on the EVM side via the
 * `pqcKeyStatus(address) returns (bool registered, uint8 algorithmId, bytes
 * pubkey, bool possessionProven)` precompile at `0x0000000000000000000000000000000000000A02` (exposed
 * as `pqcKeyStatus` in `@qorechain/evm`). The helpers below prefer the
 * `qor_getPQCKeyStatus` JSON-RPC method, which needs no viem peer; the
 * precompile is the documented alternative for callers already on the EVM side.
 */

import type { EncodeObject } from "@cosmjs/proto-signing";
import { shake256 } from "@noble/hashes/sha3";
import { bytesToHex, hexToBytes } from "@noble/hashes/utils";

import { pqc as pqcMsg } from "../messages/qorechain";
import { validateClassicalKeyForSender } from "../pqc/classical-key";
import { assertProofOfPossession, signProofOfPossession, validateRegisteredPqcKey } from "../pqc/key-integrity";
import { CHAIN_UPGRADE_V3_2_3, isUpgradeApplied } from "../tx/upgrades";
import {
  isProofOfPossessionExpected,
  lookupProtocolFeature,
  PQC_POSSESSION_PROOF_FEATURE,
} from "../pqc/protocol-features";
import {
  generatePqcKeypair,
  AlgorithmDilithium5,
  type PqcKeypair,
} from "../accounts/pqc";
import type { TxClient, FeeInput, AutoFeeOptions } from "../tx/builder";
import type { BroadcastResult } from "../tx/broadcast";
import { pqcStatusAddress, type QorClient } from "../query/qor";
import type { FetchLike } from "../query/http";
import {
  buildHybridTx,
  signAndBroadcastHybrid,
  type BuildHybridTxOptions,
  type SignAndBroadcastHybridOptions,
  type BuiltHybridTx,
} from "../tx/hybrid-tx";

/** EVM precompile address for the `pqcKeyStatus` read (documented alternative). */
export const PQC_KEY_STATUS_PRECOMPILE_ADDRESS =
  "0x0000000000000000000000000000000000000A02";

/**
 * A source for PQC status reads: a {@link QorClient} directly, or any object
 * exposing one as `.qor` and/or a REST client as `.rest` (e.g. the composed
 * `QoreChainClient`). When `.rest` is present the status is read over REST,
 * the route every public endpoint serves.
 */
export type PqcStatusSource =
  | QorClient
  | { qor?: QorClient; rest?: { getPqcAccount<T = Record<string, unknown>>(address: string): Promise<T> } };

/** Resolve the underlying {@link QorClient} from a {@link PqcStatusSource}. */
function resolveQor(source: PqcStatusSource): QorClient {
  if ("qor" in source && source.qor) return source.qor;
  return source as QorClient;
}

/** Read the status through a REST client's `getPqcAccount` (singular route). */
async function statusFromRest(
  rest: { getPqcAccount<T = Record<string, unknown>>(address: string): Promise<T> },
  address: string,
): Promise<PqcStatus> {
  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const body = await rest.getPqcAccount<Record<string, unknown> | null>(address);
      if (body == null || typeof body.found !== "boolean") {
        throw new Error('no "found" field in the answer');
      }
      if (!body.found) return { registered: false };
      const account = (body.account ?? {}) as Record<string, unknown>;
      const status: PqcStatus = { registered: true };
      if (typeof account.public_key === "string") status.pubkey = account.public_key;
      if (typeof account.possession_proven === "boolean") status.possessionProven = account.possession_proven;
      return status;
    } catch (e) {
      lastError = e;
    }
  }
  throw new Error(
    `cannot tell whether ${address} has a registered PQC key: ${
      lastError instanceof Error ? lastError.message : String(lastError)
    }`,
  );
}

/** Normalized PQC registration status for an address. */
export interface PqcStatus {
  /** Whether the address has a registered PQC key. */
  registered: boolean;
  /** The registered algorithm id, when known (Dilithium-5 = {@link AlgorithmDilithium5}). */
  algorithmId?: number;
  /**
   * The registered PQC public key, when the chain returns it: bytes from
   * `qor_getPQCKeyStatus`, the base64 string from the REST route, or the
   * string an older answer carried. Read it with {@link pqcStatusPublicKey}.
   */
  pubkey?: string | Uint8Array;
  /**
   * Whether the key was proven by a proof of possession (chain v3.2.4): a
   * registration carrying a valid proof, or a rotation or migration. False
   * for a key registered without one; absent on nodes below v3.2.4.
   */
  possessionProven?: boolean;
}

/** Truthy-coerce a JSON value the chain may return as bool/number/string. */
function asBool(v: unknown): boolean {
  if (typeof v === "boolean") return v;
  if (typeof v === "number") return v !== 0;
  if (typeof v === "string") return v === "true" || v === "1";
  return false;
}

/** Parse a numeric field the chain may return as number or string. */
function asNumber(v: unknown): number | undefined {
  if (typeof v === "number") return v;
  if (typeof v === "string" && v.trim() !== "" && !Number.isNaN(Number(v))) {
    return Number(v);
  }
  return undefined;
}

/** Decode a base64 (std or URL-safe, padded or not) string; `undefined` when it is not base64. */
function decodeBase64(s: string): Uint8Array | undefined {
  const std = s.replace(/-/g, "+").replace(/_/g, "/").replace(/=+$/, "");
  if (std === "" || !/^[A-Za-z0-9+/]+$/.test(std) || std.length % 4 === 1) return undefined;
  try {
    const bin = atob(std + "=".repeat((4 - (std.length % 4)) % 4));
    return Uint8Array.from(bin, (c) => c.charCodeAt(0));
  } catch {
    return undefined;
  }
}

/** Is `v` a plain JSON object (not null, not an array)? */
function isObject(v: unknown): v is Record<string, unknown> {
  return v != null && typeof v === "object" && !Array.isArray(v);
}

/**
 * Read a `qor_getPQCKeyStatus` answer into a {@link PqcStatus}. Throws on
 * anything it cannot read: an unreadable answer is never "not registered".
 */
function statusFromQorAnswer(raw: unknown, address: string): PqcStatus {
  const unknownAnswer = (why: string): Error =>
    new Error(`qor_getPQCKeyStatus ${why} for ${address}; cannot tell whether a PQC key is registered`);
  // No answer is not "not registered": reading it that way is what makes a
  // client re-register a key the chain already has, and pay the fee each time.
  if (!isObject(raw)) throw unknownAnswer("gave no usable answer");

  // The node's answer: { found, account: { public_key (base64), ... } }.
  if ("found" in raw) {
    if (typeof raw.found !== "boolean") throw unknownAnswer('answered a "found" that is not true or false');
    if (!raw.found) return { registered: false };
    const account = raw.account;
    if (!isObject(account)) throw unknownAnswer('answered found: true with no "account"');
    const keyRaw = account.public_key ?? account.publicKey ?? account.pubkey;
    const pubkey = typeof keyRaw === "string" ? decodeBase64(keyRaw) : undefined;
    if (!pubkey || pubkey.length === 0) throw unknownAnswer("answered found: true with no readable public key");
    const status: PqcStatus = { registered: true, pubkey };
    const algorithmId = asNumber(account.algorithm_id ?? account.algorithmId);
    if (algorithmId !== undefined) status.algorithmId = algorithmId;
    const proven = account.possession_proven ?? account.possessionProven;
    if (typeof proven === "boolean") status.possessionProven = proven;
    return status;
  }

  // An older answer shape with a registration flag.
  const registeredRaw = raw.registered ?? raw.isRegistered ?? raw.is_registered;
  if (registeredRaw != null) {
    const status: PqcStatus = { registered: asBool(registeredRaw) };
    const algorithmId = asNumber(raw.algorithmId ?? raw.algorithm_id);
    if (algorithmId !== undefined) status.algorithmId = algorithmId;
    const pubkeyRaw = raw.pubkey ?? raw.publicKey ?? raw.public_key;
    if (typeof pubkeyRaw === "string" || pubkeyRaw instanceof Uint8Array) status.pubkey = pubkeyRaw;
    return status;
  }

  // The node answers an empty object for an account without a key.
  if (Object.keys(raw).length === 0) return { registered: false };
  throw unknownAnswer('answered with neither "found" nor "registered"');
}

/**
 * Read the PQC registration status of an address via `qor_getPQCKeyStatus`
 * (or over REST when the source has a REST client).
 *
 * `address` is a `qor1` address or a `0x` EVM address; a `0x` address is
 * read as its `qor1` form (the same 20 bytes), the only form the node takes.
 *
 * The node answers `{ found: true, account: { public_key, algorithm_id,
 * possession_proven, ... } }` for a registered key, with `public_key` in
 * base64, and `{}` (or `found: false`) when there is none. This helper reads
 * that into a {@link PqcStatus}, with the key decoded to bytes. An older
 * answer carrying a `registered` / `isRegistered` / `is_registered` flag is
 * still read. Anything else (not an object, a `found` that is not a boolean,
 * `found: true` without a readable key, an object with none of these fields)
 * throws: it is unknown, never read as "not registered".
 *
 * Alternative: on the EVM side, call the `pqcKeyStatus(address)` precompile at
 * {@link PQC_KEY_STATUS_PRECOMPILE_ADDRESS} (via `@qorechain/evm`).
 */
export async function getPqcStatus(
  source: PqcStatusSource,
  address: string,
): Promise<PqcStatus> {
  const qorAddress = pqcStatusAddress(address);
  // Prefer REST when the source has it: public endpoints serve
  // /qorechain/pqc/v1/account/{address}.
  const rest = "rest" in source ? source.rest : undefined;
  if (rest && typeof rest.getPqcAccount === "function") {
    return statusFromRest(rest, qorAddress);
  }
  const qor = resolveQor(source);
  const raw = await qor.getPqcKeyStatus<unknown>(qorAddress);
  return statusFromQorAnswer(raw, qorAddress);
}

/** Positive answers per (rest, address): a registered key stays registered. */
const registeredCache = new Map<string, PqcStatus>();

/**
 * Read the PQC registration status over REST
 * (`GET {rest}/qorechain/pqc/v1/account/{address}`), the route every public
 * endpoint serves (the `qor_*` JSON-RPC namespace is not exposed publicly).
 *
 * The chain answers `{ found: false }` for an account without a key. Anything
 * else that is not a readable `found` - an HTTP error, a missing field, a
 * transport failure - is UNKNOWN: retried once, then thrown. It is never read
 * as "not registered".
 */
export async function fetchPqcStatus(opts: {
  /** The network's REST (LCD) base URL. */
  rest: string;
  /** The `qor1…` address, or a `0x` EVM address (read as its `qor1` form). */
  address: string;
  /** Injectable `fetch`. Defaults to `globalThis.fetch`. */
  fetch?: FetchLike;
}): Promise<PqcStatus> {
  const base = opts.rest.replace(/\/+$/, "");
  const address = pqcStatusAddress(opts.address);
  const key = `${base}|${address}`;
  const cached = registeredCache.get(key);
  if (cached) return { ...cached };
  const fetchImpl = opts.fetch ?? (globalThis.fetch as FetchLike);
  const url = `${base}/qorechain/pqc/v1/account/${encodeURIComponent(address)}`;
  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const res = await fetchImpl(url);
      if (!res.ok) throw new Error(`HTTP ${res.status} from ${url}`);
      const body = (await res.json()) as Record<string, unknown> | null;
      if (body == null || typeof body.found !== "boolean") {
        throw new Error(`no "found" field in the answer from ${url}`);
      }
      if (!body.found) return { registered: false };
      const account = (body.account ?? {}) as Record<string, unknown>;
      const status: PqcStatus = { registered: true };
      const algorithmId = asNumber(account.algorithm_id ?? account.algorithmId ?? account.algorithm);
      if (algorithmId !== undefined) status.algorithmId = algorithmId;
      if (typeof account.public_key === "string") status.pubkey = account.public_key;
      if (typeof account.possession_proven === "boolean") status.possessionProven = account.possession_proven;
      registeredCache.set(key, status);
      return { ...status };
    } catch (e) {
      lastError = e;
    }
  }
  throw new Error(
    `cannot tell whether ${address} has a registered PQC key: ${
      lastError instanceof Error ? lastError.message : String(lastError)
    }`,
  );
}

/** Forget cached registration answers (tests, network switches). */
export function clearPqcStatusCache(): void {
  registeredCache.clear();
}

/** The node's chain id (`/cosmos/base/tendermint/v1beta1/node_info`). */
async function fetchChainId(rest: string, fetchImpl?: FetchLike): Promise<string> {
  const f = fetchImpl ?? (globalThis.fetch as FetchLike);
  const url = `${rest.replace(/\/+$/, "")}/cosmos/base/tendermint/v1beta1/node_info`;
  const res = await f(url);
  if (!res.ok) throw new Error(`node_info query failed: HTTP ${res.status} from ${url}`);
  const body = (await res.json()) as { default_node_info?: { network?: unknown } };
  const network = body?.default_node_info?.network;
  if (typeof network !== "string" || network === "") throw new Error(`no chain id in the answer from ${url}`);
  return network;
}

/**
 * The registered public key carried by a {@link PqcStatus}, as bytes. The
 * REST route returns it base64 and {@link getPqcStatus} already decodes the
 * `qor_getPQCKeyStatus` key to bytes; a hex string from an older answer is
 * read too. `undefined` when the status carries no key or it does not decode.
 */
export function pqcStatusPublicKey(status: PqcStatus): Uint8Array | undefined {
  const raw = status.pubkey;
  if (raw instanceof Uint8Array) return raw;
  if (typeof raw !== "string" || raw === "") return undefined;
  const hex = raw.startsWith("0x") || raw.startsWith("0X") ? raw.slice(2) : raw;
  try {
    if (hex.length % 2 === 0 && /^[0-9a-fA-F]+$/.test(hex)) return hexToBytes(hex);
    const bin = atob(raw.replace(/-/g, "+").replace(/_/g, "/"));
    return Uint8Array.from(bin, (c) => c.charCodeAt(0));
  } catch {
    return undefined;
  }
}

/**
 * Whether the key a {@link PqcStatus} reports registered is `publicKey`:
 * `true` / `false`, or `undefined` when the status carries no readable key.
 */
export function isRegisteredPqcKey(status: PqcStatus, publicKey: Uint8Array): boolean | undefined {
  if (!status.registered) return false;
  const registered = pqcStatusPublicKey(status);
  if (!registered) return undefined;
  return registered.length === publicKey.length && registered.every((b, i) => b === publicKey[i]);
}

/**
 * Thrown by {@link ensurePqcRegistered} (and {@link migrateToHybrid}) when the
 * account already has a PQC key and it is NOT the caller's keypair. Nothing is
 * broadcast: the chain refuses a second registration after charging the fee,
 * and every hybrid transaction signed with the caller's key would be refused.
 * Sign with the keypair that registered the account, or rotate the key
 * (`MsgRotatePQCKey`, see `rotatePqcKeyMsgFromMnemonic`, or
 * `detectPqcDerivation` and `rotatePqcKeyMsgFromRawSpelling` for an account
 * created from a phrase typed with different case or spacing).
 */
export class PqcKeyMismatchError extends Error {
  /** A short stable identifier, like {@link QoreTxError.kind}. */
  readonly kind = "pqc_key_mismatch";
  constructor(
    /** The account. */
    readonly address: string,
    /** The key registered on chain. */
    readonly registeredPublicKey: Uint8Array,
    /** The caller's key. */
    readonly publicKey: Uint8Array,
  ) {
    super(
      `${address} already has a different PQC key registered (registered ${keyFingerprint(registeredPublicKey)}, ` +
        `this keypair ${keyFingerprint(publicKey)}). Nothing was sent. Sign with the keypair that registered ` +
        "the account, or rotate its key with MsgRotatePQCKey. If the account was created from a phrase typed " +
        "with different case or spacing, detectPqcDerivation tells which key is registered and " +
        "rotatePqcKeyMsgFromRawSpelling builds the rotation to the canonical key.",
    );
    this.name = "PqcKeyMismatchError";
    Object.setPrototypeOf(this, PqcKeyMismatchError.prototype);
  }
}

/** First 8 bytes of shake256(key), hex: enough to tell two keys apart in a message. */
function keyFingerprint(key: Uint8Array): string {
  return bytesToHex(shake256(key, { dkLen: 8 }));
}

/** True for the chain's refusal of a second registration (`pqc` 7). */
function isAlreadyRegistered(e: unknown): boolean {
  const o = e as { code?: unknown; codespace?: unknown; rawLog?: unknown; message?: unknown } | null;
  if (!o || typeof o !== "object") return false;
  const text = [o.rawLog, o.message].filter((t): t is string => typeof t === "string").join(" ");
  if (/PQC account already registered/i.test(text)) return true;
  return o.codespace === "pqc" && Number(o.code) === 7;
}

/**
 * Whether `address` has a registered PQC key.
 *
 * Thin boolean wrapper over {@link getPqcStatus} using `qor_getPQCKeyStatus`.
 * On a public endpoint (where `qor_*` is not exposed) use {@link fetchPqcStatus}.
 */
export async function isPqcRegistered(
  source: PqcStatusSource,
  address: string,
): Promise<boolean> {
  const status = await getPqcStatus(source, address);
  return status.registered;
}

/** Options for {@link ensurePqcRegistered}. */
export interface EnsurePqcRegisteredOptions {
  /**
   * The signer's ML-DSA-87 (Dilithium-5) keypair. Its `publicKey` is registered
   * on-chain as the account's Dilithium key.
   */
  pqcKeypair: PqcKeypair;
  /**
   * The account's classical ECDSA (secp256k1) public key, registered alongside
   * the Dilithium key. When omitted, an empty key is sent - the chain binds the
   * registration to the transaction signer, so this is optional for accounts
   * whose classical key is already known on-chain.
   */
  ecdsaPubkey?: Uint8Array;
  /**
   * Key-type tag forwarded to `MsgRegisterPQCKeyV2` (default `"hybrid"`).
   * `"classical_only"` is refused: it registers no post-quantum key and leaves
   * the account unable to sign (the chain refuses it from v3.2.3).
   */
  keyType?: string;
  /**
   * The key's proof of possession (chain v3.2.3), from
   * {@link ../pqc/key-integrity.signProofOfPossession}. Optional on the chain
   * today and due to become mandatory. A node below v3.2.3 refuses the whole
   * transaction when it is set, so pass it only once the network has applied
   * v3.2.3.
   *
   * {@link ensurePqcRegistered} signs it itself: with `rest`, when the network
   * reads it; without `rest`, always (every live network is past v3.2.3, and
   * a registration without it is refused after the next network upgrade). Pass it to override.
   *
   * Signed or passed, the proof is checked locally before anything is sent: it
   * must verify under `pqcKeypair.publicKey` over the proof-of-possession
   * bytes for this chain and the sender. Otherwise a
   * {@link ../pqc/key-integrity.ProofOfPossessionMismatchError} is thrown and
   * nothing is sent (the chain would charge the fee and refuse it).
   */
  proofOfPossession?: Uint8Array;
  /**
   * The chain id, for the proof of possession. When omitted,
   * {@link ensurePqcRegistered} reads it from the node at `rest`, or from the
   * connected client.
   */
  chainId?: string;
  /** Fee: explicit `StdFee` or `"auto"` (simulate + price). Default `"auto"`. */
  fee?: FeeInput;
  /** Optional memo string. */
  memo?: string;
  /** Auto-fee tuning when `fee` is `"auto"`. */
  autoFee?: AutoFeeOptions;
  /**
   * A pre-read status to avoid a redundant `qor_getPQCKeyStatus` round-trip. When
   * provided and `registered`, the registration is skipped.
   */
  status?: PqcStatus;
  /**
   * A `qor_*` JSON-RPC status source for the pre-flight check. Public endpoints
   * do not expose `qor_*`; prefer {@link rest}.
   */
  statusSource?: PqcStatusSource;
  /**
   * The network's REST (LCD) base URL for the pre-flight check
   * ({@link fetchPqcStatus}). Recommended: it works on every public endpoint.
   */
  rest?: string;
  /** Injectable `fetch` for {@link rest}. */
  fetch?: FetchLike;
  /**
   * Broadcast the registration without checking first. The chain refuses a
   * second registration AFTER charging the fee, so this is only for a caller
   * that already knows the account has no key. Without `status`,
   * `statusSource`, `rest` or `force`, the helper refuses rather than register
   * blind.
   */
  force?: boolean;
}

/** Result of {@link ensurePqcRegistered}. */
export interface EnsurePqcRegisteredResult {
  /** `true` when the key was already registered (no transaction was sent). */
  alreadyRegistered: boolean;
  /**
   * Whether the registered key was compared with `pqcKeypair` and matched.
   * `false` only when the account has a key and no answer carried it (a
   * pre-read `status` or a `qor_*` source without the key, and no `rest` to
   * read it from): the key could not be checked, so do not assume it is
   * yours. Absent when a registration was sent.
   */
  keyVerified?: boolean;
  /** The registration transaction hash, when a registration was broadcast. */
  txHash?: string;
  /** The raw broadcast result, when a registration was broadcast. */
  result?: BroadcastResult;
}

/**
 * Build the `MsgRegisterPQCKeyV2` for a signer without broadcasting.
 *
 * Useful for packing registration into a larger transaction body, or for the
 * offline build path. Uses `/qorechain.pqc.v1.MsgRegisterPQCKeyV2` - the
 * chain's current (classical-exempt bootstrap) registration path - with an
 * explicit `algorithmId` (ML-DSA-87 / Dilithium-5).
 *
 * The proof of possession names the chain, so it goes with `chainId`:
 *  - `chainId` and no `proofOfPossession`: the proof is signed here with
 *    `pqcKeypair` (a v3.3.0 network refuses a first registration without one);
 *  - `chainId` and a `proofOfPossession`: the proof is checked here the way
 *    the chain checks it;
 *  - a `proofOfPossession` without `chainId` throws: it could not be checked,
 *    and a proof for another chain costs the fee and is refused;
 *  - neither: no proof (only for a network below v3.2.3).
 */
export function buildRegisterPqcKeyMsg(
  sender: string,
  opts: Pick<EnsurePqcRegisteredOptions, "pqcKeypair" | "ecdsaPubkey" | "keyType" | "proofOfPossession" | "chainId">,
): EncodeObject {
  const keyType = opts.keyType ?? "hybrid";
  // Refusals the chain makes after the fee is charged; caught here instead.
  // Not network-gated: such a registration is wrong on any network.
  validateClassicalKeyForSender(sender, opts.ecdsaPubkey);
  validateRegisteredPqcKey(keyType, opts.pqcKeypair.publicKey);
  let proofOfPossession = opts.proofOfPossession;
  const hasProof = proofOfPossession !== undefined && proofOfPossession.length > 0;
  if (hasProof && !opts.chainId) {
    throw new Error(
      "buildRegisterPqcKeyMsg: a proof of possession needs `chainId`: the proof names the chain and is checked " +
        "here before it is sent (pass the network's chain id, e.g. qorechain-vladi)",
    );
  }
  if (opts.chainId) {
    if (!hasProof) {
      proofOfPossession = signProofOfPossession({ chainId: opts.chainId, account: sender, keypair: opts.pqcKeypair });
    }
    // Checked as the chain will check it.
    assertProofOfPossession({
      chainId: opts.chainId,
      account: sender,
      publicKey: opts.pqcKeypair.publicKey,
      algorithmId: AlgorithmDilithium5,
      proof: proofOfPossession!,
    });
  }
  return pqcMsg.registerPqcKeyV2({
    sender,
    publicKey: opts.pqcKeypair.publicKey,
    algorithmId: AlgorithmDilithium5,
    ecdsaPubkey: opts.ecdsaPubkey ?? new Uint8Array(0),
    keyType,
    proofOfPossession: proofOfPossession ?? new Uint8Array(0),
  });
}

/**
 * Register the signer's PQC key if it is not already registered - idempotent.
 *
 * It reads the account's status first (`rest`, `statusSource` or a pre-read
 * `status`). When the account already has a key, this returns
 * `{ alreadyRegistered: true }` WITHOUT broadcasting, provided the registered
 * key is `pqcKeypair`'s. When it is a different key it throws a
 * {@link PqcKeyMismatchError}: the caller's hybrid transactions would all be
 * refused. A status that carries no public key is re-read over `rest`; when
 * there is no `rest` either, the result says `keyVerified: false` instead of
 * claiming the key is yours. Otherwise it builds
 * and broadcasts `MsgRegisterPQCKeyV2` with the signer's Dilithium public key
 * plus the supplied ECDSA public key.
 *
 * This is the single call that registers the signer's ML-DSA-87 key: run it once
 * at startup (or before the first hybrid tx) and the account is PQC-registered
 * thereafter.
 *
 * @param tx - A connected signing client (the sender address is its identity).
 * @param opts - The signer's PQC keypair, optional ECDSA pubkey, and write opts.
 */
export async function ensurePqcRegistered(
  tx: TxClient,
  opts: EnsurePqcRegisteredOptions,
): Promise<EnsurePqcRegisteredResult> {
  const sender = tx.senderAddress;

  // Pre-flight: skip the registration entirely when already registered. A
  // registration the chain refuses still costs its fee, so the helper never
  // registers without an answer unless told to (`force`).
  let status = opts.status;
  if (!status && opts.rest) {
    status = await fetchPqcStatus({ rest: opts.rest, address: sender, fetch: opts.fetch });
  } else if (!status && opts.statusSource) {
    status = await getPqcStatus(opts.statusSource, sender);
  } else if (!status && !opts.force) {
    throw new Error(
      "ensurePqcRegistered: pass `rest` (the network's REST URL) so the helper can check whether the key is " +
        "already registered; registering blind charges a fee every time the key exists. Use `force: true` " +
        "only when the account is known to have no key.",
    );
  }
  if (status?.registered) {
    // Registered, but by whom? A different key means the caller's hybrid
    // transactions would all be refused; say so now rather than "done".
    let match = isRegisteredPqcKey(status, opts.pqcKeypair.publicKey);
    if (match === false) {
      await throwIfStillMismatched(sender, opts, status);
      match = true;
    } else if (match === undefined && opts.rest) {
      // The answer carried no key (a pre-read status, a qor_* source): read
      // it over REST rather than take "registered" for "yours".
      registeredCache.delete(`${opts.rest.replace(/\/+$/, "")}|${sender}`);
      const fresh = await fetchPqcStatus({ rest: opts.rest, address: sender, fetch: opts.fetch });
      match = isRegisteredPqcKey(fresh, opts.pqcKeypair.publicKey);
      if (fresh.registered && match === false) {
        throw new PqcKeyMismatchError(sender, pqcStatusPublicKey(fresh)!, opts.pqcKeypair.publicKey);
      }
    }
    return { alreadyRegistered: true, keyVerified: match === true };
  }

  // From chain v3.2.3 the registration carries a proof that the registrant
  // holds the key. Sign it when the network's "pqc-possession-flag" switch is
  // on (or, on a node that does not list it, when v3.2.3 is applied), and never
  // before: a node below it refuses the whole transaction for the field.
  // Without `rest` there is no switch to read: the proof is attached, because
  // every live network is past v3.2.3, and a registration without it is
  // refused after the next network upgrade (pqc code 231).
  let proofOfPossession = opts.proofOfPossession;
  if (!proofOfPossession) {
    const rest = opts.rest;
    const applied = rest
      ? await isProofOfPossessionExpected({
          rest,
          fetch: opts.fetch,
          fallback: () => isUpgradeApplied({ rest, upgrade: CHAIN_UPGRADE_V3_2_3, fetch: opts.fetch }),
        })
      : true;
    if (applied) {
      const chainId =
        opts.chainId ??
        tx.expectedChainId ??
        (rest ? await fetchChainId(rest, opts.fetch) : await tx.getChainId());
      if (!chainId) {
        throw new Error(
          "ensurePqcRegistered: the registration needs a proof of possession, which names the chain; pass " +
            "`chainId` or `rest`",
        );
      }
      proofOfPossession = signProofOfPossession({ chainId, account: sender, keypair: opts.pqcKeypair });
    }
  }

  // A proof the block would refuse still costs the fee: check it here, the way
  // the chain will (this account, this key, the registration bytes), whether
  // the helper signed it or the caller passed it.
  let proofChainId: string | undefined;
  if (proofOfPossession && proofOfPossession.length > 0) {
    const chainId =
      opts.chainId ??
      tx.expectedChainId ??
      (opts.rest ? await fetchChainId(opts.rest, opts.fetch) : await tx.getChainId());
    if (!chainId) {
      throw new Error(
        "ensurePqcRegistered: the proof of possession names the chain; pass `chainId` or `rest` so it can be " +
          "checked before it is sent",
      );
    }
    assertProofOfPossession({
      chainId,
      account: sender,
      publicKey: opts.pqcKeypair.publicKey,
      algorithmId: AlgorithmDilithium5,
      proof: proofOfPossession,
    });
    proofChainId = chainId;
  }

  const message = buildRegisterPqcKeyMsg(sender, { ...opts, proofOfPossession, chainId: proofChainId });
  let result: BroadcastResult;
  try {
    result = await tx.signAndBroadcast([message], opts.fee ?? "auto", opts.memo ?? "", {
      autoFee: opts.autoFee,
    });
  } catch (e) {
    // The key was registered after all (a race, or a stale answer): not an
    // error for a helper whose job is "make sure it is registered".
    if (isAlreadyRegistered(e)) {
      if (opts.rest) {
        registeredCache.delete(`${opts.rest.replace(/\/+$/, "")}|${sender}`);
        const now = await fetchPqcStatus({ rest: opts.rest, address: sender, fetch: opts.fetch });
        if (now.registered && isRegisteredPqcKey(now, opts.pqcKeypair.publicKey) === false) {
          throw new PqcKeyMismatchError(sender, pqcStatusPublicKey(now)!, opts.pqcKeypair.publicKey);
        }
        return { alreadyRegistered: true, keyVerified: isRegisteredPqcKey(now, opts.pqcKeypair.publicKey) === true };
      }
      return { alreadyRegistered: true, keyVerified: false };
    }
    throw e;
  }
  return {
    alreadyRegistered: false,
    txHash: result.transactionHash,
    result,
  };
}

/**
 * The status said "registered, with another key". When it came over REST, read
 * it once more uncached (a rotation may have just landed) before throwing.
 */
async function throwIfStillMismatched(
  sender: string,
  opts: EnsurePqcRegisteredOptions,
  status: PqcStatus,
): Promise<void> {
  let current = status;
  if (opts.rest && !opts.status) {
    registeredCache.delete(`${opts.rest.replace(/\/+$/, "")}|${sender}`);
    current = await fetchPqcStatus({ rest: opts.rest, address: sender, fetch: opts.fetch });
  }
  if (current.registered && isRegisteredPqcKey(current, opts.pqcKeypair.publicKey) === false) {
    throw new PqcKeyMismatchError(sender, pqcStatusPublicKey(current)!, opts.pqcKeypair.publicKey);
  }
}

/** Options for {@link buildProvePqcKeyPossessionMsg}. */
export interface ProvePqcKeyPossessionMsgOptions {
  /** The account's registered ML-DSA-87 keypair: it signs the proof. */
  pqcKeypair: PqcKeypair;
  /** The chain id the proof names, e.g. `qorechain-diana`. */
  chainId: string;
}

/**
 * Build `MsgProvePQCKeyPossession` for `address` without broadcasting: the
 * key signs the same proof-of-possession bytes a registration carries
 * ({@link ../pqc/key-integrity.signProofOfPossession}, algorithm 1, the
 * account, the key), deterministically. Send it with the account's hybrid
 * signature, made by that same key. Refuses an empty address or chain id and
 * a key that protects nothing.
 */
export function buildProvePqcKeyPossessionMsg(
  address: string,
  opts: ProvePqcKeyPossessionMsgOptions,
): EncodeObject {
  if (!address) throw new Error("buildProvePqcKeyPossessionMsg: the account address is required");
  if (!opts.chainId) throw new Error("buildProvePqcKeyPossessionMsg: chainId is required, the proof names the chain");
  validateRegisteredPqcKey(undefined, opts.pqcKeypair.publicKey);
  const proofOfPossession = signProofOfPossession({
    chainId: opts.chainId,
    account: address,
    algorithmId: AlgorithmDilithium5,
    keypair: opts.pqcKeypair,
  });
  // Checked as the chain will: a keypair whose secret key is not its public
  // key's makes a proof the block refuses (after charging the fee).
  assertProofOfPossession({
    chainId: opts.chainId,
    account: address,
    publicKey: opts.pqcKeypair.publicKey,
    algorithmId: AlgorithmDilithium5,
    proof: proofOfPossession,
  });
  return pqcMsg.provePqcKeyPossession({ sender: address, proofOfPossession });
}

/** Options for {@link ensurePqcPossessionProven}. */
export interface EnsurePqcPossessionProvenOptions {
  /**
   * The account's registered ML-DSA-87 keypair. Defaults to the keypair the
   * {@link TxClient} signs hybrid with; when both are given they must be the
   * same key.
   */
  pqcKeypair?: PqcKeypair;
  /** The network's REST (LCD) base URL: the account is read from it. Required. */
  rest: string;
  /** Injectable `fetch` for `rest`. */
  fetch?: FetchLike;
  /** The chain id the proof names. When omitted, read from the node at `rest`. */
  chainId?: string;
  /** Fee: explicit `StdFee` or `"auto"` (simulate + price). Default `"auto"`. */
  fee?: FeeInput;
  /** Optional memo string. */
  memo?: string;
  /** Auto-fee tuning when `fee` is `"auto"`. */
  autoFee?: AutoFeeOptions;
}

/** Result of {@link ensurePqcPossessionProven}. */
export interface EnsurePqcPossessionProvenResult {
  /** `true` when the key was already proven (no transaction was sent). */
  alreadyProven: boolean;
  /** The transaction hash, when a proof was broadcast. */
  txHash?: string;
  /** The raw broadcast result, when a proof was broadcast. */
  result?: BroadcastResult;
}

/**
 * Make sure the account's registered key is marked `possession_proven` -
 * idempotent, like {@link ensurePqcRegistered}.
 *
 * Keys registered before proofs were required carry `possession_proven:
 * false`, and governance may later restrict such keys to proving, rotating or
 * migrating only. This reads the account over `rest` (uncached) and:
 *
 * - the key is proven: returns `{ alreadyProven: true }` and sends nothing;
 * - the key is registered but unproven: checks that it is `pqcKeypair`'s
 *   (a {@link PqcKeyMismatchError} otherwise), that the network takes the
 *   message (the `pqc-possession-proof` switch), then signs and sends
 *   `MsgProvePQCKeyPossession` with the account's hybrid signature;
 * - the account has no key: throws, pointing to {@link ensurePqcRegistered}
 *   (a new registration carries its proof already).
 *
 * The {@link TxClient} must sign hybrid with the registered key (connect it
 * with `pqcKeypair`).
 */
export async function ensurePqcPossessionProven(
  tx: TxClient,
  opts: EnsurePqcPossessionProvenOptions,
): Promise<EnsurePqcPossessionProvenResult> {
  const sender = tx.senderAddress;
  if (!opts.rest) {
    throw new Error("ensurePqcPossessionProven: pass `rest` (the network's REST URL) to read the account's key");
  }
  const pqcKeypair = opts.pqcKeypair ?? tx.pqcKeypair;
  if (!pqcKeypair) {
    throw new Error(
      "ensurePqcPossessionProven: the TxClient does not sign hybrid; connect it with `pqcKeypair` (the registered key)",
    );
  }

  // Read the account fresh: the registration cache keeps the old flag.
  const cacheKey = `${opts.rest.replace(/\/+$/, "")}|${pqcStatusAddress(sender)}`;
  registeredCache.delete(cacheKey);
  const status = await fetchPqcStatus({ rest: opts.rest, address: sender, fetch: opts.fetch });
  registeredCache.delete(cacheKey);

  if (!status.registered) {
    throw new Error(
      `ensurePqcPossessionProven: ${sender} has no registered PQC key, so there is nothing to prove. Nothing was sent. ` +
        "Register it with ensurePqcRegistered: a new registration carries its proof of possession.",
    );
  }
  if (status.possessionProven === true) return { alreadyProven: true };

  const match = isRegisteredPqcKey(status, pqcKeypair.publicKey);
  if (match === undefined) {
    throw new Error(
      `ensurePqcPossessionProven: the answer for ${sender} carries no readable public key; cannot check it is this keypair's. Nothing was sent.`,
    );
  }
  if (match === false) {
    throw new PqcKeyMismatchError(sender, pqcStatusPublicKey(status)!, pqcKeypair.publicKey);
  }
  const signing = tx.pqcKeypair;
  if (!signing || !sameBytes(signing.publicKey, pqcKeypair.publicKey)) {
    throw new Error(
      "ensurePqcPossessionProven: the TxClient must sign hybrid with the registered key; connect it with that " +
        "`pqcKeypair`. Nothing was sent.",
    );
  }

  const feature = await lookupProtocolFeature({ rest: opts.rest, name: PQC_POSSESSION_PROOF_FEATURE, fetch: opts.fetch });
  if (feature !== "enabled") {
    throw new Error(
      "ensurePqcPossessionProven: the network does not take MsgProvePQCKeyPossession yet " +
        `(the ${PQC_POSSESSION_PROOF_FEATURE} switch is ${feature === "disabled" ? "off" : "not listed"}). Nothing was sent.`,
    );
  }

  const chainId = opts.chainId ?? tx.expectedChainId ?? (await fetchChainId(opts.rest, opts.fetch));
  const message = buildProvePqcKeyPossessionMsg(sender, { pqcKeypair, chainId });
  const result = await tx.signAndBroadcast([message], opts.fee ?? "auto", opts.memo ?? "", {
    autoFee: opts.autoFee,
  });
  registeredCache.delete(cacheKey);
  return { alreadyProven: false, txHash: result.transactionHash, result };
}

function sameBytes(a: Uint8Array, b: Uint8Array): boolean {
  return a.length === b.length && a.every((x, i) => x === b[i]);
}

/** Options for {@link migratePqcKey} (PQC key rotation). */
export interface MigratePqcKeyOptions {
  /** The current (old) PQC public key being rotated out. */
  oldPublicKey: Uint8Array;
  /** The new PQC public key to register. */
  newPublicKey: Uint8Array;
  /** The new key's algorithm id (default {@link AlgorithmDilithium5}). */
  newAlgorithmId?: number;
  /** Signature by the OLD key proving ownership of the rotation request. */
  oldSignature: Uint8Array;
  /** Signature by the NEW key proving ownership of the new key. */
  newSignature: Uint8Array;
  /** Fee: explicit `StdFee` or `"auto"`. Default `"auto"`. */
  fee?: FeeInput;
  /** Optional memo string. */
  memo?: string;
  /** Auto-fee tuning when `fee` is `"auto"`. */
  autoFee?: AutoFeeOptions;
}

/**
 * Rotate an account's PQC key via `MsgMigratePQCKey`, signed CLASSICALLY.
 *
 * The chain proves ownership of BOTH the old and new keys (the caller supplies
 * `oldSignature` / `newSignature` per the chain's migration contract), so key
 * rotation never strands an account. Use this when upgrading algorithms or
 * rolling a compromised key.
 *
 * @deprecated From chain v3.2.3 (and in the mempool of every v3.2.3 node) an
 * account that has a PQC key must send `MsgMigratePQCKey` with the hybrid
 * signature; a classical one is refused. Use {@link migratePqcKeyHybrid}.
 */
export async function migratePqcKey(
  tx: TxClient,
  opts: MigratePqcKeyOptions,
): Promise<BroadcastResult> {
  validateRegisteredPqcKey(undefined, opts.newPublicKey);
  const message = pqcMsg.migratePqcKey({
    sender: tx.senderAddress,
    oldPublicKey: opts.oldPublicKey,
    newPublicKey: opts.newPublicKey,
    newAlgorithmId: opts.newAlgorithmId ?? AlgorithmDilithium5,
    oldSignature: opts.oldSignature,
    newSignature: opts.newSignature,
  });
  return tx.signAndBroadcast([message], opts.fee ?? "auto", opts.memo ?? "", {
    autoFee: opts.autoFee,
  });
}

/** Options for {@link migratePqcKeyHybrid}. */
export type MigratePqcKeyHybridOptions = Omit<SignAndBroadcastHybridOptions, "messages"> &
  Pick<
    MigratePqcKeyOptions,
    "oldPublicKey" | "newPublicKey" | "newAlgorithmId" | "oldSignature" | "newSignature"
  > & {
    /** The account rotating its key (`qor1…`), the transaction's signer. */
    sender: string;
  };

/**
 * Rotate an account's PQC key via `MsgMigratePQCKey`, with the hybrid
 * signature the chain requires from v3.2.3 for an account that has a key.
 *
 * `pqcKeypair` is the CURRENTLY registered key (the one being rotated out): the
 * transaction's hybrid signature is verified against it. Works on every
 * network, before and after v3.2.3.
 */
export async function migratePqcKeyHybrid(opts: MigratePqcKeyHybridOptions): Promise<BroadcastResult> {
  const { sender, oldPublicKey, newPublicKey, newAlgorithmId, oldSignature, newSignature, ...hybrid } = opts;
  validateRegisteredPqcKey(undefined, newPublicKey);
  const message = pqcMsg.migratePqcKey({
    sender,
    oldPublicKey,
    newPublicKey,
    newAlgorithmId: newAlgorithmId ?? AlgorithmDilithium5,
    oldSignature,
    newSignature,
  });
  return signAndBroadcastHybrid({ ...hybrid, messages: [message] });
}

/** Options for {@link migrateToHybrid}. */
export interface MigrateToHybridOptions extends EnsurePqcRegisteredOptions {
  /**
   * A status source used both for the registration pre-flight and (when omitted
   * elsewhere) the idempotency check. Forwarded to {@link ensurePqcRegistered}.
   */
  statusSource?: PqcStatusSource;
}

/**
 * A hybrid send path returned by {@link migrateToHybrid}: the account has a
 * registered PQC key (it is checked to be `pqcKeypair`'s only when `keyVerified`
 * is `true`), and these methods build / broadcast hybrid (classical +
 * ML-DSA-87) transactions via {@link buildHybridTx} / {@link signAndBroadcastHybrid}.
 *
 * The `pqcKeypair` is bound, so callers pass everything else hybrid signing
 * needs (registry, classical signer, chainId, account number, sequence, ...).
 */
export interface HybridSendPath {
  /** Whether the PQC key was already registered before this call. */
  alreadyRegistered: boolean;
  /**
   * Whether the registered key was compared with `pqcKeypair` and matched
   * (see {@link EnsurePqcRegisteredResult.keyVerified}). `false` means the
   * account has a key that could not be checked: do not assume it is yours.
   * Absent when a registration was sent.
   */
  keyVerified?: boolean;
  /** The registration tx hash, when a registration was broadcast. */
  registrationTxHash?: string;
  /** The bound ML-DSA-87 keypair used for the hybrid half. */
  pqcKeypair: PqcKeypair;
  /** Build a fully signed hybrid tx (PQC keypair pre-bound). */
  buildHybridTx(
    opts: Omit<BuildHybridTxOptions, "pqcKeypair">,
  ): Promise<BuiltHybridTx>;
  /** Build, sign, and broadcast a hybrid tx (PQC keypair pre-bound). */
  signAndBroadcastHybrid(
    opts: Omit<SignAndBroadcastHybridOptions, "pqcKeypair">,
  ): Promise<BroadcastResult>;
}

/**
 * Register the account's PQC key and hand back a hybrid send path.
 *
 * Ensures the signer's PQC key is registered (idempotent - see
 * {@link ensurePqcRegistered}), then returns a {@link HybridSendPath} with the
 * keypair pre-bound to the existing {@link buildHybridTx} /
 * {@link signAndBroadcastHybrid} builders. When the account already had a key,
 * check `keyVerified` on the result: only `true` means the registered key was
 * confirmed to be `pqcKeypair`'s, so the hybrid signatures will verify.
 *
 * @param tx - A connected signing client (used for the registration tx).
 * @param opts - The PQC keypair and registration/idempotency options.
 */
export async function migrateToHybrid(
  tx: TxClient,
  opts: MigrateToHybridOptions,
): Promise<HybridSendPath> {
  const ensured = await ensurePqcRegistered(tx, opts);
  const pqcKeypair = opts.pqcKeypair;

  return {
    alreadyRegistered: ensured.alreadyRegistered,
    ...(ensured.keyVerified !== undefined ? { keyVerified: ensured.keyVerified } : {}),
    registrationTxHash: ensured.txHash,
    pqcKeypair,
    buildHybridTx: (o) => buildHybridTx({ ...o, pqcKeypair }),
    signAndBroadcastHybrid: (o) =>
      signAndBroadcastHybrid({ ...o, pqcKeypair }),
  };
}

export { generatePqcKeypair };
export type { PqcKeypair };
