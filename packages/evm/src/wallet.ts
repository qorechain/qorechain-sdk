/**
 * EVM browser-wallet integration for QoreChain (MetaMask and any EIP-1193
 * provider, with optional EIP-6963 multi-wallet discovery).
 *
 * Builds a viem `WalletClient` over an injected provider so dApps can request
 * accounts, add/switch the QoreChain EVM network, and sign + send transactions.
 *
 * ```ts
 * import { getEvmWalletClient, addQoreChainNetwork } from "@qorechain/evm";
 * import { getNetwork } from "@qorechain/sdk";
 *
 * // Asks the wallet to switch to (or add) the network's EVM chain, and
 * // throws EvmChainMismatchError when it stays on another chain.
 * const { walletClient, address } = await getEvmWalletClient({ network: getNetwork("mainnet") });
 * ```
 */

import {
  createWalletClient,
  custom,
  defineChain,
  type Address,
  type Chain,
  type WalletClient,
} from "viem";

/**
 * The minimal EIP-1193 provider surface used here. Declared structurally so no
 * wallet types package is required; `window.ethereum` is structurally
 * compatible.
 */
export interface Eip1193Provider {
  request(args: { method: string; params?: unknown[] | object }): Promise<unknown>;
  on?(event: string, listener: (...args: unknown[]) => void): void;
  removeListener?(event: string, listener: (...args: unknown[]) => void): void;
}

/** Window augmentation for the default injected EVM provider. */
interface EthereumWindow {
  ethereum?: Eip1193Provider;
}

/** Subset of a qorechain-sdk network needed to add the EVM chain to a wallet. */
export interface EvmNetworkInfo {
  /** EVM endpoints (`evmRpc`, optional `evmWs`). */
  endpoints: { evmRpc: string; evmWs?: string };
  /** Display coin info (used for the native currency). */
  coin: { display: string };
  /** The network's EVM chain id from its configuration (9801 mainnet, 9800 testnet). */
  evmChainId?: number;
}

/** Options for {@link getEvmWalletClient}. */
export interface GetEvmWalletClientOptions {
  /** The EIP-1193 provider to use. Defaults to `window.ethereum`. */
  provider?: Eip1193Provider;
  /**
   * The EVM chain id the wallet must be on. Defaults to `network.evmChainId`.
   * When the wallet is on another chain it is asked to switch (and to add the
   * chain when it does not know it); {@link EvmChainMismatchError} is thrown
   * when it stays on another chain.
   */
  chainId?: number;
  /**
   * The network to connect to (e.g. `getNetwork("mainnet")` from
   * `@qorechain/sdk`). Supplies the expected EVM chain id (9801 mainnet, 9800
   * testnet) and the RPC URL used when the chain has to be added to the wallet.
   */
  network?: EvmNetworkInfo;
  /**
   * Ask the wallet to switch when it is on another chain. Defaults to `true`;
   * with `false` a wrong chain is refused without asking the wallet.
   */
  switchChain?: boolean;
  /**
   * With no `chainId` and no `network`, accept whatever chain the wallet is on.
   * Defaults to `false`: the wallet must then be on a QoreChain EVM chain
   * ({@link QORECHAIN_EVM_CHAIN_IDS}).
   */
  allowAnyChain?: boolean;
  /** Native currency decimals for the viem chain. Defaults to 18. */
  decimals?: number;
}

/** The result of {@link getEvmWalletClient}. */
export interface EvmWalletConnection {
  /** viem wallet client bound to the connected account and chain. */
  walletClient: WalletClient;
  /** The connected (first) account address. */
  address: Address;
  /** The underlying EIP-1193 provider. */
  provider: Eip1193Provider;
  /** The viem `Chain` object describing the connected network. */
  chain: Chain;
}

/** Resolve the EIP-1193 provider from options or `window`, or throw. */
function resolveProvider(provider?: Eip1193Provider): Eip1193Provider {
  if (provider) return provider;
  if (typeof window === "undefined") {
    throw new Error(
      "EVM wallet: no browser `window` available. Run in a browser, or pass `provider` explicitly.",
    );
  }
  const injected = (window as unknown as EthereumWindow).ethereum;
  if (!injected) {
    throw new Error(
      "EVM wallet: no injected EIP-1193 provider found (window.ethereum). Install MetaMask, or pass `provider`.",
    );
  }
  return injected;
}

/** Ask an EVM JSON-RPC endpoint (not the wallet) for its chain id. */
async function rpcChainId(rpcUrl: string, fetchImpl: typeof fetch = globalThis.fetch): Promise<number> {
  const res = await fetchImpl(rpcUrl, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "eth_chainId", params: [] }),
  });
  if (!res.ok) throw new Error(`EVM wallet: eth_chainId failed: HTTP ${res.status} from ${rpcUrl}`);
  const body = (await res.json()) as { result?: unknown };
  if (typeof body.result !== "string") throw new Error(`EVM wallet: eth_chainId returned no result from ${rpcUrl}`);
  return Number(BigInt(body.result));
}

/** Convert a numeric chain id to its `0x`-prefixed hex form. */
export function toHexChainId(chainId: number): `0x${string}` {
  return `0x${chainId.toString(16)}`;
}

/**
 * Request the provider's accounts via `eth_requestAccounts`.
 *
 * @returns The authorized account addresses (the first is the active account).
 */
export async function requestAccounts(
  provider: Eip1193Provider,
): Promise<Address[]> {
  const accounts = (await provider.request({
    method: "eth_requestAccounts",
  })) as Address[];
  if (!accounts || accounts.length === 0) {
    throw new Error("EVM wallet: provider returned no accounts");
  }
  return accounts;
}

/**
 * Add the QoreChain EVM network to the wallet via `wallet_addEthereumChain`.
 *
 * The chain id comes from configuration, never from the wallet: `opts.chainId`,
 * else `network.evmChainId`, else `eth_chainId` asked of the network's own
 * `evmRpc` endpoint. Asking the wallet would let a wallet that is on another
 * chain register that chain under QoreChain's name and RPC URL. Native currency
 * is QOR with 18 decimals (the EVM convention).
 */
export async function addQoreChainNetwork(
  provider: Eip1193Provider,
  network: EvmNetworkInfo,
  opts: { chainId?: number; blockExplorerUrl?: string; fetch?: typeof fetch } = {},
): Promise<void> {
  const chainId = opts.chainId ?? network.evmChainId ?? (await rpcChainId(network.endpoints.evmRpc, opts.fetch));
  if (!Number.isSafeInteger(chainId) || chainId <= 0) {
    throw new Error(`EVM wallet: invalid chain id ${String(chainId)}`);
  }
  await provider.request({
    method: "wallet_addEthereumChain",
    params: [
      {
        chainId: toHexChainId(chainId),
        chainName:
          network.coin.display === "QOR" ? "QoreChain EVM" : network.coin.display,
        nativeCurrency: {
          name: network.coin.display,
          symbol: network.coin.display,
          decimals: 18,
        },
        rpcUrls: [network.endpoints.evmRpc],
        ...(opts.blockExplorerUrl
          ? { blockExplorerUrls: [opts.blockExplorerUrl] }
          : {}),
      },
    ],
  });
}

/** The EVM chain ids of the public QoreChain networks: mainnet 9801, testnet 9800. */
export const QORECHAIN_EVM_CHAIN_IDS: readonly number[] = [9801, 9800];

/**
 * Thrown when a wallet is on another EVM chain than the one expected and could
 * not be switched to it. Nothing was signed.
 */
export class EvmChainMismatchError extends Error {
  /** A short stable identifier. */
  readonly kind = "evm_chain_mismatch";
  constructor(
    /** The expected EVM chain id; `undefined` when any QoreChain chain would do. */
    readonly expected: number | undefined,
    /** The chain id the wallet is on. */
    readonly actual: number,
    detail?: string,
  ) {
    super(
      (expected === undefined
        ? `the wallet is on EVM chain ${actual}, which is not a QoreChain network (${QORECHAIN_EVM_CHAIN_IDS.join(", ")}); ` +
          "pass `network` or `chainId`, or `allowAnyChain: true`"
        : `the wallet is on EVM chain ${actual}, expected ${expected}`) + (detail ? ` (${detail})` : ""),
    );
    this.name = "EvmChainMismatchError";
    Object.setPrototypeOf(this, EvmChainMismatchError.prototype);
  }
}

/** The chain id the wallet is on now. */
async function walletChainId(provider: Eip1193Provider): Promise<number> {
  const raw = await provider.request({ method: "eth_chainId" });
  try {
    return Number(BigInt(raw as string | number));
  } catch {
    throw new Error(`EVM wallet: eth_chainId returned ${String(raw)}`);
  }
}

/** The numeric EIP-1193 / JSON-RPC error code of `e`, also when wrapped (MetaMask mobile). */
function errorCode(e: unknown): number | undefined {
  const o = e as { code?: unknown; data?: { originalError?: { code?: unknown } } } | null;
  const nested = o?.data?.originalError?.code;
  if (typeof nested === "number") return nested;
  return typeof o?.code === "number" ? o.code : undefined;
}

/** Options for {@link ensureEvmChain}. */
export interface EnsureEvmChainOptions {
  /**
   * The network, used to add the chain (`wallet_addEthereumChain`) when the
   * wallet does not know it. Without it the chain is only switched to.
   */
  network?: EvmNetworkInfo;
  /** Block explorer URL passed when the chain is added. */
  blockExplorerUrl?: string;
  /** Ask the wallet to switch. Defaults to `true`; `false` only checks. */
  switchChain?: boolean;
}

/**
 * Make sure the wallet is on EVM chain `expected`.
 *
 * Reads `eth_chainId`; when the wallet is on another chain, asks it to switch
 * (`wallet_switchEthereumChain`) and, when it does not know the chain and
 * `network` is given, to add it (`wallet_addEthereumChain`). Reads the chain id
 * again afterwards.
 *
 * @throws {@link EvmChainMismatchError} when the wallet is still on another chain.
 */
export async function ensureEvmChain(
  provider: Eip1193Provider,
  expected: number,
  opts: EnsureEvmChainOptions = {},
): Promise<void> {
  if (!Number.isSafeInteger(expected) || expected <= 0) {
    throw new Error(`EVM wallet: invalid chain id ${String(expected)}`);
  }
  const before = await walletChainId(provider);
  if (before === expected) return;
  if (opts.switchChain === false) throw new EvmChainMismatchError(expected, before);
  let detail: string | undefined;
  try {
    await switchChain(provider, expected);
  } catch (e) {
    const code = errorCode(e);
    // 4902: the wallet does not know the chain. -32601: no switch method.
    if ((code === 4902 || code === -32601) && opts.network) {
      try {
        await addQoreChainNetwork(provider, opts.network, {
          chainId: expected,
          blockExplorerUrl: opts.blockExplorerUrl,
        });
        if ((await walletChainId(provider)) !== expected) await switchChain(provider, expected);
      } catch (addError) {
        detail = addError instanceof Error ? addError.message : String(addError);
      }
    } else {
      detail = e instanceof Error ? e.message : String(e);
    }
  }
  const after = await walletChainId(provider);
  if (after !== expected) throw new EvmChainMismatchError(expected, after, detail);
}

/**
 * Switch the wallet to the given EVM chain via `wallet_switchEthereumChain`.
 * Sends the request only; {@link ensureEvmChain} also adds a missing chain and
 * checks the result.
 */
export async function switchChain(
  provider: Eip1193Provider,
  chainId: number,
): Promise<void> {
  await provider.request({
    method: "wallet_switchEthereumChain",
    params: [{ chainId: toHexChainId(chainId) }],
  });
}

/**
 * Connect to an injected EVM wallet and return a viem `WalletClient`.
 *
 * Requests accounts (`eth_requestAccounts`), makes sure the wallet is on the
 * expected EVM chain (`chainId`, else `network.evmChainId`; see
 * {@link ensureEvmChain}), and builds a wallet client over a viem `custom`
 * transport. With neither, the wallet must be on a QoreChain EVM chain unless
 * `allowAnyChain` is set.
 *
 * Browser-only: throws a clear error if no `window` or no injected provider.
 */
export async function getEvmWalletClient(
  opts: GetEvmWalletClientOptions = {},
): Promise<EvmWalletConnection> {
  const provider = resolveProvider(opts.provider);
  const accounts = await requestAccounts(provider);
  const address = accounts[0];

  const expected = opts.chainId ?? opts.network?.evmChainId;
  let chainId: number;
  if (expected !== undefined) {
    await ensureEvmChain(provider, expected, { network: opts.network, switchChain: opts.switchChain });
    chainId = expected;
  } else {
    chainId = await walletChainId(provider);
    if (!opts.allowAnyChain && !QORECHAIN_EVM_CHAIN_IDS.includes(chainId)) {
      throw new EvmChainMismatchError(undefined, chainId);
    }
  }
  const decimals = opts.decimals ?? 18;

  const chain = defineChain({
    id: chainId,
    name: "QoreChain EVM",
    nativeCurrency: { name: "QOR", symbol: "QOR", decimals },
    rpcUrls: { default: { http: opts.network ? [opts.network.endpoints.evmRpc] : [] } },
  });

  const walletClient = createWalletClient({
    account: address,
    chain,
    transport: custom(provider),
  });

  return { walletClient, address, provider, chain };
}

/** A provider announced via the EIP-6963 discovery protocol. */
export interface Eip6963ProviderDetail {
  info: {
    uuid: string;
    name: string;
    icon: string;
    rdns: string;
  };
  provider: Eip1193Provider;
}

/**
 * Discover injected EVM providers via EIP-6963 (`eip6963:requestProvider`).
 *
 * Returns the providers that announce themselves within `timeoutMs` (default
 * 200ms). `window.ethereum` remains the baseline default for the other helpers;
 * use this when you want to let the user pick among multiple installed wallets.
 *
 * Resolves to an empty array outside a browser environment.
 */
export function discoverEvmProviders(
  timeoutMs = 200,
): Promise<Eip6963ProviderDetail[]> {
  if (typeof window === "undefined") return Promise.resolve([]);

  return new Promise((resolve) => {
    const found = new Map<string, Eip6963ProviderDetail>();
    const onAnnounce = (event: Event): void => {
      const detail = (event as CustomEvent<Eip6963ProviderDetail>).detail;
      if (detail?.info?.uuid) found.set(detail.info.uuid, detail);
    };
    window.addEventListener("eip6963:announceProvider", onAnnounce as EventListener);
    window.dispatchEvent(new Event("eip6963:requestProvider"));
    setTimeout(() => {
      window.removeEventListener(
        "eip6963:announceProvider",
        onAnnounce as EventListener,
      );
      resolve([...found.values()]);
    }, timeoutMs);
  });
}
