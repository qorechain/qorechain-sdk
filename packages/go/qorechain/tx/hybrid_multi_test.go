package tx

import (
	"bytes"
	"strings"
	"testing"

	sdktx "github.com/cosmos/cosmos-sdk/types/tx"
	banktypes "github.com/cosmos/cosmos-sdk/x/bank/types"
	"github.com/cosmos/gogoproto/proto"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/accounts"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"
)

type multiFixture struct {
	accs []accounts.Secp256k1Account
	msgs []Message
	k0   pqc.Keypair
	k1   pqc.Keypair
}

func newMultiFixture(t *testing.T, n int) *multiFixture {
	t.Helper()
	f := &multiFixture{}
	for i := 0; i < n; i++ {
		acc, err := accounts.DeriveNativeAccount(testMnemonic, uint32(i))
		if err != nil {
			t.Fatal(err)
		}
		f.accs = append(f.accs, acc)
		f.msgs = append(f.msgs, Message{TypeURL: MsgSendTypeURL, Value: &banktypes.MsgSend{
			FromAddress: acc.Address, ToAddress: acc.Address, Amount: coins("uqor", "1"),
		}})
	}
	var err error
	if f.k0, err = pqc.GeneratePQCKeypair(); err != nil {
		t.Fatal(err)
	}
	if f.k1, err = pqc.GeneratePQCKeypair(); err != nil {
		t.Fatal(err)
	}
	return f
}

func (f *multiFixture) build(keys []*pqc.Keypair, allowKeyless bool) (*BuiltMultiSignerHybridTx, error) {
	signers := make([]MultiSigner, len(keys))
	for i, k := range keys {
		signers[i] = MultiSigner{Account: f.accs[i], AccountNumber: uint64(10 + i), Sequence: uint64(i), PQCKeypair: k}
	}
	return BuildMultiSignerHybridTx(BuildMultiSignerHybridTxParams{
		Signers:             signers,
		Messages:            f.msgs[:len(keys)],
		Fee:                 sampleFee(),
		ChainID:             testChainID,
		Memo:                "multi",
		SignBytesVersion:    signbytes.V2,
		AllowKeylessSigners: allowKeyless,
	})
}

func hybridExtsOf(t *testing.T, bodyBytes []byte) []pqcv1.PQCHybridSignature {
	t.Helper()
	var body sdktx.TxBody
	if err := proto.Unmarshal(bodyBytes, &body); err != nil {
		t.Fatal(err)
	}
	var out []pqcv1.PQCHybridSignature
	for _, o := range body.ExtensionOptions {
		if o.TypeUrl != pqc.HybridSigTypeURL {
			continue
		}
		var s pqcv1.PQCHybridSignature
		if err := s.Unmarshal(o.Value); err != nil {
			t.Fatal(err)
		}
		out = append(out, s)
	}
	return out
}

func TestMultiSignerHybridSharedKey(t *testing.T) {
	f := newMultiFixture(t, 2)
	built, err := f.build([]*pqc.Keypair{&f.k0, &f.k0}, false)
	if err != nil {
		t.Fatal(err)
	}
	exts := hybridExtsOf(t, built.BodyBytes)
	if len(exts) != 1 {
		t.Fatalf("%d extensions, want 1", len(exts))
	}
	if !pqc.PQCVerify(f.k0.PublicKey, built.PQCSignedMessage, exts[0].PQCSignature) {
		t.Error("extension does not verify")
	}
	// The signed bytes are the single signer form over the body without the
	// extension and the full auth info.
	var body sdktx.TxBody
	if err := proto.Unmarshal(built.BodyBytes, &body); err != nil {
		t.Fatal(err)
	}
	body.ExtensionOptions = nil
	b0, _ := proto.Marshal(&body)
	want, _ := signbytes.Hybrid(signbytes.V2, testChainID, b0, built.AuthInfoBytes)
	if !bytes.Equal(want, built.PQCSignedMessage) {
		t.Error("signed bytes are not the hybrid sign-bytes of B0 and the auth info")
	}
	var auth sdktx.AuthInfo
	if err := proto.Unmarshal(built.AuthInfoBytes, &auth); err != nil {
		t.Fatal(err)
	}
	if len(auth.SignerInfos) != 2 || auth.SignerInfos[1].Sequence != 1 {
		t.Errorf("signer infos: %+v", auth.SignerInfos)
	}
	if len(built.TxRaw.Signatures) != 2 {
		t.Errorf("%d classical signatures, want 2", len(built.TxRaw.Signatures))
	}
	if got := built.SignerKeyIndex; len(got) != 2 || got[0] != 0 || got[1] != 0 {
		t.Errorf("signer key index %v", got)
	}
}

// From chain v3.3.0 a transaction carries at most one hybrid extension, so
// signers with their own distinct keys are refused before anything is signed.
func TestMultiSignerHybridDistinctKeysRefused(t *testing.T) {
	f := newMultiFixture(t, 3)
	for _, keys := range [][]*pqc.Keypair{{&f.k0, &f.k1}, {&f.k0, &f.k1, &f.k0}} {
		built, err := f.build(keys, false)
		if built != nil || !IsPQCSingleHybridExtension(err) || err.Error() != PQCSingleHybridExtensionReason {
			t.Fatalf("%d signers: %v", len(keys), err)
		}
	}
	if _, err := f.build([]*pqc.Keypair{&f.k0, nil, &f.k1}, true); !IsPQCSingleHybridExtension(err) {
		t.Fatalf("keyless between two keys: %v", err)
	}
}

func TestMultiSignerHybridSingleKeyMatchesSingleSigner(t *testing.T) {
	f := newMultiFixture(t, 1)
	single, err := BuildHybridTx(BuildHybridTxParams{
		Account: f.accs[0], PQCKeypair: f.k0, Messages: f.msgs, Fee: sampleFee(), ChainID: testChainID,
		AccountNumber: 10, Sequence: 0, Memo: "multi", SignBytesVersion: signbytes.V2,
	})
	if err != nil {
		t.Fatal(err)
	}
	multi, err := f.build([]*pqc.Keypair{&f.k0}, false)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(single.TxRawBytes, multi.TxRawBytes) {
		t.Error("single key multi-signer tx differs from the single signer hybrid tx")
	}
}

func TestMultiSignerHybridRefusals(t *testing.T) {
	f := newMultiFixture(t, 3)
	if _, err := f.build([]*pqc.Keypair{&f.k0, nil}, false); err == nil || !strings.Contains(err.Error(), "no post-quantum key") {
		t.Errorf("keyless signer: %v", err)
	}
	built, err := f.build([]*pqc.Keypair{&f.k0, nil, &f.k0}, true)
	if err != nil {
		t.Fatalf("keyless allowed: %v", err)
	}
	if len(hybridExtsOf(t, built.BodyBytes)) != 1 || built.SignerKeyIndex[1] != -1 {
		t.Error("keyless signer took an extension")
	}
	weak := pqc.Keypair{PublicKey: make([]byte, pqc.MLDSA87PublicKeyLength), SecretKey: f.k1.SecretKey}
	copy(weak.PublicKey, f.k1.PublicKey[:32])
	if _, err := f.build([]*pqc.Keypair{&f.k0, &weak}, false); err == nil || !strings.Contains(err.Error(), "all zero") {
		t.Errorf("degenerate key: %v", err)
	}
	mismatch := pqc.Keypair{PublicKey: f.k1.PublicKey, SecretKey: f.k0.SecretKey}
	if _, err := f.build([]*pqc.Keypair{&mismatch}, false); err == nil || !strings.Contains(err.Error(), "does not match") {
		t.Errorf("mismatched keypair: %v", err)
	}
}

func distributedInput(t *testing.T, f *multiFixture) MultiSignerHybridSignBytesParams {
	t.Helper()
	encoded, err := encodeMessages(f.msgs)
	if err != nil {
		t.Fatal(err)
	}
	bodyBytes, err := proto.Marshal(&sdktx.TxBody{Messages: encoded, Memo: "multi"})
	if err != nil {
		t.Fatal(err)
	}
	var pubs [][]byte
	var seqs []uint64
	for i, a := range f.accs {
		pubs = append(pubs, a.PublicKey)
		seqs = append(seqs, uint64(i))
	}
	authInfoBytes, err := MultiSignerAuthInfoBytes(pubs, seqs, sampleFee())
	if err != nil {
		t.Fatal(err)
	}
	return MultiSignerHybridSignBytesParams{
		BodyBytes: bodyBytes, AuthInfoBytes: authInfoBytes, ChainID: testChainID, SignBytesVersion: signbytes.V2,
		SignerPQCPublicKeys: [][]byte{f.k0.PublicKey, f.k0.PublicKey, f.k0.PublicKey},
	}
}

func TestMultiSignerHybridDistributed(t *testing.T) {
	f := newMultiFixture(t, 3)
	in := distributedInput(t, f)
	prep, err := MultiSignerHybridSignBytesFor(in)
	if err != nil {
		t.Fatal(err)
	}
	if len(prep.Keys) != 1 || !bytes.Equal(prep.Keys[0], f.k0.PublicKey) {
		t.Fatal("keys")
	}
	s0, _ := pqc.PQCSign(f.k0.SecretKey, prep.SignBytes)
	s1, _ := pqc.PQCSign(f.k1.SecretKey, prep.SignBytes)
	finalBody, err := AttachMultiSignerHybridSignatures(AttachMultiSignerHybridSignaturesParams{in, [][]byte{s0}})
	if err != nil {
		t.Fatal(err)
	}
	// Same body as the one-shot builder for the same transaction.
	built, err := f.build([]*pqc.Keypair{&f.k0, &f.k0, &f.k0}, false)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(finalBody, built.BodyBytes) {
		t.Error("distributed body differs from the one-shot body")
	}
	if !bytes.Equal(in.AuthInfoBytes, built.AuthInfoBytes) {
		t.Error("auth info differs from the one-shot auth info")
	}

	attach := func(sigs ...[]byte) error {
		_, err := AttachMultiSignerHybridSignatures(AttachMultiSignerHybridSignaturesParams{in, sigs})
		return err
	}
	bad := append([]byte(nil), s0...)
	bad[10] ^= 1
	other, _ := pqc.PQCSign(f.k0.SecretKey, []byte{1, 2, 3})
	for name, c := range map[string]struct {
		sigs [][]byte
		want string
	}{
		"missing":     {nil, "expected 1"},
		"extra":       {[][]byte{s0, s1}, "expected 1"},
		"wrong key":   {[][]byte{s1}, "does not verify"},
		"tampered":    {[][]byte{bad}, "does not verify"},
		"other bytes": {[][]byte{other}, "does not verify"},
	} {
		if err := attach(c.sigs...); err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: %v", name, err)
		}
	}

	// Step 1 ignores existing hybrid extensions; step 2 refuses to add more.
	again := in
	again.BodyBytes = finalBody
	prep2, err := MultiSignerHybridSignBytesFor(again)
	if err != nil || !bytes.Equal(prep2.SignBytes, prep.SignBytes) {
		t.Errorf("sign bytes over a signed body: %v", err)
	}
	if _, err := AttachMultiSignerHybridSignatures(AttachMultiSignerHybridSignaturesParams{again, [][]byte{s0}}); err == nil ||
		!strings.Contains(err.Error(), "already carries") {
		t.Errorf("body with extensions: %v", err)
	}

	// Two distinct keys: refused at both steps.
	two := in
	two.SignerPQCPublicKeys = [][]byte{f.k0.PublicKey, f.k1.PublicKey, f.k0.PublicKey}
	if _, err := MultiSignerHybridSignBytesFor(two); !IsPQCSingleHybridExtension(err) {
		t.Errorf("two keys, step 1: %v", err)
	}
	if _, err := AttachMultiSignerHybridSignatures(AttachMultiSignerHybridSignaturesParams{two, [][]byte{s0, s1}}); !IsPQCSingleHybridExtension(err) {
		t.Errorf("two keys, step 2: %v", err)
	}

	keyless := in
	keyless.SignerPQCPublicKeys = [][]byte{f.k0.PublicKey, nil, f.k0.PublicKey}
	if _, err := MultiSignerHybridSignBytesFor(keyless); err == nil {
		t.Error("keyless signer admitted by default")
	}
	keyless.AllowKeylessSigners = true
	if p, err := MultiSignerHybridSignBytesFor(keyless); err != nil || p.SignerKeyIndex[1] != -1 {
		t.Errorf("keyless allowed: %v", err)
	}
	weak := make([]byte, pqc.MLDSA87PublicKeyLength)
	copy(weak, f.k1.PublicKey[:32])
	degenerate := in
	degenerate.SignerPQCPublicKeys = [][]byte{f.k0.PublicKey, weak, f.k0.PublicKey}
	if _, err := MultiSignerHybridSignBytesFor(degenerate); err == nil || !strings.Contains(err.Error(), "all zero") {
		t.Errorf("degenerate key: %v", err)
	}
}
