import { describe, it, expect } from "vitest";
import { BaseError, decodeFunctionData, keccak256, toBytes, toHex } from "viem";

import {
  IQORE_CROSSVM_ABI,
  CROSSVM_SELECTORS,
  CROSSVM_CALLBACK_BIT,
  CrossVmTargetVmError,
  crossVmCallData,
  crossVmCallWithCallbackData,
  bridgeSvmCallData,
  bridgeSvmCallRequest,
  decodeBridgeAnswer,
  decodeEvmError,
  encodeSvmInstruction,
  EVM_TX_GAS_CAP,
  PRECOMPILE_ADDRESSES,
} from "../src/index";

// Produced with `cast calldata "<sig>" 1 "qor1contract" 0x7b7d` (Foundry).
const TAIL =
  "0000000000000000000000000000000000000000000000000000000000000001" +
  "0000000000000000000000000000000000000000000000000000000000000060" +
  "00000000000000000000000000000000000000000000000000000000000000a0" +
  "000000000000000000000000000000000000000000000000000000000000000c" +
  "716f7231636f6e74726163740000000000000000000000000000000000000000" +
  "0000000000000000000000000000000000000000000000000000000000000002" +
  "7b7d000000000000000000000000000000000000000000000000000000000000";

describe("cross-VM callback method (chain v3.3.0)", () => {
  it("selectors are the keccak of the signatures", () => {
    const sel = (s: string) => keccak256(toBytes(s)).slice(0, 10);
    expect(sel("executeCrossVMCall(uint8,string,bytes)")).toBe("0x3c11078c");
    expect(sel("executeCrossVMCallWithCallback(uint8,string,bytes)")).toBe("0xe152b7a0");
    expect(CROSSVM_SELECTORS).toEqual({
      executeCrossVMCall: "0x3c11078c",
      executeCrossVMCallWithCallback: "0xe152b7a0",
    });
  });

  it("encodes both methods byte for byte", () => {
    const args = { targetVM: 1, targetContract: "qor1contract", payload: "0x7b7d" as const };
    expect(crossVmCallData(args)).toBe(`0x3c11078c${TAIL}`);
    expect(crossVmCallWithCallbackData(args)).toBe(`0xe152b7a0${TAIL}`);
    expect(crossVmCallWithCallbackData({ ...args, payload: Uint8Array.from([0x7b, 0x7d]) })).toBe(`0xe152b7a0${TAIL}`);
    const { functionName } = decodeFunctionData({ abi: IQORE_CROSSVM_ABI, data: crossVmCallWithCallbackData(args) });
    expect(functionName).toBe("executeCrossVMCallWithCallback");
  });

  it("refuses bit 0x80 on executeCrossVMCall and names the callback method", () => {
    expect(CROSSVM_CALLBACK_BIT).toBe(0x80);
    for (const vm of [0x81, 0x82, 0x80, 0xff]) {
      let err: unknown;
      try {
        crossVmCallData({ targetVM: vm, targetContract: "qor1contract", payload: "0x" });
      } catch (e) {
        err = e;
      }
      expect(err).toBeInstanceOf(CrossVmTargetVmError);
      expect((err as CrossVmTargetVmError).kind).toBe("crossvm_callback_bit");
      expect((err as CrossVmTargetVmError).targetVM).toBe(vm);
      expect((err as Error).message).toMatch(/executeCrossVMCallWithCallback/);
    }
  });

  it("the callback method takes target VM 1 or 2 only", () => {
    for (const vm of [0, 3, 0x81, 0x82, 256, -1, 1.5]) {
      let err: unknown;
      try {
        crossVmCallWithCallbackData({ targetVM: vm, targetContract: "qor1contract", payload: "0x" });
      } catch (e) {
        err = e;
      }
      expect(err).toBeInstanceOf(CrossVmTargetVmError);
      expect((err as CrossVmTargetVmError).kind).toBe("crossvm_callback_target_vm");
    }
    expect(crossVmCallWithCallbackData({ targetVM: 2, targetContract: "x", payload: "0x" }).slice(0, 10)).toBe("0xe152b7a0");
  });

  it("executeCrossVMCall still refuses a target VM outside uint8", () => {
    expect(() => crossVmCallData({ targetVM: 256, targetContract: "x", payload: "0x" })).toThrow(CrossVmTargetVmError);
    expect(() => crossVmCallData({ targetVM: -1, targetContract: "x", payload: "0x" })).toThrow(CrossVmTargetVmError);
  });

  it("the SVM helpers take callback: true", () => {
    const SYSTEM = "11111111111111111111111111111111";
    const opts = { program: SYSTEM, accounts: [], data: "0x01" as const };
    const plain = bridgeSvmCallData(opts);
    const cb = bridgeSvmCallData({ ...opts, callback: true });
    expect(plain.slice(0, 10)).toBe("0x3c11078c");
    expect(cb).toBe(`0xe152b7a0${plain.slice(10)}`);
    const req = bridgeSvmCallRequest({ ...opts, callback: true });
    expect(req).toEqual({ to: PRECOMPILE_ADDRESSES.crossVmBridge, data: cb, value: 0n });
    const { args } = decodeFunctionData({ abi: IQORE_CROSSVM_ABI, data: cb });
    expect(args[2]).toBe(encodeSvmInstruction([], "0x01"));
  });

  it("decodes the answer of either method", () => {
    const answer = `0x${"0".repeat(62)}20${"0".repeat(62)}02abcd${"0".repeat(60)}` as const;
    expect(decodeBridgeAnswer(answer)).toBe("0xabcd");
    expect(toHex(0)).toBe("0x0");
  });
});

describe("EVM gas cap answer (chain v3.3.0)", () => {
  it("is 16,777,216", () => {
    expect(EVM_TX_GAS_CAP).toBe(16_777_216n);
  });

  it("decodeEvmError names the cap for 'gas required exceeds allowance'", () => {
    const viemErr = new BaseError("Execution reverted", {
      cause: new BaseError("gas required exceeds allowance (16777216)"),
    });
    const d = decodeEvmError(viemErr);
    expect(d.kind).toBe("gas_cap_exceeded");
    expect(d.message).toMatch(/16,777,216/);
    const plain = decodeEvmError(new Error("RPC error: gas required exceeds allowance (16777216)"));
    expect(plain.kind).toBe("gas_cap_exceeded");
    expect(decodeEvmError(new Error("nonce too low")).kind).toBe("rpc");
  });
});

describe("simulateWithRiskScore and the gas cap", () => {
  it("throws EvmGasCapExceededError when estimateGas answers the cap", async () => {
    const { simulateWithRiskScore, EvmGasCapExceededError } = await import("../src/index");
    const client = {
      estimateGas: async () => {
        throw new BaseError("Estimate gas failed", { cause: new BaseError("gas required exceeds allowance (16777216)") });
      },
      call: async () => ({ data: `0x${"0".repeat(64 * 4)}` }),
      getCode: async () => "0x",
    };
    const p = simulateWithRiskScore(client as never, {
      from: "0x0000000000000000000000000000000000000001",
      to: "0x0000000000000000000000000000000000000002",
      data: "0x12345678",
    });
    await expect(p).rejects.toBeInstanceOf(EvmGasCapExceededError);
    await expect(p).rejects.toMatchObject({ kind: "evm_gas_cap_exceeded", cap: 16_777_216n });
  });
});
