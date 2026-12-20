import { describe, it, expect, vi } from "vitest";

import {
  searchTxs,
  searchTxsByHeightRange,
  heightRangeQuery,
  iterateTxsByHeightWindows,
  SearchTooManyMatchesError,
  isSearchTooManyMatches,
  MAX_SEARCH_MATCHES,
} from "../../src/search";
import { QoreHttpError } from "../../src/query/http";
import type { RestClient } from "../../src/query/rest";

// The node's answer past [rpc] max_search_matches (engine text, passed on by
// the REST gateway as a gRPC error body).
const TOO_MANY =
  '{"code":2,"message":"the query matches too many results: more than 100000 transactions; narrow it (for example with a height range)","details":[]}';

function tooMany(): QoreHttpError {
  return new QoreHttpError(500, "https://lcd/cosmos/tx/v1beta1/txs", TOO_MANY);
}

describe("height range search (chain v3.3.0)", () => {
  it("builds the height range predicates", () => {
    expect(heightRangeQuery("message.sender='qor1a'", 10, 20)).toBe(
      "message.sender='qor1a' AND tx.height>=10 AND tx.height<=20",
    );
    expect(heightRangeQuery({ "message.sender": "qor1a" }, 5n, 5n)).toBe(
      "message.sender='qor1a' AND tx.height>=5 AND tx.height<=5",
    );
    expect(heightRangeQuery("", 1, 2)).toBe("tx.height>=1 AND tx.height<=2");
    expect(() => heightRangeQuery("a='b'", 20, 10)).toThrow(/fromHeight/);
    expect(() => heightRangeQuery("a='b'", 0, 10)).toThrow(/positive/);
    expect(() => heightRangeQuery("a='b'", 1.5, 10)).toThrow(/positive/);
    expect(MAX_SEARCH_MATCHES).toBe(100_000);
  });

  it("searchTxsByHeightRange sends the ranged query", async () => {
    const get = vi.fn(async () => ({ tx_responses: [] }));
    await searchTxsByHeightRange({ get } as unknown as RestClient, { "message.sender": "qor1a" }, {
      fromHeight: 100,
      toHeight: 200,
      limit: 50,
      page: 2,
    });
    expect(get).toHaveBeenCalledWith("/cosmos/tx/v1beta1/txs", {
      query: "message.sender='qor1a' AND tx.height>=100 AND tx.height<=200",
      limit: 50,
      order_by: "ORDER_BY_ASC",
      page: 2,
    });
  });

  it("maps the node's too-many-matches answer to a typed error", async () => {
    const get = vi.fn(async () => {
      throw tooMany();
    });
    const err = await searchTxs({ get } as unknown as RestClient, "message.sender='qor1a'").catch((e: unknown) => e);
    expect(err).toBeInstanceOf(SearchTooManyMatchesError);
    expect((err as SearchTooManyMatchesError).kind).toBe("search_too_many_matches");
    expect((err as Error).message).toMatch(/height range/);
    expect((err as SearchTooManyMatchesError).query).toBe("message.sender='qor1a'");
    expect(isSearchTooManyMatches(err)).toBe(true);
    expect(isSearchTooManyMatches(tooMany())).toBe(true);
    expect(isSearchTooManyMatches(new Error("the query matches too many results: more than 10 blocks"))).toBe(true);
    expect(isSearchTooManyMatches(new QoreHttpError(500, "u", "boom"))).toBe(false);
  });

  it("other errors pass through", async () => {
    const boom = new QoreHttpError(400, "u", "bad query");
    const get = vi.fn(async () => {
      throw boom;
    });
    await expect(searchTxs({ get } as unknown as RestClient, "x='y'")).rejects.toBe(boom);
  });

  it("walks a height span in windows and pages, in order", async () => {
    // Txs at heights 1..25, one per height; pages of 4.
    const get = vi.fn(async (_path: string, params: Record<string, unknown>) => {
      const m = /tx\.height>=(\d+) AND tx\.height<=(\d+)/.exec(String(params.query))!;
      const lo = Number(m[1]);
      const hi = Number(m[2]);
      const all = [];
      for (let h = lo; h <= Math.min(hi, 25); h++) all.push({ txhash: `H${h}`, height: String(h) });
      const page = Number(params.page ?? 1);
      const limit = Number(params.limit);
      return { tx_responses: all.slice((page - 1) * limit, page * limit), total: String(all.length) };
    });
    const seen: string[] = [];
    for await (const tx of iterateTxsByHeightWindows({ get } as unknown as RestClient, "message.action='send'", {
      fromHeight: 1,
      toHeight: 30,
      windowBlocks: 10,
      limit: 4,
    })) {
      seen.push(tx.txhash);
    }
    expect(seen).toEqual(Array.from({ length: 25 }, (_, i) => `H${i + 1}`));
    const queries = get.mock.calls.map((c) => String((c[1] as Record<string, unknown>).query));
    expect(queries[0]).toBe("message.action='send' AND tx.height>=1 AND tx.height<=10");
    expect(queries.some((q) => q.endsWith("tx.height>=21 AND tx.height<=30"))).toBe(true);
  });

  it("halves a window the node refuses, down to one block", async () => {
    const get = vi.fn(async (_path: string, params: Record<string, unknown>) => {
      const m = /tx\.height>=(\d+) AND tx\.height<=(\d+)/.exec(String(params.query))!;
      const lo = Number(m[1]);
      const hi = Number(m[2]);
      if (hi - lo + 1 > 3) throw tooMany();
      return { tx_responses: [{ txhash: `R${lo}-${hi}`, height: String(lo) }], total: "1" };
    });
    const seen: string[] = [];
    for await (const tx of iterateTxsByHeightWindows({ get } as unknown as RestClient, "a='b'", {
      fromHeight: 1,
      toHeight: 8,
      windowBlocks: 8,
    })) {
      seen.push(tx.txhash);
    }
    // 8 -> 4 -> 2 blocks per window, then kept at 2.
    expect(seen).toEqual(["R1-2", "R3-4", "R5-6", "R7-8"]);
  });

  it("gives up with the typed error when one block still matches too many", async () => {
    const get = vi.fn(async () => {
      throw tooMany();
    });
    const it = iterateTxsByHeightWindows({ get } as unknown as RestClient, "a='b'", { fromHeight: 7, toHeight: 9 });
    await expect(it.next()).rejects.toBeInstanceOf(SearchTooManyMatchesError);
  });
});
