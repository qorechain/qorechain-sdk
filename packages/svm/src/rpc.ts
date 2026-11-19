/**
 * Raw JSON-RPC send for the SVM gateway that keeps the error `code` and `data`
 * (`@solana/web3.js` drops them), so a refused send can be re-priced from the
 * gateway's quote ({@link readSvmFeeQuote}) and a busy node retried
 * ({@link isRetryableSvmError}).
 */

import { SvmRpcError } from "./errors";

/** A minimal `fetch` shape. */
export type SvmFetchLike = (
  url: string,
  init: { method: string; headers: Record<string, string>; body: string },
) => Promise<{ ok: boolean; status: number; json(): Promise<unknown> }>;

/** Options for {@link sendSvmTransactionRaw}. */
export interface SendSvmTransactionRawOptions {
  /** Skip the gateway's simulation. Defaults to false. */
  skipPreflight?: boolean;
  /** Injectable `fetch`. Defaults to `globalThis.fetch`. */
  fetch?: SvmFetchLike;
  /** Retries on -32020 (node starting) / -32005 (busy). Defaults to 0. */
  retries?: number;
  /** Delay between retries in ms. Defaults to 1000. */
  retryDelayMs?: number;
}

function toBase64(bytes: Uint8Array): string {
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s);
}

/**
 * Send a signed Solana wire transaction with `sendTransaction` (base64).
 * Returns the signature, or throws an {@link SvmRpcError} carrying the
 * gateway's `code` and `data`.
 */
export async function sendSvmTransactionRaw(
  rpcUrl: string,
  wireTransaction: Uint8Array,
  opts: SendSvmTransactionRawOptions = {},
): Promise<string> {
  const fetchImpl = opts.fetch ?? (globalThis.fetch as unknown as SvmFetchLike);
  const body = JSON.stringify({
    jsonrpc: "2.0",
    id: 1,
    method: "sendTransaction",
    params: [toBase64(wireTransaction), { encoding: "base64", skipPreflight: opts.skipPreflight ?? false }],
  });
  const retries = opts.retries ?? 0;
  for (let attempt = 0; ; attempt++) {
    const res = await fetchImpl(rpcUrl, { method: "POST", headers: { "content-type": "application/json" }, body });
    const json = (await res.json().catch(() => undefined)) as
      | { result?: unknown; error?: { code?: unknown; message?: unknown; data?: unknown } }
      | undefined;
    if (json?.error) {
      const code = typeof json.error.code === "number" ? json.error.code : 0;
      const err = new SvmRpcError(code, String(json.error.message ?? "sendTransaction failed"), json.error.data);
      if (attempt < retries && (code === -32020 || code === -32005)) {
        await new Promise((r) => setTimeout(r, opts.retryDelayMs ?? 1000));
        continue;
      }
      throw err;
    }
    if (!res.ok) throw new SvmRpcError(0, `sendTransaction failed: HTTP ${res.status}`);
    if (typeof json?.result !== "string") throw new SvmRpcError(0, "sendTransaction returned no signature");
    return json.result;
  }
}
