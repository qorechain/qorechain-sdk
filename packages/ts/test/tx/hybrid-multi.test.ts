import { describe, it, expect, vi } from "vitest";
import { Registry, makeAuthInfoBytes, encodePubkey } from "@cosmjs/proto-signing";
import { encodeSecp256k1Pubkey } from "@cosmjs/amino";
import { defaultRegistryTypes } from "@cosmjs/stargate";
import { SignMode } from "cosmjs-types/cosmos/tx/signing/v1beta1/signing";
import { AuthInfo, TxBody, TxRaw } from "cosmjs-types/cosmos/tx/v1beta1/tx";
import { MsgSend } from "cosmjs-types/cosmos/bank/v1beta1/tx";

import {
  attachMultiSignerHybridSignatures,
  buildMultiSignerHybridTx,
  checkMultiSignerRegisteredKeys,
  multiSignerHybridSignBytes,
} from "../../src/tx/hybrid-multi";
import { buildHybridTx } from "../../src/tx/hybrid-tx";
import { PqcSingleHybridExtensionError } from "../../src/errors";
import { hybridSignBytes } from "../../src/tx/signbytes";
import { directSignerFromPrivateKey } from "../../src/tx/signer-adapter";
import {
  generatePqcKeypair,
  pqcSign,
  pqcVerify,
  HYBRID_SIG_TYPE_URL,
  type PqcKeypair,
} from "../../src/accounts/pqc";
import { PQCHybridSignature as PQCHybridSignatureProto } from "../../src/codegen/qorechain/pqc/v1/hybrid";

const CHAIN_ID = "qorechain-diana";
const FEE = { amount: [{ denom: "uqor", amount: "5000" }], gas: "300000" };
const registry = () => new Registry(defaultRegistryTypes);

const K0 = generatePqcKeypair(new Uint8Array(32).fill(1));
const K1 = generatePqcKeypair(new Uint8Array(32).fill(2));

async function party(seed: number) {
  const priv = new Uint8Array(32).fill(0).map((_, i) => (i + seed) & 0xff);
  const signer = await directSignerFromPrivateKey(priv, "qor");
  const [account] = await signer.getAccounts();
  const msg = {
    typeUrl: "/cosmos.bank.v1beta1.MsgSend",
    value: MsgSend.fromPartial({
      fromAddress: account.address,
      toAddress: account.address,
      amount: [{ denom: "uqor", amount: "1" }],
    }),
  };
  return { signer, account, msg };
}

function hybridExts(bodyBytes: Uint8Array) {
  return TxBody.decode(bodyBytes)
    .extensionOptions.filter((o) => o.typeUrl === HYBRID_SIG_TYPE_URL)
    .map((o) => PQCHybridSignatureProto.decode(o.value));
}

async function build(keys: (PqcKeypair | null)[], extra: { allowKeylessSigners?: boolean } = {}) {
  const parties = await Promise.all(keys.map((_, i) => party(i + 1)));
  return {
    parties,
    built: await buildMultiSignerHybridTx({
      registry: registry(),
      signers: parties.map((p, i) => ({
        signer: p.signer,
        accountNumber: 10 + i,
        sequence: i,
        pqcKeypair: keys[i],
      })),
      messages: parties.map((p) => p.msg),
      fee: FEE,
      memo: "multi",
      chainId: CHAIN_ID,
      signBytesVersion: "v2",
      ...extra,
    }),
  };
}

describe("buildMultiSignerHybridTx", () => {
  it("refuses two signers with different keys: one hybrid extension per transaction (chain v3.3.0)", async () => {
    const err = await build([K0, K1]).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(PqcSingleHybridExtensionError);
    expect((err as PqcSingleHybridExtensionError).kind).toBe("pqc_single_hybrid_extension");
    expect((err as PqcSingleHybridExtensionError).distinctKeys).toBe(2);
    expect((err as Error).message).toContain(
      "a transaction carries at most one post-quantum signature; send one transaction per post-quantum signer or use a post-quantum multisig account",
    );
    await expect(build([K0, K1, K0])).rejects.toBeInstanceOf(PqcSingleHybridExtensionError);
  });

  it("signers sharing one key: one extension, no public key, signed over the single signer bytes", async () => {
    const { built } = await build([K0, K0, K0]);
    const exts = hybridExts(built.bodyBytes);
    expect(exts).toHaveLength(1);
    expect(built.pqcPublicKeys).toEqual([K0.publicKey]);
    expect(built.signerKeyIndex).toEqual([0, 0, 0]);
    expect(pqcVerify(K0.publicKey, built.pqcSignedMessage, exts[0].pqcSignature)).toBe(true);
    const b0 = TxBody.encode({ ...TxBody.decode(built.bodyBytes), extensionOptions: [] }).finish();
    expect(built.pqcSignedMessage).toEqual(hybridSignBytes("v2", CHAIN_ID, b0, built.authInfoBytes));
    const auth = AuthInfo.decode(built.authInfoBytes);
    expect(auth.signerInfos.map((s) => s.sequence)).toEqual([0n, 1n, 2n]);
    expect(built.txRaw.signatures).toHaveLength(3);
  });

  it("a single key gives the single signer hybrid transaction byte for byte", async () => {
    const p = await party(1);
    const common = {
      registry: registry(),
      messages: [p.msg],
      fee: FEE,
      memo: "m",
      chainId: CHAIN_ID,
      signBytesVersion: "v2" as const,
    };
    const single = await buildHybridTx({ ...common, signer: p.signer, pqcKeypair: K0, accountNumber: 4, sequence: 2 });
    const multi = await buildMultiSignerHybridTx({
      ...common,
      signers: [{ signer: p.signer, pqcKeypair: K0, accountNumber: 4, sequence: 2 }],
    });
    expect(multi.txRawBytes).toEqual(single.txRawBytes);
  });

  it("refuses a keyless signer unless allowed", async () => {
    await expect(build([K0, null])).rejects.toThrow(/no post-quantum key/);
    const { built } = await build([K0, null, K0], { allowKeylessSigners: true });
    expect(hybridExts(built.bodyBytes)).toHaveLength(1);
    expect(built.signerKeyIndex).toEqual([0, null, 0]);
    await expect(build([K0, null, K1], { allowKeylessSigners: true })).rejects.toBeInstanceOf(
      PqcSingleHybridExtensionError,
    );
  });

  it("refuses an all-zero (degenerate) key", async () => {
    const weak = { publicKey: new Uint8Array(K1.publicKey.length), secretKey: K1.secretKey };
    weak.publicKey.set(K1.publicKey.subarray(0, 32));
    await expect(build([K0, weak])).rejects.toThrow(/all zero/);
    await expect(build([weak, K0])).rejects.toThrow(/all zero/);
  });

  it("refuses a keypair whose secret does not match its public key", async () => {
    await expect(build([{ publicKey: K1.publicKey, secretKey: K0.secretKey }])).rejects.toThrow(/does not match/);
  });
});

describe("distributed multi-signer hybrid signing", () => {
  async function unsigned() {
    const ps = await Promise.all([party(1), party(2), party(3)]);
    const bodyBytes = TxBody.encode(
      TxBody.fromPartial({ messages: ps.map((p) => registry().encodeAsAny(p.msg)), memo: "d" }),
    ).finish();
    const authInfoBytes = makeAuthInfoBytes(
      ps.map((p, i) => ({ pubkey: encodePubkey(encodeSecp256k1Pubkey(p.account.pubkey)), sequence: BigInt(i) })),
      FEE.amount,
      300000,
      undefined,
      undefined,
      SignMode.SIGN_MODE_DIRECT,
    );
    const input = {
      bodyBytes,
      authInfoBytes,
      chainId: CHAIN_ID,
      signBytesVersion: "v2" as const,
      signerPqcPublicKeys: [K0.publicKey, K0.publicKey, K0.publicKey],
    };
    return { ps, input };
  }

  it("refuses two distinct keys in both steps (chain v3.3.0)", async () => {
    const { input } = await unsigned();
    const two = { ...input, signerPqcPublicKeys: [K0.publicKey, K1.publicKey, K0.publicKey] };
    expect(() => multiSignerHybridSignBytes(two)).toThrow(PqcSingleHybridExtensionError);
    expect(() => attachMultiSignerHybridSignatures({ ...two, signatures: [new Uint8Array(1), new Uint8Array(1)] })).toThrow(
      PqcSingleHybridExtensionError,
    );
  });

  it("computes the sign bytes and the key, then attaches the checked signature", async () => {
    const { ps, input } = await unsigned();
    const prep = multiSignerHybridSignBytes(input);
    expect(prep.keys).toEqual([K0.publicKey]);
    expect(prep.signerKeyIndex).toEqual([0, 0, 0]);
    const sigs = [pqcSign(K0.secretKey, prep.signBytes)];
    const finalBody = attachMultiSignerHybridSignatures({ ...input, signatures: sigs });
    const exts = hybridExts(finalBody);
    expect(exts.map((e) => e.pqcSignature)).toEqual(sigs);

    // Matches the one-shot builder for the same transaction.
    const oneShot = await buildMultiSignerHybridTx({
      registry: registry(),
      signers: ps.map((p, i) => ({ signer: p.signer, accountNumber: i, sequence: i, pqcKeypair: K0 })),
      messages: ps.map((p) => p.msg),
      fee: FEE,
      memo: "d",
      chainId: CHAIN_ID,
      signBytesVersion: "v2",
    });
    expect(finalBody).toEqual(oneShot.bodyBytes);
    expect(TxRaw.decode(oneShot.txRawBytes).bodyBytes).toEqual(finalBody);
  });

  it("refuses missing, extra, duplicate and invalid signatures", async () => {
    const { input } = await unsigned();
    const { signBytes } = multiSignerHybridSignBytes(input);
    const s0 = pqcSign(K0.secretKey, signBytes);
    const attach = (signatures: Uint8Array[]) => attachMultiSignerHybridSignatures({ ...input, signatures });
    expect(() => attach([])).toThrow(/expected 1/);
    expect(() => attach([s0, s0])).toThrow(/expected 1/);
    const bad = new Uint8Array(s0);
    bad[10] ^= 1;
    expect(() => attach([bad])).toThrow(/does not verify/);
    expect(() => attach([pqcSign(K1.secretKey, signBytes)])).toThrow(/does not verify/);
    expect(() => attach([pqcSign(K0.secretKey, new Uint8Array([1, 2, 3]))])).toThrow(/does not verify/);
  });

  it("refuses a body that already carries a hybrid signature", async () => {
    const { input } = await unsigned();
    const { signBytes } = multiSignerHybridSignBytes(input);
    const sigs = [pqcSign(K0.secretKey, signBytes)];
    const finalBody = attachMultiSignerHybridSignatures({ ...input, signatures: sigs });
    // Step 1 ignores the extension, step 2 refuses to add more.
    expect(multiSignerHybridSignBytes({ ...input, bodyBytes: finalBody }).signBytes).toEqual(signBytes);
    expect(() => attachMultiSignerHybridSignatures({ ...input, bodyBytes: finalBody, signatures: sigs })).toThrow(
      /already carries/,
    );
  });

  it("refuses a keyless signer by default and a degenerate key", async () => {
    const { input } = await unsigned();
    expect(() => multiSignerHybridSignBytes({ ...input, signerPqcPublicKeys: [K0.publicKey, null, K0.publicKey] })).toThrow(
      /no post-quantum key/,
    );
    const ok = multiSignerHybridSignBytes({
      ...input,
      signerPqcPublicKeys: [K0.publicKey, null, K0.publicKey],
      allowKeylessSigners: true,
    });
    expect(ok.signerKeyIndex).toEqual([0, null, 0]);
    const weak = new Uint8Array(K1.publicKey.length);
    weak.set(K1.publicKey.subarray(0, 32));
    expect(() => multiSignerHybridSignBytes({ ...input, signerPqcPublicKeys: [K0.publicKey, weak, K0.publicKey] })).toThrow(
      /all zero/,
    );
  });
});

describe("registered key check", () => {
  const b64 = (b: Uint8Array) => Buffer.from(b).toString("base64");
  /** A REST mock answering the account route from an address -> key map. */
  function restWith(registered: Record<string, Uint8Array | null>) {
    return vi.fn(async (url: string) => {
      const m = /\/qorechain\/pqc\/v1\/account\/([^/?]+)$/.exec(url);
      if (!m) return { ok: false, status: 404, json: async () => ({}) } as unknown as Response;
      const k = registered[decodeURIComponent(m[1])] ?? null;
      const body = k ? { found: true, account: { public_key: b64(k) } } : { found: false, account: null };
      return { ok: true, status: 200, json: async () => body } as unknown as Response;
    });
  }
  async function buildChecked(
    keys: (PqcKeypair | null)[],
    registered: (PqcKeypair | null)[],
    extra: { allowKeylessSigners?: boolean; checkRegisteredKeys?: boolean } = {},
  ) {
    const parties = await Promise.all(keys.map((_, i) => party(i + 1)));
    const map: Record<string, Uint8Array | null> = {};
    parties.forEach((p, i) => (map[p.account.address] = registered[i]?.publicKey ?? null));
    const fetch = restWith(map);
    const signDirect = parties.map((p) => vi.spyOn(p.signer, "signDirect"));
    const run = buildMultiSignerHybridTx({
      registry: registry(),
      signers: parties.map((p, i) => ({ signer: p.signer, accountNumber: i, sequence: i, pqcKeypair: keys[i] })),
      messages: parties.map((p) => p.msg),
      fee: FEE,
      chainId: CHAIN_ID,
      signBytesVersion: "v2",
      rest: "https://lcd/",
      fetch,
      ...extra,
    });
    return { parties, fetch, signDirect, run };
  }

  it("passes when every supplied key is the registered one", async () => {
    const { run, fetch } = await buildChecked([K0, K0, K0], [K0, K0, K0]);
    const built = await run;
    expect(hybridExts(built.bodyBytes)).toHaveLength(1);
    expect(fetch).toHaveBeenCalledTimes(3);
  });

  it("passes with a keyless signer that has no registered key, when allowed", async () => {
    const { run } = await buildChecked([K0, null], [K0, null], { allowKeylessSigners: true });
    expect((await run).signerKeyIndex).toEqual([0, null]);
  });

  it("refuses a supplied key that differs from the registered one, before signing", async () => {
    const { run, parties, signDirect } = await buildChecked([K0, K0], [K0, K1]);
    const err = await run.catch((e: Error) => e);
    expect(err).toBeInstanceOf(Error);
    expect((err as Error).message).toMatch(/differs from the key registered/);
    expect((err as Error).message).toContain(parties[1].account.address);
    for (const s of signDirect) expect(s).not.toHaveBeenCalled();
  });

  it("refuses a supplied key for a signer with no registered key", async () => {
    const { run, parties } = await buildChecked([K0, K0], [K0, null]);
    const err = (await run.catch((e: Error) => e)) as Error;
    expect(err.message).toMatch(/has no registered post-quantum key/);
    expect(err.message).toContain(parties[1].account.address);
  });

  it("refuses a signer without a supplied key that has a registered key", async () => {
    const { run, parties } = await buildChecked([K0, null], [K0, K1], { allowKeylessSigners: true });
    const err = (await run.catch((e: Error) => e)) as Error;
    expect(err.message).toMatch(/has a registered post-quantum key/);
    expect(err.message).toContain(parties[1].account.address);
  });

  it("refuses when the registration cannot be read", async () => {
    const parties = await Promise.all([party(1)]);
    const fetch = vi.fn(async () => ({ ok: false, status: 500, json: async () => ({}) }) as unknown as Response);
    await expect(
      checkMultiSignerRegisteredKeys({
        rest: "https://lcd",
        fetch,
        signers: [{ address: parties[0].account.address, pqcPublicKey: K0.publicKey }],
      }),
    ).rejects.toThrow(new RegExp(`cannot read the registered post-quantum key of ${parties[0].account.address}`));
  });

  it("checkRegisteredKeys: false skips the lookup", async () => {
    const { run, fetch } = await buildChecked([K0, K0], [K0, K1], { checkRegisteredKeys: false });
    expect(hybridExts((await run).bodyBytes)).toHaveLength(1);
    expect(fetch).not.toHaveBeenCalled();
  });

  it("checkMultiSignerRegisteredKeys serves the distributed flow", async () => {
    const ps = await Promise.all([party(1), party(2)]);
    const fetch = restWith({ [ps[0].account.address]: K0.publicKey, [ps[1].account.address]: K1.publicKey });
    const signers = [
      { address: ps[0].account.address, pqcPublicKey: K0.publicKey },
      { address: ps[1].account.address, pqcPublicKey: K1.publicKey },
    ];
    await expect(checkMultiSignerRegisteredKeys({ rest: "https://lcd", fetch, signers })).resolves.toBeUndefined();
    await expect(
      checkMultiSignerRegisteredKeys({
        rest: "https://lcd",
        fetch,
        signers: [signers[0], { address: ps[1].account.address, pqcPublicKey: K0.publicKey }],
      }),
    ).rejects.toThrow(/differs from the key registered/);
  });
});
