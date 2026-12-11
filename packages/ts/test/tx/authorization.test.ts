import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  authorizationText,
  buildMetaMaskExecuteCosmos,
  buildMetaMaskExecuteEvm,
  buildPhantomExecuteCosmos,
  cosmosAuthSignBytes,
  cosmosAuthorizationView,
  evmAuthSignBytesV2,
  evmAuthorizationView,
  formatWeiAsQor,
  resolveAuthorizationForm,
} from "../../src";

const vectors = JSON.parse(
  readFileSync(new URL("../fixtures/readable-authorization.json", import.meta.url), "utf8"),
) as { name: string; chain: string; account: string; digest: string; text: string }[];
const unhex = (h: string) => Uint8Array.from(Buffer.from(h.replace(/^0x/, ""), "hex"));
const TO = "0x00000000000000000000000000000000000000aa";
const ADDRESS = "0x" + "11".repeat(20);
const REST = "http://node";
const base = { relayer: "qor1relayer", chainId: "qorechain-diana", account: "qor1account" };

// eslint-disable-next-line @typescript-eslint/no-explicit-any
const answer = (features: unknown[], status = 200): any => async () => ({
  ok: status === 200,
  status,
  json: async () => ({ features }),
});
const on = (name: string, enabled = true) => ({ name, enabled });
const metaMask = (seen: Uint8Array[]) => ({
  request: async ({ params }: { params: unknown[] }) => {
    seen.push(unhex(params[0] as string));
    return "0x" + "22".repeat(65);
  },
});
const utf8 = (b: Uint8Array) => new TextDecoder().decode(b);

describe("readable authorization", () => {
  it("matches the chain vectors", () => {
    const views: Record<string, ReturnType<typeof cosmosAuthorizationView>> = {
      "cosmos send": cosmosAuthorizationView({ to: "qor1recipient", amount: "1500000uqor", nonce: 4 }),
      "evm call": evmAuthorizationView({ to: TO, value: "1500000000000000000", data: unhex("a9059cbb0102"), gasLimit: 50000, nonce: 2 }),
      "evm call, no value or data": evmAuthorizationView({ to: TO, value: "", gasLimit: 21000, nonce: 0 }),
      "evm deploy": evmAuthorizationView({ data: unhex("6080"), gasLimit: 3000000, nonce: 1 }),
      "svm execute": { action: "svm execute", details: [] },
    };
    expect(vectors.length).toBe(10);
    for (const v of vectors) {
      expect(authorizationText({ view: views[v.name], chainId: v.chain, account: v.account, digest: unhex(v.digest) })).toBe(v.text);
    }
  });

  it("formats wei", () => {
    expect(formatWeiAsQor("1")).toBe("0.000000000000000001 QOR (1 wei)");
    expect(formatWeiAsQor("10000000000000000000")).toBe("10 QOR (10000000000000000000 wei)");
    expect(() => formatWeiAsQor("-1")).toThrow(/negative/);
  });

  it("the network decides, per kind of key", async () => {
    const fetch = answer([on("aa-eth-sign-typed"), on("aa-ed25519-sign-readable", false)]);
    const ask = (scheme: "ed25519" | "secp256k1", n: number, f = fetch) =>
      resolveAuthorizationForm({ rest: REST, scheme, pubkey: new Uint8Array(n), fetch: f });
    expect(await ask("secp256k1", 20)).toBe("readable");
    expect(await ask("ed25519", 32)).toBe("digest");
    expect(await ask("secp256k1", 33)).toBe("digest");
    expect(await ask("secp256k1", 20, answer([]))).toBe("digest");
    await expect(ask("secp256k1", 20, answer([], 503))).rejects.toThrow(/503/);
    await expect(ask("secp256k1", 5)).rejects.toThrow(/unknown linked key/);
  });

  it("MetaMask signs the form the network verifies", async () => {
    const args = { ...base, address: ADDRESS, to: "qor1to", nonce: 3, rest: REST };
    const digest = cosmosAuthSignBytes({ ...base, pubkey: unhex(ADDRESS), to: "qor1to", amount: "100uqor", nonce: 3 });
    const a: Uint8Array[] = [];
    const m = await buildMetaMaskExecuteCosmos({ ...args, amount: "0100uqor", provider: metaMask(a), fetch: answer([on("aa-eth-sign-typed")]) });
    const view = cosmosAuthorizationView({ to: "qor1to", amount: "100uqor", nonce: 3 });
    expect(utf8(a[0])).toBe(authorizationText({ view, ...base, digest }));
    expect(m.value.amount).toEqual([{ denom: "uqor", amount: "100" }]);
    const b: Uint8Array[] = [];
    await buildMetaMaskExecuteCosmos({ ...args, amount: "100uqor", provider: metaMask(b), fetch: answer([]) });
    expect(b[0]).toEqual(digest);
  });

  it("MetaMask EVM: `rest` also picks the digest version", async () => {
    const seen: Uint8Array[] = [];
    const call = { to: TO, value: "5", gasLimit: 60000, nonce: 1 };
    await buildMetaMaskExecuteEvm({
      ...base, ...call, address: ADDRESS, provider: metaMask(seen), rest: REST,
      fetch: answer([on("aa-eth-sign-typed"), on("abstractaccount-hardening")]),
    });
    const digest = evmAuthSignBytesV2({ ...base, ...call, pubkey: unhex(ADDRESS), data: new Uint8Array(0) });
    expect(utf8(seen[0])).toBe(authorizationText({ view: evmAuthorizationView(call), ...base, digest }));
  });

  it("MetaMask builders never guess, Phantom signs the digest by default", async () => {
    const seen: Uint8Array[] = [];
    const send = { ...base, to: "qor1to", amount: "1uqor", nonce: 0 };
    await expect(buildMetaMaskExecuteCosmos({ ...send, address: ADDRESS, provider: metaMask(seen) })).rejects.toThrow(/authorizationForm/);
    expect(seen.length).toBe(0);
    const wallet = { publicKey: new Uint8Array(32), signMessage: async (m: Uint8Array) => { seen.push(m); return new Uint8Array(64); } };
    await buildPhantomExecuteCosmos({ ...send, wallet });
    expect(seen[0].length).toBe(32);
    await buildPhantomExecuteCosmos({ ...send, wallet, authorizationForm: "readable" });
    expect(utf8(seen[1])).toMatch(/^QoreChain authorization v1\naction: send\n/);
  });
});
