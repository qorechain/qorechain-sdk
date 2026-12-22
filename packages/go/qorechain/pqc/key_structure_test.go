package pqc

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"strings"
	"testing"
)

type keyStructureVector struct {
	Name                 string
	Algorithm            string
	AlgorithmID          int
	PublicKey            string
	WeakV1               bool
	WeakV2               bool
	ProbeVerifies        bool
	ProbeSignatureSha256 string
}

func loadKeyStructureVectors(t *testing.T) (string, []keyStructureVector) {
	t.Helper()
	raw, err := os.ReadFile("testdata/key-structure-v2-vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		ProbeMessage string               `json:"probeMessage"`
		Vectors      []keyStructureVector `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	if len(f.Vectors) < 20 {
		t.Fatalf("only %d vectors", len(f.Vectors))
	}
	return f.ProbeMessage, f.Vectors
}

func ksHex(t *testing.T, s string) []byte {
	t.Helper()
	b, err := hex.DecodeString(s)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestKeyStructureSharedVectors(t *testing.T) {
	probe, vectors := loadKeyStructureVectors(t)
	if string(KeyStructureProbeMessage) != probe {
		t.Fatalf("probe message %q, fixture %q", KeyStructureProbeMessage, probe)
	}
	for _, v := range vectors {
		t.Run(v.Name, func(t *testing.T) {
			pub := ksHex(t, v.PublicKey)
			if got := HasWeakKeyStructure(v.AlgorithmID, pub); got != v.WeakV1 {
				t.Errorf("version 1: got %v, want %v", got, v.WeakV1)
			}
			if got := HasWeakKeyStructureV2(v.AlgorithmID, pub); got != v.WeakV2 {
				t.Errorf("version 2: got %v, want %v", got, v.WeakV2)
			}
			if v.Algorithm != "ML-DSA-87" {
				return
			}
			sig := StructureProbeSignatureMLDSA87(pub, KeyStructureProbeMessage)
			if len(sig) != MLDSA87SignatureLength {
				t.Fatalf("probe signature is %d bytes", len(sig))
			}
			sum := sha256.Sum256(sig)
			if hex.EncodeToString(sum[:]) != v.ProbeSignatureSha256 {
				t.Errorf("probe signature sha256 %x, want %s", sum, v.ProbeSignatureSha256)
			}
			if got := StructureProbeVerifiesMLDSA87(pub); got != v.ProbeVerifies {
				t.Errorf("probe verifies: got %v, want %v", got, v.ProbeVerifies)
			}
			// Algorithm 0 (unspecified) is judged as ML-DSA-87, as on the chain.
			if got := HasWeakKeyStructureV2(AlgorithmUnspecified, pub); got != v.WeakV2 {
				t.Errorf("algorithm 0: got %v, want %v", got, v.WeakV2)
			}
		})
	}
}

// The standalone probe function, and its aliases, on every shared vector: the
// keys of another algorithm or size never verify.
func TestStructureProbeStandaloneAllVectors(t *testing.T) {
	_, vectors := loadKeyStructureVectors(t)
	if len(vectors) != 31 {
		t.Fatalf("%d vectors, want 31", len(vectors))
	}
	for _, v := range vectors {
		pub := ksHex(t, v.PublicKey)
		for name, f := range map[string]func([]byte) bool{
			"StructureProbeVerifiesMLDSA87":    StructureProbeVerifiesMLDSA87,
			"KeyStructureProbeVerifies":        KeyStructureProbeVerifies,
			"KeyStructureProbeVerifiesMLDSA87": KeyStructureProbeVerifiesMLDSA87,
		} {
			if got := f(pub); got != v.ProbeVerifies {
				t.Errorf("%s %s: got %v, want %v", name, v.Name, got, v.ProbeVerifies)
			}
		}
		sig := StructureProbeSignatureMLDSA87(pub, KeyStructureProbeMessage)
		if string(KeyStructureProbeSignature(pub, KeyStructureProbeMessage)) != string(sig) ||
			string(KeyStructureProbeMLDSA87(pub, KeyStructureProbeMessage)) != string(sig) {
			t.Errorf("%s: alias signature differs", v.Name)
		}
	}
	// The all-zero key: the probe verifies, though PQCVerify refuses the key.
	zero := make([]byte, MLDSA87PublicKeyLength)
	if !StructureProbeVerifiesMLDSA87(zero) {
		t.Fatal("probe must verify for the all-zero key")
	}
	if PQCVerify(zero, KeyStructureProbeMessage, StructureProbeSignatureMLDSA87(zero, KeyStructureProbeMessage)) {
		t.Fatal("PQCVerify must refuse the all-zero key")
	}
}

func TestKeyStructureScope(t *testing.T) {
	_, vectors := loadKeyStructureVectors(t)
	var near512 []byte
	for _, v := range vectors {
		if v.Name == "mldsa87 all 512" {
			near512 = ksHex(t, v.PublicKey)
		}
	}
	if near512 == nil {
		t.Fatal("vector missing")
	}
	if HasWeakKeyStructureV2(AlgorithmDilithium5, near512[:2591]) {
		t.Error("a key of another size is judged")
	}
	if HasWeakKeyStructureV2(9, near512) || HasWeakKeyStructureV2(AlgorithmMLKEM1024, near512) {
		t.Error("a key of another algorithm is judged")
	}
	for i := 0; i < 3; i++ {
		kp, err := GeneratePQCKeypair()
		if err != nil {
			t.Fatal(err)
		}
		if HasWeakKeyStructureV2(AlgorithmDilithium5, kp.PublicKey) {
			t.Fatal("an honest key fails the rule")
		}
	}
}

func TestKeyStructureAppliedByVerifyAndExtension(t *testing.T) {
	_, vectors := loadKeyStructureVectors(t)
	n := 0
	for _, v := range vectors {
		if v.Algorithm != "ML-DSA-87" || !v.WeakV2 || v.WeakV1 {
			continue
		}
		n++
		pub := ksHex(t, v.PublicKey)
		sig := StructureProbeSignatureMLDSA87(pub, KeyStructureProbeMessage)
		if PQCVerify(pub, KeyStructureProbeMessage, sig) {
			t.Errorf("%s: PQCVerify accepts a key the rule refuses", v.Name)
		}
		_, err := EncodeHybridSignatureExtension(AlgorithmDilithium5, make([]byte, MLDSA87SignatureLength), pub)
		if err == nil || !strings.Contains(err.Error(), "not the shape an honest key generation produces") {
			t.Errorf("%s: embedding the key: %v", v.Name, err)
		}
	}
	if n < 4 {
		t.Fatalf("only %d keys that only version 2 refuses", n)
	}
}
