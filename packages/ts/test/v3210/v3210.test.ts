import { describe, it, expect, vi } from "vitest";

import {
  encodeCrossVmSvmInstruction,
  encodeCrossVmSvmInstructionHex,
  decodeCrossVmSvmInstruction,
  bridgeSvmTarget,
  isCanonicalSvmProgram,
  parseBridgeSvmProgram,
  fetchBridgeSvmProgram,
  bridgeSvmAllowlistEntry,
} from "../../src/helpers/crossvm-svm";
import { openSvmWindowMsg, parseSvmWindow } from "../../src/pqc/svm-window";
import { validateCrossVmUpdateParams, crossvmUpdateParamsFromCurrent } from "../../src/governance";
import { MsgOpenSVMWindow } from "../../src/codegen/qorechain/pqc/v1/tx";
import { MsgUpdateParams } from "../../src/codegen/qorechain/crossvm/v1/tx";

const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");
const fromHex = (h: string) => Uint8Array.from(Buffer.from(h, "hex"));

const SYSTEM = "11111111111111111111111111111111";
const A = Uint8Array.from({ length: 32 }, (_, i) => i + 1);
const B = Uint8Array.from({ length: 32 }, (_, i) => 0xff - i);
const DATA = Uint8Array.from([2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0]);
// Produced by the chain's EncodeCrossVMInstruction (x/svm/types/crossvm_payload.go).
const VECTOR =
  "0000000000000002" +
  "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20" + "03" +
  "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0" + "02" +
  "000000000000000c" + "0200000040420f0000000000";

describe("cross-VM SVM instruction payload", () => {
  it("matches the chain's encoding", () => {
    const p = encodeCrossVmSvmInstruction(
      [
        { address: A, isSigner: true, isWritable: true },
        { address: B, isWritable: true },
      ],
      DATA,
    );
    expect(hex(p)).toBe(VECTOR);
    expect(encodeCrossVmSvmInstructionHex([], new Uint8Array())).toBe("0x" + "00".repeat(16));
  });

  it("decodes what it encodes, and refuses what the chain refuses", () => {
    const d = decodeCrossVmSvmInstruction("0x" + VECTOR);
    expect(d.accounts).toHaveLength(2);
    expect(d.accounts[0].isSigner).toBe(true);
    expect(d.accounts[1]).toMatchObject({ isSigner: false, isWritable: true });
    expect(hex(d.data)).toBe(hex(DATA));
    expect(() => decodeCrossVmSvmInstruction(fromHex(VECTOR + "00"))).toThrow(/declares 12 data bytes but carries 13/);
    const badFlag = VECTOR.slice(0, 16 + 64) + "04" + VECTOR.slice(16 + 66);
    expect(() => decodeCrossVmSvmInstruction(fromHex(badFlag))).toThrow(/unknown flag bits/);
    expect(() => decodeCrossVmSvmInstruction(fromHex("00000000000000ff"))).toThrow(/declares 255 accounts/);
    expect(() => encodeCrossVmSvmInstruction([{ address: new Uint8Array(31) }], DATA)).toThrow(/32 bytes/);
  });
});

describe("bridge allowlist entries for SVM programs", () => {
  it("spells the target canonically", () => {
    expect(bridgeSvmTarget(SYSTEM)).toBe(`svm:${SYSTEM}`);
    expect(isCanonicalSvmProgram("abc")).toBe(false);
    expect(() => bridgeSvmTarget("1" + SYSTEM)).toThrow(/canonical/);
  });

  const program = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj";
  const answer = {
    found: true,
    builtin: false,
    upgrade_authority: "8NfyW2mBxZ8UMmspqXgX2Fs6fYxkZ3a3t7z5DkJ2s4ab",
    code_hash: "AB".repeat(32),
    deploy_slot: "12345",
    unpinned_allowed: false,
    target: `svm:${program}`,
    abi: "solana",
  };

  it("reads the program query and builds a pinned entry", async () => {
    const fetch = vi.fn(async (url: string) => {
      expect(url).toBe(`https://rest.example/qorechain/crossvm/v1/bridge_svm_program/${program}`);
      return new Response(JSON.stringify(answer));
    });
    const info = await fetchBridgeSvmProgram({ rest: "https://rest.example/", program, fetch: fetch as never });
    expect(info.deploySlot).toBe(12345n);
    const e = bridgeSvmAllowlistEntry(info);
    expect(e.target).toBe(`svm:${program}`);
    expect(e.pin?.svmDeploySlot).toBe("12345");
    expect(hex(e.pin!.svmCodeHash)).toBe("ab".repeat(32));
    expect(e.pin?.codeId).toBe("0");
  });

  it("refuses what the chain would refuse", () => {
    const info = parseBridgeSvmProgram(answer);
    expect(() => bridgeSvmAllowlistEntry(info, { pin: "unpinned" })).toThrow(/unpinned/);
    expect(() => bridgeSvmAllowlistEntry({ ...info, abi: "legacy" })).toThrow(/legacy-ABI/);
    expect(() => bridgeSvmAllowlistEntry({ ...info, found: false })).toThrow(/no deployed/);
    const builtin = parseBridgeSvmProgram({ ...answer, builtin: true, unpinned_allowed: true, abi: "builtin", target: `svm:${SYSTEM}` });
    expect(bridgeSvmAllowlistEntry(builtin)).toEqual({ target: `svm:${SYSTEM}` });
    expect(() => bridgeSvmAllowlistEntry(builtin, { pin: "pinned" })).toThrow(/built-in/);
  });
});

describe("crossvm MsgUpdateParams with SVM entries (v3.2.10)", () => {
  const PROG = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj";
  const base = {
    authority: "qor10d07y265gmmuvt4z0w9aw880jnsr700jx6rch9",
    maxMessageSize: 1024,
    maxQueueSize: 100,
    queueTimeoutBlocks: 100,
    enabled: true,
    bridgeAllowedTargets: [`svm:${PROG}`],
    bridgeTargetPins: [],
    maxPendingPerSender: 0,
    maxCosmosTxGas: 0,
    recordRetentionBlocks: 0,
    maxBlockWasmGas: 0,
    maxTxWasmShareBps: 0,
    maxBlockLevelWasmGas: 0,
    queueWasmReserveBps: 0,
    wasmCongestionMaxFactor: 0,
    wasmCongestionTargetBps: 0,
    maxBlockUploadBps: 0,
    maxQueueTimeoutsPerBlock: 0,
  };

  it("refuses svm: entries below v3.2.10 and admits them from it", () => {
    expect(() => validateCrossVmUpdateParams(base)).toThrow(/need chain v3.2.10/);
    expect(() => validateCrossVmUpdateParams(base, { svmBridge: true })).not.toThrow();
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeAllowedTargets: ["svm:abc"] }, { svmBridge: true }),
    ).toThrow(/invalid program address/);
  });

  it("holds SVM pins to their shape", () => {
    const target = `svm:${PROG}`;
    const pin = { target, codeId: 0, historyLen: 0, svmCodeHash: new Uint8Array(32), svmDeploySlot: 7 };
    expect(() => validateCrossVmUpdateParams({ ...base, bridgeTargetPins: [pin] }, { svmBridge: true })).not.toThrow();
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeTargetPins: [{ ...pin, codeId: 3 }] }, { svmBridge: true }),
    ).toThrow(/cannot carry a CosmWasm code/);
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeTargetPins: [{ ...pin, svmCodeHash: new Uint8Array(31) }] }, { svmBridge: true }),
    ).toThrow(/32-byte SVM code hash/);
  });

  it("checks strict CPI entries and refuses a silent drop", () => {
    const target = `svm:${PROG}`;
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeSvmStrictCpi: ["svm:other"] }, { svmBridge: true }),
    ).toThrow(/names no listed svm: entry/);
    expect(() => validateCrossVmUpdateParams({ ...base, bridgeSvmStrictCpi: [target] })).toThrow(/v3.2.10/);
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeSvmStrictCpi: [] }, { svmBridge: true, currentStrictCpi: [target] }),
    ).toThrow(/out of strict CPI mode/);
    expect(() =>
      validateCrossVmUpdateParams(
        { ...base, bridgeSvmStrictCpi: [], clearBridgeSvmStrictCpi: true },
        { svmBridge: true, currentStrictCpi: [target] },
      ),
    ).not.toThrow();
    // Delisting needs no flag.
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeAllowedTargets: [] }, { svmBridge: true, currentStrictCpi: [target] }),
    ).not.toThrow();
  });

  it("refuses strict mode for a built-in program", () => {
    const sys = `svm:${SYSTEM}`;
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeAllowedTargets: [sys], bridgeSvmStrictCpi: [sys] }, { svmBridge: true }),
    ).toThrow(/built-in/);
  });

  it("refuses relisting a delisted-strict entry without strict mode", () => {
    const target = `svm:${PROG}`;
    expect(() => validateCrossVmUpdateParams(base, { svmBridge: true, currentStrictDelisted: [target] })).toThrow(
      /taken off the allowlist while in strict CPI mode/,
    );
    expect(() =>
      validateCrossVmUpdateParams({ ...base, bridgeSvmStrictCpi: [target] }, { svmBridge: true, currentStrictDelisted: [target] }),
    ).not.toThrow();
    expect(() =>
      validateCrossVmUpdateParams(
        { ...base, clearBridgeSvmStrictCpi: true },
        { svmBridge: true, currentStrictDelisted: [target] },
      ),
    ).not.toThrow();
  });

  it("copies SVM pins and strict entries from the params in force", async () => {
    const target = `svm:${PROG}`;
    const params = {
      params: {
        max_message_size: "1024",
        max_queue_size: 100,
        queue_timeout_blocks: "100",
        enabled: true,
        bridge_allowed_targets: [target],
        bridge_target_pins: [
          { target, code_id: "0", history_len: "0", svm_code_hash: Buffer.alloc(32, 7).toString("base64"), svm_deploy_slot: "9" },
        ],
        bridge_svm_strict_cpi: [target],
      },
    };
    const fetch = vi.fn(async () => new Response(JSON.stringify(params)));
    const m = await crossvmUpdateParamsFromCurrent({
      rest: "https://rest.example",
      authority: base.authority,
      svmBridge: true,
      fetch: fetch as never,
    });
    const v = m.value as MsgUpdateParams;
    expect(v.bridgeTargetPins[0].svmDeploySlot).toBe("9");
    expect(hex(v.bridgeTargetPins[0].svmCodeHash)).toBe("07".repeat(32));
    expect(v.bridgeSvmStrictCpi).toEqual([target]);
    await expect(
      crossvmUpdateParamsFromCurrent({
        rest: "https://rest.example",
        authority: base.authority,
        svmBridge: true,
        changes: { bridgeSvmStrictCpi: [] },
        fetch: fetch as never,
      }),
    ).rejects.toThrow(/out of strict CPI mode/);
  });
});

describe("SVM window bridge budget (v3.2.10)", () => {
  const ok = {
    sender: "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d",
    svmPubkey: "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj",
    blocks: 100,
    maxTxs: 5,
    maxValue: 1_000_000,
    svmKeyProof: new Uint8Array(64).fill(1),
  };

  it("encodes fields 10 and 11, and leaves them out when unset", () => {
    const m = openSvmWindowMsg({ ...ok, bridgeMaxTxs: 3, bridgeMaxValue: 50_000 });
    const back = MsgOpenSVMWindow.decode(MsgOpenSVMWindow.encode(MsgOpenSVMWindow.fromPartial(m.value)).finish());
    expect(back.bridgeMaxTxs).toBe("3");
    expect(back.bridgeMaxValue).toBe("50000");
    const plain = MsgOpenSVMWindow.encode(MsgOpenSVMWindow.fromPartial(openSvmWindowMsg(ok).value)).finish();
    expect(plain[plain.length - 66]).toBe(0x3a); // ends with field 7, the proof
  });

  it("checks the bridge budget covers the flat fee", () => {
    expect(() => openSvmWindowMsg({ ...ok, bridgeMaxTxs: 3, bridgeMaxValue: 4000, svmFlatFee: 1400 })).toThrow(/4200 uqor/);
    expect(() => openSvmWindowMsg({ ...ok, bridgeMaxTxs: 3, bridgeMaxValue: 4200, svmFlatFee: 1400 })).not.toThrow();
  });

  it("reads the bridge budget from the window query", () => {
    const w = parseSvmWindow({ found: true, bridge_max_txs: "3", bridge_used_txs: "1", bridge_max_value: "5000", bridge_used_value: "1400" });
    expect(w.bridgeRemainingTxs).toBe(2n);
    expect(w.bridgeRemainingValue).toBe(3600n);
    expect(parseSvmWindow({ found: true }).bridgeMaxTxs).toBe(0n);
  });
});

describe("detecting the SVM bridge (v3.2.10)", () => {
  const feat = (list: unknown[]) => new Response(JSON.stringify({ features: list }));
  it("reads the protocol switch first", async () => {
    const { isCrossVmBridgeSvmEnabled } = await import("../../src/governance");
    const on = vi.fn(async () => feat([{ name: "crossvm-bridge-svm", enabled: true }]));
    expect(await isCrossVmBridgeSvmEnabled({ rest: "https://a.example", fetch: on as never })).toBe(true);
    const off = vi.fn(async () => feat([{ name: "crossvm-bridge-svm", enabled: false }]));
    expect(await isCrossVmBridgeSvmEnabled({ rest: "https://b.example", fetch: off as never })).toBe(false);
  });

  it("falls back to the exact v3.2.10 plan only when the switch is not listed", async () => {
    const { isCrossVmBridgeSvmEnabled } = await import("../../src/governance");
    const urls: string[] = [];
    const f = vi.fn(async (url: string) => {
      urls.push(url);
      if (url.includes("protocol_features")) return feat([]);
      return new Response(JSON.stringify({ height: url.includes("v3.2.10") ? "123" : "0" }));
    });
    expect(await isCrossVmBridgeSvmEnabled({ rest: "https://c.example", fetch: f as never })).toBe(true);
    expect(urls.some((u) => u.includes("applied_plan/v3.2.10"))).toBe(true);
  });

  it("does not guess when the network cannot be asked", async () => {
    const { isCrossVmBridgeSvmEnabled } = await import("../../src/governance");
    const f = vi.fn(async () => new Response("boom", { status: 500 }));
    await expect(isCrossVmBridgeSvmEnabled({ rest: "https://d.example", fetch: f as never })).rejects.toThrow();
  });
});
