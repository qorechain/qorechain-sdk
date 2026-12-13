import { describe, it, expect, vi } from "vitest";
import { RestClient } from "../../src/query/rest";
import { estimateFee, STATIC_FALLBACK } from "../../src/tx/fees";

function jsonResponse(body: unknown) {
  return {
    ok: true,
    status: 200,
    statusText: "",
    json: async () => body,
    text: async () => JSON.stringify(body),
  } as unknown as Response;
}

function errorResponse(status: number) {
  return {
    ok: false,
    status,
    statusText: "err",
    json: async () => ({}),
    text: async () => "boom",
  } as unknown as Response;
}

describe("estimateFee", () => {
  it("makes no request and returns the static fee for any urgency", async () => {
    const fetchMock = vi.fn(async () =>
      jsonResponse({ suggested_fee: "1200uqor", node_local: true }),
    );
    const rest = new RestClient("http://host:1317", { fetch: fetchMock });
    const fast = await estimateFee(rest, { urgency: "fast", gas: 250000 });
    const normal = await estimateFee(rest, { gas: 250000 });
    expect(fetchMock).not.toHaveBeenCalled();
    // 250000 gas * 0.15 uqor/gas = 37500 uqor.
    expect(fast).toEqual({ amount: [{ denom: "uqor", amount: "37500" }], gas: "250000" });
    expect(normal).toEqual(fast);
  });

  it("returns a static gas-price fee", async () => {
    const fetchMock = vi.fn(async () => errorResponse(503));
    const rest = new RestClient("http://host:1317", {
      fetch: fetchMock,
      retries: 0,
    });
    const fee = await estimateFee(rest, { gas: 200000 });
    // 200000 gas * 0.15 uqor/gas = 30000 uqor (ceil).
    expect(fee.gas).toBe("200000");
    expect(fee.amount).toEqual([{ denom: "uqor", amount: "30000" }]);
  });

  it("honours a custom static fallback gas price and denom", async () => {
    const fetchMock = vi.fn(async () => errorResponse(500));
    const rest = new RestClient("http://host:1317", {
      fetch: fetchMock,
      retries: 0,
    });
    const fee = await estimateFee(rest, {
      gas: 100000,
      fallbackGasPrice: "0.1",
      denom: "uqor",
    });
    expect(fee.amount).toEqual([{ denom: "uqor", amount: "10000" }]);
  });

  it("exposes the default static fallback constants", () => {
    expect(STATIC_FALLBACK.gasPrice).toBe("0.15");
    expect(STATIC_FALLBACK.denom).toBe("uqor");
    expect(STATIC_FALLBACK.gas).toBe("200000");
  });
});
