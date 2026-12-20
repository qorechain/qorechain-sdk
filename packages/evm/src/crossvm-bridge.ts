/**
 * The cross-VM bridge precompile `0x0901`:
 * `executeCrossVMCall(uint8 targetVM, string targetContract, bytes payload) returns (bytes)`
 * and, from chain v3.3.0,
 * `executeCrossVMCallWithCallback(uint8 targetVM, string targetContract, bytes payload) returns (bytes)`.
 *
 * The precompile answers only once governance has opened it on the network
 * (its address in the active precompiles and the target on the bridge
 * allowlist). On mainnet it is closed at the v3.3.0 upgrade and opens through
 * a later governance vote; a call to a closed precompile returns empty data.
 *
 * A contract that must be callable by the chain below its call (a swap or
 * flash-loan callback from a CosmWasm contract or an SVM program) calls
 * `executeCrossVMCallWithCallback` (selector `0xe152b7a0`), targetVM 1
 * (CosmWasm) or 2 (SVM), and must be written to be reentered. Setting bit 0x80
 * in targetVM on `executeCrossVMCall` (0x81, 0x82), which earlier builds used to
 * ask for a callback, is refused by the network from v3.3.0, and the encoders
 * here refuse it with a {@link CrossVmTargetVmError}.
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
  {
    type: "function",
    name: "executeCrossVMCallWithCallback",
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

/** The 4-byte selectors of the bridge methods. */
export const CROSSVM_SELECTORS = {
  executeCrossVMCall: "0x3c11078c",
  executeCrossVMCallWithCallback: "0xe152b7a0",
} as const;

/**
 * The bit earlier builds set in targetVM to ask for a callback. From chain
 * v3.3.0 the network refuses it; use `executeCrossVMCallWithCallback`.
 */
export const CROSSVM_CALLBACK_BIT = 0x80;

/** Thrown by the bridge encoders for a targetVM the network would refuse. */
export class CrossVmTargetVmError extends Error {
  constructor(
    /**
     * `crossvm_callback_bit`: targetVM sets bit 0x80 on `executeCrossVMCall`.
     * `crossvm_callback_target_vm`: the callback method takes 1 or 2 only, or
     * targetVM is not a uint8.
     */
    readonly kind: "crossvm_callback_bit" | "crossvm_callback_target_vm",
    /** The targetVM that was passed. */
    readonly targetVM: number,
    message: string,
  ) {
    super(message);
    this.name = "CrossVmTargetVmError";
    Object.setPrototypeOf(this, CrossVmTargetVmError.prototype);
  }
}

/** Arguments of either bridge method. */
export interface CrossVmCallArgs {
  /** 1 = CosmWasm, 2 = SVM. */
  targetVM: number;
  /** The target: a CosmWasm `qor1...` address or a base58 SVM program. */
  targetContract: string;
  /** The payload: a JSON execute message (CosmWasm) or an encoded SVM instruction. */
  payload: Uint8Array | Hex;
}

function checkUint8(targetVM: number): void {
  if (!Number.isInteger(targetVM) || targetVM < 0 || targetVM > 0xff) {
    throw new CrossVmTargetVmError(
      "crossvm_callback_target_vm",
      targetVM,
      `targetVM ${String(targetVM)} is not a uint8; use 1 (CosmWasm) or 2 (SVM)`,
    );
  }
}

/**
 * Calldata for `executeCrossVMCall(targetVM, targetContract, payload)`.
 *
 * @throws {@link CrossVmTargetVmError} (`crossvm_callback_bit`) when targetVM
 *   sets bit 0x80: the network refuses 0x81 / 0x82 from v3.3.0; call
 *   {@link crossVmCallWithCallbackData} instead.
 */
export function crossVmCallData(args: CrossVmCallArgs): Hex {
  checkUint8(args.targetVM);
  if (args.targetVM & CROSSVM_CALLBACK_BIT) {
    throw new CrossVmTargetVmError(
      "crossvm_callback_bit",
      args.targetVM,
      `targetVM 0x${args.targetVM.toString(16)} sets bit 0x80, which the network refuses from chain v3.3.0; ` +
        "to be called back, call executeCrossVMCallWithCallback with targetVM 1 (CosmWasm) or 2 (SVM)",
    );
  }
  return encodeFunctionData({
    abi: IQORE_CROSSVM_ABI,
    functionName: "executeCrossVMCall",
    args: [args.targetVM, args.targetContract, toHex(bytesOf(args.payload))],
  });
}

/**
 * Calldata for `executeCrossVMCallWithCallback(targetVM, targetContract,
 * payload)` (chain v3.3.0): the same call, by a contract that the chain may
 * call back below it. Only a contract written to be reentered should use it.
 *
 * @throws {@link CrossVmTargetVmError} (`crossvm_callback_target_vm`) unless
 *   targetVM is 1 (CosmWasm) or 2 (SVM).
 */
export function crossVmCallWithCallbackData(args: CrossVmCallArgs): Hex {
  if (args.targetVM !== BRIDGE_TARGET_VM.cosmwasm && args.targetVM !== BRIDGE_TARGET_VM.svm) {
    throw new CrossVmTargetVmError(
      "crossvm_callback_target_vm",
      args.targetVM,
      `executeCrossVMCallWithCallback takes targetVM 1 (CosmWasm) or 2 (SVM), got ${String(args.targetVM)}`,
    );
  }
  return encodeFunctionData({
    abi: IQORE_CROSSVM_ABI,
    functionName: "executeCrossVMCallWithCallback",
    args: [args.targetVM, args.targetContract, toHex(bytesOf(args.payload))],
  });
}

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

/** Options of {@link bridgeSvmCallData} and {@link bridgeSvmCallRequest}. */
export interface BridgeSvmCallOptions {
  program: string;
  accounts: readonly SvmInstructionAccount[];
  data: Uint8Array | Hex;
  /**
   * Use `executeCrossVMCallWithCallback` (chain v3.3.0) so the program may
   * call the calling contract back. Default `false`.
   */
  callback?: boolean;
}

/**
 * Calldata for `executeCrossVMCall(2, program, payload)` (chain v3.2.10), or
 * `executeCrossVMCallWithCallback(2, program, payload)` with `callback: true`.
 */
export function bridgeSvmCallData(opts: BridgeSvmCallOptions): Hex {
  const args: CrossVmCallArgs = {
    targetVM: BRIDGE_TARGET_VM.svm,
    targetContract: canonicalProgram(opts.program),
    payload: encodeSvmInstruction(opts.accounts, opts.data),
  };
  return opts.callback ? crossVmCallWithCallbackData(args) : crossVmCallData(args);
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
export function bridgeSvmCallRequest(opts: BridgeSvmCallOptions): { to: Address; data: Hex; value: bigint } {
  return { to: PRECOMPILE_ADDRESSES.crossVmBridge, data: bridgeSvmCallData(opts), value: 0n };
}

/** Decode the bridge's answer (ABI `bytes`, the same for both methods) to the callee's raw return data. */
export function decodeBridgeAnswer(returnData: Hex): Hex {
  return decodeFunctionResult({ abi: IQORE_CROSSVM_ABI, functionName: "executeCrossVMCall", data: returnData });
}
