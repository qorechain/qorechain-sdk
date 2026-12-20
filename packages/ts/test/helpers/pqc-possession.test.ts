import { describe, it, expect, vi, beforeEach } from "vitest";

import {
  ensurePqcPossessionProven,
  buildProvePqcKeyPossessionMsg,
  clearPqcStatusCache,
  fetchPqcStatus,
  PqcKeyMismatchError,
} from "../../src/helpers";
import * as root from "../../src";
import { msg } from "../../src/messages";
import { qorechainRegistry } from "../../src/messages/registry";
import { generatePqcKeypair, type PqcKeypair } from "../../src/accounts/pqc";
import { proofOfPossessionSignBytes, verifyProofOfPossession } from "../../src/pqc/key-integrity";
import { MsgProvePQCKeyPossession } from "../../src/codegen/qorechain/pqc/v1/tx";
import { decodeTxError } from "../../src/errors";
import type { TxClient } from "../../src/tx/builder";

const ADDR = "qor15yk64u7zc9g9k2yr2wmzeva5qgwxps6yjecvvu";
const CHAIN = "qorechain-diana";
const REST = "https://lcd.example";
const TYPE_URL = "/qorechain.pqc.v1.MsgProvePQCKeyPossession";

const kp = generatePqcKeypair();
const other = generatePqcKeypair();

function b64(bytes: Uint8Array): string {
  return btoa(String.fromCharCode(...bytes));
}

/** A fake TxClient that signs hybrid with `pqcKeypair` and records what it sends. */
function fakeTx(pqcKeypair: PqcKeypair | null = kp) {
  const signAndBroadcast = vi.fn(async () => ({ transactionHash: "ABCDEF", code: 0, height: 1 }));
  const tx = {
    senderAddress: ADDR,
    signAndBroadcast,
    pqcKeypair: pqcKeypair ?? undefined,
    getChainId: async () => CHAIN,
  } as unknown as TxClient;
  return { tx, signAndBroadcast };
}

interface Answers {
  account?: unknown;
  features?: unknown;
  featuresStatus?: number;
  chainId?: string;
}

/** A REST mock answering the account, protocol_features and node_info routes. */
function fakeRest(a: Answers) {
  const json = (status: number, body: unknown) => ({ ok: status >= 200 && status < 300, status, json: async () => body });
  return vi.fn(async (url: string) => {
    if (url.includes("/qorechain/pqc/v1/account/")) return json(200, a.account);
    if (url.endsWith("/qorechain/pqc/v1/protocol_features")) {
      return json(a.featuresStatus ?? 200, a.features ?? { features: [{ name: "pqc-possession-proof", enabled: true }] });
    }
    if (url.endsWith("/cosmos/base/tendermint/v1beta1/node_info")) {
      return json(200, { default_node_info: { network: a.chainId ?? CHAIN } });
    }
    return json(404, {});
  });
}

const registered = (key: Uint8Array, proven?: boolean) => ({
  found: true,
  account: {
    address: ADDR,
    public_key: b64(key),
    algorithm_id: "ALGORITHM_DILITHIUM5",
    ...(proven === undefined ? {} : { possession_proven: proven }),
  },
});

beforeEach(() => clearPqcStatusCache());

describe("MsgProvePQCKeyPossession encoding", () => {
  it("composer carries the type url and encodes to the golden bytes", () => {
    const m = msg.pqc.provePqcKeyPossession({ sender: "qor1abc", proofOfPossession: new Uint8Array([1, 2, 3]) });
    expect(m.typeUrl).toBe(TYPE_URL);
    const bytes = MsgProvePQCKeyPossession.encode(m.value as MsgProvePQCKeyPossession).finish();
    // field 1 (sender, string) then field 2 (proof_of_possession, bytes)
    expect(Array.from(bytes)).toEqual([0x0a, 7, ...new TextEncoder().encode("qor1abc"), 0x12, 3, 1, 2, 3]);
  });

  it("round-trips through the default registry", () => {
    const registry = qorechainRegistry();
    expect(registry.lookupType(TYPE_URL)).toBeTruthy();
    const m = msg.pqc.provePqcKeyPossession({ sender: ADDR, proofOfPossession: new Uint8Array([9, 8]) });
    const decoded = registry.decode({ typeUrl: TYPE_URL, value: registry.encode(m) }) as MsgProvePQCKeyPossession;
    expect(decoded.sender).toBe(ADDR);
    expect(Array.from(decoded.proofOfPossession)).toEqual([9, 8]);
  });

  it("is exported from the package root", () => {
    expect(root.ensurePqcPossessionProven).toBe(ensurePqcPossessionProven);
    expect(root.buildProvePqcKeyPossessionMsg).toBe(buildProvePqcKeyPossessionMsg);
  });
});

describe("buildProvePqcKeyPossessionMsg", () => {
  it("signs the registration proof bytes with the key, and the proof verifies", () => {
    const m = buildProvePqcKeyPossessionMsg(ADDR, { pqcKeypair: kp, chainId: CHAIN });
    expect(m.typeUrl).toBe(TYPE_URL);
    const value = m.value as MsgProvePQCKeyPossession;
    expect(value.sender).toBe(ADDR);
    expect(
      verifyProofOfPossession({ chainId: CHAIN, account: ADDR, publicKey: kp.publicKey, proof: value.proofOfPossession }),
    ).toBe(true);
    // Bound to the chain, the account and the key.
    expect(
      verifyProofOfPossession({ chainId: "qorechain-vladi", account: ADDR, publicKey: kp.publicKey, proof: value.proofOfPossession }),
    ).toBe(false);
    expect(
      verifyProofOfPossession({ chainId: CHAIN, account: ADDR, publicKey: other.publicKey, proof: value.proofOfPossession }),
    ).toBe(false);
    expect(new TextDecoder().decode(proofOfPossessionSignBytes({ chainId: CHAIN, account: ADDR, publicKey: kp.publicKey }))).toMatch(
      /^qorechain-pqc-pop-v1\|qorechain-diana\|1\|qor1/,
    );
  });

  it("refuses a missing address, chain id or a key that protects nothing", () => {
    expect(() => buildProvePqcKeyPossessionMsg("", { pqcKeypair: kp, chainId: CHAIN })).toThrow(/address/);
    expect(() => buildProvePqcKeyPossessionMsg(ADDR, { pqcKeypair: kp, chainId: "" })).toThrow(/chainId/);
    const degenerate = { publicKey: new Uint8Array(2592), secretKey: kp.secretKey } as PqcKeypair;
    degenerate.publicKey.set(kp.publicKey.subarray(0, 32));
    expect(() => buildProvePqcKeyPossessionMsg(ADDR, { pqcKeypair: degenerate, chainId: CHAIN })).toThrow(/t1/);
  });
});

describe("ensurePqcPossessionProven", () => {
  it("does nothing for a key already proven", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const fetch = fakeRest({ account: registered(kp.publicKey, true) });
    const res = await ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: REST, fetch });
    expect(res).toEqual({ alreadyProven: true });
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("proves an unproven key with one MsgProvePQCKeyPossession whose proof verifies", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const fetch = fakeRest({ account: registered(kp.publicKey, false) });
    const res = await ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: REST, fetch });
    expect(res.alreadyProven).toBe(false);
    expect(res.txHash).toBe("ABCDEF");
    expect(signAndBroadcast).toHaveBeenCalledOnce();
    const [messages] = signAndBroadcast.mock.calls[0] as unknown as [{ typeUrl: string; value: MsgProvePQCKeyPossession }[]];
    expect(messages).toHaveLength(1);
    expect(messages[0].typeUrl).toBe(TYPE_URL);
    expect(messages[0].value.sender).toBe(ADDR);
    expect(
      verifyProofOfPossession({ chainId: CHAIN, account: ADDR, publicKey: kp.publicKey, proof: messages[0].value.proofOfPossession }),
    ).toBe(true);
  });

  it("reads the chain id from the node when not given, and defaults the keypair to the client's", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const fetch = fakeRest({ account: registered(kp.publicKey), chainId: "qorechain-devnet" });
    await ensurePqcPossessionProven(tx, { rest: REST, fetch });
    const [messages] = signAndBroadcast.mock.calls[0] as unknown as [{ value: MsgProvePQCKeyPossession }[]];
    expect(
      verifyProofOfPossession({
        chainId: "qorechain-devnet",
        account: ADDR,
        publicKey: kp.publicKey,
        proof: messages[0].value.proofOfPossession,
      }),
    ).toBe(true);
  });

  it("reads the account fresh, not from the registration cache", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const stale = fakeRest({ account: registered(kp.publicKey, false) });
    await fetchPqcStatus({ rest: REST, address: ADDR, fetch: stale }); // caches proven=false
    const fetch = fakeRest({ account: registered(kp.publicKey, true) });
    const res = await ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: REST, fetch });
    expect(res.alreadyProven).toBe(true);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("refuses a keypair that is not the registered key, and sends nothing", async () => {
    const { tx, signAndBroadcast } = fakeTx(other);
    const fetch = fakeRest({ account: registered(kp.publicKey, false) });
    await expect(ensurePqcPossessionProven(tx, { pqcKeypair: other, rest: REST, fetch })).rejects.toBeInstanceOf(
      PqcKeyMismatchError,
    );
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("refuses an account with no registered key, pointing to ensurePqcRegistered", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    const fetch = fakeRest({ account: { found: false } });
    await expect(ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: REST, fetch })).rejects.toThrow(
      /ensurePqcRegistered/,
    );
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });

  it("refuses when the network does not take the message yet", async () => {
    for (const features of [
      { features: [{ name: "pqc-possession-proof", enabled: false }] },
      { features: [{ name: "pqc-possession-flag", enabled: true }] },
    ]) {
      const { tx, signAndBroadcast } = fakeTx();
      const fetch = fakeRest({ account: registered(kp.publicKey, false), features });
      await expect(ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: REST, fetch })).rejects.toThrow(
        /does not take MsgProvePQCKeyPossession yet/,
      );
      expect(signAndBroadcast).not.toHaveBeenCalled();
    }
  });

  it("refuses when the client does not sign hybrid with that key", async () => {
    const fetch = fakeRest({ account: registered(kp.publicKey, false) });
    const classical = fakeTx(null);
    await expect(ensurePqcPossessionProven(classical.tx, { pqcKeypair: kp, rest: REST, fetch })).rejects.toThrow(
      /pqcKeypair/,
    );
    const wrong = fakeTx(other);
    await expect(ensurePqcPossessionProven(wrong.tx, { pqcKeypair: kp, rest: REST, fetch })).rejects.toThrow(
      /pqcKeypair/,
    );
    expect(classical.signAndBroadcast).not.toHaveBeenCalled();
    expect(wrong.signAndBroadcast).not.toHaveBeenCalled();
  });

  it("needs rest, and never guesses on an unreadable answer", async () => {
    const { tx, signAndBroadcast } = fakeTx();
    await expect(ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: "" })).rejects.toThrow(/rest/);
    const fetch = fakeRest({ account: { nope: 1 } });
    await expect(ensurePqcPossessionProven(tx, { pqcKeypair: kp, rest: REST, fetch })).rejects.toThrow(/cannot tell/);
    expect(signAndBroadcast).not.toHaveBeenCalled();
  });
});

describe("pqc 231 hint", () => {
  it("names the possession helper", () => {
    const e = decodeTxError({ code: 231, codespace: "pqc", rawLog: "PQC proof of possession does not verify" });
    expect(e.message).toMatch(/ensurePqcPossessionProven/);
  });

  it("a key already proven has its own kind: nothing to send", () => {
    const e = decodeTxError({ code: 231, codespace: "pqc", rawLog: "the key of qor1x is already proven" });
    expect(e.kind).toBe("pqc_possession_already_proven");
    expect(e.message).toMatch(/nothing to send/);
  });
});
