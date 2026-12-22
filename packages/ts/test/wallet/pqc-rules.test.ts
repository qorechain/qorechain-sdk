import { describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { sha256 } from "@noble/hashes/sha256";
import { bytesToHex, hexToBytes } from "@noble/hashes/utils";
import { generatePqcKeypair } from "../../src/accounts/pqc";
import { derivePqcCanonical, derivePqcLegacy, derivePqcRawSpelling } from "../../src/wallet/authenticator";
import {
  PQC_MAX_GENERATION,
  PqcAccountIndexMismatchError,
  PqcGenerationExhaustedError,
  PqcKeyNotFoundError,
  derivePqcKeyByRule,
  derivePqcNextRotation,
  nextPqcKeyRotation,
  derivePqcPathRule,
  derivePqcPathRuleFromNodeKey,
  derivePqcPhraseRule,
  pqcKeySearchOrder,
  pqcPathRuleHdPath,
  pqcPathRuleNodeKey,
  resolvePqcKey,
  resolvePqcKeyOffline,
  type PqcKeyRule,
  type PqcKeyRuleMatch,
} from "../../src/wallet/pqc-rules";
import type { FetchLike } from "../../src/query/http";

interface VectorKey {
  rule: PqcKeyRule;
  generation: number;
  seed: string;
  publicKeyPrefix: string;
  publicKeySha256: string;
}
interface VectorCase {
  name: string;
  addressKind: "cosmos" | "eth-style" | "eth-native";
  phrase: string;
  accountIndex: number;
  address: string;
  addressInputs: string[];
  keys: VectorKey[];
}

// The one vector file every SDK language reads.
const VECTORS = JSON.parse(
  readFileSync(new URL("../../../../test-vectors/pqc-derivation-rules.json", import.meta.url), "utf8"),
) as { cases: VectorCase[] };

const REST = "https://rest.example";
const SPEC = VECTORS.cases.find((c) => c.name === "spec-24-word")!;

function restServing(registered: Uint8Array | null, calls: string[] = []): FetchLike {
  return (async (url: string) => {
    calls.push(url);
    const body =
      registered === null
        ? { found: false }
        : { found: true, account: { public_key: Buffer.from(registered).toString("base64"), algorithm_id: 1 } };
    return { ok: true, status: 200, json: async () => body };
  }) as unknown as FetchLike;
}

describe("spec vectors (docs/PQC_MLDSA_DERIVATION.md)", () => {
  it("rule 2 generation 0 and 1 match the published values", () => {
    const n0 = derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 0 });
    expect(bytesToHex(n0.publicKey.slice(0, 16))).toBe("cca02668df442156df6aefdc861adec2");
    expect(bytesToHex(sha256(n0.publicKey))).toBe(
      "6e3abda4323844c217a63c7a3893aa8e9ab3227b7c4bd32ef208cdd08599c722",
    );
    const n1 = derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 1 });
    expect(bytesToHex(n1.publicKey.slice(0, 16))).toBe("7966f79915e00c211cab80039c4b622c");
    expect(bytesToHex(sha256(n1.publicKey))).toBe(
      "0d68838756ea98e46a8f770d36b7a052836846325de131c2b12a5cee2896e102",
    );
    const seeds = SPEC.keys.filter((k) => k.rule === "path").map((k) => k.seed.slice(0, 32));
    expect(seeds.slice(0, 2)).toEqual(["f2d8ef6d4440d2378614b4b75a392d5c", "f406c8302b769a026436cbd6797f0c83"]);
  });

  it("rule 1 generation 0 is the existing derivePqcCanonical vector", () => {
    const c = VECTORS.cases.find((x) => x.name === "sdk-12-word")!;
    const kp = derivePqcPhraseRule(c.address, c.phrase, 0);
    expect(bytesToHex(sha256(kp.publicKey))).toBe(
      "3d7bd2b98be09288b43a2fa18049789782d35c408f93099724417249707d1585",
    );
    expect(kp.publicKey).toEqual(derivePqcCanonical(c.address, c.phrase).publicKey);
  });

  it("the path rule node is m/44'/118'/0'/20561'/i'", () => {
    expect(pqcPathRuleHdPath(0)).toBe("m/44'/118'/0'/20561'/0'");
    expect(pqcPathRuleHdPath(7)).toBe("m/44'/118'/0'/20561'/7'");
  });
});

describe("shared vector file", () => {
  for (const c of VECTORS.cases) {
    for (const k of c.keys) {
      it(`${c.name}: ${k.rule} generation ${k.generation}`, () => {
        const fromSeed = generatePqcKeypair(hexToBytes(k.seed));
        expect(bytesToHex(fromSeed.publicKey.slice(0, 16))).toBe(k.publicKeyPrefix);
        expect(bytesToHex(sha256(fromSeed.publicKey))).toBe(k.publicKeySha256);
        for (const input of c.addressInputs) {
          const kp = derivePqcKeyByRule(input, c.phrase, k, { accountIndex: c.accountIndex });
          expect(bytesToHex(sha256(kp.publicKey))).toBe(k.publicKeySha256);
        }
      });
    }
  }

  it("the path rule from the node key equals the path rule from the phrase", () => {
    const node = pqcPathRuleNodeKey(SPEC.phrase, 0);
    expect(derivePqcPathRuleFromNodeKey(SPEC.address, node, 1).publicKey).toEqual(
      derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 1 }).publicKey,
    );
  });

  it("the phrase and path rules use the canonical phrase; the legacy key uses the phrase as given", () => {
    const typed = `  ${SPEC.phrase.toUpperCase().replace(/ /g, "   ")} `;
    expect(derivePqcPhraseRule(SPEC.address, typed, 3).publicKey).toEqual(
      derivePqcPhraseRule(SPEC.address, SPEC.phrase, 3).publicKey,
    );
    expect(derivePqcPathRule(SPEC.address, typed, { generation: 2 }).publicKey).toEqual(
      derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 2 }).publicKey,
    );
    expect(derivePqcKeyByRule(SPEC.address, typed, { rule: "legacy", generation: 0 }).publicKey).toEqual(
      derivePqcLegacy(typed).publicKey,
    );
  });

  it("refuses a generation outside 0..32 and a bad phrase", () => {
    expect(() => derivePqcPhraseRule(SPEC.address, SPEC.phrase, 33)).toThrow(/generation/);
    expect(() => derivePqcPhraseRule(SPEC.address, SPEC.phrase, -1)).toThrow(/generation/);
    expect(() => derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 1.5 })).toThrow(/generation/);
    expect(() => derivePqcKeyByRule(SPEC.address, SPEC.phrase, { rule: "legacy", generation: 1 })).toThrow();
    expect(() => derivePqcPathRule(SPEC.address, "abandon abandon abandon")).toThrow(/invalid mnemonic/);
    expect(() => derivePqcPathRuleFromNodeKey(SPEC.address, new Uint8Array(31))).toThrow(/32 bytes/);
  });
});

describe("search order", () => {
  it("is phrase 0..32, path 0..32, legacy, raw-spelling 0..32", () => {
    const order = pqcKeySearchOrder();
    expect(order).toHaveLength(3 * (PQC_MAX_GENERATION + 1) + 1);
    expect(order[0]).toEqual({ rule: "phrase", generation: 0 });
    expect(order[32]).toEqual({ rule: "phrase", generation: 32 });
    expect(order[33]).toEqual({ rule: "path", generation: 0 });
    expect(order[65]).toEqual({ rule: "path", generation: 32 });
    expect(order[66]).toEqual({ rule: "legacy", generation: 0 });
    expect(order[67]).toEqual({ rule: "raw-spelling", generation: 0 });
    expect(order[68]).toEqual({ rule: "raw-spelling", generation: 1 });
    expect(order[99]).toEqual({ rule: "raw-spelling", generation: 32 });
  });
});

describe("every vector key is found by the resolver", () => {
  for (const c of VECTORS.cases) {
    for (const k of c.keys) {
      it(`${c.name}: ${k.rule} generation ${k.generation}`, () => {
        const registered = generatePqcKeypair(hexToBytes(k.seed)).publicKey;
        for (const input of c.addressInputs) {
          const got = resolvePqcKeyOffline(input, c.phrase, registered, { accountIndex: c.accountIndex });
          expect({ rule: got.rule, generation: got.generation }).toEqual({ rule: k.rule, generation: k.generation });
        }
      });
    }
  }

  it("path keys appear only for the m/44'/118'/0'/0/i address kinds", () => {
    for (const c of VECTORS.cases) {
      if (c.keys.some((k) => k.rule === "path")) expect(["cosmos", "eth-style"]).toContain(c.addressKind);
    }
  });
});

describe("next rotation", () => {
  it("continues within the rule of the current key", () => {
    expect(nextPqcKeyRotation({ rule: "phrase", generation: 0 })).toEqual({ rule: "phrase", generation: 1 });
    expect(nextPqcKeyRotation({ rule: "path", generation: 31 })).toEqual({ rule: "path", generation: 32 });
    expect(nextPqcKeyRotation({ rule: "legacy", generation: 0 })).toEqual({ rule: "phrase", generation: 0 });
    expect(nextPqcKeyRotation({ rule: "raw-spelling", generation: 0 })).toEqual({ rule: "phrase", generation: 0 });
    // A raw-spelling key rotates to the canonical rule 1 key of the same generation.
    expect(nextPqcKeyRotation({ rule: "raw-spelling", generation: 5 })).toEqual({ rule: "phrase", generation: 5 });
    expect(nextPqcKeyRotation({ rule: "raw-spelling", generation: 32 })).toEqual({ rule: "phrase", generation: 32 });
    expect(() => nextPqcKeyRotation({ rule: "raw-spelling", generation: 33 })).toThrow(/generation/);
    const raw = VECTORS.cases.find((x) => x.name === "raw-spelling-24-word")!;
    expect(derivePqcNextRotation(raw.address, raw.phrase, { rule: "raw-spelling", generation: 1 }).keypair.publicKey).toEqual(
      derivePqcPhraseRule(raw.address, SPEC.phrase, 1).publicKey,
    );
    const next = derivePqcNextRotation(SPEC.address, SPEC.phrase, { rule: "path", generation: 1 });
    expect(next.rule).toBe("path");
    expect(next.generation).toBe(2);
    expect(next.keypair.publicKey).toEqual(derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 2 }).publicKey);
  });

  it("throws PqcGenerationExhaustedError past generation 32, no wrap-around", () => {
    for (const rule of ["phrase", "path"] as const) {
      const err = (() => {
        try {
          derivePqcNextRotation(SPEC.address, SPEC.phrase, { rule, generation: 32 });
        } catch (e) {
          return e;
        }
      })();
      expect(err).toBeInstanceOf(PqcGenerationExhaustedError);
      expect((err as PqcGenerationExhaustedError).kind).toBe("pqc_generation_exhausted");
      expect((err as PqcGenerationExhaustedError).rule).toBe(rule);
      expect((err as PqcGenerationExhaustedError).generation).toBe(32);
      expect((err as Error).message).toMatch(/move the funds to a new account/i);
      expect((err as Error).message).not.toContain("abandon");
    }
    expect(() => nextPqcKeyRotation({ rule: "phrase", generation: 33 })).toThrow(/generation/);
  });
});

describe("resolvePqcKey (mocked REST)", () => {
  const targets: PqcKeyRuleMatch[] = [
    { rule: "phrase", generation: 0 },
    { rule: "phrase", generation: 1 },
    { rule: "phrase", generation: 32 },
    { rule: "path", generation: 0 },
    { rule: "path", generation: 1 },
    { rule: "path", generation: 32 },
    { rule: "legacy", generation: 0 },
  ];

  for (const t of targets) {
    it(`finds ${t.rule} generation ${t.generation}`, async () => {
      const registered = derivePqcKeyByRule(SPEC.address, SPEC.phrase, t).publicKey;
      const calls: string[] = [];
      const got = await resolvePqcKey(SPEC.address, SPEC.phrase, {
        rest: `${REST}/`,
        fetch: restServing(registered, calls),
      });
      expect(got.rule).toBe(t.rule);
      expect(got.generation).toBe(t.generation);
      expect(got.keypair.publicKey).toEqual(registered);
      expect(calls).toEqual([`${REST}/qorechain/pqc/v1/account/${SPEC.address}`]);
    });
  }

  it("reads a 0x address as its qor1 form", async () => {
    const registered = derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 2 }).publicKey;
    const calls: string[] = [];
    const got = await resolvePqcKey(SPEC.addressInputs[2], SPEC.phrase, { rest: REST, fetch: restServing(registered, calls) });
    expect(got).toMatchObject({ rule: "path", generation: 2 });
    expect(calls[0]).toBe(`${REST}/qorechain/pqc/v1/account/${SPEC.address}`);
  });

  it("uses the account index for the path rule", async () => {
    const c = VECTORS.cases.find((x) => x.name === "spec-24-word-index-1")!;
    const k = c.keys.find((x) => x.rule === "path" && x.generation === 5)!;
    const registered = derivePqcPathRule(c.address, c.phrase, { accountIndex: 1, generation: 5 }).publicKey;
    expect(bytesToHex(sha256(registered))).toBe(k.publicKeySha256);
    const got = await resolvePqcKey(c.address, c.phrase, { rest: REST, accountIndex: 1, fetch: restServing(registered) });
    expect(got).toMatchObject({ rule: "path", generation: 5 });
    await expect(
      resolvePqcKey(c.address, c.phrase, { rest: REST, accountIndex: 0, fetch: restServing(registered) }),
    ).rejects.toBeInstanceOf(PqcAccountIndexMismatchError);
  });

  it("does not find a path rule key made over an address that is not m/44'/118'/0'/0/i", () => {
    // sdk-12-word's address is the eth-native m/44'/60'/0'/0/0 address: rule 2 is not defined for it.
    const c = VECTORS.cases.find((x) => x.name === "sdk-12-word")!;
    expect(c.addressKind).toBe("eth-native");
    const offSpec = derivePqcPathRule(c.address, c.phrase, { generation: 0 }).publicKey;
    const err = (() => {
      try {
        resolvePqcKeyOffline(c.address, c.phrase, offSpec);
      } catch (e) {
        return e;
      }
    })();
    expect(err).toBeInstanceOf(PqcKeyNotFoundError);
    expect(err).not.toBeInstanceOf(PqcAccountIndexMismatchError);
    expect((err as PqcKeyNotFoundError).kind).toBe("pqc_key_not_found");
  });

  it("finds the path rule for both forms of the m/44'/118'/0'/0/i address", async () => {
    for (const name of ["sdk-12-word-cosmos", "sdk-12-word-eth-style"]) {
      const c = VECTORS.cases.find((x) => x.name === name)!;
      const k = c.keys.find((x) => x.rule === "path" && x.generation === 1)!;
      const registered = generatePqcKeypair(hexToBytes(k.seed)).publicKey;
      for (const input of c.addressInputs) {
        const calls: string[] = [];
        const got = await resolvePqcKey(input, c.phrase, { rest: REST, fetch: restServing(registered, calls) });
        expect(got).toMatchObject({ rule: "path", generation: 1 });
        expect(calls).toEqual([`${REST}/qorechain/pqc/v1/account/${c.address}`]);
      }
    }
  });

  it("throws PqcAccountIndexMismatchError when nothing matches and the address is not at the account index", async () => {
    const c = VECTORS.cases.find((x) => x.name === "spec-24-word-index-1")!;
    const other = generatePqcKeypair(new Uint8Array(32).fill(5)).publicKey;
    const err = await resolvePqcKey(c.address, c.phrase, { rest: REST, fetch: restServing(other) }).catch(
      (e: unknown) => e,
    );
    expect(err).toBeInstanceOf(PqcAccountIndexMismatchError);
    expect(err).toBeInstanceOf(PqcKeyNotFoundError);
    expect((err as PqcAccountIndexMismatchError).kind).toBe("pqc_account_index_mismatch");
    expect((err as PqcAccountIndexMismatchError).reason).toBe("no-match");
    expect((err as PqcAccountIndexMismatchError).accountIndex).toBe(0);
    expect((err as PqcAccountIndexMismatchError).address).toBe(c.address);
    expect((err as Error).message).toMatch(/account index 0/);
    expect((err as Error).message).not.toContain("abandon");
    // At the right index it is a plain no-match.
    const right = await resolvePqcKey(c.address, c.phrase, { rest: REST, accountIndex: 1, fetch: restServing(other) }).catch(
      (e: unknown) => e,
    );
    expect(right).toBeInstanceOf(PqcKeyNotFoundError);
    expect(right).not.toBeInstanceOf(PqcAccountIndexMismatchError);
    // An eth-native m/44'/60'/0'/0/i address at its index is a plain no-match too.
    const eth = VECTORS.cases.find((x) => x.name === "sdk-12-word")!;
    const ethErr = (() => {
      try {
        resolvePqcKeyOffline(eth.address, eth.phrase, other);
      } catch (e) {
        return e;
      }
    })();
    expect((ethErr as PqcKeyNotFoundError).kind).toBe("pqc_key_not_found");
    // The phrase rule does not depend on the index: its keys are still found.
    const r1 = derivePqcPhraseRule(c.address, c.phrase, 3).publicKey;
    expect(resolvePqcKeyOffline(c.address, c.phrase, r1, { accountIndex: 0 })).toMatchObject({
      rule: "phrase",
      generation: 3,
    });
  });

  it("throws PqcKeyNotFoundError (no-match) when no candidate is the registered key", async () => {
    const other = generatePqcKeypair(new Uint8Array(32).fill(7)).publicKey;
    const err = await resolvePqcKey(SPEC.address, SPEC.phrase, { rest: REST, fetch: restServing(other) }).catch(
      (e: unknown) => e,
    );
    expect(err).toBeInstanceOf(PqcKeyNotFoundError);
    expect((err as PqcKeyNotFoundError).reason).toBe("no-match");
    expect((err as PqcKeyNotFoundError).kind).toBe("pqc_key_not_found");
    expect((err as PqcKeyNotFoundError).address).toBe(SPEC.address);
    expect((err as Error).message).not.toContain("abandon");
  });

  it("throws PqcKeyNotFoundError (not-registered) when the account has no key", async () => {
    const err = await resolvePqcKey(SPEC.address, SPEC.phrase, { rest: REST, fetch: restServing(null) }).catch(
      (e: unknown) => e,
    );
    expect(err).toBeInstanceOf(PqcKeyNotFoundError);
    expect((err as PqcKeyNotFoundError).reason).toBe("not-registered");
  });

  it("throws (never 'not registered') on an unreadable answer, after one retry", async () => {
    let n = 0;
    const broken = (async () => {
      n++;
      return { ok: false, status: 502, json: async () => ({}) };
    }) as unknown as FetchLike;
    await expect(resolvePqcKey(SPEC.address, SPEC.phrase, { rest: REST, fetch: broken })).rejects.toThrow(
      /cannot read the registered PQC key/,
    );
    expect(n).toBe(2);
  });

  it("stores the match in the cache and tries the cached match first", async () => {
    const cache = new Map<string, PqcKeyRuleMatch>();
    const registered = derivePqcPathRule(SPEC.address, SPEC.phrase, { generation: 4 }).publicKey;
    await resolvePqcKey(SPEC.address, SPEC.phrase, { rest: REST, fetch: restServing(registered), cache });
    expect(cache.get(SPEC.address)).toEqual({ rule: "path", generation: 4 });

    // A stale entry (the key was rotated) is replaced after the full search.
    const rotated = derivePqcPhraseRule(SPEC.address, SPEC.phrase, 1).publicKey;
    const got = resolvePqcKeyOffline(SPEC.address, SPEC.phrase, rotated, { cache });
    expect(got).toMatchObject({ rule: "phrase", generation: 1 });
    expect(cache.get(SPEC.address)).toEqual({ rule: "phrase", generation: 1 });

    // A malformed entry is ignored.
    cache.set(SPEC.address, { rule: "path", generation: 99 });
    expect(resolvePqcKeyOffline(SPEC.address, SPEC.phrase, rotated, { cache })).toMatchObject({
      rule: "phrase",
      generation: 1,
    });
  });

  it("drops the cached entry when the registered key differs from the cached one", () => {
    const cache = new Map<string, PqcKeyRuleMatch>();
    const deleted: string[] = [];
    const spy = {
      get: (a: string) => cache.get(a),
      set: (a: string, m: PqcKeyRuleMatch) => cache.set(a, m),
      delete: (a: string) => {
        deleted.push(a);
        return cache.delete(a);
      },
    };
    const gen0 = derivePqcPhraseRule(SPEC.address, SPEC.phrase, 0).publicKey;
    resolvePqcKeyOffline(SPEC.address, SPEC.phrase, gen0, { cache: spy });
    expect(cache.get(SPEC.address)).toEqual({ rule: "phrase", generation: 0 });
    expect(deleted).toEqual([]);

    // Same registered key: the entry is kept and nothing is dropped.
    resolvePqcKeyOffline(SPEC.address, SPEC.phrase, gen0, { cache: spy });
    expect(deleted).toEqual([]);

    // The key on chain moved to generation 2: the entry is dropped, then the new match stored.
    const gen2 = derivePqcPhraseRule(SPEC.address, SPEC.phrase, 2).publicKey;
    expect(resolvePqcKeyOffline(SPEC.address, SPEC.phrase, gen2, { cache: spy })).toMatchObject({
      rule: "phrase",
      generation: 2,
    });
    expect(deleted).toEqual([SPEC.address]);
    expect(cache.get(SPEC.address)).toEqual({ rule: "phrase", generation: 2 });
  });

  it("leaves no entry when the registered key matches no candidate", () => {
    const cache = new Map<string, PqcKeyRuleMatch>([[SPEC.address, { rule: "path", generation: 3 }]]);
    const other = generatePqcKeypair(new Uint8Array(32).fill(9)).publicKey;
    expect(() => resolvePqcKeyOffline(SPEC.address, SPEC.phrase, other, { cache })).toThrow(PqcKeyNotFoundError);
    expect(cache.has(SPEC.address)).toBe(false);
  });

  it("leaves no entry when the account no longer has a registered key", async () => {
    const cache = new Map<string, PqcKeyRuleMatch>([[SPEC.address, { rule: "phrase", generation: 0 }]]);
    await expect(
      resolvePqcKey(SPEC.address, SPEC.phrase, { rest: REST, fetch: restServing(null), cache }),
    ).rejects.toBeInstanceOf(PqcKeyNotFoundError);
    expect(cache.has(SPEC.address)).toBe(false);
  });

  it("keys the cache by the lower-case qor1 form, so a 0x or upper-case input drops the same entry", () => {
    const c = VECTORS.cases.find((x) => x.addressInputs.length > 1) ?? SPEC;
    const cache = new Map<string, PqcKeyRuleMatch>([[c.address, { rule: "phrase", generation: 0 }]]);
    const gen1 = derivePqcPhraseRule(c.address, c.phrase, 1).publicKey;
    for (const input of c.addressInputs) {
      expect(resolvePqcKeyOffline(input, c.phrase, gen1, { cache })).toMatchObject({ rule: "phrase", generation: 1 });
    }
    expect([...cache.keys()]).toEqual([c.address]);
    expect(cache.get(c.address)).toEqual({ rule: "phrase", generation: 1 });
  });

  it("finds the raw-spelling key last, from the phrase exactly as typed", async () => {
    const c = VECTORS.cases.find((x) => x.name === "raw-spelling-24-word")!;
    const k = c.keys.find((x) => x.rule === "raw-spelling")!;
    const registered = derivePqcRawSpelling(c.address, c.phrase).publicKey;
    expect(bytesToHex(sha256(registered))).toBe(k.publicKeySha256);
    const got = await resolvePqcKey(c.address, c.phrase, { rest: REST, fetch: restServing(registered) });
    expect(got).toMatchObject({ rule: "raw-spelling", generation: 0 });
    expect(got.keypair.publicKey).toEqual(registered);
    // The canonical spelling cannot reach it: it is recognised from the typed phrase only.
    expect(() => resolvePqcKeyOffline(c.address, SPEC.phrase, registered)).toThrow(PqcKeyNotFoundError);
    // For a typed phrase, the phrase rule still matches first when it is the registered key.
    const canonical = derivePqcCanonical(c.address, c.phrase).publicKey;
    expect(resolvePqcKeyOffline(c.address, c.phrase, canonical)).toMatchObject({ rule: "phrase", generation: 0 });
  });

  it("finds raw-spelling generations 1..32, after every other key", async () => {
    const c = VECTORS.cases.find((x) => x.name === "raw-spelling-24-word")!;
    for (const k of c.keys.filter((x) => x.rule === "raw-spelling" && x.generation > 0)) {
      const registered = derivePqcKeyByRule(c.address, c.phrase, k).publicKey;
      expect(bytesToHex(sha256(registered))).toBe(k.publicKeySha256);
      const got = await resolvePqcKey(c.address, c.phrase, { rest: REST, fetch: restServing(registered) });
      expect(got).toMatchObject({ rule: "raw-spelling", generation: k.generation });
      // Recognised from the phrase as stored only, never from the canonical spelling.
      expect(() => resolvePqcKeyOffline(c.address, SPEC.phrase, registered)).toThrow(PqcKeyNotFoundError);
    }
    // The cache keeps a raw-spelling generation like any other.
    const cache = new Map<string, PqcKeyRuleMatch>();
    const gen2 = derivePqcKeyByRule(c.address, c.phrase, { rule: "raw-spelling", generation: 2 }).publicKey;
    resolvePqcKeyOffline(c.address, c.phrase, gen2, { cache });
    expect(cache.get(c.address)).toEqual({ rule: "raw-spelling", generation: 2 });
    expect(resolvePqcKeyOffline(c.address, c.phrase, gen2, { cache })).toMatchObject({ rule: "raw-spelling", generation: 2 });
    expect(() => derivePqcKeyByRule(c.address, c.phrase, { rule: "raw-spelling", generation: 33 })).toThrow(/generation/);
  });

  it("requires a valid BIP-39 phrase for the legacy and raw-spelling keys", () => {
    const junk = "not a valid phrase at all";
    expect(() => resolvePqcKeyOffline(SPEC.address, junk, derivePqcLegacy(junk).publicKey)).toThrow(/invalid mnemonic/);
  });

  it("resolvePqcKeyOffline takes the registered key directly", () => {
    const registered = derivePqcLegacy(SPEC.phrase).publicKey;
    expect(resolvePqcKeyOffline(SPEC.address, SPEC.phrase, registered)).toMatchObject({
      rule: "legacy",
      generation: 0,
    });
    expect(() => resolvePqcKeyOffline(SPEC.address, SPEC.phrase, new Uint8Array(2592))).toThrow(PqcKeyNotFoundError);
  });
});
