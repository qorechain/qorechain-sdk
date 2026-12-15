import { describe, it, expect } from "vitest";
import {
  ACCOUNT_PREFIX,
  VALIDATOR_PREFIX,
  CONSENSUS_PREFIX,
  validateAccountAddress,
  validateValidatorAddress,
  validateConsensusAddress,
  isValidAccountAddress,
  isValidValidatorAddress,
  isValidConsensusAddress,
  qorToEvm,
  evmToQor,
  bech32ToHex,
  hexToBech32,
  isValidBech32,
} from "../../src/utils/address";
import * as sdk from "../../src/index";

// Payload bytes 0x01..0x14 (20 bytes) or 0x00..0x1f (32 bytes); shared with the other SDKs' tests.
const ACC20 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const ACC32 = "qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x";
const ACC21 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5wh9dcc";
const ACC19 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yych96wtu";
const ACC33 = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5tpwxqergd3c8g7ruszzpuh7xn";
const VAL20 = "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws";
const VAL32 = "qorvaloper1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0sqge8sq";
const CONS20 = "qorvalcons1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5rlztz3";
const COSMOS20 = "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu";
const ACC20_M = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc574t3ku"; // bech32m checksum
const ACC20_BADCK = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman8";
const ACC20_MIXED = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7";
const EVM20 = "0x0102030405060708090a0b0c0d0e0f1011121314";

const seq = (n: number, start: number) => Uint8Array.from({ length: n }, (_, i) => start + i);

describe("strict address helpers", () => {
  it("exports the prefixes and helpers", () => {
    expect([ACCOUNT_PREFIX, VALIDATOR_PREFIX, CONSENSUS_PREFIX]).toEqual(["qor", "qorvaloper", "qorvalcons"]);
    for (const name of [
      "validateAccountAddress",
      "validateValidatorAddress",
      "validateConsensusAddress",
      "isValidAccountAddress",
      "isValidValidatorAddress",
      "isValidConsensusAddress",
    ]) {
      expect(sdk).toHaveProperty(name);
    }
  });

  it("accounts: qor, 20 or 32 bytes, all lower or all upper case", () => {
    expect(validateAccountAddress(ACC20)).toEqual(seq(20, 1));
    expect(validateAccountAddress(ACC32)).toEqual(seq(32, 0));
    expect(validateAccountAddress(ACC20.toUpperCase())).toEqual(seq(20, 1));
    for (const bad of [ACC19, ACC21, ACC33, VAL20, CONS20, COSMOS20, ACC20_M, ACC20_BADCK, ACC20_MIXED, "", "qor1", EVM20]) {
      expect(() => validateAccountAddress(bad), bad).toThrow();
      expect(isValidAccountAddress(bad)).toBe(false);
    }
    expect(isValidAccountAddress(undefined as unknown as string)).toBe(false);
    expect(() => validateAccountAddress(ACC21)).toThrow(/21 bytes/);
    expect(() => validateAccountAddress(VAL20)).toThrow(/"qor"/);
  });

  it("validators: qorvaloper, 20 bytes", () => {
    expect(validateValidatorAddress(VAL20)).toEqual(seq(20, 1));
    expect(isValidValidatorAddress(VAL20.toUpperCase())).toBe(true);
    for (const bad of [VAL32, ACC20, CONS20, ACC20_MIXED, ""]) {
      expect(() => validateValidatorAddress(bad), bad).toThrow();
      expect(isValidValidatorAddress(bad)).toBe(false);
    }
  });

  it("consensus: qorvalcons, 20 bytes", () => {
    expect(validateConsensusAddress(CONS20)).toEqual(seq(20, 1));
    expect(isValidConsensusAddress(CONS20)).toBe(true);
    for (const bad of [VAL20, ACC20, ""]) {
      expect(() => validateConsensusAddress(bad), bad).toThrow();
      expect(isValidConsensusAddress(bad)).toBe(false);
    }
  });

  it("qorToEvm needs a 20-byte qor address", () => {
    expect(qorToEvm(ACC20)).toBe(EVM20);
    expect(qorToEvm(ACC20.toUpperCase())).toBe(EVM20);
    for (const bad of [ACC32, ACC21, VAL20, COSMOS20, ACC20_MIXED, ACC20_BADCK]) {
      expect(() => qorToEvm(bad), bad).toThrow();
    }
  });

  it("evmToQor needs exactly 20 bytes", () => {
    expect(evmToQor(EVM20)).toBe(ACC20);
    expect(evmToQor(EVM20.slice(2))).toBe(ACC20);
    expect(() => evmToQor("0x01020304")).toThrow(/expected 20/);
    expect(() => evmToQor(`${EVM20}15`)).toThrow(/expected 20/);
  });

  it("the generic primitives still take any prefix and length", () => {
    expect(bech32ToHex(VAL32)).toBe(`0x${Buffer.from(seq(32, 0)).toString("hex")}`);
    expect(hexToBech32("0x0102", "cosmos").startsWith("cosmos1")).toBe(true);
    expect(isValidBech32(ACC21)).toBe(true);
  });
});
