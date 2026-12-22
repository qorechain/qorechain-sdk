import { describe, it, expect } from "vitest";

import { decodeTxError } from "../../src/errors";
import { deriveUnifiedAccount } from "../../src/accounts/unified";
import { derivePqcCanonical } from "../../src/wallet/authenticator";

const PHRASE =
  "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const REGISTERED = "post-quantum public key already registered for another account";

describe("pqc 417: a key another account holds", () => {
  it("decodes the code with a hint to generate a new key", () => {
    const e = decodeTxError({ code: 417, codespace: "pqc", rawLog: `failed to execute message; ${REGISTERED}` });
    expect(e.kind).toBe("pqc_key_in_use");
    expect(e.codespace).toBe("pqc");
    expect(e.message).toMatch(/^this post-quantum key is already used by another account; generate a new key/);
    expect(e.message).toMatch(/derivePqcCanonical/);
  });

  it("recognises the refusal from its text alone", () => {
    const e = decodeTxError({ code: 0, rawLog: `rpc error: code = Unknown desc = ${REGISTERED} [abc]: unknown request` } as never);
    expect(e.kind).toBe("pqc_key_in_use");
    expect(e.code).toBe(417);
  });

  it("an account re-registering its own key still decodes as code 7", () => {
    expect(decodeTxError({ code: 7, codespace: "pqc" }).kind).not.toBe("pqc_key_in_use");
  });
});

describe("the canonical post-quantum key is bound to the account", () => {
  it("two accounts of one phrase get two different keys", async () => {
    const a0 = await deriveUnifiedAccount(PHRASE, 0);
    const a1 = await deriveUnifiedAccount(PHRASE, 1);
    expect(a0.cosmos).not.toBe(a1.cosmos);
    expect(Buffer.from(a0.pqc.publicKey)).not.toEqual(Buffer.from(a1.pqc.publicKey));
  });

  it("derivePqcCanonical gives a different key for each address", async () => {
    const a0 = await deriveUnifiedAccount(PHRASE, 0);
    const a1 = await deriveUnifiedAccount(PHRASE, 1);
    const k0 = derivePqcCanonical(a0.cosmos, PHRASE);
    const k1 = derivePqcCanonical(a1.cosmos, PHRASE);
    expect(Buffer.from(k0.publicKey)).not.toEqual(Buffer.from(k1.publicKey));
    expect(Buffer.from(k0.publicKey)).toEqual(Buffer.from(a0.pqc.publicKey));
    expect(Buffer.from(k1.publicKey)).toEqual(Buffer.from(a1.pqc.publicKey));
  });
});
