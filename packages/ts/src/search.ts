/**
 * Block and transaction lookup/search over the Native REST (LCD) endpoints.
 *
 * Wraps the standard `/cosmos/tx/v1beta1` and `/cosmos/base/tendermint/v1beta1`
 * routes: fetch a single transaction by hash, fetch a block by height (or the
 * latest), and search transactions by an events query. A small query builder
 * turns an attribute map (e.g. `{ "message.sender": addr }`) into the
 * `query=...` parameter the REST API expects (Cosmos SDK v0.53: predicates
 * joined with ` AND `; the old `events` parameter is no longer read).
 *
 * Responses are typed loosely (the gateway JSON is large and version-sensitive)
 * via a caller-supplied generic; the shapes here cover the common fields.
 */

import type { RestClient } from "./query/rest";
import type { QueryValue } from "./query/http";

/**
 * The most transactions or blocks a node's `tx_search` / `block_search`
 * matches before it refuses the query (chain v3.3.0 default of the node's
 * `[rpc] max_search_matches`). Query by height range to stay below it.
 */
export const MAX_SEARCH_MATCHES = 100_000;

const TOO_MANY_TEXT = "matches too many results";

/**
 * The node refused a search whose query matches more transactions or blocks
 * than it serves ({@link MAX_SEARCH_MATCHES} by default, chain v3.3.0).
 * Narrow the query with a height range: {@link searchTxsByHeightRange}, or
 * walk a long history with {@link iterateTxsByHeightWindows}.
 */
export class SearchTooManyMatchesError extends Error {
  /** A short stable identifier. */
  readonly kind = "search_too_many_matches";
  constructor(
    /** The query the node refused. */
    readonly query: string,
    /** The node's own answer, when known. */
    readonly cause?: unknown,
  ) {
    super(
      `the node refuses this search: it matches more than the node serves (${MAX_SEARCH_MATCHES.toLocaleString(
        "en-US",
      )} transactions or blocks by default); pass a height range (searchTxsByHeightRange) or walk the history in ` +
        `windows (iterateTxsByHeightWindows). Query: ${query}`,
    );
    this.name = "SearchTooManyMatchesError";
    Object.setPrototypeOf(this, SearchTooManyMatchesError.prototype);
  }
}

/** Whether `err` is the node's "the query matches too many results" refusal. */
export function isSearchTooManyMatches(err: unknown): boolean {
  if (err instanceof SearchTooManyMatchesError) return true;
  const e = err as { body?: unknown; message?: unknown } | null | undefined;
  return [e?.body, e?.message].some((t) => typeof t === "string" && t.includes(TOO_MANY_TEXT));
}

/** A transaction-response envelope from `/cosmos/tx/v1beta1/txs/{hash}`. */
export interface GetTxResponse {
  tx?: unknown;
  tx_response?: {
    txhash: string;
    height: string;
    code: number;
    codespace?: string;
    raw_log?: string;
    gas_used?: string;
    gas_wanted?: string;
    [k: string]: unknown;
  };
}

/** A block-response envelope from the consensus REST block routes. */
export interface GetBlockResponse {
  block_id?: unknown;
  block?: {
    header?: { height?: string; time?: string; chain_id?: string };
    data?: { txs?: string[] };
    [k: string]: unknown;
  };
}

/** A paginated tx-search response from `/cosmos/tx/v1beta1/txs`. */
export interface SearchTxsResponse {
  txs?: unknown[];
  tx_responses?: GetTxResponse["tx_response"][];
  total?: string;
  pagination?: { next_key: string | null; total?: string };
}

/** Ordering for tx search. */
export type TxOrderBy = "asc" | "desc";

/** Options for {@link searchTxs}. */
export interface SearchTxsOptions {
  /** 1-based page number. */
  page?: number;
  /** Page size. */
  limit?: number;
  /** Result ordering by block height. Defaults to the node default. */
  orderBy?: TxOrderBy;
}

/** Attribute filters for {@link buildEventsQuery}, e.g. `{ "message.sender": addr }`. */
export type EventFilters = Record<string, string | number>;

/**
 * Build the `query` value for the REST tx-search endpoint.
 *
 * Each `key=value` pair is rendered as `key='value'` (numbers unquoted) and
 * the predicates are joined with ` AND ` - the format
 * `/cosmos/tx/v1beta1/txs?query=...` expects on Cosmos SDK v0.53.
 *
 * @example buildEventsQuery({ "message.sender": "qor1...", "tx.height": 5 })
 *   // => "message.sender='qor1...' AND tx.height=5"
 */
export function buildEventsQuery(filters: EventFilters): string {
  return Object.entries(filters)
    .map(([key, value]) =>
      typeof value === "number" ? `${key}=${value}` : `${key}='${value}'`,
    )
    .join(" AND ");
}

/** Map a REST `order_by` enum value from the friendly {@link TxOrderBy}. */
function orderByParam(orderBy?: TxOrderBy): QueryValue {
  if (orderBy === "asc") return "ORDER_BY_ASC";
  if (orderBy === "desc") return "ORDER_BY_DESC";
  return undefined;
}

/** Fetch a single transaction by its (hex) hash. */
export function getTx(rest: RestClient, hash: string): Promise<GetTxResponse> {
  return rest.get<GetTxResponse>(
    `/cosmos/tx/v1beta1/txs/${encodeURIComponent(hash)}`,
  );
}

/** Fetch a block by height (`/cosmos/base/tendermint/v1beta1/blocks/{height}`). */
export function getBlock(
  rest: RestClient,
  height: number | string,
): Promise<GetBlockResponse> {
  return rest.get<GetBlockResponse>(
    `/cosmos/base/tendermint/v1beta1/blocks/${encodeURIComponent(String(height))}`,
  );
}

/** Fetch the latest block (`/cosmos/base/tendermint/v1beta1/blocks/latest`). */
export function getLatestBlock(rest: RestClient): Promise<GetBlockResponse> {
  return rest.get<GetBlockResponse>(
    "/cosmos/base/tendermint/v1beta1/blocks/latest",
  );
}

/**
 * Search transactions by an events query.
 *
 * @param rest - A {@link RestClient}.
 * @param query - A tx-search query string (predicates joined with ` AND `,
 *   see {@link buildEventsQuery}) or an attribute-filter object passed through
 *   {@link buildEventsQuery}. Sent as the `query` parameter.
 * @param opts - Page, limit, and ordering. The page size is sent as `limit`;
 *   the tx-search endpoint ignores `pagination.*`.
 * @throws {@link SearchTooManyMatchesError} when the node refuses the query as
 *   matching too many transactions (chain v3.3.0): pass a height range.
 */
export async function searchTxs(
  rest: RestClient,
  query: string | EventFilters,
  opts: SearchTxsOptions = {},
): Promise<SearchTxsResponse> {
  const q = typeof query === "string" ? query : buildEventsQuery(query);
  const params: Record<string, QueryValue> = {
    query: q,
    limit: opts.limit,
    order_by: orderByParam(opts.orderBy),
  };
  if (opts.page !== undefined) {
    params["page"] = opts.page;
  }
  try {
    return await rest.get<SearchTxsResponse>("/cosmos/tx/v1beta1/txs", params);
  } catch (err) {
    if (isSearchTooManyMatches(err)) throw new SearchTooManyMatchesError(q, err);
    throw err;
  }
}

/** A block height: a positive safe integer. */
type Height = number | bigint;

function heightOf(name: string, h: Height): bigint {
  if (typeof h === "number" && !Number.isSafeInteger(h)) throw new Error(`${name} must be a positive integer`);
  const b = BigInt(h);
  if (b < 1n) throw new Error(`${name} must be a positive integer`);
  return b;
}

/**
 * Add `tx.height>=fromHeight AND tx.height<=toHeight` to a tx-search query.
 *
 * @throws when a height is not a positive integer or `fromHeight > toHeight`.
 */
export function heightRangeQuery(query: string | EventFilters, fromHeight: Height, toHeight: Height): string {
  const from = heightOf("fromHeight", fromHeight);
  const to = heightOf("toHeight", toHeight);
  if (from > to) throw new Error(`fromHeight ${from} is above toHeight ${to}`);
  const q = typeof query === "string" ? query.trim() : buildEventsQuery(query);
  const range = `tx.height>=${from} AND tx.height<=${to}`;
  return q === "" ? range : `${q} AND ${range}`;
}

/** Options for {@link searchTxsByHeightRange}. */
export interface SearchTxsByHeightRangeOptions extends SearchTxsOptions {
  /** First height searched (inclusive). */
  fromHeight: Height;
  /** Last height searched (inclusive). */
  toHeight: Height;
}

/**
 * Search transactions by an events query within a height range (chain
 * v3.3.0 nodes refuse a search matching more than {@link MAX_SEARCH_MATCHES}).
 * Ordered by height ascending unless `orderBy` says otherwise.
 *
 * @throws {@link SearchTooManyMatchesError} when the range still matches too
 *   many: narrow it.
 */
export function searchTxsByHeightRange(
  rest: RestClient,
  query: string | EventFilters,
  opts: SearchTxsByHeightRangeOptions,
): Promise<SearchTxsResponse> {
  return searchTxs(rest, heightRangeQuery(query, opts.fromHeight, opts.toHeight), {
    page: opts.page,
    limit: opts.limit,
    orderBy: opts.orderBy ?? "asc",
  });
}

/** Options for {@link iterateTxsByHeightWindows}. */
export interface IterateTxsByHeightWindowsOptions {
  /** First height (inclusive). */
  fromHeight: Height;
  /** Last height (inclusive). */
  toHeight: Height;
  /** Blocks per window. Defaults to 10,000. Halved when the node refuses a window. */
  windowBlocks?: number;
  /** Page size inside a window. Defaults to 100. */
  limit?: number;
}

/**
 * Walk every transaction matching `query` from `fromHeight` to `toHeight`,
 * in ascending height order, one height window at a time and page by page
 * inside each window. A window the node refuses as matching too many is
 * halved (the smaller size is kept for the rest of the walk), down to one
 * block; a single block that still matches too many throws
 * {@link SearchTooManyMatchesError}.
 */
export async function* iterateTxsByHeightWindows(
  rest: RestClient,
  query: string | EventFilters,
  opts: IterateTxsByHeightWindowsOptions,
): AsyncGenerator<NonNullable<NonNullable<SearchTxsResponse["tx_responses"]>[number]>> {
  const from = heightOf("fromHeight", opts.fromHeight);
  const to = heightOf("toHeight", opts.toHeight);
  if (from > to) throw new Error(`fromHeight ${from} is above toHeight ${to}`);
  let window = BigInt(opts.windowBlocks ?? 10_000);
  if (window < 1n) throw new Error("windowBlocks must be at least 1");
  const limit = opts.limit ?? 100;
  if (!Number.isSafeInteger(limit) || limit < 1) throw new Error("limit must be a positive integer");

  let lo = from;
  while (lo <= to) {
    const hi = lo + window - 1n < to ? lo + window - 1n : to;
    const q = heightRangeQuery(query, lo, hi);
    let page = 1;
    let first: SearchTxsResponse;
    try {
      first = await searchTxs(rest, q, { page, limit, orderBy: "asc" });
    } catch (err) {
      if (err instanceof SearchTooManyMatchesError && hi > lo) {
        window = (hi - lo + 1n) / 2n;
        if (window < 1n) window = 1n;
        continue;
      }
      throw err;
    }
    let res = first;
    let seen = 0;
    for (;;) {
      const items = (res.tx_responses ?? []).filter((t): t is NonNullable<typeof t> => !!t);
      for (const t of items) yield t;
      seen += items.length;
      const total = Number(res.total ?? res.pagination?.total ?? NaN);
      if (items.length < limit || (Number.isFinite(total) && seen >= total)) break;
      page += 1;
      res = await searchTxs(rest, q, { page, limit, orderBy: "asc" });
    }
    lo = hi + 1n;
  }
}
