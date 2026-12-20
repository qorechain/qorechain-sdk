import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { hashTypedData } from "viem";

import {
  authorizationTypedData,
  authorizationTypedDataHash,
  AUTHORIZATION_TYPED_DATA_DOMAIN,
} from "../../src";

const vectors = JSON.parse(
  readFileSync(new URL("../fixtures/readable-authorization.json", import.meta.url), "utf8"),
) as { name: string; action: string; chain: string; account: string; details: string; digest: string; typed_data_hash: string }[];
const unhex = (h: string) => Uint8Array.from(Buffer.from(h.replace(/^0x/, ""), "hex"));
const hex = (b: Uint8Array) => "0x" + Buffer.from(b).toString("hex");

function viewOf(v: (typeof vectors)[number]) {
  const details: [string, string][] = v.details === "" ? [] : v.details.split("\n").map((l) => {
    const i = l.indexOf(": ");
    return [l.slice(0, i), l.slice(i + 2)];
  });
  return { action: v.action, details };
}

describe("EIP-712 linked-key authorization (chain vectors)", () => {
  it("has the chain's domain", () => {
    expect(AUTHORIZATION_TYPED_DATA_DOMAIN).toEqual({ name: "QoreChain", version: "1" });
  });

  for (const v of vectors) {
    it(`${v.name} on ${v.chain}: typed-data hash matches the chain`, () => {
      const p = { view: viewOf(v), chainId: v.chain, account: v.account, digest: unhex(v.digest) };
      expect(hex(authorizationTypedDataHash(p))).toBe(v.typed_data_hash);
      const td = authorizationTypedData(p);
      expect(td.primaryType).toBe("QoreChainAuthorization");
      expect(td.message.details).toBe(v.details);
      // What eth_signTypedData_v4 signs for that JSON is the same hash.
      expect(hashTypedData(td as never)).toBe(v.typed_data_hash);
      // Serialisable as the wallet request takes it.
      expect(JSON.parse(JSON.stringify(td))).toEqual(td);
    });
  }

  it("refuses a digest that is not 32 bytes", () => {
    expect(() =>
      authorizationTypedDataHash({ view: { action: "send", details: [] }, chainId: "c", account: "a", digest: new Uint8Array(31) }),
    ).toThrow(/32 bytes/);
  });
});

describe("MetaMask builders sign EIP-712 with typedData: true", () => {
  it("asks eth_signTypedData_v4 for the readable form, personal_sign otherwise", async () => {
    const { buildMetaMaskExecuteCosmos, authorizationTypedData: td, cosmosAuthorizationView, cosmosAuthSignBytes } = await import(
      "../../src"
    );
    const calls: { method: string; params: unknown[] }[] = [];
    const provider = {
      request: async (a: { method: string; params: unknown[] }) => (calls.push(a), "0x" + "22".repeat(65)),
    };
    const address = "0x" + "11".repeat(20);
    const base = { provider, address, relayer: "qor1relayer", chainId: "qorechain-diana", account: "qor1account", to: "qor1to", amount: "5uqor", nonce: 2 };
    await buildMetaMaskExecuteCosmos({ ...base, authorizationForm: "readable", typedData: true });
    expect(calls[0].method).toBe("eth_signTypedData_v4");
    expect(calls[0].params[0]).toBe(address);
    const digest = cosmosAuthSignBytes({ chainId: base.chainId, account: base.account, pubkey: unhex(address), to: "qor1to", amount: "5uqor", nonce: 2 });
    const expected = td({ view: cosmosAuthorizationView({ to: "qor1to", amount: "5uqor", nonce: 2 }), chainId: base.chainId, account: base.account, digest });
    expect(JSON.parse(calls[0].params[1] as string)).toEqual(expected);
    await buildMetaMaskExecuteCosmos({ ...base, authorizationForm: "digest", typedData: true });
    expect(calls[1].method).toBe("personal_sign");
    await buildMetaMaskExecuteCosmos({ ...base, authorizationForm: "readable" });
    expect(calls[2].method).toBe("personal_sign");
  });
});
