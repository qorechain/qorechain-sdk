package pqc

import (
	"bytes"
	"testing"

	"golang.org/x/crypto/sha3"
)

func shake64(parts ...[]byte) []byte {
	h := sha3.NewShake256()
	for _, p := range parts {
		h.Write(p)
	}
	out := make([]byte, 64)
	h.Read(out)
	return out
}

// forgeForZeroKey makes a signature that satisfies the ML-DSA-87 verification
// equations for the all-zero public key without any secret: with t1 = 0 and
// z = 0, w'1 = 0, so the challenge is just H(mu || w1Encode(0)).
func forgeForZeroKey(message []byte) (publicKey, signature []byte) {
	publicKey = make([]byte, MLDSA87PublicKeyLength)
	tr := shake64(publicKey)
	mu := shake64(tr, []byte{0, 0}, message)
	ctilde := shake64(mu, make([]byte, 1024))
	signature = append(append([]byte{}, ctilde...), bytes.Repeat([]byte{0, 0, 8, 0, 0x80}, 896)...)
	signature = append(signature, make([]byte, 83)...)
	return publicKey, signature
}

func TestPQCVerifyRefusesDegenerateKey(t *testing.T) {
	msg := []byte("degenerate key forgery")
	pk, sig := forgeForZeroKey(msg)
	if len(sig) != MLDSA87SignatureLength {
		t.Fatalf("forged signature length %d", len(sig))
	}
	if !IsDegeneratePQCPublicKey(pk) {
		t.Fatal("all-zero key not reported degenerate")
	}
	if PQCVerify(pk, msg, sig) {
		t.Fatal("PQCVerify accepted a signature forged for the all-zero key")
	}
	kp, err := GeneratePQCKeypair()
	if err != nil {
		t.Fatal(err)
	}
	if IsDegeneratePQCPublicKey(kp.PublicKey) {
		t.Fatal("honest key reported degenerate")
	}
	good, err := PQCSign(kp.SecretKey, msg)
	if err != nil {
		t.Fatal(err)
	}
	if !PQCVerify(kp.PublicKey, msg, good) {
		t.Fatal("honest signature refused")
	}
}
