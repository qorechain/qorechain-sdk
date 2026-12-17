import { describe, it, expect, vi } from "vitest";
import { secp256k1 } from "@noble/curves/secp256k1";
import { ripemd160 } from "@noble/hashes/ripemd160";
import { sha256 } from "@noble/hashes/sha256";
import { bech32 } from "bech32";

import { ensurePqcRegistered, buildProvePqcKeyPossessionMsg, clearPqcStatusCache } from "../../src/helpers";
import { generatePqcKeypair, pqcSign } from "../../src/accounts/pqc";
import {
  assertProofOfPossession,
  ProofOfPossessionMismatchError,
  signProofOfPossession,
} from "../../src/pqc/key-integrity";
import type { TxClient } from "../../src/tx/builder";

const CHAIN = "qorechain-diana";
const ECDSA = secp256k1.getPublicKey(new Uint8Array(32).fill(0x11), true);
const ADDR = bech32.encode("qor", bech32.toWords(ripemd160(sha256(ECDSA))));
const OTHER = bech32.encode("qor", bech32.toWords(new Uint8Array(20).fill(7)));
const KP = generatePqcKeypair(new Uint8Array(32).fill(4));

/** The bytes a multisig member key signs: another domain than the single-key proof. */
function multisigMemberBytes(chainId: string, account: string, publicKey: Uint8Array): Uint8Array {
  const enc = new TextEncoder();
  const alg = new Uint8Array([0, 0, 0, 1]);
  const parts = [enc.encode(`qorechain-pqc-multisig-pop-v1|${chainId}|`), alg, enc.encode(`|${account}|`), publicKey];
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let o = 0;
  for (const p of parts) {
    out.set(p, o);
    o += p.length;
  }
  return out;
}

function fakeTx() {
  const signAndBroadcast = vi.fn(async () => ({ transactionHash: "DEADBEEF", code: 0 }));
  const tx = {
    senderAddress: ADDR,
    signAndBroadcast,
    getChainId: async () => CHAIN,
  } as unknown as TxClient;
  return { tx, signAndBroadcast };
}

async function registerWith(proofOfPossession: Uint8Array) {
  clearPqcStatusCache();
  const { tx, signAndBroadcast } = fakeTx();
  const run = ensurePqcRegistered(tx, {
    pqcKeypair: KP,
    ecdsaPubkey: ECDSA,
    status: { registered: false },
    chainId: CHAIN,
    proofOfPossession,
  });
  return { run, signAndBroadcast };
}

describe("proof of possession: checked locally before anything is sent", () => {
  it("a valid proof passes and is sent", async () => {
    const proof = signProofOfPossession({ chainId: CHAIN, account: ADDR, keypair: KP });
    expect(() => assertProofOfPossession({ chainId: CHAIN, account: ADDR, publicKey: KP.publicKey, proof })).not.toThrow();
    const { run, signAndBroadcast } = await registerWith(proof);
    await expect(run).resolves.toMatchObject({ alreadyRegistered: false, txHash: "DEADBEEF" });
    expect(signAndBroadcast).toHaveBeenCalledTimes(1);
  });

  it("a proof made for another account is refused and nothing is sent", async () => {
    const proof = signProofOfPossession({ chainId: CHAIN, account: OTHER, keypair: KP });
    const { run, signAndBroadcast } = await registerWith(proof);
    const err = await run.catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ProofOfPossessionMismatchError);
    expect((err as ProofOfPossessionMismatchError).kind).toBe("pqc_proof_of_possession_mismatch");
    expect((err as Error).message).toMatch(/not for this account, key and message/);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("a proof over multisig member bytes is refused", async () => {
    const proof = pqcSign(KP.secretKey, multisigMemberBytes(CHAIN, ADDR, KP.publicKey));
    const { run, signAndBroadcast } = await registerWith(proof);
    await expect(run).rejects.toBeInstanceOf(ProofOfPossessionMismatchError);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("a corrupted proof is refused", async () => {
    const proof = signProofOfPossession({ chainId: CHAIN, account: ADDR, keypair: KP });
    proof[10] ^= 0xff;
    const { run, signAndBroadcast } = await registerWith(proof);
    await expect(run).rejects.toBeInstanceOf(ProofOfPossessionMismatchError);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("the possession proof builder refuses a keypair whose secret is not its public key's", () => {
    const other = generatePqcKeypair(new Uint8Array(32).fill(5));
    expect(() =>
      buildProvePqcKeyPossessionMsg(ADDR, {
        chainId: CHAIN,
        pqcKeypair: { publicKey: KP.publicKey, secretKey: other.secretKey },
      }),
    ).toThrow(ProofOfPossessionMismatchError);
  });
});
