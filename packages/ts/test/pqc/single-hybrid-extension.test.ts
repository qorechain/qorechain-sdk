import { describe, it, expect } from "vitest";

import {
  decodeTxError,
  txErrorFrom,
  PqcSingleHybridExtensionError,
  PQC_SINGLE_HYBRID_EXTENSION_MESSAGE,
  CHAIN_UPGRADE_V3_3_0,
} from "../../src/index";

const CHAIN_TEXT =
  "malformed PQC extension payload: 2 PQC hybrid signature extensions; a transaction carries at most one";

describe("one post-quantum hybrid signature extension per transaction (chain v3.3.0)", () => {
  it("names the plan", () => {
    expect(CHAIN_UPGRADE_V3_3_0).toBe("v3.3.0");
  });

  it("decodes the chain's refusal (pqc 24) into pqc_single_hybrid_extension", () => {
    const d = decodeTxError({ code: 24, codespace: "pqc", rawLog: CHAIN_TEXT });
    expect(d.kind).toBe("pqc_single_hybrid_extension");
    expect(d.code).toBe(24);
    expect(d.codespace).toBe("pqc");
    expect(d.message).toContain(PQC_SINGLE_HYBRID_EXTENSION_MESSAGE);
    const e = txErrorFrom({ code: 24, codespace: "pqc", rawLog: CHAIN_TEXT, txHash: "AB" });
    expect(e.kind).toBe("pqc_single_hybrid_extension");
    expect(e.txHash).toBe("AB");
  });

  it("decodes the text alone (a failed simulation or a CheckTx log)", () => {
    const d = decodeTxError({ code: 0, rawLog: `failed to execute message; ${CHAIN_TEXT}` });
    expect(d.kind).toBe("pqc_single_hybrid_extension");
    expect(d.codespace).toBe("pqc");
    expect(decodeTxError({ code: 1, codespace: "sdk", rawLog: "a transaction carries at most one" }).kind).toBe(
      "pqc_single_hybrid_extension",
    );
  });

  it("leaves the PQC multisig refusal alone", () => {
    const d = decodeTxError({
      code: 322,
      codespace: "pqc",
      rawLog: "malformed PQC multisig signature extension: a transaction carries at most one PQC multisig extension",
    });
    expect(d.kind).not.toBe("pqc_single_hybrid_extension");
  });

  it("the builder error carries the same kind and message", () => {
    const e = new PqcSingleHybridExtensionError(2);
    expect(e).toBeInstanceOf(Error);
    expect(e.kind).toBe("pqc_single_hybrid_extension");
    expect(e.distinctKeys).toBe(2);
    expect(e.message.startsWith(PQC_SINGLE_HYBRID_EXTENSION_MESSAGE)).toBe(true);
    expect(PQC_SINGLE_HYBRID_EXTENSION_MESSAGE).toBe(
      "a transaction carries at most one post-quantum signature; send one transaction per post-quantum signer or use a post-quantum multisig account",
    );
  });
});
