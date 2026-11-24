/**
 * The SVM authorisation window (chain v3.2.9).
 *
 * The SVM counterpart of the EVM window: a Cosmos-lane message, signed with
 * the account's hybrid (post-quantum) signature, lets ONE ed25519 (Solana) key
 * sign Solana-format transactions for the account, bounded by blocks,
 * transaction count and total native outflow, and optionally narrowed to
 * listed programs.
 *
 * Opening a window needs a proof that the account holds the Solana key
 * (`svm_key_proof`): the key's own ed25519 signature over
 * {@link svmWindowKeyProofSignBytes}. The bytes name a per-key nonce, so read
 * it first with {@link fetchSvmWindowKeyProof} (or let
 * {@link prepareSvmWindowKeyProof} do it). The SDK always builds the bytes
 * itself and only compares them with the node's copy; it never signs bytes a
 * node handed it.
 *
 * Show {@link svmWindowLimitsNotice} wherever a window is opened: token
 * amounts are not counted in `maxValue`.
 */

import type { EncodeObject } from "@cosmjs/proto-signing";
import { ed25519 } from "@noble/curves/ed25519";
import { base58 } from "@scure/base";

import { pqc as pqcMsg } from "../messages/qorechain";
import { isValidBech32 } from "../utils/address";
import type { FetchLike } from "../query/http";

/** The fixed prefix of the key-proof sign bytes. */
export const SVM_WINDOW_KEY_PROOF_PREFIX = "qorechain-svm-window-key-v1";

/** The SPL Token program. Naming it in `allowedPrograms` lets the window make lasting token grants. */
export const SPL_TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA";
/** The Token-2022 program. */
export const SPL_TOKEN_2022_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb";

/** Mainnet chain id: the SVM lane is off there, so SVM writes are refused locally. */
export const SVM_DISABLED_CHAIN_IDS: readonly string[] = ["qorechain-vladi"];

const U64_MAX = (1n << 64n) - 1n;

/** A Solana public key: 32 raw bytes or its base58 form. */
export type SvmPubkeyInput = Uint8Array | string;

/** Normalise a Solana public key to its 32 raw bytes. */
export function svmPubkeyBytes(key: SvmPubkeyInput): Uint8Array {
  const bytes = typeof key === "string" ? base58.decode(key.trim()) : key;
  if (bytes.length !== 32) {
    throw new Error(`svm pubkey must be 32 bytes, got ${bytes.length}`);
  }
  return bytes;
}

/** The base58 (Bitcoin alphabet) form Solana prints. */
export function svmPubkeyBase58(key: SvmPubkeyInput): string {
  return base58.encode(svmPubkeyBytes(key));
}

function toNonce(n: bigint | number | string | undefined): bigint {
  const v = n === undefined ? 0n : BigInt(n);
  if (v < 0n || v > U64_MAX) throw new Error(`key proof nonce out of range: ${v}`);
  return v;
}

/** What the key proof binds. */
export interface SvmWindowKeyProofParams {
  /** The chain id exactly as in the transaction, e.g. `qorechain-diana`. */
  chainId: string;
  /** The sender (bech32, lower case) exactly as in `MsgOpenSVMWindow.sender`. */
  sender: string;
  /** The Solana key the window binds. */
  svmPubkey: SvmPubkeyInput;
  /** The key's window-proof nonce N (0 for its first window). */
  nonce?: bigint | number | string;
}

/**
 * The exact UTF-8 bytes the Solana key signs:
 * `qorechain-svm-window-key-v1|<chain id>|<sender>|<base58 pubkey>` and, for
 * N > 0, `|<N>` in decimal.
 */
export function svmWindowKeyProofSignBytes(p: SvmWindowKeyProofParams): Uint8Array {
  if (!p.chainId) throw new Error("chainId is required");
  if (!p.sender || p.sender !== p.sender.toLowerCase() || !isValidBech32(p.sender)) {
    throw new Error("sender must be a canonical (lower-case) bech32 address");
  }
  const nonce = toNonce(p.nonce);
  const parts = [SVM_WINDOW_KEY_PROOF_PREFIX, p.chainId, p.sender, svmPubkeyBase58(p.svmPubkey)];
  if (nonce > 0n) parts.push(nonce.toString(10));
  return new TextEncoder().encode(parts.join("|"));
}

/**
 * Sign the key proof with the Solana key's 32-byte ed25519 seed (pure
 * Ed25519, RFC 8032). A wallet (Phantom and the like) produces the same thing
 * with `signMessage(svmWindowKeyProofSignBytes(...))`; pass that result as
 * `svmKeyProof` instead.
 *
 * @throws when the seed does not belong to `svmPubkey`.
 */
export function signSvmWindowKeyProof(seed: Uint8Array, p: SvmWindowKeyProofParams): Uint8Array {
  if (seed.length !== 32) throw new Error(`ed25519 seed must be 32 bytes, got ${seed.length}`);
  const pub = ed25519.getPublicKey(seed);
  const want = svmPubkeyBytes(p.svmPubkey);
  if (!equalBytes(pub, want)) throw new Error("the ed25519 seed does not match svmPubkey");
  return ed25519.sign(svmWindowKeyProofSignBytes(p), seed);
}

/** Check a key proof locally before broadcasting. */
export function verifySvmWindowKeyProof(proof: Uint8Array, p: SvmWindowKeyProofParams): boolean {
  if (proof.length !== 64) return false;
  try {
    return ed25519.verify(proof, svmWindowKeyProofSignBytes(p), svmPubkeyBytes(p.svmPubkey), { zip215: false });
  } catch {
    return false;
  }
}

/** The node's answer to the key-proof nonce query. */
export interface SvmWindowKeyProofInfo {
  svmPubkey: string;
  /** The next nonce N the proof must sign. */
  nonce: bigint;
  keyProofRequired: boolean;
  /** The node's copy of the sign bytes (only with a sender); a cross-check only. */
  signBytes: string;
  chainId: string;
}

function trimRest(rest: string): string {
  return rest.replace(/\/+$/, "");
}

async function getJson(fetchImpl: FetchLike, url: string, what: string): Promise<Record<string, unknown>> {
  const res = await fetchImpl(url);
  if (!res.ok) throw new Error(`${what} query failed: HTTP ${res.status} from ${url}`);
  const body = (await res.json()) as unknown;
  if (!body || typeof body !== "object") throw new Error(`${what} query returned no JSON object`);
  return body as Record<string, unknown>;
}

function big(v: unknown): bigint {
  if (v === undefined || v === null || v === "") return 0n;
  if (typeof v === "bigint") return v;
  if (typeof v === "number") return BigInt(Math.trunc(v));
  if (typeof v === "string") return BigInt(v.trim());
  throw new Error(`expected an integer, got ${JSON.stringify(v)}`);
}

function strings(v: unknown): string[] {
  return Array.isArray(v) ? (v as unknown[]).filter((t): t is string => typeof t === "string") : [];
}

/**
 * Read a key's next proof nonce
 * (`GET /qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey}?sender=`).
 */
export async function fetchSvmWindowKeyProof(opts: {
  rest: string;
  svmPubkey: SvmPubkeyInput;
  sender?: string;
  fetch?: FetchLike;
}): Promise<SvmWindowKeyProofInfo> {
  const fetchImpl = opts.fetch ?? (globalThis.fetch as FetchLike);
  const key = svmPubkeyBase58(opts.svmPubkey);
  const q = opts.sender ? `?sender=${encodeURIComponent(opts.sender)}` : "";
  const b = await getJson(
    fetchImpl,
    `${trimRest(opts.rest)}/qorechain/pqc/v1/svm_window_key_proof/${key}${q}`,
    "svm_window_key_proof",
  );
  return {
    svmPubkey: String(b.svm_pubkey ?? b.svmPubkey ?? key),
    nonce: toNonce(big(b.nonce)),
    keyProofRequired: (b.key_proof_required ?? b.keyProofRequired) === true,
    signBytes: String(b.sign_bytes ?? b.signBytes ?? ""),
    chainId: String(b.chain_id ?? b.chainId ?? ""),
  };
}

/**
 * Read the nonce, build the sign bytes locally and check them against the
 * node's copy (and the chain id against `chainId`). Returns the params to sign;
 * pair with {@link signSvmWindowKeyProof} or a wallet's `signMessage`.
 *
 * @throws when the node reports another chain id or other sign bytes.
 */
export async function prepareSvmWindowKeyProof(opts: {
  rest: string;
  chainId: string;
  sender: string;
  svmPubkey: SvmPubkeyInput;
  fetch?: FetchLike;
}): Promise<{ params: SvmWindowKeyProofParams; signBytes: Uint8Array; info: SvmWindowKeyProofInfo }> {
  const info = await fetchSvmWindowKeyProof(opts);
  if (info.chainId && info.chainId !== opts.chainId) {
    throw new Error(`the node at ${opts.rest} is on ${info.chainId}, not ${opts.chainId}`);
  }
  const params: SvmWindowKeyProofParams = {
    chainId: opts.chainId,
    sender: opts.sender,
    svmPubkey: opts.svmPubkey,
    nonce: info.nonce,
  };
  const signBytes = svmWindowKeyProofSignBytes(params);
  if (info.signBytes && info.signBytes !== new TextDecoder().decode(signBytes)) {
    throw new Error("the node's key-proof sign bytes differ from the ones built locally; not signing");
  }
  return { params, signBytes, info };
}

/** `MsgOpenSVMWindow` parameters. */
export interface OpenSvmWindowParams {
  sender: string;
  svmPubkey: SvmPubkeyInput;
  /** How many blocks the window stays open. */
  blocks: bigint | number | string;
  /** How many Solana transactions it admits. */
  maxTxs: bigint | number | string;
  /** Total native outflow, fees included, in uqor. Token amounts are NOT counted. */
  maxValue: bigint | number | string;
  /** Base58 program ids; empty admits any program (see {@link svmWindowLimitsNotice}). */
  allowedPrograms?: string[];
  /** The 64-byte ed25519 key proof (required from v3.2.9). */
  svmKeyProof: Uint8Array;
  /** Executions sent in the account's name under an authz grant (0 = none). */
  onBehalfMaxTxs?: bigint | number | string;
  /** Their total outflow in uqor; must cover `onBehalfMaxTxs` x the SVM flat fee. */
  onBehalfMaxValue?: bigint | number | string;
  /**
   * The SVM flat fee in uqor (`max(1, compute_budget_max / 1000)`, see
   * {@link fetchSvmFlatFee}); when given, the on-behalf budget is checked.
   */
  svmFlatFee?: bigint | number | string;
  /**
   * Calls into the SVM through the EVM bridge precompile `0x0901` for this
   * account (its own EVM-lane key, or code it delegated to with EIP-7702)
   * that the window admits (chain v3.2.10). 0 (the default) admits none. A
   * separate budget from `maxTxs` and the on-behalf budget. Refused by a
   * network below v3.2.10, even as 0 with `bridgeMaxValue` set.
   */
  bridgeMaxTxs?: bigint | number | string;
  /**
   * Total outflow in uqor those bridge calls may cause, the SVM flat fee each
   * one pays included (checked when `svmFlatFee` is given). Token changes
   * need `allowedPrograms` to name the token program.
   */
  bridgeMaxValue?: bigint | number | string;
  /** When given, refused locally on networks where the SVM lane is off. */
  chainId?: string;
}

function nonNeg(name: string, v: bigint | number | string | undefined): bigint {
  const n = BigInt(v ?? 0);
  if (n < 0n) throw new Error(`${name} must not be negative`);
  return n;
}

/** Refuse SVM writes on a network whose SVM lane is off (mainnet). */
export function assertSvmWritesAllowed(chainId: string): void {
  if (SVM_DISABLED_CHAIN_IDS.includes(chainId)) {
    throw new Error(
      `the SVM lane is not open on ${chainId}; SVM windows and Solana transactions are refused there`,
    );
  }
}

/** Build `MsgOpenSVMWindow`, checking the bounds the chain enforces first. */
export function openSvmWindowMsg(p: OpenSvmWindowParams): EncodeObject {
  if (p.chainId) assertSvmWritesAllowed(p.chainId);
  if (!p.sender || p.sender !== p.sender.toLowerCase() || !isValidBech32(p.sender)) {
    throw new Error("sender must be a canonical (lower-case) bech32 address");
  }
  const svmPubkey = svmPubkeyBytes(p.svmPubkey);
  const blocks = nonNeg("blocks", p.blocks);
  const maxTxs = nonNeg("maxTxs", p.maxTxs);
  const maxValue = nonNeg("maxValue", p.maxValue);
  if (blocks === 0n) throw new Error("blocks must be at least 1");
  if (maxTxs === 0n) throw new Error("maxTxs must be at least 1");
  if (!p.svmKeyProof || p.svmKeyProof.length !== 64) {
    throw new Error("svmKeyProof must be the 64-byte ed25519 signature (see signSvmWindowKeyProof)");
  }
  const allowedPrograms = (p.allowedPrograms ?? []).map((id) => {
    if (base58.decode(id).length !== 32) throw new Error(`allowedPrograms: ${id} is not a 32-byte base58 id`);
    return id;
  });
  const onBehalfMaxTxs = nonNeg("onBehalfMaxTxs", p.onBehalfMaxTxs);
  const onBehalfMaxValue = p.onBehalfMaxValue === undefined ? undefined : nonNeg("onBehalfMaxValue", p.onBehalfMaxValue);
  if (onBehalfMaxTxs > 0n && p.svmFlatFee !== undefined) {
    const min = onBehalfMaxTxs * nonNeg("svmFlatFee", p.svmFlatFee);
    if ((onBehalfMaxValue ?? 0n) < min) {
      throw new Error(
        `onBehalfMaxValue must be at least onBehalfMaxTxs x the SVM flat fee (${min} uqor), plus what the grantee is meant to move`,
      );
    }
  }
  const bridgeMaxTxs = nonNeg("bridgeMaxTxs", p.bridgeMaxTxs);
  const bridgeMaxValue = p.bridgeMaxValue === undefined ? undefined : nonNeg("bridgeMaxValue", p.bridgeMaxValue);
  if (bridgeMaxTxs > 0n && p.svmFlatFee !== undefined) {
    const min = bridgeMaxTxs * nonNeg("svmFlatFee", p.svmFlatFee);
    if ((bridgeMaxValue ?? 0n) < min) {
      throw new Error(
        `bridgeMaxValue must be at least bridgeMaxTxs x the SVM flat fee (${min} uqor), plus what the bridge calls are meant to move`,
      );
    }
  }
  return pqcMsg.openSvmWindow({
    sender: p.sender,
    svmPubkey,
    blocks: blocks.toString(),
    maxTxs: maxTxs.toString(),
    maxValue: maxValue.toString(),
    allowedPrograms,
    svmKeyProof: p.svmKeyProof,
    onBehalfMaxTxs: onBehalfMaxTxs.toString(),
    // Nullable on chain: omitted (empty) keeps the encoding of a window without an on-behalf budget.
    onBehalfMaxValue: onBehalfMaxValue === undefined ? "" : onBehalfMaxValue.toString(),
    // v3.2.10. Zero / empty encode as nothing, so a window without a bridge
    // budget is the same message an older network accepts.
    bridgeMaxTxs: bridgeMaxTxs.toString(),
    bridgeMaxValue: bridgeMaxValue === undefined ? "" : bridgeMaxValue.toString(),
  });
}

/** Build `MsgCloseSVMWindow`; the revocation takes effect at once. */
export function closeSvmWindowMsg(sender: string): EncodeObject {
  if (!sender || sender !== sender.toLowerCase() || !isValidBech32(sender)) {
    throw new Error("sender must be a canonical (lower-case) bech32 address");
  }
  return pqcMsg.closeSvmWindow({ sender });
}

/** The user-facing limits to show when opening a window (from the chain's SDK note). */
export function svmWindowLimitsNotice(allowedPrograms: string[] = []): string[] {
  const names = new Set(allowedPrograms);
  if (names.has(SPL_TOKEN_PROGRAM_ID) || names.has(SPL_TOKEN_2022_PROGRAM_ID)) {
    return [
      "Grants made under an explicit token scope outlive the window. Delegates and authority changes made through the window stay in place after it closes, expires, or the post-quantum key is rotated. Revoke them with the account's own signature.",
    ];
  }
  if (allowedPrograms.length > 0) return [];
  return [
    "Token amounts are not counted in the window's value limit, which counts native QOR only. With the default scope the authorised Solana key can transfer and burn this account's SPL tokens, and mint with a mint authority the account holds, for the transaction fee alone.",
    "The default scope refuses lasting grants: approving a delegate, changing a token account's owner or close authority, or changing a mint or freeze authority. These need the account's own post-quantum signature, or a window whose allowed programs name the token program.",
  ];
}

const GRANT_REFUSALS = [
  "cannot approve a delegate",
  "cannot hand over the ownership",
  "cannot hand over the close authority",
  "cannot change the mint or freeze authority",
  "cannot change the extension authorities",
  "cannot leave a delegate on new token account",
  "cannot leave a close authority other than its owner on new token account",
  "cannot leave a mint or freeze authority it does not hold on new mint",
  "cannot leave extension authorities on new mint",
];

/** The text to show for a lasting grant refused by a default-scope window. */
export const SVM_WINDOW_GRANT_REFUSED_TEXT =
  "This action needs your own signature (or a window that allows the token program).";

/**
 * Map a refused window-signed Solana transaction to user text. Returns
 * {@link SVM_WINDOW_GRANT_REFUSED_TEXT} for a lasting token grant the window
 * may not make, otherwise `undefined`.
 */
export function classifySvmWindowRefusal(err: unknown): string | undefined {
  const text = errorText(err).toLowerCase();
  if (!text) return undefined;
  if (text.includes("the grant would outlive the window") || GRANT_REFUSALS.some((r) => text.includes(r))) {
    return SVM_WINDOW_GRANT_REFUSED_TEXT;
  }
  return undefined;
}

function errorText(err: unknown): string {
  if (typeof err === "string") return err;
  if (err instanceof Error) return err.message;
  if (err && typeof err === "object") {
    const o = err as Record<string, unknown>;
    if (typeof o.rawLog === "string") return o.rawLog;
    if (typeof o.message === "string") return o.message;
  }
  return "";
}

/** An account's SVM window as the chain reports it. */
export interface SvmWindow {
  found: boolean;
  address: string;
  svmPubkey: string;
  live: boolean;
  openedHeight: bigint;
  expiryHeight: bigint;
  maxTxs: bigint;
  usedTxs: bigint;
  maxValue: bigint;
  usedValue: bigint;
  remainingBlocks: bigint;
  remainingTxs: bigint;
  remainingValue: bigint;
  allowedPrograms: string[];
  keyProven: boolean;
  keyProofRequired: boolean;
  /** Whether the bound key can sign through the window right now. */
  keyUsable: boolean;
  /** The next proof nonce for the bound key. */
  keyProofNonce: bigint;
  /** The EVM bridge budget (v3.2.10; zero when the window has none). */
  bridgeMaxTxs: bigint;
  bridgeUsedTxs: bigint;
  bridgeMaxValue: bigint;
  bridgeUsedValue: bigint;
  bridgeRemainingTxs: bigint;
  bridgeRemainingValue: bigint;
}

/** Parse the REST answer of `/qorechain/pqc/v1/svm_window/{address}` (or `svm_window_by_key`). */
export function parseSvmWindow(body: unknown): SvmWindow {
  const b = (body ?? {}) as Record<string, unknown>;
  return {
    found: b.found === true,
    address: String(b.address ?? ""),
    svmPubkey: String(b.svm_pubkey ?? b.svmPubkey ?? ""),
    live: b.live === true,
    openedHeight: big(b.opened_height ?? b.openedHeight),
    expiryHeight: big(b.expiry_height ?? b.expiryHeight),
    maxTxs: big(b.max_txs ?? b.maxTxs),
    usedTxs: big(b.used_txs ?? b.usedTxs),
    maxValue: big(b.max_value ?? b.maxValue),
    usedValue: big(b.used_value ?? b.usedValue),
    remainingBlocks: big(b.remaining_blocks ?? b.remainingBlocks),
    remainingTxs: big(b.remaining_txs ?? b.remainingTxs),
    remainingValue: big(b.remaining_value ?? b.remainingValue),
    allowedPrograms: strings(b.allowed_programs ?? b.allowedPrograms),
    keyProven: (b.key_proven ?? b.keyProven) === true,
    keyProofRequired: (b.key_proof_required ?? b.keyProofRequired) === true,
    keyUsable: (b.key_usable ?? b.keyUsable) === true,
    keyProofNonce: big(b.key_proof_nonce ?? b.keyProofNonce),
    ...bridgeBudget(b),
  };
}

function bridgeBudget(b: Record<string, unknown>) {
  const bridgeMaxTxs = big(b.bridge_max_txs ?? b.bridgeMaxTxs);
  const bridgeUsedTxs = big(b.bridge_used_txs ?? b.bridgeUsedTxs);
  const bridgeMaxValue = big(b.bridge_max_value ?? b.bridgeMaxValue);
  const bridgeUsedValue = big(b.bridge_used_value ?? b.bridgeUsedValue);
  const left = (max: bigint, used: bigint) => (max > used ? max - used : 0n);
  return {
    bridgeMaxTxs,
    bridgeUsedTxs,
    bridgeMaxValue,
    bridgeUsedValue,
    bridgeRemainingTxs: left(bridgeMaxTxs, bridgeUsedTxs),
    bridgeRemainingValue: left(bridgeMaxValue, bridgeUsedValue),
  };
}

/**
 * Read an SVM window over REST by account (`address`) or by Solana key
 * (`svmPubkey`). Answers `{ found: false }` when there is none.
 */
export async function fetchSvmWindow(opts: {
  rest: string;
  address?: string;
  svmPubkey?: SvmPubkeyInput;
  fetch?: FetchLike;
}): Promise<SvmWindow> {
  const fetchImpl = opts.fetch ?? (globalThis.fetch as FetchLike);
  let path: string;
  if (opts.address) path = `svm_window/${encodeURIComponent(opts.address)}`;
  else if (opts.svmPubkey !== undefined) path = `svm_window_by_key/${svmPubkeyBase58(opts.svmPubkey)}`;
  else throw new Error("fetchSvmWindow: pass address or svmPubkey");
  return parseSvmWindow(await getJson(fetchImpl, `${trimRest(opts.rest)}/qorechain/pqc/v1/${path}`, "svm_window"));
}

/**
 * The SVM flat fee in uqor, `max(1, compute_budget_max / 1000)`, read from
 * `/qorechain/svm/v1/params`. Size `onBehalfMaxValue` with it.
 */
export async function fetchSvmFlatFee(opts: { rest: string; fetch?: FetchLike }): Promise<bigint> {
  const fetchImpl = opts.fetch ?? (globalThis.fetch as FetchLike);
  const b = await getJson(fetchImpl, `${trimRest(opts.rest)}/qorechain/svm/v1/params`, "svm params");
  const params = (b.params ?? b) as Record<string, unknown>;
  const cbm = big(params.compute_budget_max ?? params.computeBudgetMax);
  const fee = cbm / 1000n;
  return fee < 1n ? 1n : fee;
}

function equalBytes(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i];
  return d === 0;
}
