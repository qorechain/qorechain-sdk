import { describe, it, expect, vi } from "vitest";
import { secp256k1 } from "@noble/curves/secp256k1";
import { ripemd160 } from "@noble/hashes/ripemd160";
import { sha256 } from "@noble/hashes/sha256";
import { bech32 } from "bech32";

import {
  isPqcRegistered,
  getPqcStatus,
  ensurePqcRegistered,
  clearPqcStatusCache,
  buildRegisterPqcKeyMsg,
  migratePqcKey,
  migrateToHybrid,
  PQC_KEY_STATUS_PRECOMPILE_ADDRESS,
} from "../../src/helpers";
import { generatePqcKeypair } from "../../src/accounts/pqc";
import { verifyProofOfPossession } from "../../src/pqc/key-integrity";
import type { TxClient } from "../../src/tx/builder";
import type { QorClient } from "../../src/query/qor";
import { MsgRegisterPQCKeyV2, MsgMigratePQCKey } from "../../src/codegen/qorechain/pqc/v1/tx";

// A real secp256k1 key and the account it derives to (cosmos path), because
// from chain v3.2.2 the registration's ecdsa_pubkey must belong to the sender.
const ECDSA = secp256k1.getPublicKey(new Uint8Array(32).fill(0x11), true);
const ADDR = bech32.encode("qor", bech32.toWords(ripemd160(sha256(ECDSA))));

/** A fake QorClient returning a fixed getPQCKeyStatus payload. */
function fakeQor(payload: unknown) {
  const getPqcKeyStatus = vi.fn(async () => payload);
  const qor = { getPqcKeyStatus } as unknown as QorClient;
  return { qor, getPqcKeyStatus };
}

/** A fake TxClient capturing the messages handed to signAndBroadcast. */
function fakeTx(chainId: string | null = "qorechain-diana") {
  const signAndBroadcast = vi.fn(async () => ({
    transactionHash: "DEADBEEF",
    code: 0,
  }));
  const getChainId = async () => chainId ?? undefined;
  const tx = { senderAddress: ADDR, signAndBroadcast, getChainId } as unknown as TxClient;
  return { tx, signAndBroadcast };
}

describe("getPqcStatus / isPqcRegistered", () => {
  it("normalizes a registered status (camelCase fields)", async () => {
    const { qor } = fakeQor({
      registered: true,
      algorithmId: 2,
      pubkey: "0xabcd",
    });
    const status = await getPqcStatus(qor, ADDR);
    expect(status).toEqual({ registered: true, algorithmId: 2, pubkey: "0xabcd" });
    expect(await isPqcRegistered(qor, ADDR)).toBe(true);
  });

  it("normalizes snake_case + string fields", async () => {
    const { qor } = fakeQor({
      registered: "true",
      algorithm_id: "2",
      public_key: "0x1234",
    });
    const status = await getPqcStatus(qor, ADDR);
    expect(status.registered).toBe(true);
    expect(status.algorithmId).toBe(2);
    expect(status.pubkey).toBe("0x1234");
  });

  it("reads an explicit registered: false as not registered", async () => {
    const { qor } = fakeQor({ registered: false });
    expect(await isPqcRegistered(qor, ADDR)).toBe(false);
  });

  it("refuses to read an empty answer as 'not registered'", async () => {
    const { qor: nullQor } = fakeQor(null);
    await expect(isPqcRegistered(nullQor, ADDR)).rejects.toThrow(/cannot tell/);
  });

  it("throws on an answer without a registered field instead of reading it as 'not registered'", async () => {
    for (const payload of [{}, { algorithmId: 1 }, { status: "ok" }, { registered: null }]) {
      const { qor } = fakeQor(payload);
      await expect(getPqcStatus(qor, ADDR)).rejects.toThrow(/cannot tell/);
    }
  });

  it("reads isRegistered / is_registered as the registration field", async () => {
    expect((await getPqcStatus(fakeQor({ isRegistered: true }).qor, ADDR)).registered).toBe(true);
    expect((await getPqcStatus(fakeQor({ is_registered: false }).qor, ADDR)).registered).toBe(false);
  });

  it("accepts a source exposing `.qor` (composed client)", async () => {
    const { qor, getPqcKeyStatus } = fakeQor({ registered: true });
    const source = { qor };
    expect(await isPqcRegistered(source, ADDR)).toBe(true);
    expect(getPqcKeyStatus).toHaveBeenCalledWith(ADDR);
  });

  it("exposes the precompile address as the documented alternative", () => {
    expect(PQC_KEY_STATUS_PRECOMPILE_ADDRESS).toBe(
      "0x0000000000000000000000000000000000000A02",
    );
  });
});

describe("buildRegisterPqcKeyMsg", () => {
  it("builds MsgRegisterPQCKeyV2 with the signer's ML-DSA-87 pubkey", () => {
    const kp = generatePqcKeypair();
    const ecdsa = ECDSA;
    const m = buildRegisterPqcKeyMsg(ADDR, {
      pqcKeypair: kp,
      ecdsaPubkey: ecdsa,
    });
    expect(m.typeUrl).toBe("/qorechain.pqc.v1.MsgRegisterPQCKeyV2");
    const v = m.value as MsgRegisterPQCKeyV2;
    expect(v.sender).toBe(ADDR);
    expect(v.publicKey).toEqual(kp.publicKey);
    expect(v.algorithmId).toBe(1); // AlgorithmDilithium5 (ML-DSA-87)
    expect(v.ecdsaPubkey).toEqual(ecdsa);
    expect(v.keyType).toBe("hybrid"); // default
  });

  it("defaults the ecdsa pubkey to empty when omitted", () => {
    const kp = generatePqcKeypair();
    const m = buildRegisterPqcKeyMsg(ADDR, { pqcKeypair: kp, keyType: "pqc" });
    const v = m.value as MsgRegisterPQCKeyV2;
    expect(v.ecdsaPubkey).toEqual(new Uint8Array(0));
    expect(v.keyType).toBe("pqc");
  });
});

describe("ensurePqcRegistered", () => {
  it("skips registration when already registered (idempotent)", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const { qor } = fakeQor({ registered: true });
    const kp = generatePqcKeypair();
    const res = await ensurePqcRegistered(tx, {
      pqcKeypair: kp,
      statusSource: qor,
    });
    expect(res.alreadyRegistered).toBe(true);
    expect(res.txHash).toBeUndefined();
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("registers when not registered and returns the tx hash", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const { qor } = fakeQor({ registered: false });
    const kp = generatePqcKeypair();
    const res = await ensurePqcRegistered(tx, {
      pqcKeypair: kp,
      ecdsaPubkey: ECDSA,
      statusSource: qor,
    });
    expect(res.alreadyRegistered).toBe(false);
    expect(res.txHash).toBe("DEADBEEF");
    expect(signAndBroadcast).toHaveBeenCalledOnce();
    const [messages] = signAndBroadcast.mock.calls[0];
    const v = (messages as { value: MsgRegisterPQCKeyV2 }[])[0].value;
    expect(v.publicKey).toEqual(kp.publicKey);
    // No `rest`: the proof is attached anyway, signed for the connected chain.
    expect(
      verifyProofOfPossession({ chainId: "qorechain-diana", account: ADDR, publicKey: kp.publicKey, proof: v.proofOfPossession }),
    ).toBe(true);
  });

  it("a keyless vesting account's first transaction is the registration alone, with its proof", async () => {
    // A vesting account created by someone else has no public key on chain
    // and no PQC key. The account type does not change the flow: the first
    // transaction carries one message, the registration with its proof.
    const vestingAccount = {
      "@type": "/cosmos.vesting.v1beta1.ContinuousVestingAccount",
      base_vesting_account: { base_account: { address: ADDR, pub_key: null, sequence: "0" } },
    };
    expect(vestingAccount.base_vesting_account.base_account.pub_key).toBeNull();
    const { tx, signAndBroadcast } = fakeTx();
    const kp = generatePqcKeypair();
    const res = await ensurePqcRegistered(tx, {
      pqcKeypair: kp,
      status: { registered: false },
      chainId: "qorechain-diana",
    });
    expect(res.alreadyRegistered).toBe(false);
    expect(signAndBroadcast).toHaveBeenCalledOnce();
    const [messages] = signAndBroadcast.mock.calls[0] as unknown as [{ typeUrl: string; value: MsgRegisterPQCKeyV2 }[]];
    expect(messages).toHaveLength(1);
    expect(messages[0].typeUrl).toBe("/qorechain.pqc.v1.MsgRegisterPQCKeyV2");
    expect(
      verifyProofOfPossession({ chainId: "qorechain-diana", account: ADDR, publicKey: kp.publicKey, proof: messages[0].value.proofOfPossession }),
    ).toBe(true);
  });

  it("refuses to register without a proof when the chain id is unknown", async () => {
    const { tx, signAndBroadcast } = fakeTx(null);
    await expect(
      ensurePqcRegistered(tx, { pqcKeypair: generatePqcKeypair(), force: true }),
    ).rejects.toThrow(/pass `chainId` or `rest`/);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("refuses to register blind when it has no way to check", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const kp = generatePqcKeypair();
    await expect(ensurePqcRegistered(tx, { pqcKeypair: kp })).rejects.toThrow(/pass `rest`/);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("registers without a check only when forced", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const res = await ensurePqcRegistered(tx, { pqcKeypair: generatePqcKeypair(), force: true });
    expect(res.alreadyRegistered).toBe(false);
    expect(signAndBroadcast).toHaveBeenCalledOnce();
  });

  it("checks over REST (singular route, `found`) and skips a registered key", async () => {
    clearPqcStatusCache();
    const { tx, signAndBroadcast } = fakeTx();
    const kp = generatePqcKeypair();
    const fetch = vi.fn(async () => ({
      ok: true,
      status: 200,
      json: async () => ({
        found: true,
        account: { address: ADDR, public_key: Buffer.from(kp.publicKey).toString("base64") },
      }),
    }));
    const res = await ensurePqcRegistered(tx, { pqcKeypair: kp, rest: "https://lcd/", fetch });
    expect(res.alreadyRegistered).toBe(true);
    expect(signAndBroadcast).not.toHaveBeenCalled();
    expect(fetch).toHaveBeenCalledWith(`https://lcd/qorechain/pqc/v1/account/${ADDR}`);
    // A positive answer is cached: the next call asks nobody.
    await ensurePqcRegistered(tx, { pqcKeypair: kp, rest: "https://lcd", fetch });
    expect(fetch).toHaveBeenCalledOnce();
  });

  it("registers over REST when the chain says found: false", async () => {
    clearPqcStatusCache();
    const { tx, signAndBroadcast } = fakeTx();
    const fetch = vi.fn(async () => ({ ok: true, status: 200, json: async () => ({ found: false, account: null }) }));
    const res = await ensurePqcRegistered(tx, { pqcKeypair: generatePqcKeypair(), rest: "https://lcd", fetch });
    expect(res.alreadyRegistered).toBe(false);
    expect(signAndBroadcast).toHaveBeenCalledOnce();
  });

  it("never reads an unclear answer as 'not registered': retries, then throws", async () => {
    clearPqcStatusCache();
    const { tx, signAndBroadcast } = fakeTx();
    for (const answer of [
      { ok: false, status: 501, json: async () => ({ code: 12 }) },
      { ok: true, status: 200, json: async () => ({ registered: false }) },
    ]) {
      const fetch = vi.fn(async () => answer);
      await expect(
        ensurePqcRegistered(tx, { pqcKeypair: generatePqcKeypair(), rest: "https://lcd", fetch }),
      ).rejects.toThrow(/cannot tell/);
      expect(fetch).toHaveBeenCalledTimes(2);
    }
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("treats the chain's 'already registered' refusal as success", async () => {
    const tx = {
      senderAddress: ADDR,
      getChainId: async () => "qorechain-diana",
      signAndBroadcast: vi.fn(async () => {
        throw Object.assign(new Error("tx failed"), { code: 7, codespace: "pqc", rawLog: "PQC account already registered" });
      }),
    } as unknown as TxClient;
    const res = await ensurePqcRegistered(tx, { pqcKeypair: generatePqcKeypair(), force: true });
    expect(res.alreadyRegistered).toBe(true);
  });

  it("honors a pre-read status to avoid a redundant round-trip", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const kp = generatePqcKeypair();
    const res = await ensurePqcRegistered(tx, {
      pqcKeypair: kp,
      status: { registered: true },
    });
    expect(res.alreadyRegistered).toBe(true);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });
});

describe("migratePqcKey", () => {
  it("builds + broadcasts MsgMigratePQCKey", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const res = await migratePqcKey(tx, {
      oldPublicKey: new Uint8Array([1]),
      newPublicKey: new Uint8Array([2]),
      oldSignature: new Uint8Array([3]),
      newSignature: new Uint8Array([4]),
    });
    expect(res.transactionHash).toBe("DEADBEEF");
    const [messages] = signAndBroadcast.mock.calls[0];
    const m = (messages as { typeUrl: string; value: MsgMigratePQCKey }[])[0];
    expect(m.typeUrl).toBe("/qorechain.pqc.v1.MsgMigratePQCKey");
    expect(m.value.sender).toBe(ADDR);
    expect(m.value.newAlgorithmId).toBe(1); // Dilithium-5 default
  });
});

describe("migrateToHybrid", () => {
  it("ensures registration and returns a hybrid send path with the keypair bound", async () => {
    const { tx } = fakeTx();
    const { qor } = fakeQor({ registered: true });
    const kp = generatePqcKeypair();
    const path = await migrateToHybrid(tx, {
      pqcKeypair: kp,
      statusSource: qor,
    });
    expect(path.alreadyRegistered).toBe(true);
    // The qor_* answer carried no key and there is no REST to read it from.
    expect(path.keyVerified).toBe(false);
    expect(path.pqcKeypair).toBe(kp);
    expect(typeof path.buildHybridTx).toBe("function");
    expect(typeof path.signAndBroadcastHybrid).toBe("function");
  });
});

describe("getPqcStatus over a source's REST client", () => {
  const restOf = (impl: () => Promise<unknown>) => ({ getPqcAccount: vi.fn(impl) }) as never;

  it("prefers .rest (the route public endpoints serve) over .qor", async () => {
    const getPqcKeyStatus = vi.fn();
    const rest = restOf(async () => ({ found: true, account: { public_key: "AAAA" } }));
    const status = await getPqcStatus({ qor: { getPqcKeyStatus } as never, rest }, ADDR);
    expect(status).toEqual({ registered: true, pubkey: "AAAA" });
    expect(getPqcKeyStatus).not.toHaveBeenCalled();
  });

  it("reads found: false as not registered", async () => {
    expect(await isPqcRegistered({ rest: restOf(async () => ({ found: false, account: null })) }, ADDR)).toBe(false);
  });

  it("throws, after one retry, when the answer is unclear", async () => {
    const rest = restOf(async () => {
      throw new Error("HTTP 501");
    });
    await expect(getPqcStatus({ rest }, ADDR)).rejects.toThrow(/cannot tell/);
    expect((rest as { getPqcAccount: ReturnType<typeof vi.fn> }).getPqcAccount).toHaveBeenCalledTimes(2);
  });
});

describe("ensurePqcRegistered: proof of possession (chain v3.2.3)", () => {
  async function register(plans: Record<string, string>, features?: unknown) {
    clearPqcStatusCache();
    const { clearUpgradeCache } = await import("../../src/tx/upgrades");
    clearUpgradeCache();
    const { tx, signAndBroadcast } = fakeTx();
    const fetch = vi.fn(async (url: string) => {
      const ok = (body: unknown) => ({ ok: true, status: 200, json: async () => body });
      if (url.includes("/qorechain/pqc/v1/account/")) return ok({ found: false, account: null });
      if (url.endsWith("/qorechain/pqc/v1/protocol_features")) {
        if (features === undefined) return { ok: false, status: 404, json: async () => ({}) };
        if (features === "down") throw new TypeError("fetch failed");
        return ok({ features });
      }
      if (url.includes("/applied_plan/")) return ok({ height: plans[url.split("/").pop()!] ?? "0" });
      if (url.endsWith("/node_info")) return ok({ default_node_info: { network: "qorechain-diana" } });
      throw new Error(`unexpected ${url}`);
    });
    const kp = generatePqcKeypair(new Uint8Array(32).fill(1));
    await ensurePqcRegistered(tx, { pqcKeypair: kp, rest: `https://lcd-${Object.keys(plans).length}`, fetch });
    if (signAndBroadcast.mock.calls.length === 0) throw new Error("nothing broadcast");
    const msg = (signAndBroadcast.mock.calls[0]![0] as Array<{ value: { proofOfPossession: Uint8Array } }>)[0]!;
    return { msg, kp };
  }

  it("signs and attaches it once the network has applied v3.2.3", async () => {
    const { msg, kp } = await register({ "v3.2.3": "8003746" });
    const { verifyProofOfPossession } = await import("../../src/pqc/key-integrity");
    expect(msg.value.proofOfPossession.length).toBe(4627);
    expect(
      verifyProofOfPossession({ chainId: "qorechain-diana", account: ADDR, publicKey: kp.publicKey, proof: msg.value.proofOfPossession }),
    ).toBe(true);
  });

  it("leaves it off before v3.2.3 (an older node refuses the field)", async () => {
    const { msg } = await register({});
    expect(msg.value.proofOfPossession.length).toBe(0);
  });

  const flag = (enabled: boolean) => [{ name: "pqc-possession-flag", enabled, known: true, staged: false }];

  it("signs it when the pqc-possession-flag switch is on, even with no applied plan (a fork or event chain)", async () => {
    const { msg } = await register({}, flag(true));
    expect(msg.value.proofOfPossession.length).toBe(4627);
  });

  it("leaves it off when the switch is listed and off, whatever the plans say", async () => {
    const { msg } = await register({ "v3.2.3": "8003746" }, flag(false));
    expect(msg.value.proofOfPossession.length).toBe(0);
  });

  it("falls back to the v3.2.3 plan when the node does not list the switch", async () => {
    const other = [{ name: "pqc-sign-bytes-v2", enabled: true, known: true, staged: false }];
    expect((await register({ "v3.2.3": "8003746" }, other)).msg.value.proofOfPossession.length).toBe(4627);
  });

  it("refuses to register when the network cannot be asked", async () => {
    await expect(register({ "v3.2.3": "8003746" }, "down")).rejects.toThrow(/cannot reach/);
  });
});

describe("migrateToHybrid keyVerified", () => {
  it("passes keyVerified: true through when the registered key is the caller's", async () => {
    const { tx } = fakeTx();
    const kp = generatePqcKeypair();
    const path = await migrateToHybrid(tx, {
      pqcKeypair: kp,
      status: { registered: true, pubkey: kp.publicKey },
    });
    expect(path.alreadyRegistered).toBe(true);
    expect(path.keyVerified).toBe(true);
  });

  it("leaves keyVerified absent when a registration was sent", async () => {
    const { tx } = fakeTx();
    const path = await migrateToHybrid(tx, {
      pqcKeypair: generatePqcKeypair(),
      ecdsaPubkey: ECDSA,
      statusSource: fakeQor({ registered: false }).qor,
    });
    expect(path.alreadyRegistered).toBe(false);
    expect(path.registrationTxHash).toBe("DEADBEEF");
    expect(path.keyVerified).toBeUndefined();
  });
});
