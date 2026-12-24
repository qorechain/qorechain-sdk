/**
 * Transaction tracking, broadcast-and-wait, and a transient-error retry helper.
 *
 * After a `sync`/`async` broadcast you hold only a tx hash; the tx is in the
 * mempool but not yet in a block. {@link waitForTx} polls the REST tx endpoint
 * until the tx is included (or a timeout elapses), decoding the result and
 * throwing a typed {@link QoreTxError} if it landed with a non-zero code.
 *
 * {@link broadcastAndWait} chains a `sync` broadcast with {@link waitForTx}.
 * {@link withRetry} retries a function with exponential backoff - useful for
 * wrapping flaky read RPC calls.
 */

import { sha256 } from "@noble/hashes/sha256";

import { QoreHttpError, joinUrl, type FetchLike } from "./query/http";
import { QoreTxError, txErrorFrom } from "./errors";
import { getTx, type GetTxResponse } from "./search";
import type { RestClient } from "./query/rest";

/**
 * The transaction hash the network gives `txBytes` (the encoded `TxRaw`):
 * upper-case hex SHA-256. Known before the broadcast, so a broadcast whose
 * answer is lost can still be looked up.
 */
export function txHashOf(txBytes: Uint8Array): string {
  let s = "";
  for (const b of sha256(txBytes)) s += b.toString(16).padStart(2, "0");
  return s.toUpperCase();
}

const TRANSIENT_CODES = new Set([
  "ECONNREFUSED",
  "ECONNRESET",
  "ECONNABORTED",
  "ETIMEDOUT",
  "EAI_AGAIN",
  "ENOTFOUND",
  "EPIPE",
  "EHOSTUNREACH",
  "ENETUNREACH",
  "UND_ERR_SOCKET",
  "UND_ERR_CONNECT_TIMEOUT",
  "UND_ERR_HEADERS_TIMEOUT",
  "UND_ERR_BODY_TIMEOUT",
]);

const TRANSIENT_TEXT =
  /fetch failed|socket hang up|network ?error|timed out|status code (5\d\d|408|429)|bad gateway|service unavailable|gateway time-?out|ECONN(REFUSED|RESET|ABORTED)|ETIMEDOUT|EAI_AGAIN/i;

/**
 * Whether an error says nothing about a transaction's fate: a connection
 * error, a timeout, an HTTP 5xx, 408 or 429. During a network upgrade the
 * nodes pause and answer like this for a while. A CheckTx refusal (an error
 * with a numeric `code`) and any other 4xx are final.
 */
export function isTransientNetworkError(err: unknown): boolean {
  const seen = new Set<unknown>();
  let e: unknown = err;
  while (e && typeof e === "object" && !seen.has(e)) {
    seen.add(e);
    if (e instanceof QoreHttpError) {
      return e.status >= 500 || e.status === 408 || e.status === 429;
    }
    const o = e as { code?: unknown; name?: unknown; message?: unknown; cause?: unknown };
    if (typeof o.code === "number") return false;
    if (typeof o.code === "string" && TRANSIENT_CODES.has(o.code)) return true;
    if (o.name === "AbortError" || o.name === "TimeoutError") return true;
    if (typeof o.message === "string" && TRANSIENT_TEXT.test(o.message)) return true;
    e = o.cause;
  }
  return false;
}

/**
 * A transaction was not seen in a block before the deadline. It may still be
 * in a block or in a mempool: look it up later by {@link txHash} and do not
 * send it again until the lookup says it is unknown well after its timeout.
 */
export class TxInclusionTimeoutError extends Error {
  /** A short stable identifier. */
  readonly kind = "tx_inclusion_timeout";
  constructor(
    /** The transaction hash to look up. */
    readonly txHash: string,
    /** How long it waited, in ms. */
    readonly timeoutMs: number,
    /** `true` when the broadcast itself got no answer (the node may never have received it). */
    readonly broadcastUnconfirmed = false,
    /** The last error seen while waiting, when there was one. */
    readonly lastError?: unknown,
  ) {
    super(
      `timed out after ${timeoutMs}ms waiting for tx ${txHash} to be included` +
        (broadcastUnconfirmed ? " (the broadcast got no answer, so the network may or may not have it)" : "") +
        `; it may still be included: look it up by hash later and do not send it again`,
    );
    this.name = "TxInclusionTimeoutError";
    Object.setPrototypeOf(this, TxInclusionTimeoutError.prototype);
  }
}

/** A function that fetches a tx by hash; defaults to {@link getTx} over REST. */
export type GetTxFn = (hash: string) => Promise<GetTxResponse>;

/** Options for {@link waitForTx}. */
export interface WaitForTxOptions {
  /** Total time to wait before giving up, in ms. Defaults to 60000. */
  timeoutMs?: number;
  /** Delay between polls, in ms. Defaults to 2000. */
  pollIntervalMs?: number;
}

/** Options for {@link broadcastAndWait}. */
export interface BroadcastAndWaitOptions extends WaitForTxOptions {
  /**
   * The transaction's hash ({@link txHashOf} of its bytes). When the
   * broadcast fails with a connection error, a 5xx or a timeout, the
   * transaction may have reached the network: with the hash the wait goes on
   * by hash instead of failing (it is never sent again).
   */
  txHash?: string;
}

/** The decoded result of an included transaction. */
export interface IncludedTx {
  /** The transaction hash. */
  txHash: string;
  /** Block height the tx was included in. */
  height: number;
  /** ABCI result code (`0` = success). */
  code: number;
  /**
   * Gas used, when reported.
   *
   * A plain number, not a bigint: gas is bounded by the chain's max gas,
   * far below `Number.MAX_SAFE_INTEGER`, so the result stays
   * JSON-serializable (`JSON.stringify` throws on bigint).
   */
  gasUsed?: number;
  /** Gas wanted, when reported. A plain number, for the same reason as `gasUsed`. */
  gasWanted?: number;
  /** Raw ABCI log. */
  rawLog?: string;
  /** The full REST response, for callers that need more. */
  raw: GetTxResponse;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** A REST "tx not found yet" error (404 / NotFound code) is expected while polling. */
function isNotFound(err: unknown): boolean {
  if (err instanceof QoreHttpError) {
    if (err.status === 404) return true;
    // gRPC-gateway returns 400/500 with a NotFound code in the body for an
    // unknown hash on some node versions.
    if (err.body && /not\s*found|tx not found|code\s*=\s*5/i.test(err.body)) {
      return true;
    }
  }
  return false;
}

/**
 * Read an ABCI result `code` from a JSON tx response.
 *
 * An absent code is `0` (proto3 JSON leaves a zero field out). A non-negative
 * safe integer, or a string of decimal digits within the safe range, is that
 * number. Anything else returns `undefined`: the answer cannot be read as a
 * success.
 */
export function parseTxCode(raw: unknown): number | undefined {
  if (raw === undefined || raw === null) return 0;
  if (typeof raw === "number") {
    return Number.isSafeInteger(raw) && raw >= 0 ? raw : undefined;
  }
  if (typeof raw === "string" && /^[0-9]+$/.test(raw)) {
    const n = Number(raw);
    return Number.isSafeInteger(n) ? n : undefined;
  }
  return undefined;
}

/**
 * Map a REST tx response into the decoded {@link IncludedTx}.
 *
 * An answer without a `tx_response` object, or whose `tx_response` has no
 * `txhash` or names a different transaction, is not an inclusion and returns
 * `undefined` (still pending). A `code` that cannot be read as an integer
 * throws a {@link QoreTxError} with code `-1`.
 */
function toIncludedTx(hash: string, res: GetTxResponse | undefined): IncludedTx | undefined {
  const r: unknown = res?.tx_response;
  if (typeof r !== "object" || r === null || Array.isArray(r)) return undefined;
  const tr = r as NonNullable<GetTxResponse["tx_response"]>;
  if (typeof tr.txhash !== "string" || tr.txhash === "") return undefined;
  if (tr.txhash.toUpperCase() !== hash.toUpperCase()) return undefined;
  const rawLog = typeof tr.raw_log === "string" ? tr.raw_log : undefined;
  const code = parseTxCode(tr.code as unknown);
  if (code === undefined) {
    throw new QoreTxError(
      {
        code: -1,
        codespace: typeof tr.codespace === "string" && tr.codespace ? tr.codespace : "sdk",
        kind: "unreadable_code",
        message: `the transaction result has a code that is not an integer: ${String(
          JSON.stringify(tr.code as unknown),
        )}${rawLog ? ` (${rawLog})` : ""}`,
        rawLog,
      },
      tr.txhash,
    );
  }
  return {
    txHash: tr.txhash,
    height: tr.height ? Number(tr.height) : 0,
    code,
    gasUsed: tr.gas_used ? Number(tr.gas_used) : undefined,
    gasWanted: tr.gas_wanted ? Number(tr.gas_wanted) : undefined,
    rawLog,
    raw: res as GetTxResponse,
  };
}

/**
 * Poll for a transaction until it is included in a block or the timeout elapses.
 *
 * @param fetcher - A {@link RestClient} (uses {@link getTx}) or a custom
 *   {@link GetTxFn}.
 * @param txHash - The transaction hash to wait for.
 * @param opts - Timeout and poll interval.
 * A lookup that fails with a connection error, a timeout, an HTTP 5xx, 408 or
 * 429 (a node pausing, as during a network upgrade) says nothing about the
 * transaction, so the polling goes on until the deadline.
 *
 * @returns The decoded {@link IncludedTx} once found.
 * @throws A {@link QoreTxError} if the tx is included with a non-zero code, a
 *   {@link TxInclusionTimeoutError} (with the hash) if it is not seen within
 *   `timeoutMs`, or a lookup error that is final (another 4xx).
 */
export async function waitForTx(
  fetcher: RestClient | GetTxFn,
  txHash: string,
  opts: WaitForTxOptions = {},
): Promise<IncludedTx> {
  return waitForTxInternal(fetcher, txHash, opts, false);
}

async function waitForTxInternal(
  fetcher: RestClient | GetTxFn,
  txHash: string,
  opts: WaitForTxOptions,
  broadcastUnconfirmed: boolean,
): Promise<IncludedTx> {
  const timeoutMs = opts.timeoutMs ?? 60_000;
  const pollIntervalMs = opts.pollIntervalMs ?? 2_000;
  const get: GetTxFn =
    typeof fetcher === "function" ? fetcher : (h) => getTx(fetcher, h);

  const deadline = Date.now() + timeoutMs;
  let lastError: unknown;
  for (;;) {
    let res: GetTxResponse | undefined;
    try {
      res = await get(txHash);
    } catch (err) {
      if (!isNotFound(err) && !isTransientNetworkError(err)) throw err;
      lastError = err;
    }

    const included = toIncludedTx(txHash, res);
    if (included) {
      if (included.code !== 0) {
        throw txErrorFrom({
          code: included.code,
          codespace: res?.tx_response?.codespace,
          rawLog: included.rawLog,
          txHash: included.txHash,
        });
      }
      return included;
    }

    if (Date.now() + pollIntervalMs > deadline) {
      throw new TxInclusionTimeoutError(txHash, timeoutMs, broadcastUnconfirmed, lastError);
    }
    await sleep(pollIntervalMs);
  }
}

/** A broadcaster returning a tx hash (e.g. `TxClient.signAndBroadcast` in sync mode). */
export type SyncBroadcaster = () => Promise<{ transactionHash: string }>;

/**
 * Broadcast (sync) once and then wait for inclusion. The transaction is never
 * sent twice: with `opts.txHash`, a broadcast that fails with a connection
 * error, a 5xx or a timeout goes on to wait by that hash.
 *
 * @param broadcast - A function that submits the tx and resolves to its hash.
 * @param fetcher - A {@link RestClient} or {@link GetTxFn} used to poll.
 * @param opts - {@link BroadcastAndWaitOptions}.
 */
export async function broadcastAndWait(
  broadcast: SyncBroadcaster,
  fetcher: RestClient | GetTxFn,
  opts: BroadcastAndWaitOptions = {},
): Promise<IncludedTx> {
  let transactionHash: string;
  try {
    ({ transactionHash } = await broadcast());
  } catch (err) {
    if (!opts.txHash || !isTransientNetworkError(err)) throw err;
    return waitForTxInternal(fetcher, opts.txHash, opts, true);
  }
  return waitForTx(fetcher, transactionHash, opts);
}

/** Options for {@link broadcastTxBytesAndWait}. */
export interface BroadcastTxBytesOptions extends WaitForTxOptions {
  /** Injectable `fetch`. Defaults to `globalThis.fetch`. */
  fetch?: FetchLike;
  /** Timeout of the broadcast request itself, in ms. Defaults to 30000. */
  requestTimeoutMs?: number;
}

function toBase64(bytes: Uint8Array): string {
  let bin = "";
  for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(bin);
}

/**
 * Broadcast signed transaction bytes once over REST
 * (`POST /cosmos/tx/v1beta1/txs`, sync mode) and wait for the block, riding
 * through a node pause such as a network upgrade:
 *
 *  - the hash is computed locally first ({@link txHashOf});
 *  - the request is sent once and never repeated;
 *  - a lost answer (connection error, timeout, 5xx), or the node saying the tx
 *    is already in its mempool (code 19), goes on to wait by hash;
 *  - lookups that fail the same way are retried until the deadline;
 *  - a CheckTx refusal throws the decoded {@link QoreTxError} at once.
 *
 * @throws {@link TxInclusionTimeoutError} with the hash when the deadline passes.
 */
export async function broadcastTxBytesAndWait(
  rest: string,
  txBytes: Uint8Array,
  opts: BroadcastTxBytesOptions = {},
): Promise<IncludedTx> {
  const txHash = txHashOf(txBytes);
  const f = opts.fetch ?? (globalThis.fetch as FetchLike);
  const fetcher: GetTxFn = async (h) => {
    const res = await f(joinUrl(rest, `/cosmos/tx/v1beta1/txs/${h}`));
    if (!res.ok) {
      let body: string | undefined;
      try {
        body = await res.text();
      } catch {
        body = undefined;
      }
      throw new QoreHttpError(res.status, `/cosmos/tx/v1beta1/txs/${h}`, body);
    }
    return (await res.json()) as GetTxResponse;
  };

  const requestTimeoutMs = opts.requestTimeoutMs ?? 30_000;
  let unconfirmed = false;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), requestTimeoutMs);
  try {
    const res = await f(joinUrl(rest, "/cosmos/tx/v1beta1/txs"), {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ tx_bytes: toBase64(txBytes), mode: "BROADCAST_MODE_SYNC" }),
      signal: controller.signal,
    });
    if (!res.ok) {
      let body: string | undefined;
      try {
        body = await res.text();
      } catch {
        body = undefined;
      }
      throw new QoreHttpError(res.status, "/cosmos/tx/v1beta1/txs", body);
    }
    const answer = (await res.json()) as { tx_response?: { code?: unknown; codespace?: string; raw_log?: string } };
    const tr = answer?.tx_response;
    const code = parseTxCode(tr?.code);
    if (code !== undefined && code !== 0 && !(code === 19 && (tr?.codespace ?? "sdk") === "sdk")) {
      throw txErrorFrom({ code, codespace: tr?.codespace, rawLog: tr?.raw_log, txHash });
    }
  } catch (err) {
    if (err instanceof QoreTxError || !isTransientNetworkError(err)) throw err;
    unconfirmed = true;
  } finally {
    clearTimeout(timer);
  }
  return waitForTxInternal(fetcher, txHash, opts, unconfirmed);
}

/** A transaction as cosmjs's `StargateClient.getTx` returns it. */
export interface IndexedTxLike {
  height: number;
  hash: string;
  code: number;
  rawLog?: string;
  events?: ReadonlyArray<{ type: string; attributes: ReadonlyArray<{ key: string; value: string }> }>;
  msgResponses?: ReadonlyArray<{ typeUrl: string; value: Uint8Array }>;
  gasUsed?: bigint;
  gasWanted?: bigint;
}

/** The part of a cosmjs `StargateClient` {@link commitTxBytes} uses. */
export interface CommitTransport {
  /** Submit and return after CheckTx (cosmjs `broadcastTxSync`). */
  broadcastTxSync(tx: Uint8Array): Promise<string>;
  /** Look a transaction up by hash; `null` while it is not in a block. */
  getTx(id: string): Promise<IndexedTxLike | null>;
}

/** The delivery result of {@link commitTxBytes}, shaped like cosmjs's `DeliverTxResponse`. */
export interface CommittedTx {
  transactionHash: string;
  code: number;
  height: number;
  rawLog?: string;
  gasUsed?: bigint;
  gasWanted?: bigint;
  events?: IndexedTxLike["events"];
  msgResponses?: IndexedTxLike["msgResponses"];
}

/**
 * The commit broadcast of {@link broadcastTxBytesAndWait} over a cosmjs
 * transport: send once, then wait by the locally computed hash through
 * connection errors, timeouts and 5xx answers. A CheckTx refusal (an error
 * with a numeric code other than 19, "already in the mempool") is rethrown as
 * is. The delivery code is returned, not thrown.
 *
 * @throws {@link TxInclusionTimeoutError} with the hash when the deadline passes.
 */
export async function commitTxBytes(
  transport: CommitTransport,
  txBytes: Uint8Array,
  opts: WaitForTxOptions = {},
): Promise<CommittedTx> {
  const txHash = txHashOf(txBytes);
  const timeoutMs = opts.timeoutMs ?? 60_000;
  const pollIntervalMs = opts.pollIntervalMs ?? 3_000;
  let unconfirmed = false;
  try {
    await transport.broadcastTxSync(txBytes);
  } catch (err) {
    const code = (err as { code?: unknown } | null)?.code;
    const inMempool = code === 19 && ((err as { codespace?: unknown }).codespace ?? "sdk") === "sdk";
    if (!inMempool) {
      if (!isTransientNetworkError(err)) throw err;
      unconfirmed = true;
    }
  }
  const deadline = Date.now() + timeoutMs;
  let lastError: unknown;
  for (;;) {
    try {
      const found = await transport.getTx(txHash);
      if (found) {
        return {
          transactionHash: txHash,
          code: found.code,
          height: found.height,
          rawLog: found.rawLog,
          gasUsed: found.gasUsed,
          gasWanted: found.gasWanted,
          events: found.events,
          msgResponses: found.msgResponses,
        };
      }
    } catch (err) {
      if (!isTransientNetworkError(err)) throw err;
      lastError = err;
    }
    if (Date.now() + pollIntervalMs > deadline) {
      throw new TxInclusionTimeoutError(txHash, timeoutMs, unconfirmed, lastError);
    }
    await sleep(pollIntervalMs);
  }
}

/** Options for {@link withRetry}. */
export interface RetryOptions {
  /** Number of retries after the first attempt. Defaults to 3. */
  retries?: number;
  /** Initial backoff in ms (doubled each retry). Defaults to 250. */
  backoff?: number;
  /** Maximum backoff in ms. Defaults to 5000. */
  maxBackoff?: number;
  /** Predicate deciding whether an error is retryable. Defaults to retry all. */
  shouldRetry?: (err: unknown, attempt: number) => boolean;
}

/**
 * Run `fn`, retrying on failure with exponential backoff.
 *
 * @param fn - The operation to run (receives the 0-based attempt number).
 * @param opts - Retry count, backoff, and an optional retry predicate.
 * @returns The first successful result.
 * @throws The last error if all attempts fail or `shouldRetry` returns false.
 */
export async function withRetry<T>(
  fn: (attempt: number) => Promise<T>,
  opts: RetryOptions = {},
): Promise<T> {
  const retries = opts.retries ?? 3;
  const baseBackoff = opts.backoff ?? 250;
  const maxBackoff = opts.maxBackoff ?? 5_000;
  const shouldRetry = opts.shouldRetry ?? (() => true);

  let lastError: unknown;
  for (let attempt = 0; attempt <= retries; attempt++) {
    try {
      return await fn(attempt);
    } catch (err) {
      lastError = err;
      if (attempt === retries || !shouldRetry(err, attempt)) throw err;
      const delay = Math.min(baseBackoff * 2 ** attempt, maxBackoff);
      if (delay > 0) await sleep(delay);
    }
  }
  throw lastError;
}
