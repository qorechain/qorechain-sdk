package tx

import (
	"errors"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"
)

const singleExtensionMessage = "a transaction carries at most one post-quantum signature; send one transaction per post-quantum signer or use a post-quantum multisig account"

func TestDecodeSingleHybridExtension(t *testing.T) {
	log := "malformed PQC extension payload: 2 PQC hybrid signature extensions; a transaction carries at most one"
	e := DecodeTxError(24, "pqc", log)
	if e == nil || e.Reason != singleExtensionMessage {
		t.Fatalf("24: %+v", e)
	}
	if KindPQCSingleHybridExtension != "pqc_single_hybrid_extension" {
		t.Fatal(KindPQCSingleHybridExtension)
	}
	if !IsPQCSingleHybridExtension(e) {
		t.Fatal("IsPQCSingleHybridExtension(decoded) = false")
	}
	if r := DecodeRefusalText("rpc error: code = Unknown desc = " + log); r == nil || r.Code != 24 || r.Codespace != "pqc" ||
		r.Reason != PQCSingleHybridExtensionReason {
		t.Fatalf("text: %+v", r)
	}
	// The multisig variant is a different refusal.
	ms := DecodeTxError(322, "pqc", "malformed PQC multisig signature extension: a transaction carries at most one PQC multisig extension")
	if ms == nil || ms.Reason == PQCSingleHybridExtensionReason || IsPQCSingleHybridExtension(ms) {
		t.Fatalf("multisig: %+v", ms)
	}
}

func TestMultiSignerRefusesTwoDistinctKeys(t *testing.T) {
	f := newMultiFixture(t, 2)
	_, err := f.build([]*pqc.Keypair{&f.k0, &f.k1}, false)
	var se0 *PQCSingleHybridExtensionError
	if !errors.As(err, &se0) {
		t.Fatalf("one-shot: %v", err)
	}
	_, err = MultiSignerHybridSignBytesFor(MultiSignerHybridSignBytesParams{
		SignerPQCPublicKeys: [][]byte{f.k0.PublicKey, f.k1.PublicKey},
		ChainID:             testChainID,
		SignBytesVersion:    signbytes.V2,
	})
	var se *PQCSingleHybridExtensionError
	if !errors.As(err, &se) || se.DistinctKeys != 2 || se.Kind != KindPQCSingleHybridExtension || err.Error() != singleExtensionMessage {
		t.Fatalf("err = %v", err)
	}
	if !IsPQCSingleHybridExtension(err) {
		t.Fatal("IsPQCSingleHybridExtension = false")
	}
}
