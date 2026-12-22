import { describe, expect, it, vi } from "vitest";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

// Stand in for a `@qorechain/pqc` whose verify refuses some keys before it
// verifies (0.2.6 refuses keys whose public vector is all zero). The structure
// probe must not depend on it: it is judged on exactly those keys.
vi.mock("@qorechain/pqc", async (importOriginal) => {
  const real = await importOriginal<typeof import("@qorechain/pqc")>();
  const refusing = {
    ...real.mldsa87,
    verify: (pk: Uint8Array, msg: Uint8Array, sig: Uint8Array) =>
      pk.subarray(32).every((b) => b === 0) ? false : real.mldsa87.verify(pk, msg, sig),
  };
  return { ...real, mldsa87: refusing, mldsa: refusing };
});

const {
  KEY_STRUCTURE_PROBE_MESSAGE,
  keyStructureProbeMlDsa87,
  keyStructureProbeSignature,
  keyStructureProbeVerifies,
  keyStructureProbeVerifiesMlDsa87,
  structureProbeSignatureMlDsa87,
  structureProbeVerifiesMlDsa87,
} = await import("../../src/index");

interface Vector {
  Name: string;
  Algorithm: string;
  PublicKey: string;
  ProbeVerifies?: boolean;
}

const here = dirname(fileURLToPath(import.meta.url));
const fixture = JSON.parse(readFileSync(join(here, "../fixtures/key-structure-v2-vectors.json"), "utf8")) as {
  vectors: Vector[];
};

function unhex(s: string): Uint8Array {
  return Uint8Array.from(s.match(/../g)!.map((b) => parseInt(b, 16)));
}

describe("structure probe: the standalone function uses a plain FIPS 204 verifier", () => {
  it("has all 31 shared vectors", () => {
    expect(fixture.vectors.length).toBe(31);
  });

  for (const v of fixture.vectors) {
    const want = v.ProbeVerifies ?? false;
    it(`${v.Name}: probe verifies ${want}`, () => {
      const pub = unhex(v.PublicKey);
      expect(structureProbeVerifiesMlDsa87(pub)).toBe(want);
      expect(keyStructureProbeVerifies(pub)).toBe(want);
      expect(keyStructureProbeVerifiesMlDsa87(pub)).toBe(want);
    });
  }

  it("verifies for the all-zero key even when the pqc wrapper refuses it", () => {
    const zero = new Uint8Array(2592);
    expect(structureProbeVerifiesMlDsa87(zero)).toBe(true);
  });
});

describe("structure probe: name aliases", () => {
  it("are the same functions", () => {
    expect(keyStructureProbeSignature).toBe(structureProbeSignatureMlDsa87);
    expect(keyStructureProbeMlDsa87).toBe(structureProbeSignatureMlDsa87);
    expect(keyStructureProbeVerifies).toBe(structureProbeVerifiesMlDsa87);
    expect(keyStructureProbeVerifiesMlDsa87).toBe(structureProbeVerifiesMlDsa87);
    const pk = new Uint8Array(2592).fill(3);
    expect(keyStructureProbeSignature(pk, KEY_STRUCTURE_PROBE_MESSAGE)).toEqual(
      structureProbeSignatureMlDsa87(pk, KEY_STRUCTURE_PROBE_MESSAGE),
    );
  });
});
