/**
 * Cross-VM calls into SVM programs.
 *
 * Two pieces:
 *
 *  - The payload format of a call into an SVM program, used both by a native
 *    `MsgCrossVMCall` with `targetVm: "svm"` and, from chain v3.2.10, by an EVM
 *    contract or account calling the bridge precompile `0x0901` with target VM 2:
 *
 *        BE64(n) ‖ n × [ address(32) ‖ flags(1) ] ‖ BE64(len(data)) ‖ data
 *
 *    with flags = 1 (signer) | 2 (writable). The chain refuses unknown flag
 *    bits, short or trailing bytes. Only the caller's own address may be a
 *    signer; the chain checks that, not this encoder.
 *
 *  - The governance side of the v3.2.10 EVM bridge to the SVM: the bridge calls
 *    only programs on the crossvm allowlist (`svm:<program>`), each pinned to its
 *    code hash and last deploy slot unless the program may be listed unpinned.
 *    {@link fetchBridgeSvmProgram} reads what a proposal needs and
 *    {@link bridgeSvmAllowlistEntry} turns it into the allowlist entry and pin.
 */

import { base58, hex } from "@scure/base";

import type { FetchLike } from "../query/http";

/** The bridge precompile's target VM number for the SVM (`executeCrossVMCall(2, program, payload)`). */
export const CROSSVM_BRIDGE_TARGET_VM_SVM = 2;

/** One account an SVM instruction may touch. */
export interface SvmAccountMetaInput {
  /** Base58 address or its 32 raw bytes. */
  address: string | Uint8Array;
  isSigner?: boolean;
  isWritable?: boolean;
}

/** An account as decoded from a payload. */
export interface SvmAccountMeta {
  address: string;
  isSigner: boolean;
  isWritable: boolean;
}

function address32(a: string | Uint8Array, what: string): Uint8Array {
  const bytes = typeof a === "string" ? base58.decode(a) : a;
  if (bytes.length !== 32) throw new Error(`${what}: an SVM address is 32 bytes, got ${bytes.length}`);
  return bytes;
}

function dataBytes(d: Uint8Array | string): Uint8Array {
  if (d instanceof Uint8Array) return d;
  if (!/^0x([0-9a-fA-F]{2})*$/.test(d)) throw new Error("svm instruction data must be bytes or 0x-prefixed hex");
  return hex.decode(d.slice(2).toLowerCase());
}

function writeBe64(out: Uint8Array, at: number, n: bigint): void {
  new DataView(out.buffer, out.byteOffset, out.byteLength).setBigUint64(at, n, false);
}

/**
 * Encode the payload of a cross-VM call into an SVM program (the chain's
 * `EncodeCrossVMInstruction`).
 */
export function encodeCrossVmSvmInstruction(
  accounts: readonly SvmAccountMetaInput[],
  data: Uint8Array | string,
): Uint8Array {
  const d = dataBytes(data);
  const out = new Uint8Array(8 + accounts.length * 33 + 8 + d.length);
  writeBe64(out, 0, BigInt(accounts.length));
  let at = 8;
  accounts.forEach((m, i) => {
    out.set(address32(m.address, `accounts[${i}]`), at);
    out[at + 32] = (m.isSigner ? 1 : 0) | (m.isWritable ? 2 : 0);
    at += 33;
  });
  writeBe64(out, at, BigInt(d.length));
  out.set(d, at + 8);
  return out;
}

/** The same payload as `0x` hex, for an EVM call or `{ svm: { data } }`. */
export function encodeCrossVmSvmInstructionHex(
  accounts: readonly SvmAccountMetaInput[],
  data: Uint8Array | string,
): `0x${string}` {
  return `0x${hex.encode(encodeCrossVmSvmInstruction(accounts, data))}`;
}

/**
 * Decode a payload the way the chain does: every length checked against what
 * remains, unknown flag bits and trailing bytes refused.
 */
export function decodeCrossVmSvmInstruction(payload: Uint8Array | string): {
  accounts: SvmAccountMeta[];
  data: Uint8Array;
} {
  const p = dataBytes(payload);
  const view = new DataView(p.buffer, p.byteOffset, p.byteLength);
  if (p.length < 8) throw new Error("payload too short for the account count");
  const n = view.getBigUint64(0, false);
  const rest = p.length - 8;
  if (n > BigInt(Math.floor(rest / 33))) {
    throw new Error(`payload declares ${n} accounts but carries at most ${Math.floor(rest / 33)}`);
  }
  const accounts: SvmAccountMeta[] = [];
  let at = 8;
  for (let i = 0; i < Number(n); i++) {
    const flags = p[at + 32];
    if ((flags & ~3) !== 0) throw new Error(`account ${i} has unknown flag bits set: ${flags.toString(2).padStart(8, "0")}`);
    accounts.push({
      address: base58.encode(p.slice(at, at + 32)),
      isSigner: (flags & 1) !== 0,
      isWritable: (flags & 2) !== 0,
    });
    at += 33;
  }
  if (p.length - at < 8) throw new Error("payload too short for the data length");
  const len = view.getBigUint64(at, false);
  at += 8;
  if (len !== BigInt(p.length - at)) {
    throw new Error(`payload declares ${len} data bytes but carries ${p.length - at}`);
  }
  return { accounts, data: p.slice(at) };
}

/** Whether `program` is the canonical base58 spelling of a 32-byte address. */
export function isCanonicalSvmProgram(program: string): boolean {
  try {
    const b = base58.decode(program);
    return b.length === 32 && base58.encode(b) === program;
  } catch {
    return false;
  }
}

/** The allowlist entry of an SVM program, `svm:<canonical base58>`. */
export function bridgeSvmTarget(program: string): string {
  if (!isCanonicalSvmProgram(program)) {
    throw new Error(`${JSON.stringify(program)} is not the canonical base58 spelling of a 32-byte program address`);
  }
  return `svm:${program}`;
}

/** What `GET /qorechain/crossvm/v1/bridge_svm_program/{program}` answers (v3.2.10). */
export interface BridgeSvmProgram {
  found: boolean;
  /** A built-in program (System, SPL Token, ATA, Memo): listed unpinned only. */
  builtin: boolean;
  /** Base58; empty when the program is immutable. */
  upgradeAuthority: string;
  /** SHA-256 of the program's runnable code, hex. */
  codeHash: string;
  deploySlot: bigint;
  /** Whether the program may be listed without a pin. */
  unpinnedAllowed: boolean;
  /** The allowlist entry, `svm:<program>`. */
  target: string;
  /** `builtin`, `solana` or `legacy`. A legacy-ABI program cannot be listed. */
  abi: string;
}

/** Parse the REST answer of the bridge program query. */
export function parseBridgeSvmProgram(body: unknown): BridgeSvmProgram {
  const b = (body ?? {}) as Record<string, unknown>;
  const v = (snake: string): unknown => {
    if (b[snake] !== undefined) return b[snake];
    return b[snake.replace(/_([a-z])/g, (_, c: string) => c.toUpperCase())];
  };
  const slot = v("deploy_slot");
  return {
    found: v("found") === true,
    builtin: v("builtin") === true,
    upgradeAuthority: String(v("upgrade_authority") ?? ""),
    codeHash: String(v("code_hash") ?? "").toLowerCase(),
    deploySlot: BigInt(slot === undefined || slot === null || slot === "" ? 0 : (slot as string | number)),
    unpinnedAllowed: v("unpinned_allowed") === true,
    target: String(v("target") ?? ""),
    abi: String(v("abi") ?? ""),
  };
}

/**
 * Read what a governance proposal needs to list `program` on the EVM bridge
 * (chain v3.2.10). A node answers an error for a large program whose code
 * hash no transaction has recorded yet; retry after one does.
 */
export async function fetchBridgeSvmProgram(opts: {
  rest: string;
  program: string;
  fetch?: FetchLike;
}): Promise<BridgeSvmProgram> {
  bridgeSvmTarget(opts.program);
  const f = opts.fetch ?? (globalThis.fetch as FetchLike);
  const url = `${opts.rest.replace(/\/+$/, "")}/qorechain/crossvm/v1/bridge_svm_program/${opts.program}`;
  const res = await f(url);
  if (!res.ok) throw new Error(`bridge SVM program query failed: HTTP ${res.status} from ${url}`);
  return parseBridgeSvmProgram(await res.json());
}

/** A crossvm `BridgeTargetPin` for an SVM entry. */
export interface BridgeSvmPin {
  target: string;
  codeId: string;
  historyLen: string;
  svmCodeHash: Uint8Array;
  svmDeploySlot: string;
}

/**
 * Turn a {@link fetchBridgeSvmProgram} answer into the allowlist entry and,
 * unless the program is listed unpinned, its pin. Refuses what the chain would
 * refuse: a program that does not exist, a legacy-ABI program, a pinned
 * built-in, an unpinned program that may not be listed unpinned.
 *
 * `pin`: `"auto"` (default) pins every program except a built-in;
 * `"pinned"` / `"unpinned"` force the choice.
 */
export function bridgeSvmAllowlistEntry(
  info: BridgeSvmProgram,
  opts: { pin?: "auto" | "pinned" | "unpinned" } = {},
): { target: string; pin?: BridgeSvmPin } {
  if (!info.found) throw new Error("the address names no deployed or built-in SVM program");
  if (info.abi === "legacy") throw new Error(`${info.target}: a legacy-ABI program cannot be listed on the bridge`);
  const mode = opts.pin ?? "auto";
  const pinned = mode === "pinned" || (mode === "auto" && !info.builtin);
  if (!pinned) {
    if (!info.unpinnedAllowed) {
      throw new Error(`${info.target}: may not be listed unpinned (upgradable by a key other than governance)`);
    }
    return { target: info.target };
  }
  if (info.builtin) throw new Error(`${info.target}: a built-in program is listed unpinned only`);
  if (!/^[0-9a-f]{64}$/.test(info.codeHash)) throw new Error(`${info.target}: the query returned no 32-byte code hash`);
  return {
    target: info.target,
    pin: {
      target: info.target,
      codeId: "0",
      historyLen: "0",
      svmCodeHash: hex.decode(info.codeHash),
      svmDeploySlot: info.deploySlot.toString(),
    },
  };
}
