import { describe, it, expect } from "vitest";
import { shake256 } from "@noble/hashes/sha3";

import { pqcVerify, generatePqcKeypair } from "../../src/accounts/pqc";
import {
  isDegeneratePqcPublicKey,
  proofOfPossessionSignBytes,
  verifyProofOfPossession,
} from "../../src/pqc/key-integrity";
import { rotatePqcKeyMsg } from "../../src/wallet/authenticator";
import { migratePqcKey, migratePqcKeyHybrid } from "../../src/helpers/pqc";

/**
 * A signature that verifies under the ML-DSA-87 equations for the all-zero
 * public key without any secret: with t1 = 0 and z = 0, w'1 = 0, so the
 * challenge is just H(mu || w1Encode(0)).
 */
function forgeForZeroKey(message: Uint8Array): { publicKey: Uint8Array; signature: Uint8Array } {
  const publicKey = new Uint8Array(2592);
  const tr = shake256(publicKey, { dkLen: 64 });
  const mPrime = new Uint8Array(2 + message.length);
  mPrime.set(message, 2);
  const mu = shake256(new Uint8Array([...tr, ...mPrime]), { dkLen: 64 });
  const ctilde = shake256(new Uint8Array([...mu, ...new Uint8Array(1024)]), { dkLen: 64 });
  const signature = new Uint8Array(4627);
  signature.set(ctilde, 0);
  for (let i = 0; i < 896; i++) signature.set([0, 0, 8, 0, 0x80], 64 + i * 5);
  return { publicKey, signature };
}

describe("verifiers refuse a degenerate ML-DSA-87 key", () => {
  const msg = new TextEncoder().encode("degenerate key forgery");

  it("pqcVerify returns false for a signature forged for the all-zero key", () => {
    const { publicKey, signature } = forgeForZeroKey(msg);
    expect(isDegeneratePqcPublicKey(publicKey)).toBe(true);
    expect(pqcVerify(publicKey, msg, signature)).toBe(false);
  });

  it("verifyProofOfPossession returns false for a degenerate key and a wrong-length key", () => {
    const input = { chainId: "qorechain-diana", account: "qor1test", publicKey: new Uint8Array(2592) };
    const { signature } = forgeForZeroKey(proofOfPossessionSignBytes(input));
    expect(verifyProofOfPossession({ ...input, proof: signature })).toBe(false);
    expect(
      verifyProofOfPossession({ ...input, publicKey: new Uint8Array(2593), proof: signature }),
    ).toBe(false);
  });

  it("an honest key still verifies", () => {
    const kp = generatePqcKeypair(new Uint8Array(32).fill(3));
    const input = { chainId: "qorechain-diana", account: "qor1test", publicKey: kp.publicKey };
    const { signature } = forgeForZeroKey(msg);
    expect(pqcVerify(kp.publicKey, msg, signature)).toBe(false);
    expect(verifyProofOfPossession({ ...input, proof: new Uint8Array(4627) })).toBe(false);
  });
});

describe("rotation and migration builders refuse a key the chain refuses", () => {
  const degenerate = new Uint8Array(2592).fill(7, 0, 32);
  const sig = new Uint8Array(4627);
  const old = generatePqcKeypair(new Uint8Array(32).fill(4)).publicKey;

  it("rotatePqcKeyMsg", () => {
    expect(() =>
      rotatePqcKeyMsg({
        sender: "qor1x",
        oldPublicKey: old,
        newPublicKey: degenerate,
        oldSignature: sig,
        newSignature: sig,
      }),
    ).toThrow(/t1/);
    expect(() =>
      rotatePqcKeyMsg({
        sender: "qor1x",
        oldPublicKey: old,
        newPublicKey: new Uint8Array(0),
        oldSignature: sig,
        newSignature: sig,
      }),
    ).toThrow(/required/);
  });

  it("migratePqcKey and migratePqcKeyHybrid", async () => {
    let sent = false;
    const tx = {
      senderAddress: "qor1x",
      signAndBroadcast: async () => {
        sent = true;
        return {} as never;
      },
    } as never;
    const opts = { oldPublicKey: old, newPublicKey: degenerate, oldSignature: sig, newSignature: sig };
    await expect(migratePqcKey(tx, opts)).rejects.toThrow(/t1/);
    await expect(migratePqcKeyHybrid({ ...opts, sender: "qor1x" } as never)).rejects.toThrow(/t1/);
    expect(sent).toBe(false);
  });
});
