package pqcdx

import (
	"encoding/binary"
	"errors"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
)

// multisigMemberBytes are the bytes a multisig member key signs: another
// domain than the single-key proof of possession.
func multisigMemberBytes(chainID, account string, publicKey []byte) []byte {
	alg := make([]byte, 4)
	binary.BigEndian.PutUint32(alg, uint32(pqc.AlgorithmDilithium5))
	out := []byte("qorechain-pqc-multisig-pop-v1|" + chainID + "|")
	out = append(out, alg...)
	out = append(out, []byte("|"+account+"|")...)
	return append(out, publicKey...)
}

func ensureWithProof(t *testing.T, proof []byte) (*gasServer, error) {
	t.Helper()
	gs := newGasServer(t, `{"found":false,"account":null}`)
	signer := restSigner(t, gs.URL)
	_, err := New(signer, Options{}).EnsurePQCRegistered(RegisterOptions{ProofOfPossession: proof})
	return gs, err
}

func TestPopLocalCheckValidProofIsSent(t *testing.T) {
	signer := testSigner(t)
	proof, err := messages.SignProofOfPossession(signer.ChainID, signer.Account.Address, signer.PQCKeypair)
	if err != nil {
		t.Fatal(err)
	}
	if err := messages.AssertProofOfPossession(signer.ChainID, signer.Account.Address, signer.PQCKeypair.PublicKey, proof); err != nil {
		t.Fatalf("valid proof refused: %v", err)
	}
	gs, err := ensureWithProof(t, proof)
	if err != nil {
		t.Fatalf("valid proof refused: %v", err)
	}
	if len(gs.broadcasts) != 1 {
		t.Fatalf("broadcasts = %d, want 1", len(gs.broadcasts))
	}
}

func refusedLocally(t *testing.T, gs *gasServer, err error) {
	t.Helper()
	if !errors.Is(err, messages.ErrProofOfPossessionMismatch) {
		t.Fatalf("err = %v, want ErrProofOfPossessionMismatch", err)
	}
	if len(gs.broadcasts) != 0 {
		t.Fatalf("broadcasts = %d, want none", len(gs.broadcasts))
	}
}

func TestPopLocalCheckProofForAnotherAccountIsRefused(t *testing.T) {
	signer := testSigner(t)
	proof, err := messages.SignProofOfPossession(signer.ChainID, "qor1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq", signer.PQCKeypair)
	if err != nil {
		t.Fatal(err)
	}
	gs, err := ensureWithProof(t, proof)
	refusedLocally(t, gs, err)
}

func TestPopLocalCheckMultisigMemberProofIsRefused(t *testing.T) {
	signer := testSigner(t)
	proof, err := pqc.PQCSign(signer.PQCKeypair.SecretKey, multisigMemberBytes(signer.ChainID, signer.Account.Address, signer.PQCKeypair.PublicKey))
	if err != nil {
		t.Fatal(err)
	}
	gs, err := ensureWithProof(t, proof)
	refusedLocally(t, gs, err)
}

func TestPopLocalCheckCorruptedProofIsRefused(t *testing.T) {
	signer := testSigner(t)
	proof, err := messages.SignProofOfPossession(signer.ChainID, signer.Account.Address, signer.PQCKeypair)
	if err != nil {
		t.Fatal(err)
	}
	proof[10] ^= 0xff
	gs, err := ensureWithProof(t, proof)
	refusedLocally(t, gs, err)
}

func TestPopLocalCheckBuildRegisterRefusesAForeignProof(t *testing.T) {
	signer := testSigner(t)
	proof, _ := messages.SignProofOfPossession(signer.ChainID, "qor1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq", signer.PQCKeypair)
	_, err := New(signer, Options{}).BuildRegister(RegisterOptions{ProofOfPossession: proof})
	if !errors.Is(err, messages.ErrProofOfPossessionMismatch) {
		t.Fatalf("err = %v", err)
	}
}

func TestPopLocalCheckProveMsgRefusesAMismatchedKeypair(t *testing.T) {
	signer := testSigner(t)
	other := seededKeypair(9)
	kp := pqc.Keypair{PublicKey: signer.PQCKeypair.PublicKey, SecretKey: other.SecretKey}
	_, err := messages.BuildProvePQCKeyPossessionMsg(signer.Account.Address, kp, signer.ChainID)
	if !errors.Is(err, messages.ErrProofOfPossessionMismatch) {
		t.Fatalf("err = %v", err)
	}
}
