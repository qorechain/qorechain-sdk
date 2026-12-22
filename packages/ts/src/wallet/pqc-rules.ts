/**
 * The two official rules that derive an account's ML-DSA-87 key from a
 * recovery phrase, and the resolver that finds which one an account uses.
 *
 * Rule 1, the phrase rule (`qorechain:pqc:v1`), for wallets that hold the
 * phrase words:
 *
 *     generation 0:      seed = SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)
 *     generation 1..32:  seed = SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)
 *
 * Rule 2, the path rule (`qorechain:pqc:path:v1`), for wallets that get BIP-32
 * nodes but never the phrase:
 *
 *     node = BIP-32 (secp256k1) from the BIP-39 seed (empty passphrase), path m/44'/118'/0'/20561'/i'
 *     seed = SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || privkey(node), 32)
 *            generation 0..32
 *
 * In both, `address` is the account's `qor1` address as lower-case bech32 text
 * (a `0x` address is read as its `qor1` form), `phrase` is the canonical BIP-39
 * spelling (NFKD, single spaces, lower case) and `n` is written in decimal.
 *
 * Rule 2 is defined only for the address of the classical key
 * m/44'/118'/0'/0/i, in Cosmos form (RIPEMD160(SHA256(compressed key))) or
 * eth-style form (last 20 bytes of Keccak-256 of the uncompressed key).
 *
 * Two older kinds of key are recognised by the resolver but never created: the
 * legacy key, SHAKE-256(phrase as stored, 32), and the raw-spelling keys, rule 1
 * generations 0..32 over the phrase exactly as stored (before canonical form).
 *
 * Every wallet that holds the phrase accepts both rules: {@link resolvePqcKey}
 * derives the candidates in the official order (rule 1 generation 0, rule 1
 * generations 1..32, rule 2 generations 0..32, the legacy key, the raw-spelling
 * keys, generations 0..32) and returns the first whose public key equals the key
 * registered on chain. If none matches, it throws {@link PqcKeyNotFoundError}:
 * never sign with a key that is not the registered one.
 */

import { mnemonicToSeedSync } from "@scure/bip39";
import { HDKey } from "@scure/bip32";
import { secp256k1 } from "@noble/curves/secp256k1";
import { sha256 } from "@noble/hashes/sha256";
import { ripemd160 } from "@noble/hashes/ripemd160";
import { keccak_256 } from "@noble/hashes/sha3";
import { shake256 } from "@qorechain/pqc";
import { generatePqcKeypair, type PqcKeypair } from "../accounts/pqc";
import { canonicalMnemonic, checkAccountIndex } from "../accounts/wallet";
import type { FetchLike } from "../query/http";
import { bytesToBech32 } from "../utils/address";
import { canonicalAccount, derivePqcCanonical, derivePqcLegacy, derivePqcRawSpelling } from "./authenticator";

const enc = new TextEncoder();

/**
 * The rule that produced a PQC key: phrase (rule 1), path (rule 2), or one of the
 * two older keys that are recognised but never created (legacy, raw-spelling).
 */
export type PqcKeyRule = "phrase" | "path" | "legacy" | "raw-spelling";

/** Rule 1, the phrase rule (`qorechain:pqc:v1`). */
export const PQC_RULE_PHRASE: PqcKeyRule = "phrase";
/** Rule 2, the path rule (`qorechain:pqc:path:v1`). */
export const PQC_RULE_PATH: PqcKeyRule = "path";
/** The legacy key, SHAKE-256(phrase as stored): recognised, never created. */
export const PQC_RULE_LEGACY: PqcKeyRule = "legacy";
/**
 * The raw-spelling keys: rule 1 generations 0..32 over the phrase exactly as
 * stored (not put in canonical form). Recognised, never created.
 */
export const PQC_RULE_RAW_SPELLING: PqcKeyRule = "raw-spelling";

/** The highest generation of either rule and of the raw-spelling keys (generations are 0..32). */
export const PQC_MAX_GENERATION = 32;

/** The hardened BIP-32 branch of the path rule: 20561 = 0x5051. */
export const PQC_PATH_RULE_BRANCH = 20561;

/** A rule and generation: what {@link resolvePqcKey} matched, and what a cache keeps. */
export interface PqcKeyRuleMatch {
  rule: PqcKeyRule;
  /** 0..32 for the phrase rule, the path rule and the raw-spelling keys; always 0 for the legacy key. */
  generation: number;
}

/** The key {@link resolvePqcKey} found: the rule, the generation and the keypair. */
export interface ResolvedPqcKey extends PqcKeyRuleMatch {
  keypair: PqcKeypair;
}

/**
 * A cache of the matched rule and generation per address (the lower-case
 * `qor1` form). A `Map<string, PqcKeyRuleMatch>` fits. It only holds the rule
 * and generation, never key material.
 *
 * A cached entry is tried first. When the key registered on chain for the
 * address differs from the key of the cached rule and generation (the key was
 * rotated, or replaced), the entry is dropped before the full search runs; a
 * new match is stored again. The entry is also dropped when the account no
 * longer has a registered key, or when nothing matches.
 */
export interface PqcKeyRuleCache {
  get(address: string): PqcKeyRuleMatch | undefined;
  set(address: string, match: PqcKeyRuleMatch): unknown;
  delete(address: string): unknown;
}

/**
 * Thrown by {@link resolvePqcKey} and {@link resolvePqcKeyOffline} when no
 * candidate of either rule (nor the legacy or raw-spelling keys) is the
 * registered key, or when the account has no registered key. Do not sign: the
 * network refuses a hybrid signature from any other key.
 *
 * When, in addition, the address is not derived from the phrase at the given
 * account index, the resolvers throw the subclass
 * {@link PqcAccountIndexMismatchError} (kind `pqc_account_index_mismatch`).
 */
export class PqcKeyNotFoundError extends Error {
  /**
   * A short stable identifier, like `QoreTxError.kind`: `pqc_key_not_found`, or
   * `pqc_account_index_mismatch` for {@link PqcAccountIndexMismatchError}.
   */
  readonly kind: "pqc_key_not_found" | "pqc_account_index_mismatch" = "pqc_key_not_found";
  constructor(
    /** The account (lower-case `qor1` form). */
    readonly address: string,
    /** `"no-match"`: a key is registered but no candidate equals it. `"not-registered"`: no key on chain. */
    readonly reason: "no-match" | "not-registered",
  ) {
    super(
      reason === "not-registered"
        ? `${address} has no registered PQC key: there is nothing to match`
        : `no PQC key derived from this phrase is the key registered for ${address} ` +
            "(tried the phrase rule, generations 0..32, the path rule, generations 0..32, the legacy key and the raw-spelling keys). " +
            "Do not sign with it.",
    );
    this.name = "PqcKeyNotFoundError";
    Object.setPrototypeOf(this, PqcKeyNotFoundError.prototype);
  }
}

/**
 * Thrown by {@link resolvePqcKey} and {@link resolvePqcKeyOffline} when no
 * candidate is the registered key and the address is not derived from the
 * phrase at the account index given (default 0): it is neither the
 * m/44'/118'/0'/0/i address (Cosmos or eth-style form) nor the eth-native
 * m/44'/60'/0'/0/i address. Usually the account index is wrong (pass the index
 * of this address), or the phrase is not the one of this account. Do not sign.
 *
 * It is a {@link PqcKeyNotFoundError} with reason `"no-match"`, so code that
 * catches that class keeps working; its `kind` is `pqc_account_index_mismatch`.
 */
export class PqcAccountIndexMismatchError extends PqcKeyNotFoundError {
  /** The account index that was tried. */
  readonly accountIndex: number;
  constructor(address: string, accountIndex: number) {
    super(address, "no-match");
    (this as { kind: PqcKeyNotFoundError["kind"] }).kind = "pqc_account_index_mismatch";
    this.accountIndex = accountIndex;
    this.message =
      `no PQC key derived from this phrase is the key registered for ${address}, and ${address} ` +
      `is not derived from this phrase at account index ${accountIndex} ` +
      "(m/44'/118'/0'/0/i in Cosmos or eth-style form, or m/44'/60'/0'/0/i): " +
      "pass the account index of this address, or check that the phrase is the one of this account. " +
      "Do not sign with it.";
    this.name = "PqcAccountIndexMismatchError";
    Object.setPrototypeOf(this, PqcAccountIndexMismatchError.prototype);
  }
}

/**
 * Thrown by {@link nextPqcKeyRotation} for a key at generation 32, the last one
 * of either rule. There is no generation 33 and no wrap-around: move the funds
 * to a new account (a new phrase) instead of rotating again.
 */
export class PqcGenerationExhaustedError extends Error {
  /** A short stable identifier, like `QoreTxError.kind`. */
  readonly kind = "pqc_generation_exhausted";
  constructor(
    /** The rule of the current key. */
    readonly rule: PqcKeyRule,
    /** The current generation (32). */
    readonly generation: number,
  ) {
    super(
      `the ${rule} rule key is at generation ${generation}, the last one (${PQC_MAX_GENERATION}): it cannot be rotated again. ` +
        "Move the funds to a new account with a new recovery phrase.",
    );
    this.name = "PqcGenerationExhaustedError";
    Object.setPrototypeOf(this, PqcGenerationExhaustedError.prototype);
  }
}

function checkGeneration(generation: number): number {
  if (!Number.isInteger(generation) || generation < 0 || generation > PQC_MAX_GENERATION) {
    throw new Error(`generation must be an integer in 0..${PQC_MAX_GENERATION}, got ${generation}`);
  }
  return generation;
}

/** The BIP-32 path of the path rule's node: `m/44'/118'/0'/20561'/i'`. */
export function pqcPathRuleHdPath(accountIndex = 0): string {
  checkAccountIndex(accountIndex);
  return `m/44'/118'/0'/${PQC_PATH_RULE_BRANCH}'/${accountIndex}'`;
}

/**
 * Rule 1, the phrase rule, at any generation. Generation 0 is
 * {@link derivePqcCanonical}; generation `n` (1..32) is
 * `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`.
 *
 * @throws "invalid mnemonic" if the phrase is not a valid BIP-39 phrase once put
 *   in canonical form, if `account` is not a valid account address, or if
 *   `generation` is outside 0..32.
 */
export function derivePqcPhraseRule(account: string, mnemonic: string, generation = 0): PqcKeypair {
  checkGeneration(generation);
  if (generation === 0) return derivePqcCanonical(account, mnemonic);
  const address = canonicalAccount(account);
  const phrase = canonicalMnemonic(mnemonic);
  return generatePqcKeypair(
    shake256(enc.encode(`qorechain:pqc:rotate:v1|${address}|${generation}|${phrase}`), 32),
  );
}

/**
 * The 32-byte private key of the path rule's node, `m/44'/118'/0'/20561'/i'`,
 * from the BIP-39 seed of the canonical phrase (empty passphrase). A wallet that
 * gets BIP-32 nodes but never the phrase asks its host for this node and passes
 * the key to {@link derivePqcPathRuleFromNodeKey}.
 */
export function pqcPathRuleNodeKey(mnemonic: string, accountIndex = 0): Uint8Array {
  const phrase = canonicalMnemonic(mnemonic);
  const node = HDKey.fromMasterSeed(mnemonicToSeedSync(phrase)).derive(pqcPathRuleHdPath(accountIndex));
  if (!node.privateKey) throw new Error("failed to derive the path rule node");
  return node.privateKey;
}

/**
 * Rule 2, the path rule, from the node's private key:
 * `SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || nodeKey, 32)`.
 *
 * @throws if `nodeKey` is not 32 bytes, `account` is not a valid account
 *   address, or `generation` is outside 0..32.
 */
export function derivePqcPathRuleFromNodeKey(
  account: string,
  nodeKey: Uint8Array,
  generation = 0,
): PqcKeypair {
  checkGeneration(generation);
  if (nodeKey.length !== 32) throw new Error(`the path rule node key must be 32 bytes, got ${nodeKey.length}`);
  const address = canonicalAccount(account);
  const prefix = enc.encode(`qorechain:pqc:path:v1|${address}|${generation}|`);
  const input = new Uint8Array(prefix.length + nodeKey.length);
  input.set(prefix);
  input.set(nodeKey, prefix.length);
  return generatePqcKeypair(shake256(input, 32));
}

/** Options for {@link derivePqcPathRule}. */
export interface DerivePqcPathRuleOptions {
  /** The account index `i` of the node path. Defaults to 0. */
  accountIndex?: number;
  /** The generation, 0..32. Defaults to 0. */
  generation?: number;
}

/**
 * Rule 2, the path rule, from the phrase: the node `m/44'/118'/0'/20561'/i'`
 * ({@link pqcPathRuleNodeKey}) fed to {@link derivePqcPathRuleFromNodeKey}.
 *
 * @throws "invalid mnemonic" if the phrase is not a valid BIP-39 phrase once put
 *   in canonical form, if `account` is not a valid account address, if the
 *   account index is not in [0, 2^31 - 1], or if the generation is outside 0..32.
 */
export function derivePqcPathRule(
  account: string,
  mnemonic: string,
  opts: DerivePqcPathRuleOptions = {},
): PqcKeypair {
  const generation = checkGeneration(opts.generation ?? 0);
  const nodeKey = pqcPathRuleNodeKey(mnemonic, opts.accountIndex ?? 0);
  return derivePqcPathRuleFromNodeKey(account, nodeKey, generation);
}

/**
 * A raw-spelling key: rule 1 at `generation` (0..32) over the phrase exactly as
 * given, not its canonical form. Generation 0 is {@link derivePqcRawSpelling};
 * generation `n` is `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`.
 * Recognised, never created.
 */
function derivePqcRawSpellingRule(account: string, mnemonic: string, generation: number): PqcKeypair {
  checkGeneration(generation);
  if (generation === 0) return derivePqcRawSpelling(account, mnemonic);
  const address = canonicalAccount(account);
  canonicalMnemonic(mnemonic);
  return generatePqcKeypair(
    shake256(enc.encode(`qorechain:pqc:rotate:v1|${address}|${generation}|${mnemonic}`), 32),
  );
}

/**
 * The key of one rule and generation. For the legacy and raw-spelling keys the
 * phrase is used as given (it is never put in canonical form, though it must be
 * a valid BIP-39 phrase once it is). The legacy key has generation 0 only; the
 * raw-spelling keys have generations 0..32.
 */
export function derivePqcKeyByRule(
  account: string,
  mnemonic: string,
  match: PqcKeyRuleMatch,
  opts: { accountIndex?: number } = {},
): PqcKeypair {
  switch (match.rule) {
    case "phrase":
      return derivePqcPhraseRule(account, mnemonic, match.generation);
    case "path":
      return derivePqcPathRule(account, mnemonic, { accountIndex: opts.accountIndex, generation: match.generation });
    case "legacy":
      if (match.generation !== 0) throw new Error(`the legacy key has generation 0 only, got ${match.generation}`);
      canonicalMnemonic(mnemonic);
      return derivePqcLegacy(mnemonic);
    case "raw-spelling":
      return derivePqcRawSpellingRule(account, mnemonic, match.generation);
    default:
      throw new Error(
        `unknown PQC key rule "${String((match as PqcKeyRuleMatch).rule)}" (use phrase|path|legacy|raw-spelling)`,
      );
  }
}

/** Options shared by {@link resolvePqcKey} and {@link resolvePqcKeyOffline}. */
export interface ResolvePqcKeyOfflineOptions {
  /**
   * The account index `i` of the address, 0 by default. It is not searched:
   * pass the index of the address. The path rule is tried only when the address
   * is the m/44'/118'/0'/0/i address (Cosmos or eth-style form) at this index;
   * when nothing matches and the address is not derived from the phrase at this
   * index, the resolvers throw {@link PqcAccountIndexMismatchError}.
   */
  accountIndex?: number;
  /** Optional cache of the matched rule and generation per address. */
  cache?: PqcKeyRuleCache;
}

/** Options for {@link resolvePqcKey}. */
export interface ResolvePqcKeyOptions extends ResolvePqcKeyOfflineOptions {
  /** The network's REST (LCD) base URL. */
  rest: string;
  /** Injectable `fetch`. Defaults to `globalThis.fetch`. */
  fetch?: FetchLike;
}

function sameKey(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

/**
 * Find which rule and generation produced `registeredPublicKey`, without the
 * network. Search order: the cached match (if any), then rule 1 generation 0,
 * rule 1 generations 1..32, rule 2 generations 0..32, the legacy key, the
 * raw-spelling keys (rule 1 generations 0..32 over the phrase exactly as
 * stored). Rule 2 is tried only when `address` is the m/44'/118'/0'/0/i
 * address, in Cosmos or eth-style form, for the account index `i` given; the
 * raw-spelling keys only when the phrase as given is not already in canonical
 * form. A cached entry whose key is not `registeredPublicKey` is dropped before
 * the search; the match found is stored.
 *
 * @throws {@link PqcAccountIndexMismatchError} when nothing matches and the
 *   address is not derived from the phrase at the account index given;
 *   {@link PqcKeyNotFoundError} (`"no-match"`) when nothing else matches;
 *   "invalid mnemonic" for a phrase that is not valid BIP-39 in canonical form;
 *   an error for an invalid address or account index.
 */
export function resolvePqcKeyOffline(
  address: string,
  phrase: string,
  registeredPublicKey: Uint8Array,
  opts: ResolvePqcKeyOfflineOptions = {},
): ResolvedPqcKey {
  const account = canonicalAccount(address);
  const canonical = canonicalMnemonic(phrase);
  const accountIndex = checkAccountIndex(opts.accountIndex ?? 0);
  const cache = opts.cache;
  const rawDiffers = phrase !== canonical;

  let hd: PhraseAddresses | undefined;
  const addresses = () => (hd ??= phraseAddresses(canonical, accountIndex));
  const pathApplies = () => addresses().path.includes(account);
  const candidate = (m: PqcKeyRuleMatch): PqcKeypair | undefined => {
    if (m.rule === "path") {
      if (!pathApplies()) return undefined;
      return derivePqcPathRuleFromNodeKey(account, addresses().nodeKey, m.generation);
    }
    if (m.rule === "raw-spelling" && !rawDiffers) return undefined;
    return derivePqcKeyByRule(account, phrase, m, { accountIndex });
  };
  const found = (m: PqcKeyRuleMatch, keypair: PqcKeypair): ResolvedPqcKey => {
    cache?.set(account, { rule: m.rule, generation: m.generation });
    return { rule: m.rule, generation: m.generation, keypair };
  };

  const cached = cache?.get(account);
  if (cached) {
    let kp: PqcKeypair | undefined;
    try {
      kp = candidate(cached);
    } catch {
      kp = undefined; // a malformed cache entry is dropped below
    }
    if (kp && sameKey(kp.publicKey, registeredPublicKey)) return found(cached, kp);
    // The registered key is not the cached one: drop the entry, then search.
    cache?.delete(account);
  }

  for (const m of pqcKeySearchOrder()) {
    const kp = candidate(m);
    if (kp && sameKey(kp.publicKey, registeredPublicKey)) return found(m, kp);
  }
  if (!pathApplies() && addresses().ethNative !== account) {
    throw new PqcAccountIndexMismatchError(account, accountIndex);
  }
  throw new PqcKeyNotFoundError(account, "no-match");
}

interface PhraseAddresses {
  /** The m/44'/118'/0'/0/i address in Cosmos and eth-style form (the path rule's addresses). */
  path: [string, string];
  /** The eth-native m/44'/60'/0'/0/i address. */
  ethNative: string;
  /** The path rule's node key, m/44'/118'/0'/20561'/i'. */
  nodeKey: Uint8Array;
}

/** The addresses of a canonical phrase at account index `i` (empty passphrase), and the path rule's node key. */
function phraseAddresses(canonical: string, accountIndex: number): PhraseAddresses {
  const root = HDKey.fromMasterSeed(mnemonicToSeedSync(canonical));
  const ethAddress = (pub: Uint8Array) =>
    bytesToBech32(keccak_256(secp256k1.ProjectivePoint.fromHex(pub).toRawBytes(false).slice(1)).slice(-20), "qor");
  const pub118 = root.derive(`m/44'/118'/0'/0/${accountIndex}`).publicKey;
  const pub60 = root.derive(`m/44'/60'/0'/0/${accountIndex}`).publicKey;
  const node = root.derive(pqcPathRuleHdPath(accountIndex)).privateKey;
  if (!pub118 || !pub60 || !node) throw new Error("failed to derive the account keys");
  return {
    path: [bytesToBech32(ripemd160(sha256(pub118)), "qor"), ethAddress(pub118)],
    ethNative: ethAddress(pub60),
    nodeKey: node,
  };
}

/**
 * The official search order: rule 1 generation 0, rule 1 generations 1..32,
 * rule 2 generations 0..32, the legacy key, the raw-spelling keys, generations
 * 0..32 (100 candidates). The resolvers skip the rule 2 entries when the address
 * is not the m/44'/118'/0'/0/i address, and the raw-spelling entries when the
 * phrase is already in canonical form.
 */
export function pqcKeySearchOrder(): PqcKeyRuleMatch[] {
  const order: PqcKeyRuleMatch[] = [];
  for (let n = 0; n <= PQC_MAX_GENERATION; n++) order.push({ rule: "phrase", generation: n });
  for (let n = 0; n <= PQC_MAX_GENERATION; n++) order.push({ rule: "path", generation: n });
  order.push({ rule: "legacy", generation: 0 });
  for (let n = 0; n <= PQC_MAX_GENERATION; n++) order.push({ rule: "raw-spelling", generation: n });
  return order;
}

/**
 * The rule and generation the next rotation moves to. Rotation continues within
 * the rule of the current key: phrase `n` to phrase `n + 1`, path `n` to path
 * `n + 1`. A legacy or raw-spelling key (neither is ever created) rotates to the
 * canonical rule 1 key of the same generation: legacy to phrase 0, raw-spelling
 * `n` to phrase `n`.
 *
 * @throws {@link PqcGenerationExhaustedError} for a phrase or path key at
 *   generation 32, the last one: move the funds to a new account.
 */
export function nextPqcKeyRotation(current: PqcKeyRuleMatch): PqcKeyRuleMatch {
  switch (current.rule) {
    case "legacy":
      return { rule: "phrase", generation: 0 };
    case "raw-spelling":
      return { rule: "phrase", generation: checkGeneration(current.generation) };
    case "phrase":
    case "path":
      checkGeneration(current.generation);
      if (current.generation >= PQC_MAX_GENERATION) {
        throw new PqcGenerationExhaustedError(current.rule, current.generation);
      }
      return { rule: current.rule, generation: current.generation + 1 };
    default:
      throw new Error(`unknown PQC key rule "${String((current as PqcKeyRuleMatch).rule)}"`);
  }
}

/**
 * The keypair of the next rotation of the key `current` ({@link nextPqcKeyRotation}),
 * with its rule and generation.
 *
 * @throws {@link PqcGenerationExhaustedError} past generation 32.
 */
export function derivePqcNextRotation(
  account: string,
  mnemonic: string,
  current: PqcKeyRuleMatch,
  opts: { accountIndex?: number } = {},
): ResolvedPqcKey {
  const next = nextPqcKeyRotation(current);
  return { ...next, keypair: derivePqcKeyByRule(account, mnemonic, next, opts) };
}

/**
 * Read the key registered for `address` (`GET {rest}/qorechain/pqc/v1/account/{address}`)
 * and find which rule and generation of `phrase` produced it
 * ({@link resolvePqcKeyOffline}).
 *
 * The REST answer is `{ found: false }` for an account without a key, which
 * throws {@link PqcKeyNotFoundError} (`"not-registered"`). Anything else that is
 * not readable (an HTTP error, no `found`, no key) is retried once, then thrown:
 * it is never read as "not registered".
 *
 * @throws {@link PqcKeyNotFoundError} when nothing matches or no key is registered.
 */
export async function resolvePqcKey(
  address: string,
  phrase: string,
  opts: ResolvePqcKeyOptions,
): Promise<ResolvedPqcKey> {
  const account = canonicalAccount(address);
  canonicalMnemonic(phrase);
  const registered = await fetchRegisteredPqcPublicKey(opts.rest, account, opts.fetch);
  if (!registered) {
    opts.cache?.delete(account);
    throw new PqcKeyNotFoundError(account, "not-registered");
  }
  return resolvePqcKeyOffline(account, phrase, registered, opts);
}

/**
 * The ML-DSA public key registered for `address`, or `null` when the account has
 * none (`{ found: false }`). Unreadable answers are retried once, then thrown.
 */
export async function fetchRegisteredPqcPublicKey(
  rest: string,
  address: string,
  fetchImpl?: FetchLike,
): Promise<Uint8Array | null> {
  const base = rest.replace(/\/+$/, "");
  const account = canonicalAccount(address);
  const f = fetchImpl ?? (globalThis.fetch as FetchLike);
  const url = `${base}/qorechain/pqc/v1/account/${encodeURIComponent(account)}`;
  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const res = await f(url);
      if (!res.ok) throw new Error(`HTTP ${res.status} from ${url}`);
      const body = (await res.json()) as Record<string, unknown> | null;
      if (body == null || typeof body.found !== "boolean") throw new Error(`no "found" field in the answer from ${url}`);
      if (!body.found) return null;
      const acct = (body.account ?? {}) as Record<string, unknown>;
      const pk = acct.public_key ?? acct.publicKey;
      if (typeof pk !== "string" || pk === "") throw new Error(`the answer from ${url} carries no public key`);
      return base64ToBytes(pk);
    } catch (e) {
      lastError = e;
    }
  }
  throw new Error(
    `cannot read the registered PQC key of ${account}: ${lastError instanceof Error ? lastError.message : String(lastError)}`,
  );
}

function base64ToBytes(s: string): Uint8Array {
  const bin = atob(s.replace(/-/g, "+").replace(/_/g, "/"));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}
