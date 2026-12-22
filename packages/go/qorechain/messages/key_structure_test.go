package messages

import (
	"encoding/hex"
	"encoding/json"
	"os"
	"strings"
	"testing"
)

// The registration and KEM key builders apply the chain's key structure rule
// (version 2) to the shared vectors in ../pqc/testdata.
func TestBuildersApplyKeyStructureRule(t *testing.T) {
	raw, err := os.ReadFile("../pqc/testdata/key-structure-v2-vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Vectors []struct {
			Name, Algorithm, PublicKey string
			WeakV2                     bool
		} `json:"vectors"`
	}
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	sig, kem := 0, 0
	for _, v := range f.Vectors {
		pub, err := hex.DecodeString(v.PublicKey)
		if err != nil {
			t.Fatal(err)
		}
		switch v.Algorithm {
		case "ML-DSA-87":
			sig++
			err = ValidateRegisteredPQCKey("hybrid", pub)
		case "ML-KEM-1024":
			kem++
			err = ValidateKEMPublicKey(KEMAlgorithmMLKEM1024, pub)
		default:
			continue
		}
		if v.WeakV2 && err == nil {
			t.Errorf("%s: accepted a key the chain refuses", v.Name)
		}
		if !v.WeakV2 && err != nil {
			t.Errorf("%s: refused an honest-shaped key: %v", v.Name, err)
		}
		if v.WeakV2 && err != nil && !strings.Contains(err.Error(), "honest key generation") && !strings.Contains(err.Error(), "all zero") {
			t.Errorf("%s: unexpected refusal: %v", v.Name, err)
		}
	}
	if sig < 10 || kem < 4 {
		t.Fatalf("vectors: %d signature keys, %d KEM keys", sig, kem)
	}
}
