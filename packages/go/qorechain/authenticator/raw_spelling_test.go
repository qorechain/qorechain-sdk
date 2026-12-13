package authenticator

import (
	"crypto/sha256"
	"encoding/hex"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/unified"
)

// Shared vector, identical in every SDK language.
const (
	rawVectorCanonical = "test test test test test test test test test test test junk"
	rawVectorAddress   = "qor17w0adeg64ky0daxwd2ugyuneellmjgnxhkv37z"
	rawVectorPhrase    = "  TEST test  test\ttest test test test test test test test Junk "
	rawVectorRawHash   = "aabacea995b776b40bf515c3680669c93d6a3517f964baf3681227de63aa70af"
	rawVectorCanonHash = "496d22a541ab5e694f7d44b3b4bff765efdad1df463b11ffedab29aa453284cd"
)

func sha256Hex(b []byte) string {
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:])
}

func TestRawSpellingSharedVector(t *testing.T) {
	acct, err := unified.DeriveUnifiedAccount(rawVectorPhrase, 0)
	if err != nil {
		t.Fatal(err)
	}
	if acct.Cosmos != rawVectorAddress {
		t.Fatalf("address = %s, want %s", acct.Cosmos, rawVectorAddress)
	}
	raw, err := DerivePQCRawSpelling(rawVectorAddress, rawVectorPhrase)
	if err != nil {
		t.Fatal(err)
	}
	if got := sha256Hex(raw.PublicKey); got != rawVectorRawHash {
		t.Errorf("raw-spelling key hash = %s, want %s", got, rawVectorRawHash)
	}
	canon, err := DerivePQCCanonical(rawVectorAddress, rawVectorPhrase)
	if err != nil {
		t.Fatal(err)
	}
	if got := sha256Hex(canon.PublicKey); got != rawVectorCanonHash {
		t.Errorf("canonical key hash = %s, want %s", got, rawVectorCanonHash)
	}
	// Over the canonical spelling both derivations give the canonical key.
	same, err := DerivePQCRawSpelling(rawVectorAddress, rawVectorCanonical)
	if err != nil {
		t.Fatal(err)
	}
	if got := sha256Hex(same.PublicKey); got != rawVectorCanonHash {
		t.Errorf("raw-spelling over the canonical phrase = %s, want %s", got, rawVectorCanonHash)
	}
	// A 0x address resolves to the same key.
	evm, err := DerivePQCRawSpelling(acct.Evm, rawVectorPhrase)
	if err != nil {
		t.Fatal(err)
	}
	if sha256Hex(evm.PublicKey) != rawVectorRawHash {
		t.Error("0x address gives a different raw-spelling key")
	}
}

func TestDerivePQCRawSpellingRefusesInvalidPhrase(t *testing.T) {
	if _, err := DerivePQCRawSpelling(rawVectorAddress, "test test test test test test test test test test test test"); err == nil {
		t.Fatal("expected a bad-checksum phrase to be refused")
	}
	if _, err := DerivePQCRawSpelling(rawVectorAddress, "not a phrase"); err == nil {
		t.Fatal("expected garbage to be refused")
	}
	if _, err := DerivePQCRawSpelling("qor1bad", rawVectorPhrase); err == nil {
		t.Fatal("expected a bad address to be refused")
	}
}

func TestDetectPQCDerivation(t *testing.T) {
	canon, _ := DerivePQCCanonical(rawVectorAddress, rawVectorPhrase)
	raw, _ := DerivePQCRawSpelling(rawVectorAddress, rawVectorPhrase)
	legacy, _ := DerivePQCLegacy(rawVectorPhrase)
	other, _ := DerivePQCLegacy("something else")
	cases := []struct {
		name string
		key  []byte
		want DetectedDerivation
	}{
		{"canonical", canon.PublicKey, DetectedCanonical},
		{"raw-spelling", raw.PublicKey, DetectedRawSpelling},
		{"legacy", legacy.PublicKey, DetectedLegacy},
		{"unknown", other.PublicKey, DetectedUnknown},
		{"empty", nil, DetectedUnknown},
	}
	for _, c := range cases {
		got, err := DetectPQCDerivation(c.key, rawVectorAddress, rawVectorPhrase)
		if err != nil {
			t.Fatalf("%s: %v", c.name, err)
		}
		if got != c.want {
			t.Errorf("%s: got %q, want %q", c.name, got, c.want)
		}
	}
	// Canonical wins when the phrase is already canonical (raw == canonical).
	got, err := DetectPQCDerivation(canon.PublicKey, rawVectorAddress, rawVectorCanonical)
	if err != nil || got != DetectedCanonical {
		t.Errorf("canonical phrase: got %q, %v", got, err)
	}
	if _, err := DetectPQCDerivation(canon.PublicKey, rawVectorAddress, "not a phrase"); err == nil {
		t.Error("expected an invalid phrase to return an error")
	}
}

func TestRotateRawSpellingToCanonical(t *testing.T) {
	const chainID = "qorechain-diana"
	res, err := RotateRawSpellingToCanonical(rawVectorAddress, rawVectorPhrase, chainID, 1)
	if err != nil {
		t.Fatal(err)
	}
	if res.Msg == nil || res.Msg.Sender != rawVectorAddress {
		t.Fatalf("unexpected message: %+v", res.Msg)
	}
	if sha256Hex(res.Msg.OldPublicKey) != rawVectorRawHash {
		t.Error("old public key is not the raw-spelling key")
	}
	if sha256Hex(res.Msg.NewPublicKey) != rawVectorCanonHash {
		t.Error("new public key is not the canonical key")
	}
	sb := []byte(RotationSignBytes(chainID, 1, rawVectorAddress, res.Msg.OldPublicKey, res.Msg.NewPublicKey))
	if !pqc.PQCVerify(res.Msg.OldPublicKey, sb, res.Msg.OldSignature) {
		t.Error("old signature does not verify")
	}
	if !pqc.PQCVerify(res.Msg.NewPublicKey, sb, res.Msg.NewSignature) {
		t.Error("new signature does not verify")
	}
}

func TestRotateRawSpellingToCanonicalRefusesCanonicalPhrase(t *testing.T) {
	_, err := RotateRawSpellingToCanonical(rawVectorAddress, rawVectorCanonical, "qorechain-diana", 1)
	if err == nil || !strings.Contains(err.Error(), "nothing to rotate") {
		t.Fatalf("expected nothing-to-rotate error, got %v", err)
	}
	if _, err := RotateRawSpellingToCanonical(rawVectorAddress, "not a phrase", "qorechain-diana", 1); err == nil {
		t.Fatal("expected an invalid phrase to be refused")
	}
	if _, err := RotatePQCKeyMsgFromMnemonic(rawVectorAddress, rawVectorPhrase, "qorechain-diana", 1, DerivationCanonical, DerivationRawSpelling); err == nil {
		t.Fatal("expected the raw-spelling derivation to be refused as the new key")
	}
}
