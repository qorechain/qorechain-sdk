import { describe, it, expect, vi } from "vitest";

import {
  SvmRpcError,
  readSvmFeeQuote,
  isRetryableSvmError,
  svmRpcErrorCode,
  sendSvmTransactionRaw,
  computeBudgetFromQuote,
} from "../src";

const quoteData = { computeUnitPrice: 2500, computeUnitLimit: 300000, carrierFeeLamports: "900000", feeLamports: "950000" };

describe("gateway fee quote", () => {
  it("reads the structured quote, never the message", () => {
    const q = readSvmFeeQuote(new SvmRpcError(-32002, "insufficient priority fee", quoteData));
    expect(q).toEqual({ computeUnitPrice: 2500n, computeUnitLimit: 300000, carrierFeeLamports: 900000n, feeLamports: 950000n });
    expect(computeBudgetFromQuote(q!)).toEqual({ units: 300000, microLamports: 2500n });
    expect(readSvmFeeQuote({ error: { code: -32002, data: quoteData } })?.computeUnitPrice).toBe(2500n);
    expect(readSvmFeeQuote(new Error("insufficient priority fee: computeUnitPrice 2500"))).toBeUndefined();
  });

  it("classifies retryable codes", () => {
    expect(isRetryableSvmError(new SvmRpcError(-32020, "node is starting, no committed state"))).toBe(true);
    expect(isRetryableSvmError({ error: { code: -32005, message: "node busy" } })).toBe(true);
    expect(isRetryableSvmError(new SvmRpcError(-32002, "x"))).toBe(false);
    expect(svmRpcErrorCode(new Error("plain"))).toBeUndefined();
  });
});

describe("sendSvmTransactionRaw", () => {
  it("returns the signature", async () => {
    const f = vi.fn(async () => ({ ok: true, status: 200, json: async () => ({ jsonrpc: "2.0", id: 1, result: "sig1" }) }));
    expect(await sendSvmTransactionRaw("http://svm", new Uint8Array([1, 2, 3]), { fetch: f })).toBe("sig1");
    const body = JSON.parse((f.mock.calls[0] as unknown as [string, { body: string }])[1].body);
    expect(body.method).toBe("sendTransaction");
    expect(body.params).toEqual(["AQID", { encoding: "base64", skipPreflight: false }]);
  });

  it("keeps code and data on a refusal", async () => {
    const f = vi.fn(async () => ({
      ok: true,
      status: 200,
      json: async () => ({ error: { code: -32002, message: "insufficient priority fee", data: quoteData } }),
    }));
    const err = await sendSvmTransactionRaw("http://svm", new Uint8Array([1]), { fetch: f }).catch((e) => e);
    expect(err).toBeInstanceOf(SvmRpcError);
    expect(err.code).toBe(-32002);
    expect(readSvmFeeQuote(err)?.computeUnitLimit).toBe(300000);
  });

  it("retries a starting node", async () => {
    let n = 0;
    const f = vi.fn(async () => ({
      ok: true,
      status: 200,
      json: async () => (n++ < 2 ? { error: { code: -32020, message: "node is starting" } } : { result: "sig2" }),
    }));
    expect(await sendSvmTransactionRaw("http://svm", new Uint8Array([1]), { fetch: f, retries: 3, retryDelayMs: 1 })).toBe("sig2");
    expect(f).toHaveBeenCalledTimes(3);
  });
});
