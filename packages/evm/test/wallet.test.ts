import { describe, it, expect, vi, afterEach } from "vitest";
import {
  getEvmWalletClient,
  addQoreChainNetwork,
  switchChain,
  ensureEvmChain,
  EvmChainMismatchError,
  QORECHAIN_EVM_CHAIN_IDS,
  requestAccounts,
  toHexChainId,
  type Eip1193Provider,
} from "../src/wallet";
import * as evm from "../src/index";

const ADDRESS = "0x1111111111111111111111111111111111111111";

const NETWORK = {
  endpoints: { evmRpc: "http://node:8545", evmWs: "ws://node:8546" },
  coin: { display: "QOR" },
};

/** A fake EIP-1193 provider whose `request` is a vitest mock. */
function fakeProvider(
  handler: (method: string, params: unknown[]) => unknown,
): Eip1193Provider & { request: ReturnType<typeof vi.fn> } {
  const request = vi.fn(async ({ method, params }: { method: string; params?: unknown[] | object }) =>
    handler(method, (params ?? []) as unknown[]),
  );
  return { request } as never;
}

afterEach(() => {
  vi.restoreAllMocks();
  // @ts-expect-error test cleanup
  delete (globalThis as { window?: unknown }).window;
});

describe("toHexChainId", () => {
  it("hex-encodes a numeric chain id", () => {
    expect(toHexChainId(6699)).toBe("0x1a2b");
  });
});

describe("requestAccounts", () => {
  it("returns accounts via eth_requestAccounts", async () => {
    const provider = fakeProvider((method) => {
      if (method === "eth_requestAccounts") return [ADDRESS];
      throw new Error(method);
    });
    expect(await requestAccounts(provider)).toEqual([ADDRESS]);
  });

  it("throws when no accounts are returned", async () => {
    const provider = fakeProvider(() => []);
    await expect(requestAccounts(provider)).rejects.toThrow(/no accounts/i);
  });
});

describe("getEvmWalletClient", () => {
  it("requests accounts and builds a wallet client on the detected chain", async () => {
    const provider = fakeProvider((method) => {
      if (method === "eth_requestAccounts") return [ADDRESS];
      if (method === "eth_chainId") return "0x1a2b"; // 6699
      throw new Error(method);
    });

    const conn = await getEvmWalletClient({ provider, allowAnyChain: true });
    expect(conn.address).toBe(ADDRESS);
    expect(conn.chain.id).toBe(6699);
    expect(conn.walletClient.account?.address).toBe(ADDRESS);
    expect(conn.provider).toBe(provider);
  });

  it("uses an explicit chainId when the wallet is on it", async () => {
    const provider = fakeProvider((method) => {
      if (method === "eth_requestAccounts") return [ADDRESS];
      if (method === "eth_chainId") return "0x1092"; // 4242
      throw new Error(method);
    });
    const conn = await getEvmWalletClient({ provider, chainId: 4242 });
    expect(conn.chain.id).toBe(4242);
  });

  it("falls back to window.ethereum", async () => {
    const provider = fakeProvider((method) => {
      if (method === "eth_requestAccounts") return [ADDRESS];
      if (method === "eth_chainId") return "0x2648";
      throw new Error(method);
    });
    (globalThis as { window?: unknown }).window = { ethereum: provider };
    const conn = await getEvmWalletClient();
    expect(conn.address).toBe(ADDRESS);
  });

  it("throws when no provider and no window", async () => {
    await expect(getEvmWalletClient()).rejects.toThrow(/no browser .?window/i);
  });

  it("throws when window has no injected provider", async () => {
    (globalThis as { window?: unknown }).window = {};
    await expect(getEvmWalletClient()).rejects.toThrow(/no injected/i);
  });
});

describe("addQoreChainNetwork", () => {
  it("sends wallet_addEthereumChain with the right params, chain id from the network's RPC, not the wallet", async () => {
    const provider = fakeProvider((method) => {
      if (method === "eth_chainId") return "0x1"; // a wallet on another chain must not decide
      return undefined;
    });
    const rpc = vi.fn(async () => new Response(JSON.stringify({ jsonrpc: "2.0", id: 1, result: "0x1a2b" })));
    await addQoreChainNetwork(provider, NETWORK, {
      blockExplorerUrl: "https://explorer.example",
      fetch: rpc as unknown as typeof fetch,
    });
    expect(rpc).toHaveBeenCalledWith("http://node:8545", expect.objectContaining({ method: "POST" }));
    expect(provider.request.mock.calls.some((c) => (c[0] as { method: string }).method === "eth_chainId")).toBe(false);

    const call = provider.request.mock.calls.find(
      (c) => (c[0] as { method: string }).method === "wallet_addEthereumChain",
    );
    expect(call).toBeDefined();
    const param = (call![0] as { params: unknown[] }).params[0] as Record<string, unknown>;
    expect(param.chainId).toBe("0x1a2b");
    expect(param.rpcUrls).toEqual(["http://node:8545"]);
    expect(param.nativeCurrency).toMatchObject({ symbol: "QOR", decimals: 18 });
    expect(param.blockExplorerUrls).toEqual(["https://explorer.example"]);
  });

  it("uses an explicit chainId when provided", async () => {
    const provider = fakeProvider(() => {
      throw new Error("should not call eth_chainId");
    });
    // eth_chainId must not be called; only wallet_addEthereumChain.
    provider.request.mockImplementation(async ({ method }: { method: string }) => {
      if (method === "wallet_addEthereumChain") return undefined;
      throw new Error(method);
    });
    await addQoreChainNetwork(provider, NETWORK, { chainId: 99 });
    const param = (provider.request.mock.calls[0][0] as { params: unknown[] })
      .params[0] as Record<string, unknown>;
    expect(param.chainId).toBe("0x63");
  });

  it("uses the configured evmChainId without asking anyone", async () => {
    const provider = fakeProvider(() => undefined);
    await addQoreChainNetwork(provider, { ...NETWORK, evmChainId: 9801 });
    const param = (provider.request.mock.calls[0][0] as { params: unknown[] }).params[0] as Record<string, unknown>;
    expect(param.chainId).toBe("0x2649");
  });
});

describe("switchChain", () => {
  it("sends wallet_switchEthereumChain with hex chain id", async () => {
    const provider = fakeProvider(() => undefined);
    await switchChain(provider, 6699);
    expect(provider.request).toHaveBeenCalledWith({
      method: "wallet_switchEthereumChain",
      params: [{ chainId: "0x1a2b" }],
    });
  });
});

/** A wallet that tracks its active chain and answers switch/add like MetaMask. */
function chainWallet(
  start: number,
  opts: { known?: number[]; refuseSwitch?: boolean; noAdd?: boolean; ignoreSwitch?: boolean } = {},
) {
  let current = start;
  const known = new Set(opts.known ?? [start]);
  const provider = fakeProvider((method, params) => {
    if (method === "eth_requestAccounts") return [ADDRESS];
    if (method === "eth_chainId") return toHexChainId(current);
    if (method === "wallet_switchEthereumChain") {
      if (opts.refuseSwitch) throw Object.assign(new Error("User rejected the request."), { code: 4001 });
      const id = Number(BigInt((params[0] as { chainId: string }).chainId));
      if (!known.has(id)) throw Object.assign(new Error("Unrecognized chain ID"), { code: 4902 });
      if (!opts.ignoreSwitch) current = id;
      return null;
    }
    if (method === "wallet_addEthereumChain") {
      if (opts.noAdd) throw Object.assign(new Error("method not found"), { code: -32601 });
      const id = Number(BigInt((params[0] as { chainId: string }).chainId));
      known.add(id);
      current = id;
      return null;
    }
    throw new Error(method);
  });
  return { provider, current: () => current };
}

const MAINNET_INFO = { ...NETWORK, evmChainId: 9801 };
const TESTNET_INFO = { ...NETWORK, evmChainId: 9800 };

describe("EVM chain checks", () => {
  it("exports the QoreChain EVM chain ids and the typed error", () => {
    expect(QORECHAIN_EVM_CHAIN_IDS).toEqual([9801, 9800]);
    expect(evm.ensureEvmChain).toBe(ensureEvmChain);
    expect(evm.EvmChainMismatchError).toBe(EvmChainMismatchError);
    const e = new EvmChainMismatchError(9801, 1);
    expect(e).toBeInstanceOf(Error);
    expect(e.kind).toBe("evm_chain_mismatch");
    expect(e.expected).toBe(9801);
    expect(e.actual).toBe(1);
  });

  it("getEvmWalletClient defaults the expected chain to network.evmChainId and switches the wallet", async () => {
    const w = chainWallet(1, { known: [1, 9801] });
    const conn = await getEvmWalletClient({ provider: w.provider, network: MAINNET_INFO });
    expect(conn.chain.id).toBe(9801);
    expect(w.current()).toBe(9801);
    expect(w.provider.request).toHaveBeenCalledWith({
      method: "wallet_switchEthereumChain",
      params: [{ chainId: "0x2649" }],
    });
    expect(conn.chain.rpcUrls.default.http).toEqual(["http://node:8545"]);
  });

  it("adds the chain when the wallet does not know it, then uses it", async () => {
    const w = chainWallet(1);
    const conn = await getEvmWalletClient({ provider: w.provider, network: TESTNET_INFO });
    expect(conn.chain.id).toBe(9800);
    const add = w.provider.request.mock.calls.find(
      (c) => (c[0] as { method: string }).method === "wallet_addEthereumChain",
    );
    expect((add![0] as { params: Array<{ chainId: string }> }).params[0].chainId).toBe("0x2648");
  });

  it("throws when the user refuses to switch", async () => {
    const w = chainWallet(1, { known: [1, 9801], refuseSwitch: true });
    await expect(getEvmWalletClient({ provider: w.provider, network: MAINNET_INFO })).rejects.toBeInstanceOf(
      EvmChainMismatchError,
    );
  });

  it("throws when the wallet cannot add the chain", async () => {
    const w = chainWallet(1, { noAdd: true });
    await expect(getEvmWalletClient({ provider: w.provider, network: MAINNET_INFO })).rejects.toBeInstanceOf(
      EvmChainMismatchError,
    );
  });

  it("throws when the wallet says it switched but stays on the wrong chain", async () => {
    const w = chainWallet(1, { known: [1, 9801], ignoreSwitch: true });
    await expect(ensureEvmChain(w.provider, 9801)).rejects.toThrow(/9801/);
  });

  it("does nothing when the wallet is already on the expected chain", async () => {
    const w = chainWallet(9800);
    await ensureEvmChain(w.provider, 9800);
    expect(
      w.provider.request.mock.calls.some((c) => (c[0] as { method: string }).method === "wallet_switchEthereumChain"),
    ).toBe(false);
  });

  it("an explicit chainId wins over network.evmChainId", async () => {
    const w = chainWallet(9800, { known: [9800, 9801] });
    const conn = await getEvmWalletClient({ provider: w.provider, network: TESTNET_INFO, chainId: 9801 });
    expect(conn.chain.id).toBe(9801);
  });

  it("switchChain: false only checks and refuses a wrong chain", async () => {
    const w = chainWallet(1, { known: [1, 9801] });
    await expect(
      getEvmWalletClient({ provider: w.provider, network: MAINNET_INFO, switchChain: false }),
    ).rejects.toBeInstanceOf(EvmChainMismatchError);
    expect(w.current()).toBe(1);
  });

  it("without a network or chainId, refuses a wallet that is not on a QoreChain chain", async () => {
    const w = chainWallet(1);
    await expect(getEvmWalletClient({ provider: w.provider })).rejects.toBeInstanceOf(EvmChainMismatchError);
    const ok = chainWallet(9801);
    expect((await getEvmWalletClient({ provider: ok.provider })).chain.id).toBe(9801);
  });
});
