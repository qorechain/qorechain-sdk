import { describe, it, expect } from "vitest";

import { directSignerFromPrivateKey } from "../../src/tx/signer-adapter";

describe("directSignerFromPrivateKey", () => {
  it("defaults to the qor prefix", async () => {
    const key = new Uint8Array(32).fill(3);
    const [a] = await (await directSignerFromPrivateKey(key)).getAccounts();
    expect(a.address.startsWith("qor1")).toBe(true);
    const [b] = await (await directSignerFromPrivateKey(key, "qor")).getAccounts();
    expect(b.address).toBe(a.address);
  });
});
