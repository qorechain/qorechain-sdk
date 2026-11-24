/**
 * The cross-VM bridge precompile `0x0901`:
 * `executeCrossVMCall(uint8 targetVM, string targetContract, bytes payload) returns (bytes)`.
 *
 * Target VM 1 is CosmWasm. From chain v3.2.10, target VM 2 is the SVM: an EVM
 * contract (acting as itself) or an account (within its SVM window's bridge
 * budget) calls a program on the crossvm allowlist. The payload is an SVM
 * instruction with its accounts ({@link encodeSvmInstruction}); the answer is
 * the program's return data as ABI `bytes`. A refusal reverts with an
 * `Error(string)` reason.
 *
 * The call is synchronous, carries no value, and may not be a STATICCALL or a
 * DELEGATECALL. An account caller also needs a live EVM window that lists
 * `0x0901`.
 */

import {
  decodeFunctionResult,
  encodeFunctionData,
  toHex,
  type Address,
  type Hex,
} from "viem";

import { PRECOMPILE_ADDRESSES } from "./precompiles";

// Minimal base58 (Bitcoin alphabet) so this package needs no extra dependency.
const ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";

function b58decode(s: string): Uint8Array {
  let n = 0n;
  for (const c of s) {
    const v = ALPHABET.indexOf(c);
    if (v < 0) throw new Error(`invalid base58 character ${JSON.stringify(c)}`);
    n = n * 58n + BigInt(v);
  }
  const bytes: number[] = [];
  while (n > 0n) {
    bytes.unshift(Number(n % 256n));
    n /= 256n;
  }
  for (const c of s) {
    if (c !== "1") break;
    bytes.unshift(0);
  }
  return Uint8Array.from(bytes);
}

function b58encode(b: Uint8Array): string {
  let n = 0n;
  for (const x of b) n = n * 256n + BigInt(x);
  let out = "";
  while (n > 0n) {
    out = ALPHABET[Number(n % 58n)] + out;
    n /= 58n;
  }
  for (const x of b) {
    if (x !== 0) break;
    out = "1" + out;
  }
  return out;
}

/** `IQoreCrossVM` as the chain publishes it. */
export const IQORE_CROSSVM_ABI = [
  {
    type: "function",
    name: "executeCrossVMCall",
    stateMutability: "nonpayable",
    inputs: [
      { name: "targetVM", type: "uint8", internalType: "uint8" },
      { name: "targetContract", type: "string", internalType: "string" },
      { name: "payload", type: "bytes", internalType: "bytes" },
    ],
    outputs: [{ name: "result", type: "bytes", internalType: "bytes" }],
  },
] as const;

/** Bridge target VM numbers. */
export const BRIDGE_TARGET_VM = { cosmwasm: 1, svm: 2 } as const;

/** One account an SVM instruction may touch. */
export interface SvmInstructionAccount {
  /** Base58 address or its 32 raw bytes. */
  address: string | Uint8Array;
  /** Only the calling contract's or account's own address may be a signer. */
  isSigner?: boolean;
  isWritable?: boolean;
}

function bytesOf(d: Uint8Array | Hex): Uint8Array {
  if (d instanceof Uint8Array) return d;
  if (!/^0x([0-9a-fA-F]{2})*$/.test(d)) throw new Error("expected bytes or 0x-prefixed hex");
  const out = new Uint8Array((d.length - 2) / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(d.slice(2 + i * 2, 4 + i * 2), 16);
  return out;
}

/**
 * Encode an SVM instruction for the bridge (the chain's
 * `EncodeCrossVMInstruction`):
 * `BE64(n) ‖ n × [address(32) ‖ flags(1)] ‖ BE64(len) ‖ data`,
 * flags = 1 (signer) | 2 (writable).
 */
export function encodeSvmInstruction(accounts: readonly SvmInstructionAccount[], data: Uint8Array | Hex): Hex {
  const d = bytesOf(data);
  const out = new Uint8Array(8 + accounts.length * 33 + 8 + d.length);
  const view = new DataView(out.buffer);
  view.setBigUint64(0, BigInt(accounts.length), false);
  let at = 8;
  accounts.forEach((m, i) => {
    const a = typeof m.address === "string" ? b58decode(m.address) : m.address;
    if (a.length !== 32) throw new Error(`accounts[${i}]: an SVM address is 32 bytes, got ${a.length}`);
    out.set(a, at);
    out[at + 32] = (m.isSigner ? 1 : 0) | (m.isWritable ? 2 : 0);
    at += 33;
  });
  view.setBigUint64(at, BigInt(d.length), false);
  out.set(d, at + 8);
  return toHex(out);
}

function canonicalProgram(program: string): string {
  let ok = false;
  try {
    const b = b58decode(program);
    ok = b.length === 32 && b58encode(b) === program;
  } catch {
    ok = false;
  }
  if (!ok) throw new Error(`${JSON.stringify(program)} is not the canonical base58 spelling of a 32-byte program address`);
  return program;
}

/** Calldata for `executeCrossVMCall(2, program, payload)` (chain v3.2.10). */
export function bridgeSvmCallData(opts: {
  program: string;
  accounts: readonly SvmInstructionAccount[];
  data: Uint8Array | Hex;
}): Hex {
  return encodeFunctionData({
    abi: IQORE_CROSSVM_ABI,
    functionName: "executeCrossVMCall",
    args: [BRIDGE_TARGET_VM.svm, canonicalProgram(opts.program), encodeSvmInstruction(opts.accounts, opts.data)],
  });
}

/**
 * A transaction request for a direct bridge call from an account: send it with
 * viem's `sendTransaction` (no value: the bridge refuses one). Contracts call
 * `IQoreCrossVM(0x0901).executeCrossVMCall(2, program, payload)` with the
 * payload from {@link encodeSvmInstruction}.
 *
 * Gas: set the limit near `estimateGas` (about 1.1x), not far above it. The
 * chain charges at least half of the gas limit whatever the call uses, so an
 * oversized limit is paid for.
 */
export function bridgeSvmCallRequest(opts: {
  program: string;
  accounts: readonly SvmInstructionAccount[];
  data: Uint8Array | Hex;
}): { to: Address; data: Hex; value: bigint } {
  return { to: PRECOMPILE_ADDRESSES.crossVmBridge, data: bridgeSvmCallData(opts), value: 0n };
}

/** Decode the bridge's answer (ABI `bytes`) to the callee's raw return data. */
export function decodeBridgeAnswer(returnData: Hex): Hex {
  return decodeFunctionResult({ abi: IQORE_CROSSVM_ABI, functionName: "executeCrossVMCall", data: returnData });
}
