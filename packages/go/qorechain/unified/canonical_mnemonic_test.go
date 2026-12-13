package unified

import (
	"bytes"
	"strings"
	"testing"
)

func TestDeriveUnifiedAccountCanonicalisesPhrase(t *testing.T) {
	phrase := "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
	base, err := DeriveUnifiedAccount(phrase, 0)
	if err != nil {
		t.Fatal(err)
	}
	for _, v := range []string{
		"  " + phrase + "\n",
		strings.Replace(phrase, " ", "  ", 1),
		strings.ToUpper(phrase),
		strings.ReplaceAll(phrase, " ", "\t"),
	} {
		acc, err := DeriveUnifiedAccount(v, 0)
		if err != nil {
			t.Fatalf("variant refused: %v", err)
		}
		if acc.Cosmos != base.Cosmos || !bytes.Equal(acc.PrivateKey, base.PrivateKey) {
			t.Fatal("variant gave another account")
		}
		if !bytes.Equal(acc.Pqc.PublicKey, base.Pqc.PublicKey) {
			t.Fatal("variant gave another PQC key")
		}
	}
	if _, err := DeriveUnifiedAccount(strings.Replace(phrase, "about", "abandon", 1), 0); err == nil {
		t.Fatal("bad checksum accepted")
	}
}
