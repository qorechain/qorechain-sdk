import { describe, it, expect, vi } from "vitest";

import { estimateEvmGas, EvmGasCapExceededError, JsonRpcClient } from "../../src/index";

function rpc(answer: unknown) {
  const fetch = vi.fn(async () => new Response(JSON.stringify({ jsonrpc: "2.0", id: 1, ...(answer as object) })));
  return new JsonRpcClient("https://evm", { fetch: fetch as never });
}

describe("eth_estimateGas and the 16,777,216 gas cap (chain v3.3.0)", () => {
  it("returns the estimate", async () => {
    expect(await estimateEvmGas(rpc({ result: "0x5208" }), { from: "0x01", to: "0x02" })).toBe(21000n);
  });

  it("maps 'gas required exceeds allowance' to a typed error naming the cap", async () => {
    const err = await estimateEvmGas(rpc({ error: { code: -32000, message: "gas required exceeds allowance (16777216)" } }), {
      from: "0x01",
    }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(EvmGasCapExceededError);
    expect((err as EvmGasCapExceededError).kind).toBe("evm_gas_cap_exceeded");
    expect((err as EvmGasCapExceededError).cap).toBe(16_777_216n);
    expect((err as Error).message).toMatch(/16,777,216/);
    expect(EvmGasCapExceededError.from(new Error("nonce too low"))).toBeUndefined();
  });

  it("other errors pass through", async () => {
    await expect(estimateEvmGas(rpc({ error: { code: 3, message: "execution reverted" } }), {})).rejects.toThrow(/reverted/);
  });
});
