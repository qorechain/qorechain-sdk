import { describe, it, expect, vi } from "vitest";
import { ed25519 } from "@noble/curves/ed25519";

import {
  svmWindowKeyProofSignBytes,
  signSvmWindowKeyProof,
  verifySvmWindowKeyProof,
  prepareSvmWindowKeyProof,
  fetchSvmWindowKeyProof,
  openSvmWindowMsg,
  closeSvmWindowMsg,
  svmWindowLimitsNotice,
  classifySvmWindowRefusal,
  fetchSvmWindow,
  fetchSvmFlatFee,
  SVM_WINDOW_GRANT_REFUSED_TEXT,
  SPL_TOKEN_PROGRAM_ID,
} from "../../src/pqc/svm-window";
import { qcbWithdrawMsg, qcbCancelWithdrawalMsg, toQcbHex32 } from "../../src/helpers/qcb";
import { msg } from "../../src/messages";
import { qorechainRegistry } from "../../src/messages/registry";
import { MsgOpenSVMWindow } from "../../src/codegen/qorechain/pqc/v1/tx";
import { TxClient } from "../../src/tx/builder";

const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");
const fromHex = (h: string) => Uint8Array.from(Buffer.from(h, "hex"));

// The chain's published svm_key_proof vector (core TestSVMWindowKeyProofVector*).
const V = {
  chainId: "qorechain-diana",
  sender: "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d",
  seed: fromHex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"),
  pubHex: "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664",
  pub58: "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj",
  msg0Hex:
    "716f7265636861696e2d73766d2d77696e646f772d6b65792d76317c716f7265636861696e2d6469616e617c716f72317a7967337a7967337a7967337a7967337a7967337a7967337a7967337a796733346b717038647c3943366879626851364179636570396a61556e5036754c395a5976446a55703161536b46575055464a74706a",
  sig: {
    "0": "786b449dcd4b85c2225819c9ac993fbe97a2cfdce7f9ffba07e6895fad0b9b8d3a0634aae5b21d28d366590b3858c7085c8c856a90770fd919ee1bff728b0801",
    "1": "73cbac750db584e0d58e112c79e176e2b74ce3bab4553ceb004585e8cdac2a0eff59d609362be8dd12831cf697fd488085ff1f842196e4c274e72ea12e122403",
    "18446744073709551615":
      "2a57b1f03459ca3d57ee285df9bdde96869a5e15b330c6e3166895ab3a5164b13d7d23faaeafc28bf7eb11e92dae99fb952bb24e0e88bf3d71358852ac3a480d",
  } as Record<string, string>,
};

const base = { chainId: V.chainId, sender: V.sender, svmPubkey: V.pub58 };

function jsonFetch(body: unknown, status = 200) {
  return vi.fn(async () => ({ ok: status < 400, status, json: async () => body }) as unknown as Response);
}

describe("svm_key_proof (chain vector)", () => {
  it("derives the published public key", () => {
    expect(hex(ed25519.getPublicKey(V.seed))).toBe(V.pubHex);
  });

  it("builds the N=0 sign bytes exactly", () => {
    const b = svmWindowKeyProofSignBytes(base);
    expect(b.length).toBe(131);
    expect(hex(b)).toBe(V.msg0Hex);
    expect(hex(svmWindowKeyProofSignBytes({ ...base, svmPubkey: fromHex(V.pubHex) }))).toBe(V.msg0Hex);
  });

  it.each([
    ["0", 131],
    ["1", 133],
    ["18446744073709551615", 152],
  ])("signs N=%s like the chain", (n, len) => {
    const p = { ...base, nonce: BigInt(n) };
    expect(svmWindowKeyProofSignBytes(p).length).toBe(len);
    const sig = signSvmWindowKeyProof(V.seed, p);
    expect(hex(sig)).toBe(V.sig[n]);
    expect(verifySvmWindowKeyProof(sig, p)).toBe(true);
    expect(verifySvmWindowKeyProof(sig, { ...p, nonce: BigInt(n) === 0n ? 1n : 0n })).toBe(false);
  });

  it("refuses a nonce out of range, a non-canonical sender and a foreign seed", () => {
    expect(() => svmWindowKeyProofSignBytes({ ...base, nonce: 1n << 64n })).toThrow(/out of range/);
    expect(() => svmWindowKeyProofSignBytes({ ...base, nonce: -1n })).toThrow(/out of range/);
    expect(() => svmWindowKeyProofSignBytes({ ...base, sender: V.sender.toUpperCase() })).toThrow(/canonical/);
    expect(() => signSvmWindowKeyProof(new Uint8Array(32).fill(9), base)).toThrow(/does not match/);
  });
});

describe("key proof nonce query", () => {
  it("reads the nonce and checks the node's sign bytes", async () => {
    const text = new TextDecoder().decode(svmWindowKeyProofSignBytes({ ...base, nonce: 1n }));
    const f = jsonFetch({ svm_pubkey: V.pub58, nonce: "1", key_proof_required: true, sign_bytes: text, chain_id: V.chainId });
    const r = await prepareSvmWindowKeyProof({ rest: "https://rest/", ...base, fetch: f });
    expect(f).toHaveBeenCalledWith(
      `https://rest/qorechain/pqc/v1/svm_window_key_proof/${V.pub58}?sender=${V.sender}`,
    );
    expect(r.info.nonce).toBe(1n);
    expect(hex(signSvmWindowKeyProof(V.seed, r.params))).toBe(V.sig["1"]);
  });

  it("refuses when the node's sign bytes or chain differ", async () => {
    await expect(
      prepareSvmWindowKeyProof({ rest: "r", ...base, fetch: jsonFetch({ nonce: "0", sign_bytes: "other", chain_id: V.chainId }) }),
    ).rejects.toThrow(/differ/);
    await expect(
      prepareSvmWindowKeyProof({ rest: "r", ...base, fetch: jsonFetch({ nonce: "0", chain_id: "qorechain-vladi" }) }),
    ).rejects.toThrow(/not qorechain-diana/);
  });

  it("throws on a transport error", async () => {
    await expect(fetchSvmWindowKeyProof({ rest: "r", svmPubkey: V.pub58, fetch: jsonFetch({}, 500) })).rejects.toThrow(
      /HTTP 500/,
    );
  });
});

describe("MsgOpenSVMWindow", () => {
  const proof = fromHex(V.sig["0"]);
  const ok = { sender: V.sender, svmPubkey: V.pub58, blocks: 100, maxTxs: 5, maxValue: 1_000_000, svmKeyProof: proof };

  it("encodes fields 1-9 and round-trips through the registry", () => {
    const m = openSvmWindowMsg({ ...ok, allowedPrograms: [SPL_TOKEN_PROGRAM_ID], onBehalfMaxTxs: 2, onBehalfMaxValue: 2800 });
    expect(m.typeUrl).toBe("/qorechain.pqc.v1.MsgOpenSVMWindow");
    const any = qorechainRegistry().encodeAsAny(m);
    const back = MsgOpenSVMWindow.decode(any.value);
    expect(hex(back.svmPubkey)).toBe(V.pubHex);
    expect(back.blocks).toBe("100");
    expect(hex(back.svmKeyProof)).toBe(V.sig["0"]);
    expect(back.onBehalfMaxTxs).toBe("2");
    expect(back.onBehalfMaxValue).toBe("2800");
    expect(back.allowedPrograms).toEqual([SPL_TOKEN_PROGRAM_ID]);
  });

  it("omits fields 8 and 9 when there is no on-behalf budget", () => {
    const bytes = MsgOpenSVMWindow.encode(MsgOpenSVMWindow.fromPartial(openSvmWindowMsg(ok).value)).finish();
    // The encoding ends with field 7 (tag 0x3a, length 64, the proof): no field 8 or 9 follows.
    expect(bytes[bytes.length - 66]).toBe(0x3a);
    expect(bytes[bytes.length - 65]).toBe(64);
    expect(hex(bytes.slice(-64))).toBe(V.sig["0"]);
  });

  it("checks the bounds the chain enforces", () => {
    expect(() => openSvmWindowMsg({ ...ok, svmKeyProof: new Uint8Array(10) })).toThrow(/64-byte/);
    expect(() => openSvmWindowMsg({ ...ok, blocks: 0 })).toThrow(/blocks/);
    expect(() => openSvmWindowMsg({ ...ok, maxTxs: 0 })).toThrow(/maxTxs/);
    expect(() => openSvmWindowMsg({ ...ok, svmPubkey: new Uint8Array(31) })).toThrow(/32 bytes/);
    expect(() => openSvmWindowMsg({ ...ok, allowedPrograms: ["abc"] })).toThrow(/allowedPrograms/);
    expect(() => openSvmWindowMsg({ ...ok, onBehalfMaxTxs: 3, onBehalfMaxValue: 4000, svmFlatFee: 1400 })).toThrow(
      /4200 uqor/,
    );
    expect(() => openSvmWindowMsg({ ...ok, onBehalfMaxTxs: 3, onBehalfMaxValue: 4200, svmFlatFee: 1400 })).not.toThrow();
    expect(() => openSvmWindowMsg({ ...ok, chainId: "qorechain-vladi" })).toThrow(/not open on qorechain-vladi/);
  });

  it("builds MsgCloseSVMWindow", () => {
    expect(closeSvmWindowMsg(V.sender).typeUrl).toBe("/qorechain.pqc.v1.MsgCloseSVMWindow");
    expect(() => closeSvmWindowMsg(V.sender.toUpperCase())).toThrow(/canonical/);
  });
});

describe("window limits and refusals", () => {
  it("shows the default-scope notice, the token-scope notice, or nothing", () => {
    expect(svmWindowLimitsNotice()).toHaveLength(2);
    expect(svmWindowLimitsNotice([SPL_TOKEN_PROGRAM_ID])[0]).toMatch(/outlive the window/);
    expect(svmWindowLimitsNotice(["11111111111111111111111111111111"])).toEqual([]);
  });

  it("maps lasting-grant refusals to the user text", () => {
    expect(classifySvmWindowRefusal(new Error("svm window: cannot approve a delegate: the grant would outlive the window"))).toBe(
      SVM_WINDOW_GRANT_REFUSED_TEXT,
    );
    expect(classifySvmWindowRefusal({ rawLog: "cannot leave extension authorities on new mint" })).toBe(
      SVM_WINDOW_GRANT_REFUSED_TEXT,
    );
    expect(classifySvmWindowRefusal("insufficient funds")).toBeUndefined();
  });
});

describe("SVM window queries", () => {
  it("parses the window answer", async () => {
    const f = jsonFetch({
      found: true,
      address: V.sender,
      svm_pubkey: V.pub58,
      live: true,
      max_txs: "5",
      remaining_value: "9007199254740993",
      allowed_programs: [SPL_TOKEN_PROGRAM_ID],
      key_proven: true,
      key_proof_required: true,
      key_usable: true,
      key_proof_nonce: "2",
    });
    const w = await fetchSvmWindow({ rest: "https://rest", svmPubkey: V.pub58, fetch: f });
    expect(f).toHaveBeenCalledWith(`https://rest/qorechain/pqc/v1/svm_window_by_key/${V.pub58}`);
    expect(w).toMatchObject({ found: true, keyUsable: true, keyProofNonce: 2n, remainingValue: 9007199254740993n });
  });

  it("computes the flat fee from compute_budget_max", async () => {
    expect(await fetchSvmFlatFee({ rest: "r", fetch: jsonFetch({ params: { compute_budget_max: "1400000" } }) })).toBe(1400n);
    expect(await fetchSvmFlatFee({ rest: "r", fetch: jsonFetch({ params: { compute_budget_max: "10" } }) })).toBe(1n);
  });
});

describe("MsgSolanaTransaction + QCB", () => {
  it("encodes MsgSolanaTransaction", () => {
    const m = msg.svm.solanaTransaction({ relayer: V.sender, transaction: new Uint8Array([1, 2, 3]) });
    expect(qorechainRegistry().encodeAsAny(m).typeUrl).toBe("/qorechain.svm.v1.MsgSolanaTransaction");
  });

  it("normalises hex32 and pads EVM addresses", () => {
    expect(toQcbHex32("0x" + "AB".repeat(32))).toBe("ab".repeat(32));
    expect(toQcbHex32("0x" + "11".repeat(20))).toBe("0".repeat(24) + "11".repeat(20));
    expect(() => toQcbHex32("0x1234")).toThrow(/32 bytes/);
  });

  it("builds and encodes the user-side QCB messages", () => {
    const w = qcbWithdrawMsg({
      sender: V.sender,
      route: "ethereum",
      token: "0x" + "22".repeat(20),
      recipient: "0x" + "33".repeat(20),
      amount: 5n,
    });
    expect(w.value).toMatchObject({ route: "ethereum", amount: "5", recipient: "0".repeat(24) + "33".repeat(20) });
    expect(qorechainRegistry().encodeAsAny(w).typeUrl).toBe("/qorechain.bridge.v1.MsgQCBWithdraw");
    expect(() => qcbWithdrawMsg({ ...w.value, sender: V.sender, amount: 0 })).toThrow(/positive/);
    const c = qcbCancelWithdrawalMsg(V.sender, "ff".repeat(32));
    expect(qorechainRegistry().encodeAsAny(c).typeUrl).toBe("/qorechain.bridge.v1.MsgQCBCancelWithdrawal");
  });
});

describe("SVM writes on mainnet", () => {
  it("are refused before signing", async () => {
    const client = {
      getChainId: vi.fn(async () => "qorechain-vladi"),
      signAndBroadcast: vi.fn(),
      simulate: vi.fn(),
    };
    const tx = new TxClient({ signingClient: client as never, senderAddress: V.sender });
    await expect(
      tx.signAndBroadcast([msg.svm.solanaTransaction({ relayer: V.sender, transaction: new Uint8Array([1]) })], {
        amount: [],
        gas: "200000",
      }),
    ).rejects.toThrow(/not open on qorechain-vladi/);
    expect(client.signAndBroadcast).not.toHaveBeenCalled();
  });
});
