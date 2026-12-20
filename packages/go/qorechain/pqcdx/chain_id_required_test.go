package pqcdx

import (
	"strings"
	"testing"
)

const possessionFlagOn = `{"features":[{"name":"pqc-possession-flag","enabled":true,"known":true,"staged":false}],"height":"9"}`

// Without a chain id a proof can be neither signed nor checked: the helper
// refuses before anything is sent instead of sending a proof the chain refuses.
func TestEnsureRegisteredWithoutChainIDRefusesTheProof(t *testing.T) {
	ps := newProveServer(t, `{"found":false,"account":null}`, possessionFlagOn)
	signer := proveSigner(t, ps.URL)
	signer.ChainID = ""

	_, err := New(signer, Options{}).EnsurePQCRegistered(RegisterOptions{Force: true})
	if err == nil || !strings.Contains(strings.ToLower(err.Error()), "chain id") {
		t.Fatalf("helper-signed proof: %v", err)
	}
	_, err = New(signer, Options{}).EnsurePQCRegistered(RegisterOptions{Force: true, ProofOfPossession: []byte{1, 2, 3}})
	if err == nil || !strings.Contains(err.Error(), "ChainID is required") {
		t.Fatalf("supplied proof: %v", err)
	}
	if ps.sent() != 0 {
		t.Fatalf("broadcasts = %d", ps.sent())
	}
}
