import { describe, it, expect } from "vitest";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { sha256 } from "@noble/hashes/sha256";

import {
  KEY_STRUCTURE_PROBE_MESSAGE,
  WEAK_KEY_STRUCTURE_MESSAGE,
  hasWeakKeyStructure,
  hasWeakKeyStructureV2,
  structureProbeSignatureMlDsa87,
  structureProbeVerifiesMlDsa87,
} from "../../src/pqc/key-structure";
import { validateRegisteredPqcKey, verifyProofOfPossession } from "../../src/pqc/key-integrity";
import { validateKemPublicKey } from "../../src/pqc/kem";
import { buildHybridSignatureExtension, generatePqcKeypair, pqcVerify } from "../../src/accounts/pqc";
import * as sdk from "../../src";

interface Vector {
  Name: string;
  Algorithm: string;
  AlgorithmID: number;
  PublicKey: string;
  WeakV1: boolean;
  WeakV2: boolean;
  ProbeVerifies?: boolean;
  ProbeSignatureSha256?: string;
}

const here = dirname(fileURLToPath(import.meta.url));
const fixture = JSON.parse(
  readFileSync(join(here, "../fixtures/key-structure-v2-vectors.json"), "utf8"),
) as { probeMessage: string; vectors: Vector[] };

function unhex(s: string): Uint8Array {
  return Uint8Array.from(s.match(/../g)!.map((b) => parseInt(b, 16)));
}
function hex(b: Uint8Array): string {
  return Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
}

describe("key structure rule version 2: shared vectors", () => {
  it("uses the chain's probe message", () => {
    expect(new TextDecoder().decode(KEY_STRUCTURE_PROBE_MESSAGE)).toBe(fixture.probeMessage);
    expect(fixture.vectors.length).toBeGreaterThan(20);
  });

  for (const v of fixture.vectors) {
    it(`${v.Name}: version 1 ${v.WeakV1}, version 2 ${v.WeakV2}`, () => {
      const pub = unhex(v.PublicKey);
      expect(hasWeakKeyStructure(v.AlgorithmID, pub)).toBe(v.WeakV1);
      expect(hasWeakKeyStructureV2(v.AlgorithmID, pub)).toBe(v.WeakV2);
      if (v.Algorithm === "ML-DSA-87") {
        const sig = structureProbeSignatureMlDsa87(pub, KEY_STRUCTURE_PROBE_MESSAGE);
        expect(sig.length).toBe(4627);
        expect(hex(sha256(sig))).toBe(v.ProbeSignatureSha256);
        expect(structureProbeVerifiesMlDsa87(pub)).toBe(v.ProbeVerifies);
        // Algorithm 0 (unspecified) is judged as ML-DSA-87, as on the chain.
        expect(hasWeakKeyStructureV2(0, pub)).toBe(v.WeakV2);
      }
    });
  }
});

describe("key structure rule version 2: scope", () => {
  const near512 = fixture.vectors.find((v) => v.Name === "mldsa87 all 512")!;

  it("judges only a key of the algorithm's exact size and a known algorithm", () => {
    const pub = unhex(near512.PublicKey);
    expect(hasWeakKeyStructureV2(1, pub.subarray(0, 2591))).toBe(false);
    expect(hasWeakKeyStructureV2(9, pub)).toBe(false);
    expect(hasWeakKeyStructureV2(2, pub)).toBe(false);
  });

  it("passes honest keys from the SDK's own key generation", () => {
    for (let i = 0; i < 4; i++) {
      const kp = generatePqcKeypair(new Uint8Array(32).fill(i + 1));
      expect(hasWeakKeyStructureV2(1, kp.publicKey)).toBe(false);
    }
  });

  it("is exported from the package root", () => {
    expect(sdk.hasWeakKeyStructureV2).toBe(hasWeakKeyStructureV2);
    expect(sdk.WEAK_KEY_STRUCTURE_MESSAGE).toBe(WEAK_KEY_STRUCTURE_MESSAGE);
  });
});

describe("key structure rule version 2: where the SDK applies it", () => {
  const weakSig = fixture.vectors.filter((v) => v.Algorithm === "ML-DSA-87" && v.WeakV2 && !v.WeakV1);
  const weakKem = fixture.vectors.filter((v) => v.Algorithm === "ML-KEM-1024" && v.WeakV2 && !v.WeakV1);

  it("has keys that only version 2 refuses", () => {
    expect(weakSig.length).toBeGreaterThan(3);
    expect(weakKem.length).toBeGreaterThan(1);
  });

  it("registration and rotation refuse them with the chain's wording", () => {
    for (const v of weakSig) {
      expect(() => validateRegisteredPqcKey("hybrid", unhex(v.PublicKey))).toThrow(
        /not the shape an honest key generation produces/,
      );
    }
  });

  it("verification returns false for them, also for the probe signature that verifies under the library", () => {
    for (const v of weakSig) {
      const pub = unhex(v.PublicKey);
      const sig = structureProbeSignatureMlDsa87(pub, KEY_STRUCTURE_PROBE_MESSAGE);
      expect(pqcVerify(pub, KEY_STRUCTURE_PROBE_MESSAGE, sig)).toBe(false);
      expect(
        verifyProofOfPossession({ chainId: "qorechain-diana", account: "qor1x", publicKey: pub, proof: sig }),
      ).toBe(false);
    }
  });

  it("a hybrid signature refuses to embed them", () => {
    const pub = unhex(weakSig[0].PublicKey);
    expect(() =>
      buildHybridSignatureExtension({ algorithmId: 1, signature: new Uint8Array(4627), publicKey: pub }),
    ).toThrow(/not the shape an honest key generation produces/);
  });

  it("a KEM key registration refuses them", () => {
    for (const v of weakKem) {
      expect(() => validateKemPublicKey(unhex(v.PublicKey))).toThrow(
        /not the shape an honest key generation produces/,
      );
    }
    const honest = fixture.vectors.find((v) => v.Name === "mlkem1024 honest 0")!;
    expect(() => validateKemPublicKey(unhex(honest.PublicKey))).not.toThrow();
  });
});
