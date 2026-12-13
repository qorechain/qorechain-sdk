import { describe, it, expect } from "vitest";

import { deriveUnifiedAccount } from "../../src/accounts/unified";
import { derivePqcCanonical } from "../../src/wallet/authenticator";

const PHRASE =
  "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";
const VARIANTS = [
  `  ${PHRASE}\n`,
  PHRASE.replace(" ", "  "),
  PHRASE.toUpperCase(),
  PHRASE.replace(/ /g, "\t"),
];

describe("deriveUnifiedAccount canonicalises the phrase", () => {
  it("gives the same account and PQC key for any spacing or case of the phrase", async () => {
    const base = await deriveUnifiedAccount(PHRASE, 0);
    const canonical = derivePqcCanonical(base.cosmos, PHRASE);
    expect(Buffer.from(base.pqc.publicKey)).toEqual(Buffer.from(canonical.publicKey));
    for (const v of VARIANTS) {
      const acc = await deriveUnifiedAccount(v, 0);
      expect(acc.cosmos).toBe(base.cosmos);
      expect(acc.privateKey).toBe(base.privateKey);
      expect(Buffer.from(acc.pqc.publicKey)).toEqual(Buffer.from(base.pqc.publicKey));
      expect(Buffer.from(derivePqcCanonical(acc.cosmos, v).publicKey)).toEqual(
        Buffer.from(acc.pqc.publicKey),
      );
    }
  });

  it("still refuses a phrase that is not a valid mnemonic", async () => {
    await expect(deriveUnifiedAccount(PHRASE.replace("about", "abandon"), 0)).rejects.toThrow(
      /invalid mnemonic/,
    );
  });
});
