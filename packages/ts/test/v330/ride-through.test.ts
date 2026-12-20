import { createServer, type Server } from "node:http";
import type { AddressInfo } from "node:net";

import { afterEach, describe, it, expect, vi } from "vitest";
import { sha256 } from "@noble/hashes/sha256";

import {
  waitForTx,
  broadcastAndWait,
  broadcastTxBytesAndWait,
  commitTxBytes,
  txHashOf,
  isTransientNetworkError,
  TxInclusionTimeoutError,
} from "../../src/track";
import { QoreHttpError } from "../../src/query/http";
import { QoreTxError } from "../../src/errors";
import { TxClient, type SigningClientLike } from "../../src/tx/builder";

const TX = Uint8Array.from([1, 2, 3, 4, 5]);
const HASH = Buffer.from(sha256(TX)).toString("hex").toUpperCase();

function included(code = 0) {
  return { tx_response: { txhash: HASH, height: "77", code, raw_log: code ? "boom" : "", gas_used: "5", gas_wanted: "9" } };
}

describe("txHashOf", () => {
  it("is the upper-case hex SHA-256 of the tx bytes", () => {
    expect(txHashOf(TX)).toBe(HASH);
    expect(txHashOf(TX)).toMatch(/^[0-9A-F]{64}$/);
  });
});

describe("isTransientNetworkError", () => {
  it("reads 5xx, 408, 429, connection errors and timeouts as unknown", () => {
    expect(isTransientNetworkError(new QoreHttpError(503, "u"))).toBe(true);
    expect(isTransientNetworkError(new QoreHttpError(502, "u"))).toBe(true);
    expect(isTransientNetworkError(new QoreHttpError(429, "u"))).toBe(true);
    expect(isTransientNetworkError(new QoreHttpError(408, "u"))).toBe(true);
    expect(isTransientNetworkError(new TypeError("fetch failed"))).toBe(true);
    expect(isTransientNetworkError(Object.assign(new Error("x"), { code: "ECONNREFUSED" }))).toBe(true);
    expect(isTransientNetworkError(new TypeError("fetch failed", { cause: { code: "ECONNRESET" } }))).toBe(true);
    expect(isTransientNetworkError(Object.assign(new Error("aborted"), { name: "AbortError" }))).toBe(true);
    expect(isTransientNetworkError(new Error("Request failed with status code 502"))).toBe(true);
    expect(isTransientNetworkError(new Error("socket hang up"))).toBe(true);
  });

  it("reads a refusal and a 4xx as final", () => {
    expect(isTransientNetworkError(new QoreHttpError(400, "u"))).toBe(false);
    expect(isTransientNetworkError(new QoreHttpError(404, "u"))).toBe(false);
    // cosmjs BroadcastTxError: a CheckTx answer with a numeric code.
    expect(isTransientNetworkError(Object.assign(new Error("Broadcasting transaction failed with code 5"), { code: 5 }))).toBe(false);
    expect(isTransientNetworkError(new Error("insufficient funds"))).toBe(false);
  });
});

describe("waitForTx rides through a pause", () => {
  it("keeps polling through 5xx and connection errors until the tx shows up", async () => {
    const get = vi
      .fn()
      .mockRejectedValueOnce(new QoreHttpError(503, "u", "upstream down"))
      .mockRejectedValueOnce(new TypeError("fetch failed"))
      .mockRejectedValueOnce(new QoreHttpError(404, "u"))
      .mockResolvedValueOnce(included());
    const res = await waitForTx(get, HASH, { timeoutMs: 5_000, pollIntervalMs: 1 });
    expect(res.height).toBe(77);
    expect(get).toHaveBeenCalledTimes(4);
  });

  it("still throws a final error at once", async () => {
    const get = vi.fn().mockRejectedValue(new QoreHttpError(400, "u", "bad hash"));
    await expect(waitForTx(get, HASH, { timeoutMs: 5_000, pollIntervalMs: 1 })).rejects.toBeInstanceOf(QoreHttpError);
    expect(get).toHaveBeenCalledTimes(1);
  });

  it("times out with a typed error that carries the hash", async () => {
    const get = vi.fn().mockRejectedValue(new QoreHttpError(503, "u"));
    const err = await waitForTx(get, HASH, { timeoutMs: 30, pollIntervalMs: 5 }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(TxInclusionTimeoutError);
    const t = err as TxInclusionTimeoutError;
    expect(t.kind).toBe("tx_inclusion_timeout");
    expect(t.txHash).toBe(HASH);
    expect(t.message).toContain(HASH);
    expect(t.message).toMatch(/timed out/);
    expect(t.message).toMatch(/do not send it again/);
  });

  it("broadcastAndWait polls the given hash when the broadcast answer is lost", async () => {
    const broadcast = vi.fn().mockRejectedValue(new TypeError("fetch failed"));
    const get = vi.fn().mockResolvedValueOnce({}).mockResolvedValueOnce(included());
    const res = await broadcastAndWait(broadcast, get, { txHash: HASH, timeoutMs: 5_000, pollIntervalMs: 1 });
    expect(res.txHash).toBe(HASH);
    expect(broadcast).toHaveBeenCalledTimes(1);
    // Without a hash there is nothing to poll: the error stands.
    await expect(broadcastAndWait(broadcast, get, { pollIntervalMs: 1 })).rejects.toThrow(/fetch failed/);
  });
});

/** A REST node that answers 503 for a while, as during an upgrade pause. */
function pausingNode(opts: { failBroadcast: "503" | "drop" | "ok" | "mempool"; failLookups: number }) {
  const posts: string[] = [];
  let lookups = 0;
  const server: Server = createServer((req, res) => {
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", () => {
      if (req.method === "POST" && req.url === "/cosmos/tx/v1beta1/txs") {
        posts.push(body);
        if (opts.failBroadcast === "drop") return req.socket.destroy();
        if (opts.failBroadcast === "503") {
          res.writeHead(503).end("no blocks");
          return;
        }
        const code = opts.failBroadcast === "mempool" ? 19 : 0;
        res.writeHead(200, { "content-type": "application/json" }).end(
          JSON.stringify({ tx_response: { txhash: HASH, code, codespace: code ? "sdk" : "", raw_log: code ? "tx already in mempool" : "" } }),
        );
        return;
      }
      if (req.method === "GET" && req.url === `/cosmos/tx/v1beta1/txs/${HASH}`) {
        lookups += 1;
        if (lookups <= opts.failLookups) {
          if (lookups % 2) return req.socket.destroy();
          res.writeHead(502).end("bad gateway");
          return;
        }
        res.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify(included()));
        return;
      }
      res.writeHead(404).end();
    });
  });
  return {
    posts,
    lookups: () => lookups,
    start: () =>
      new Promise<string>((resolve) =>
        server.listen(0, "127.0.0.1", () => resolve(`http://127.0.0.1:${(server.address() as AddressInfo).port}`)),
      ),
    stop: () => new Promise<void>((resolve) => server.close(() => resolve())),
  };
}

describe("broadcastTxBytesAndWait against a pausing node", () => {
  let stop: (() => Promise<void>) | undefined;
  afterEach(async () => {
    await stop?.();
    stop = undefined;
  });

  for (const mode of ["ok", "503", "drop", "mempool"] as const) {
    it(`broadcast answer ${mode}: sends once, finds the tx by hash`, async () => {
      const node = pausingNode({ failBroadcast: mode, failLookups: 4 });
      const url = await node.start();
      stop = node.stop;
      const res = await broadcastTxBytesAndWait(url, TX, { timeoutMs: 10_000, pollIntervalMs: 5 });
      expect(res.txHash).toBe(HASH);
      expect(res.height).toBe(77);
      expect(node.posts).toHaveLength(1);
      expect(JSON.parse(node.posts[0])).toEqual({
        tx_bytes: Buffer.from(TX).toString("base64"),
        mode: "BROADCAST_MODE_SYNC",
      });
      expect(node.lookups()).toBe(5);
    });
  }

  it("a CheckTx refusal throws the decoded error and does not poll", async () => {
    const server = createServer((req, res) => {
      req.resume();
      req.on("end", () =>
        res
          .writeHead(200, { "content-type": "application/json" })
          .end(JSON.stringify({ tx_response: { txhash: HASH, code: 5, codespace: "sdk", raw_log: "insufficient funds" } })),
      );
    });
    await new Promise<void>((r) => server.listen(0, "127.0.0.1", () => r()));
    stop = () => new Promise<void>((r) => server.close(() => r()));
    const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    const err = await broadcastTxBytesAndWait(url, TX, { timeoutMs: 1_000, pollIntervalMs: 5 }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(QoreTxError);
    expect((err as QoreTxError).kind).toBe("insufficient_funds");
    expect((err as QoreTxError).txHash).toBe(HASH);
  });

  it("a node that never comes back gives the typed timeout with the hash", async () => {
    const node = pausingNode({ failBroadcast: "drop", failLookups: 1_000_000 });
    const url = await node.start();
    stop = node.stop;
    const err = await broadcastTxBytesAndWait(url, TX, { timeoutMs: 200, pollIntervalMs: 10 }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(TxInclusionTimeoutError);
    expect((err as TxInclusionTimeoutError).txHash).toBe(HASH);
    expect((err as TxInclusionTimeoutError).broadcastUnconfirmed).toBe(true);
    expect(node.posts).toHaveLength(1);
  });
});

describe("commitTxBytes (cosmjs transport)", () => {
  const indexed = { height: 12, hash: HASH, code: 0, rawLog: "", events: [], msgResponses: [], gasUsed: 4n, gasWanted: 8n, txIndex: 0, tx: TX };

  it("sends once and polls getTx through errors", async () => {
    const transport = {
      broadcastTxSync: vi.fn().mockRejectedValue(new Error("Request failed with status code 503")),
      getTx: vi
        .fn()
        .mockRejectedValueOnce(new TypeError("fetch failed"))
        .mockResolvedValueOnce(null)
        .mockResolvedValueOnce(indexed),
    };
    const res = await commitTxBytes(transport, TX, { timeoutMs: 5_000, pollIntervalMs: 1 });
    expect(res).toMatchObject({ transactionHash: HASH, height: 12, code: 0, gasUsed: 4n, gasWanted: 8n });
    expect(transport.broadcastTxSync).toHaveBeenCalledTimes(1);
    expect(transport.getTx).toHaveBeenCalledWith(HASH);
  });

  it("treats 'already in the mempool' (code 19) as sent", async () => {
    const transport = {
      broadcastTxSync: vi.fn().mockRejectedValue(Object.assign(new Error("tx already in mempool"), { code: 19, codespace: "sdk" })),
      getTx: vi.fn().mockResolvedValue(indexed),
    };
    await expect(commitTxBytes(transport, TX, { pollIntervalMs: 1 })).resolves.toMatchObject({ height: 12 });
  });

  it("rethrows a CheckTx refusal without polling", async () => {
    const refusal = Object.assign(new Error("Broadcasting transaction failed with code 5"), { code: 5, codespace: "sdk" });
    const transport = { broadcastTxSync: vi.fn().mockRejectedValue(refusal), getTx: vi.fn() };
    await expect(commitTxBytes(transport, TX, { pollIntervalMs: 1 })).rejects.toBe(refusal);
    expect(transport.getTx).not.toHaveBeenCalled();
  });

  it("TxClient commit mode signs once, broadcasts once and waits by hash when the client can look txs up", async () => {
    const signed = { bodyBytes: Uint8Array.from([1]), authInfoBytes: Uint8Array.from([2]), signatures: [Uint8Array.from([3])] };
    const { TxRaw } = await import("cosmjs-types/cosmos/tx/v1beta1/tx");
    const bytes = TxRaw.encode(TxRaw.fromPartial(signed)).finish();
    const hash = txHashOf(bytes);
    const client = {
      simulate: vi.fn(async () => 1),
      signAndBroadcast: vi.fn(),
      signAndBroadcastSync: vi.fn(),
      sign: vi.fn(async () => TxRaw.fromPartial(signed)),
      broadcastTxSync: vi.fn().mockRejectedValueOnce(new TypeError("fetch failed")),
      getTx: vi
        .fn()
        .mockRejectedValueOnce(new Error("socket hang up"))
        .mockResolvedValueOnce({ ...indexed, hash, code: 0, height: 99 }),
    };
    const tx = new TxClient({ signingClient: client as unknown as SigningClientLike, senderAddress: "qor1x" });
    const res = await tx.signAndBroadcast(
      [{ typeUrl: "/cosmos.bank.v1beta1.MsgSend", value: {} }],
      { amount: [{ denom: "uqor", amount: "1" }], gas: "100000" },
      "",
      { commitPollIntervalMs: 1 },
    );
    expect(res).toMatchObject({ transactionHash: hash, height: 99, code: 0 });
    expect(client.sign).toHaveBeenCalledTimes(1);
    expect(client.broadcastTxSync).toHaveBeenCalledTimes(1);
    expect(client.signAndBroadcast).not.toHaveBeenCalled();
  });
});
