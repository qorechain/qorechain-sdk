import { describe, it, expect } from "vitest";

import { decodeTxError } from "../../src/errors";

const CHAIN_TEXT = "PQC account already registered";
const HINT = "this account already has a post-quantum key registered; use rotation to change it";

describe("pqc 7: the account already has a key", () => {
  it("decodes the code with a specific kind and hint", () => {
    const e = decodeTxError({ code: 7, codespace: "pqc", rawLog: `failed to execute message; ${CHAIN_TEXT}` });
    expect(e.kind).toBe("pqc_key_already_registered");
    expect(e.codespace).toBe("pqc");
    expect(e.message.startsWith(HINT)).toBe(true);
    expect(e.message).toContain(CHAIN_TEXT);
  });

  it("decodes the bare code", () => {
    const e = decodeTxError({ code: 7, codespace: "pqc" });
    expect(e.kind).toBe("pqc_key_already_registered");
    expect(e.message).toBe(HINT);
  });

  it("recognises the refusal from the chain's text alone", () => {
    const e = decodeTxError({ code: 0, rawLog: `rpc error: ${CHAIN_TEXT} [abc]` } as never);
    expect(e.code).toBe(7);
    expect(e.kind).toBe("pqc_key_already_registered");
  });
});
