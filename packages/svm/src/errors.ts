/**
 * Human-readable decoding of SVM (Solana-compatible) transaction errors.
 *
 * `@solana/web3.js` throws a `SendTransactionError` (and related shapes) whose
 * useful detail - the failing instruction index, a program's custom error code,
 * and the program logs - is spread across several fields that differ slightly
 * between library versions. {@link decodeSvmError} reads those fields
 * structurally (so it works across versions) and produces a flat summary with
 * the program logs and, where present, the failing instruction index.
 */

/** A decoded SVM error. */
export interface DecodedSvmError {
  /** A readable summary message. */
  message: string;
  /** A short, stable kind discriminator. */
  kind: "instruction_error" | "simulation" | "send" | "unknown";
  /** Zero-based index of the failing instruction, when determinable. */
  instructionIndex?: number;
  /** A program's custom error code, when present in the logs. */
  customErrorCode?: number;
  /** The program logs, when available. */
  logs?: string[];
}

/** Read the program logs from the various shapes web3.js uses. */
function extractLogs(err: unknown): string[] | undefined {
  const e = err as { logs?: unknown; transactionLogs?: unknown };
  const logs = e?.logs ?? e?.transactionLogs;
  if (Array.isArray(logs)) return logs as string[];
  return undefined;
}

/** Read a base message from the various shapes web3.js uses. */
function extractMessage(err: unknown): string {
  const e = err as { transactionMessage?: unknown; message?: unknown };
  if (typeof e?.transactionMessage === "string" && e.transactionMessage) {
    return e.transactionMessage;
  }
  if (typeof e?.message === "string" && e.message) return e.message;
  return String(err);
}

/**
 * Parse the failing instruction index and a custom program error code from the
 * program logs, if either is present.
 *
 * Logs commonly contain a line like:
 *   "Program <id> failed: custom program error: 0x1"
 * and the instruction index can appear as "Error processing Instruction 2:".
 */
function parseFromLogs(logs: string[] | undefined): {
  instructionIndex?: number;
  customErrorCode?: number;
} {
  if (!logs) return {};
  let instructionIndex: number | undefined;
  let customErrorCode: number | undefined;
  for (const line of logs) {
    const instr = /instruction\s+#?(\d+)/i.exec(line);
    if (instr) instructionIndex = Number(instr[1]);
    const custom = /custom program error:\s*(0x[0-9a-fA-F]+|\d+)/i.exec(line);
    if (custom) {
      customErrorCode = custom[1].startsWith("0x")
        ? parseInt(custom[1], 16)
        : Number(custom[1]);
    }
  }
  return { instructionIndex, customErrorCode };
}

/**
 * Decode an SVM error thrown by `@solana/web3.js` into a readable, structured
 * form.
 *
 * @param error - The thrown error (a `SendTransactionError` or any value).
 */
export function decodeSvmError(error: unknown): DecodedSvmError {
  const logs = extractLogs(error);
  const base = extractMessage(error);
  const { instructionIndex, customErrorCode } = parseFromLogs(logs);

  const name = (error as { name?: string })?.name;
  const isSendError =
    name === "SendTransactionError" ||
    /simulation failed|transaction simulation/i.test(base);

  const parts: string[] = [base];
  if (instructionIndex !== undefined) {
    parts.push(`(failing instruction #${instructionIndex})`);
  }
  if (customErrorCode !== undefined) {
    parts.push(`(custom program error ${customErrorCode})`);
  }

  let kind: DecodedSvmError["kind"];
  if (customErrorCode !== undefined || instructionIndex !== undefined) {
    kind = "instruction_error";
  } else if (isSendError) {
    kind = "simulation";
  } else if (error instanceof Error) {
    kind = "send";
  } else {
    kind = "unknown";
  }

  return {
    message: parts.join(" "),
    kind,
    instructionIndex,
    customErrorCode,
    logs,
  };
}

/** Gateway JSON-RPC: the node is starting and has no committed state yet; retry shortly. */
export const SVM_RPC_NODE_STARTING = -32020;
/** Gateway JSON-RPC: node busy, or the fee payer's / client's share of the relay quota is used; retry later. */
export const SVM_RPC_BUSY = -32005;
/** Gateway JSON-RPC: the transaction's priority price does not cover its carrier fee (`data` carries the quote). */
export const SVM_RPC_INSUFFICIENT_PRIORITY_FEE = -32002;

/**
 * A JSON-RPC error from the SVM gateway with its `code` and `data` kept
 * (`@solana/web3.js` keeps only the message and the logs of a failed send).
 */
export class SvmRpcError extends Error {
  readonly code: number;
  readonly data: unknown;
  constructor(code: number, message: string, data?: unknown) {
    super(message);
    this.name = "SvmRpcError";
    this.code = code;
    this.data = data;
  }
}

/** The least priority price the gateway will relay a transaction at. */
export interface SvmFeeQuote {
  /** Micro-lamports per compute unit; set it with `setComputeUnitPrice`. */
  computeUnitPrice: bigint;
  /** The compute-unit limit the quote assumes; set it with `setComputeUnitLimit`. */
  computeUnitLimit?: number;
  /** The carrier fee in lamports. */
  carrierFeeLamports?: bigint;
  /** The whole fee in lamports. */
  feeLamports?: bigint;
}

function errorObjects(err: unknown): Record<string, unknown>[] {
  const out: Record<string, unknown>[] = [];
  let cur: unknown = err;
  for (let i = 0; i < 4 && cur && typeof cur === "object"; i++) {
    const o = cur as Record<string, unknown>;
    out.push(o);
    if (o.error && typeof o.error === "object") out.push(o.error as Record<string, unknown>);
    cur = o.cause;
  }
  return out;
}

function toBigInt(v: unknown): bigint | undefined {
  if (typeof v === "bigint") return v;
  if (typeof v === "number" && Number.isFinite(v)) return BigInt(Math.trunc(v));
  if (typeof v === "string" && /^\d+$/.test(v.trim())) return BigInt(v.trim());
  return undefined;
}

/** The JSON-RPC error code of a gateway error, when it carries one. */
export function svmRpcErrorCode(err: unknown): number | undefined {
  for (const o of errorObjects(err)) {
    if (typeof o.code === "number") return o.code;
  }
  return undefined;
}

/** Whether retrying later may succeed: the node is starting (-32020) or busy / over quota (-32005). */
export function isRetryableSvmError(err: unknown): boolean {
  const code = svmRpcErrorCode(err);
  return code === SVM_RPC_NODE_STARTING || code === SVM_RPC_BUSY;
}

/**
 * Read the gateway's fee quote from a refused send (`data.computeUnitPrice`
 * and friends). Read the structured data, never the message text. Returns
 * `undefined` when the error carries no quote.
 */
export function readSvmFeeQuote(err: unknown): SvmFeeQuote | undefined {
  for (const o of errorObjects(err)) {
    const data = o.data as Record<string, unknown> | undefined;
    if (!data || typeof data !== "object") continue;
    const price = toBigInt(data.computeUnitPrice);
    if (price === undefined) continue;
    const limit = toBigInt(data.computeUnitLimit);
    return {
      computeUnitPrice: price,
      computeUnitLimit: limit === undefined ? undefined : Number(limit),
      carrierFeeLamports: toBigInt(data.carrierFeeLamports),
      feeLamports: toBigInt(data.feeLamports),
    };
  }
  return undefined;
}
