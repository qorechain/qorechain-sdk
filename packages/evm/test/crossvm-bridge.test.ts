import { describe, it, expect } from "vitest";
import { decodeFunctionData, encodeFunctionResult, toHex } from "viem";

import {
  IQORE_CROSSVM_ABI,
  BRIDGE_TARGET_VM,
  encodeSvmInstruction,
  bridgeSvmCallData,
  bridgeSvmCallRequest,
  decodeBridgeAnswer,
  PRECOMPILE_ADDRESSES,
} from "../src/index";

const SYSTEM = "11111111111111111111111111111111";
const A = Uint8Array.from({ length: 32 }, (_, i) => i + 1);
const B = Uint8Array.from({ length: 32 }, (_, i) => 0xff - i);
const DATA = Uint8Array.from([2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0]);
// Produced by the chain's EncodeCrossVMInstruction (x/svm/types/crossvm_payload.go).
const VECTOR =
  "0x0000000000000002" +
  "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20" + "03" +
  "fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0" + "02" +
  "000000000000000c" + "0200000040420f0000000000";

describe("cross-VM bridge to the SVM (v3.2.10)", () => {
  it("encodes the SVM instruction as the chain does", () => {
    const p = encodeSvmInstruction(
      [
        { address: A, isSigner: true, isWritable: true },
        { address: B, isWritable: true },
      ],
      DATA,
    );
    expect(p).toBe(VECTOR);
    expect(encodeSvmInstruction([], "0x")).toBe(`0x${"00".repeat(16)}`);
  });

  it("decodes base58 addresses, leading zero bytes included", () => {
    const p = encodeSvmInstruction([{ address: SYSTEM, isWritable: true }], "0x01");
    expect(p).toBe(`0x0000000000000001${"00".repeat(32)}020000000000000001` + "01");
  });

  it("builds executeCrossVMCall(2, program, payload) to 0x0901 with no value", () => {
    const req = bridgeSvmCallRequest({ program: SYSTEM, accounts: [{ address: A, isSigner: true, isWritable: true }], data: DATA });
    expect(req.to).toBe(PRECOMPILE_ADDRESSES.crossVmBridge);
    expect(req.value).toBe(0n);
    const { functionName, args } = decodeFunctionData({ abi: IQORE_CROSSVM_ABI, data: req.data });
    expect(functionName).toBe("executeCrossVMCall");
    expect(args[0]).toBe(BRIDGE_TARGET_VM.svm);
    expect(args[1]).toBe(SYSTEM);
    expect(args[2]).toBe(encodeSvmInstruction([{ address: A, isSigner: true, isWritable: true }], DATA));
  });

  it("refuses a non-canonical program and a short address", () => {
    expect(() => bridgeSvmCallData({ program: "1" + SYSTEM, accounts: [], data: "0x" })).toThrow(/canonical/);
    expect(() => bridgeSvmCallData({ program: "0OIl", accounts: [], data: "0x" })).toThrow();
    expect(() => encodeSvmInstruction([{ address: new Uint8Array(31) }], "0x")).toThrow(/32 bytes/);
  });

  it("decodes the ABI bytes answer", () => {
    const ret = toHex(Uint8Array.from([1, 2, 3]));
    const encoded = encodeFunctionResult({ abi: IQORE_CROSSVM_ABI, functionName: "executeCrossVMCall", result: ret });
    expect(decodeBridgeAnswer(encoded)).toBe(ret);
  });
});
