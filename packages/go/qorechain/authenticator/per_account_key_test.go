package authenticator

import (
	"bytes"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/unified"
)

// Two accounts from one mnemonic get two different post-quantum keys: the key
// is bound to the account address.
func TestPQCKeyIsPerAccount(t *testing.T) {
	a0, err := unified.DeriveUnifiedAccount(testMnemonic, 0)
	if err != nil {
		t.Fatal(err)
	}
	a1, err := unified.DeriveUnifiedAccount(testMnemonic, 1)
	if err != nil {
		t.Fatal(err)
	}
	if a0.Cosmos == a1.Cosmos {
		t.Fatal("index 0 and 1 gave the same address")
	}
	if bytes.Equal(a0.Pqc.PublicKey, a1.Pqc.PublicKey) {
		t.Fatal("index 0 and 1 gave the same PQC key")
	}

	k0, err := DerivePQCCanonical(a0.Cosmos, testMnemonic)
	if err != nil {
		t.Fatal(err)
	}
	k1, err := DerivePQCCanonical(a1.Cosmos, testMnemonic)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Equal(k0.PublicKey, k1.PublicKey) {
		t.Fatal("same mnemonic, two addresses: same PQC key")
	}
	if !bytes.Equal(k0.PublicKey, a0.Pqc.PublicKey) || !bytes.Equal(k1.PublicKey, a1.Pqc.PublicKey) {
		t.Fatal("canonical derivation differs from the unified account key")
	}
}
