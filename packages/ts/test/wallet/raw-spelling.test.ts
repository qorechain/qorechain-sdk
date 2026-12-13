import { describe, it, expect } from "vitest";
import { sha256 } from "@noble/hashes/sha256";
import { mldsa } from "@qorechain/pqc";

import {
  derivePqcCanonical,
  derivePqcLegacy,
  derivePqcRawSpelling,
  detectPqcDerivation,
  rotatePqcKeyMsgFromRawSpelling,
  rotatePqcKeyMsgFromMnemonic,
  RAW_SPELLING_DERIVATION,
} from "../../src/wallet/authenticator";
import { deriveUnifiedAccount, qoreAddresses } from "../../src/accounts/unified";
import {
  deriveNativeAccount,
  deriveEvmAccount,
  deriveSvmAccount,
} from "../../src/accounts/wallet";
import { rotationSignBytes } from "../../src/tx/authenticator";
import { PqcKeyMismatchError } from "../../src/helpers/pqc";
import * as sdk from "../../src/index";

const CANONICAL = "test test test test test test test test test test test junk";
const ADDRESS = "qor17w0adeg64ky0daxwd2ugyuneellmjgnxhkv37z";
const RAW = "  TEST test  test\ttest test test test test test test test Junk ";
const RAW_KEY_SHA256 = "aabacea995b776b40bf515c3680669c93d6a3517f964baf3681227de63aa70af";
const CANONICAL_KEY_SHA256 = "496d22a541ab5e694f7d44b3b4bff765efdad1df463b11ffedab29aa453284cd";

const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");

describe("derivePqcRawSpelling", () => {
  it("matches the shared vector for the raw and the canonical spelling", async () => {
    expect((await deriveUnifiedAccount(RAW, 0)).cosmos).toBe(ADDRESS);
    expect(hex(sha256(derivePqcRawSpelling(ADDRESS, RAW).publicKey))).toBe(RAW_KEY_SHA256);
    expect(hex(sha256(derivePqcCanonical(ADDRESS, RAW).publicKey))).toBe(CANONICAL_KEY_SHA256);
    expect(hex(sha256(derivePqcRawSpelling(ADDRESS, CANONICAL).publicKey))).toBe(
      CANONICAL_KEY_SHA256,
    );
  });

  it("accepts the 0x form of the account", () => {
    const evm = qoreAddresses({ cosmos: ADDRESS }).evm;
    expect(hex(sha256(derivePqcRawSpelling(evm, RAW).publicKey))).toBe(RAW_KEY_SHA256);
  });

  it("refuses a phrase that is not a valid mnemonic", () => {
    expect(() => derivePqcRawSpelling(ADDRESS, "not a phrase at all")).toThrow(/invalid mnemonic/);
    expect(() => derivePqcRawSpelling(ADDRESS, RAW.replace("Junk", "test"))).toThrow(
      /invalid mnemonic/,
    );
  });
});

describe("detectPqcDerivation", () => {
  it("answers canonical for the canonical key, for any spelling", () => {
    const key = derivePqcCanonical(ADDRESS, CANONICAL).publicKey;
    expect(detectPqcDerivation(key, ADDRESS, RAW)).toBe("canonical");
    expect(detectPqcDerivation(key, ADDRESS, CANONICAL)).toBe("canonical");
  });

  it("answers raw-spelling for the key of the phrase as typed", () => {
    const key = derivePqcRawSpelling(ADDRESS, RAW).publicKey;
    expect(detectPqcDerivation(key, ADDRESS, RAW)).toBe("raw-spelling");
  });

  it("answers legacy for the legacy key", () => {
    const key = derivePqcLegacy(RAW).publicKey;
    expect(detectPqcDerivation(key, ADDRESS, RAW)).toBe("legacy");
  });

  it("answers unknown for any other key", () => {
    const other = derivePqcCanonical(ADDRESS, "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about");
    expect(detectPqcDerivation(other.publicKey, ADDRESS, RAW)).toBe("unknown");
    expect(detectPqcDerivation(new Uint8Array(32), ADDRESS, RAW)).toBe("unknown");
  });
});

describe("rotatePqcKeyMsgFromRawSpelling", () => {
  it("rotates from the raw-spelling key to the canonical key, both signing", () => {
    const chainId = "qorechain-diana";
    const { msg, oldKeypair, newKeypair } = rotatePqcKeyMsgFromRawSpelling({
      account: ADDRESS,
      mnemonic: RAW,
      chainId,
    });
    const v = msg.value as {
      sender: string;
      oldPublicKey: Uint8Array;
      newPublicKey: Uint8Array;
      oldSignature: Uint8Array;
      newSignature: Uint8Array;
    };
    expect(msg.typeUrl).toBe("/qorechain.pqc.v1.MsgRotatePQCKey");
    expect(v.sender).toBe(ADDRESS);
    expect(hex(sha256(v.oldPublicKey))).toBe(RAW_KEY_SHA256);
    expect(hex(sha256(v.newPublicKey))).toBe(CANONICAL_KEY_SHA256);
    expect(hex(oldKeypair.publicKey)).toBe(hex(v.oldPublicKey));
    expect(hex(newKeypair.publicKey)).toBe(hex(v.newPublicKey));
    const sb = new TextEncoder().encode(
      rotationSignBytes(chainId, 1, ADDRESS, v.oldPublicKey, v.newPublicKey),
    );
    expect(mldsa.verify(v.oldPublicKey, sb, v.oldSignature)).toBe(true);
    expect(mldsa.verify(v.newPublicKey, sb, v.newSignature)).toBe(true);
  });

  it("builds the same keys as the generic builder with the raw-spelling source", () => {
    const a = rotatePqcKeyMsgFromRawSpelling({ account: ADDRESS, mnemonic: RAW, chainId: "c" });
    const b = rotatePqcKeyMsgFromMnemonic({
      account: ADDRESS,
      mnemonic: RAW,
      chainId: "c",
      oldDerivation: RAW_SPELLING_DERIVATION,
    });
    expect(hex(a.oldKeypair.publicKey)).toBe(hex(b.oldKeypair.publicKey));
    expect(hex(a.newKeypair.publicKey)).toBe(hex(b.newKeypair.publicKey));
  });

  it("refuses a phrase that is already canonical", () => {
    expect(() =>
      rotatePqcKeyMsgFromRawSpelling({ account: ADDRESS, mnemonic: CANONICAL, chainId: "c" }),
    ).toThrow(/nothing to rotate/);
  });

  it("refuses the raw-spelling derivation as the target of a rotation", () => {
    expect(() =>
      rotatePqcKeyMsgFromMnemonic({
        account: ADDRESS,
        mnemonic: RAW,
        chainId: "c",
        oldDerivation: "adapter",
        newDerivation: RAW_SPELLING_DERIVATION,
      }),
    ).toThrow(/OLD key/);
  });
});

describe("key mismatch error points to the detector", () => {
  it("names detectPqcDerivation and rotatePqcKeyMsgFromRawSpelling", () => {
    const e = new PqcKeyMismatchError(ADDRESS, new Uint8Array(4), new Uint8Array(4));
    expect(e.message).toMatch(/detectPqcDerivation/);
    expect(e.message).toMatch(/rotatePqcKeyMsgFromRawSpelling/);
  });
});

describe("package entry point", () => {
  it("exports the raw-spelling API", () => {
    expect(typeof sdk.derivePqcRawSpelling).toBe("function");
    expect(typeof sdk.detectPqcDerivation).toBe("function");
    expect(typeof sdk.rotatePqcKeyMsgFromRawSpelling).toBe("function");
    expect(sdk.RAW_SPELLING_DERIVATION).toBe("raw-spelling");
  });
});

describe("address index limit", () => {
  const MAX = 2 ** 31 - 1;
  it("refuses 2^31 in every derivation", async () => {
    await expect(deriveNativeAccount(CANONICAL, { accountIndex: 2 ** 31 })).rejects.toThrow(/2\^31/);
    await expect(deriveEvmAccount(CANONICAL, { accountIndex: 2 ** 31 })).rejects.toThrow(/2\^31/);
    await expect(deriveSvmAccount(CANONICAL, { accountIndex: 2 ** 31 })).rejects.toThrow(/2\^31/);
    await expect(deriveUnifiedAccount(CANONICAL, 2 ** 31)).rejects.toThrow(/2\^31/);
  });

  it("accepts 2^31 - 1 in every derivation", async () => {
    await expect(deriveNativeAccount(CANONICAL, { accountIndex: MAX })).resolves.toBeDefined();
    await expect(deriveEvmAccount(CANONICAL, { accountIndex: MAX })).resolves.toBeDefined();
    await expect(deriveSvmAccount(CANONICAL, { accountIndex: MAX })).resolves.toBeDefined();
    await expect(deriveUnifiedAccount(CANONICAL, MAX)).resolves.toBeDefined();
  });
});
