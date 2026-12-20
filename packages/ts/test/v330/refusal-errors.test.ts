import { describe, it, expect, vi } from "vitest";

import { decodeTxError, toQoreTxError, QoreTxError } from "../../src/errors";
import { TxClient, type SigningClientLike } from "../../src/tx/builder";

/** cosmjs's BroadcastTxError, as the live network throws it on a CheckTx refusal. */
function broadcastTxError(code: number, codespace: string, log: string) {
  return Object.assign(
    new Error(`Broadcasting transaction failed with code ${code} (codespace: ${codespace}). Log: ${log}`),
    { name: "BroadcastTxError", code, codespace, log },
  );
}

const POP_LOG = "a proof of possession is required (no fee charged): PQC proof of possession does not verify";
const SIM_ERR = new Error(
  "Query failed with (6): rpc error: code = Unknown desc = dilithium pubkey required for hybrid or pqc_only key type: invalid PQC key length [cosmossdk.io/errors@v1.0.2/errors.go:151] with gas used: '1159': unknown request",
);

describe("refusals before a block become QoreTxError", () => {
  it("a cosmjs BroadcastTxError (CheckTx)", () => {
    const e = toQoreTxError(broadcastTxError(231, "pqc", POP_LOG));
    expect(e).toBeInstanceOf(QoreTxError);
    expect(e).toMatchObject({ code: 231, codespace: "pqc", kind: "pqc_proof_of_possession_invalid" });
  });

  it("the codespace and code read from the message text alone", () => {
    expect(toQoreTxError(new Error(`Broadcasting transaction failed with code 231 (codespace: pqc). Log: ${POP_LOG}`))).toMatchObject({
      code: 231,
      codespace: "pqc",
      kind: "pqc_proof_of_possession_invalid",
    });
    expect(toQoreTxError(new Error("failed: codespace: pqc code: 7 PQC account already registered"))).toMatchObject({
      code: 7,
      codespace: "pqc",
      kind: "pqc_key_already_registered",
    });
  });

  it("a refusal at simulate", () => {
    const e = toQoreTxError(SIM_ERR);
    expect(e).toBeInstanceOf(QoreTxError);
    expect(e).toMatchObject({ codespace: "pqc", code: 3, kind: "pqc_key_invalid_length" });
    const unknown = toQoreTxError(new Error("Query failed with (6): rpc error: code = Unknown desc = something new: unknown request"));
    expect(unknown).toMatchObject({ kind: "simulation_refused" });
    expect(unknown!.message).toMatch(/something new/);
  });

  it("leaves other errors alone", () => {
    expect(toQoreTxError(new Error("fetch failed"))).toBeUndefined();
    const q = new QoreTxError(decodeTxError({ code: 5, codespace: "sdk" }));
    expect(toQoreTxError(q)).toBe(q);
  });

  it("possession already proven has its own kind and hint", () => {
    const log = "PQC proof of possession does not verify: the key of qor18vakp9we35c40q7xz9llvsy04z3p2c7k5fsqju is already proven";
    const d = decodeTxError({ code: 231, codespace: "pqc", rawLog: log });
    expect(d.kind).toBe("pqc_possession_already_proven");
    expect(d.message).toMatch(/already proven; nothing to send/);
    expect(decodeTxError({ code: 0, rawLog: log }).kind).toBe("pqc_possession_already_proven");
    // A bridge deposit "already proven" is another matter.
    expect(decodeTxError({ code: 9, codespace: "bridge", rawLog: "deposit 0xab is already proven" }).kind).not.toBe(
      "pqc_possession_already_proven",
    );
  });

  it("TxClient throws QoreTxError for a CheckTx refusal and a simulation refusal", async () => {
    const client = {
      simulate: vi.fn(async () => {
        throw SIM_ERR;
      }),
      signAndBroadcast: vi.fn(async () => {
        throw broadcastTxError(231, "pqc", POP_LOG);
      }),
      signAndBroadcastSync: vi.fn(async () => {
        throw broadcastTxError(13, "sdk", "insufficient fee");
      }),
    };
    const tx = new TxClient({ signingClient: client as unknown as SigningClientLike, senderAddress: "qor1x" });
    const m = [{ typeUrl: "/cosmos.bank.v1beta1.MsgSend", value: {} }];
    const fee = { amount: [{ denom: "uqor", amount: "1" }], gas: "100000" };
    await expect(tx.signAndBroadcast(m, fee)).rejects.toMatchObject({ kind: "pqc_proof_of_possession_invalid" });
    await expect(tx.signAndBroadcast(m, fee, "", { mode: "sync" })).rejects.toMatchObject({ kind: "insufficient_fee" });
    await expect(tx.signAndBroadcast(m, "auto")).rejects.toBeInstanceOf(QoreTxError);
    await expect(tx.simulate(m)).rejects.toMatchObject({ codespace: "pqc", code: 3 });
    await expect(tx.estimateGas(m)).rejects.toBeInstanceOf(QoreTxError);
  });
});
