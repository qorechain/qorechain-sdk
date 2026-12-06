package authenticator

import (
	"bytes"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/unified"
)

func TestDerivePQCCanonicalMnemonicForms(t *testing.T) {
	const m = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
	const acc = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d"
	want, err := DerivePQCCanonical(acc, m)
	if err != nil {
		t.Fatal(err)
	}
	for _, v := range []string{strings.ToUpper(m), "  " + m + "\n", strings.ReplaceAll(m, " ", "  "), strings.ReplaceAll(m, " ", "\t")} {
		got, err := DerivePQCCanonical(acc, v)
		if err != nil {
			t.Fatalf("variant refused: %v", err)
		}
		if !bytes.Equal(got.PublicKey, want.PublicKey) {
			t.Fatal("variant gave a different key")
		}
	}
	if c, _ := CanonicalMnemonic(" " + strings.ToUpper(m) + " "); c != m {
		t.Fatalf("canonical form = %q", c)
	}
	_, err = DerivePQCCanonical(acc, "abandon abandon secretword")
	if err == nil || err.Error() != "invalid mnemonic" || strings.Contains(err.Error(), "secretword") {
		t.Fatalf("invalid phrase: err = %v", err)
	}
}

func TestUnifiedAccountMatchesCanonicalDerivation(t *testing.T) {
	const m = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
	for _, v := range []string{m, strings.ToUpper(m), "  " + m + "\n", strings.ReplaceAll(m, " ", "\t")} {
		acc, err := unified.DeriveUnifiedAccount(v, 0)
		if err != nil {
			t.Fatalf("variant refused: %v", err)
		}
		want, err := DerivePQCCanonical(acc.Cosmos, v)
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(acc.Pqc.PublicKey, want.PublicKey) {
			t.Fatal("unified account PQC key differs from the canonical derivation")
		}
	}
}
