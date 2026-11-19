package messages

import (
	"bytes"
	"crypto/ed25519"
	"encoding/hex"
	"strings"
	"testing"

	"cosmossdk.io/math"
	sdk "github.com/cosmos/cosmos-sdk/types"
	"github.com/cosmos/gogoproto/proto"

	bridgev1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/bridge/v1"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
	svmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/svm/v1"
)

// The chain's published svm_key_proof vector (core TestSVMWindowKeyProofVector*).
const (
	vChainID = "qorechain-diana"
	vSender  = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d"
	vSeedHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
	vPubHex  = "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664"
	vPub58   = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj"
	vMsg0Hex = "716f7265636861696e2d73766d2d77696e646f772d6b65792d76317c716f7265636861696e2d6469616e617c716f72317a7967337a7967337a7967337a7967337a7967337a7967337a7967337a796733346b717038647c3943366879626851364179636570396a61556e5036754c395a5976446a55703161536b46575055464a74706a"
)

var vSigs = []struct {
	nonce  uint64
	length int
	sig    string
}{
	{0, 131, "786b449dcd4b85c2225819c9ac993fbe97a2cfdce7f9ffba07e6895fad0b9b8d3a0634aae5b21d28d366590b3858c7085c8c856a90770fd919ee1bff728b0801"},
	{1, 133, "73cbac750db584e0d58e112c79e176e2b74ce3bab4553ceb004585e8cdac2a0eff59d609362be8dd12831cf697fd488085ff1f842196e4c274e72ea12e122403"},
	{18446744073709551615, 152, "2a57b1f03459ca3d57ee285df9bdde96869a5e15b330c6e3166895ab3a5164b13d7d23faaeafc28bf7eb11e92dae99fb952bb24e0e88bf3d71358852ac3a480d"},
}

func mustHex(t *testing.T, s string) []byte {
	t.Helper()
	b, err := hex.DecodeString(s)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func vParams(nonce uint64) SVMWindowKeyProofParams {
	return SVMWindowKeyProofParams{ChainID: vChainID, Sender: vSender, SVMPubkeyBase58: vPub58, Nonce: nonce}
}

func wantErr329(t *testing.T, err error, sub string) {
	t.Helper()
	if err == nil || !strings.Contains(err.Error(), sub) {
		t.Fatalf("want error containing %q, got %v", sub, err)
	}
}

func TestSVMWindowKeyProofVector(t *testing.T) {
	seed := mustHex(t, vSeedHex)
	pub := ed25519.NewKeyFromSeed(seed).Public().(ed25519.PublicKey)
	if hex.EncodeToString(pub) != vPubHex {
		t.Fatalf("pubkey %x", pub)
	}
	if b58, _ := SVMPubkeyBase58(pub); b58 != vPub58 {
		t.Fatalf("base58 %s", b58)
	}
	if raw, err := ParseSVMPubkey(vPub58); err != nil || !bytes.Equal(raw, pub) {
		t.Fatalf("ParseSVMPubkey: %x %v", raw, err)
	}

	b, err := SVMWindowKeyProofSignBytes(vParams(0))
	if err != nil || len(b) != 131 || hex.EncodeToString(b) != vMsg0Hex {
		t.Fatalf("N=0 sign bytes: %d %v", len(b), err)
	}
	// Raw key and base58 key give the same bytes.
	p := vParams(0)
	p.SVMPubkeyBase58, p.SVMPubkey = "", pub
	if b2, _ := SVMWindowKeyProofSignBytes(p); !bytes.Equal(b, b2) {
		t.Fatal("raw-key sign bytes differ")
	}

	for _, v := range vSigs {
		p := vParams(v.nonce)
		sb, err := SVMWindowKeyProofSignBytes(p)
		if err != nil || len(sb) != v.length {
			t.Fatalf("N=%d: length %d (want %d) %v", v.nonce, len(sb), v.length, err)
		}
		sig, err := SignSVMWindowKeyProof(seed, p)
		if err != nil {
			t.Fatal(err)
		}
		if hex.EncodeToString(sig) != v.sig {
			t.Fatalf("N=%d: sig %x", v.nonce, sig)
		}
		if !VerifySVMWindowKeyProof(sig, p) {
			t.Fatalf("N=%d: verify failed", v.nonce)
		}
		other := vParams(1)
		if v.nonce != 0 {
			other = vParams(0)
		}
		if VerifySVMWindowKeyProof(sig, other) {
			t.Fatalf("N=%d: verified under another nonce", v.nonce)
		}
	}
}

func TestSVMWindowKeyProofRefusals(t *testing.T) {
	p := vParams(0)
	p.Sender = strings.ToUpper(vSender)
	_, err := SVMWindowKeyProofSignBytes(p)
	wantErr329(t, err, "canonical")

	p = vParams(0)
	p.ChainID = ""
	_, err = SVMWindowKeyProofSignBytes(p)
	wantErr329(t, err, "chainId")

	_, err = SignSVMWindowKeyProof(bytes.Repeat([]byte{9}, 32), vParams(0))
	wantErr329(t, err, "does not match")
	_, err = SignSVMWindowKeyProof(make([]byte, 31), vParams(0))
	wantErr329(t, err, "32 bytes")

	p = vParams(0)
	p.SVMPubkey = make([]byte, 32)
	_, err = SVMWindowKeyProofSignBytes(p)
	wantErr329(t, err, "different keys")

	if VerifySVMWindowKeyProof(make([]byte, 10), vParams(0)) {
		t.Fatal("short proof verified")
	}
}

func okOpen(t *testing.T) OpenSVMWindowParams {
	return OpenSVMWindowParams{
		Sender: vSender, SVMPubkeyBase58: vPub58, Blocks: 100, MaxTxs: 5, MaxValue: "1000000",
		SVMKeyProof: mustHex(t, vSigs[0].sig),
	}
}

func TestOpenSVMWindowRoundTrip(t *testing.T) {
	p := okOpen(t)
	p.AllowedPrograms = []string{SPLTokenProgramID}
	p.OnBehalfMaxTxs = 2
	p.OnBehalfMaxValue = "2800"
	msg, err := NewOpenSVMWindow(p)
	if err != nil {
		t.Fatal(err)
	}
	any, err := PackAny(msg)
	if err != nil {
		t.Fatal(err)
	}
	if any.TypeUrl != "/qorechain.pqc.v1.MsgOpenSVMWindow" {
		t.Fatalf("type url %s", any.TypeUrl)
	}
	var decoded sdk.Msg
	if err := DefaultProtoCodec().UnpackAny(any, &decoded); err != nil {
		t.Fatal(err)
	}
	back := decoded.(*pqcv1.MsgOpenSVMWindow)
	if hex.EncodeToString(back.SVMPubkey) != vPubHex || back.Blocks != 100 || back.MaxTxs != 5 ||
		!back.MaxValue.Equal(math.NewInt(1000000)) || hex.EncodeToString(back.SVMKeyProof) != vSigs[0].sig ||
		back.OnBehalfMaxTxs != 2 || back.OnBehalfMaxValue == nil || !back.OnBehalfMaxValue.Equal(math.NewInt(2800)) ||
		len(back.AllowedPrograms) != 1 || back.AllowedPrograms[0] != SPLTokenProgramID {
		t.Fatalf("round trip mismatch: %+v", back)
	}
}

func TestOpenSVMWindowOmitsOnBehalfBudget(t *testing.T) {
	msg, err := NewOpenSVMWindow(okOpen(t))
	if err != nil {
		t.Fatal(err)
	}
	if msg.OnBehalfMaxValue != nil || msg.OnBehalfMaxTxs != 0 {
		t.Fatalf("on-behalf budget set: %+v", msg)
	}
	bz, err := proto.Marshal(msg)
	if err != nil {
		t.Fatal(err)
	}
	// The encoding ends with field 7 (tag 0x3a, length 64, the proof): no
	// field 8 or 9 follows.
	n := len(bz)
	if bz[n-66] != 0x3a || bz[n-65] != 64 || hex.EncodeToString(bz[n-64:]) != vSigs[0].sig {
		t.Fatalf("unexpected tail %x", bz[n-66:])
	}
	// And it equals the composer's message with no budget.
	plain := Pqc.OpenSVMWindow(vSender, mustHex(t, vPubHex), 100, 5, math.NewInt(1000000), []string{}, mustHex(t, vSigs[0].sig))
	bz2, _ := proto.Marshal(plain)
	if !bytes.Equal(bz, bz2) {
		t.Fatal("encoding differs from a window without the budget")
	}
}

func TestOpenSVMWindowBounds(t *testing.T) {
	cases := []struct {
		name string
		mod  func(*OpenSVMWindowParams)
		want string
	}{
		{"short proof", func(p *OpenSVMWindowParams) { p.SVMKeyProof = make([]byte, 10) }, "64-byte"},
		{"blocks", func(p *OpenSVMWindowParams) { p.Blocks = 0 }, "blocks"},
		{"maxTxs", func(p *OpenSVMWindowParams) { p.MaxTxs = 0 }, "maxTxs"},
		{"pubkey", func(p *OpenSVMWindowParams) { p.SVMPubkeyBase58 = ""; p.SVMPubkey = make([]byte, 31) }, "32 bytes"},
		{"programs", func(p *OpenSVMWindowParams) { p.AllowedPrograms = []string{"abc"} }, "allowedPrograms"},
		{"negative", func(p *OpenSVMWindowParams) { p.MaxValue = "-1" }, "negative"},
		{"sender", func(p *OpenSVMWindowParams) { p.Sender = strings.ToUpper(vSender) }, "canonical"},
		{"flat fee", func(p *OpenSVMWindowParams) {
			p.OnBehalfMaxTxs, p.OnBehalfMaxValue, p.SVMFlatFee = 3, "4000", 1400
		}, "4200 uqor"},
		{"flat fee no value", func(p *OpenSVMWindowParams) { p.OnBehalfMaxTxs, p.SVMFlatFee = 1, 1 }, "1 uqor"},
		{"mainnet", func(p *OpenSVMWindowParams) { p.ChainID = "qorechain-vladi" }, "not open on qorechain-vladi"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			p := okOpen(t)
			c.mod(&p)
			_, err := NewOpenSVMWindow(p)
			wantErr329(t, err, c.want)
		})
	}
	p := okOpen(t)
	p.OnBehalfMaxTxs, p.OnBehalfMaxValue, p.SVMFlatFee, p.ChainID = 3, "4200", 1400, vChainID
	if _, err := NewOpenSVMWindow(p); err != nil {
		t.Fatalf("exact budget refused: %v", err)
	}
}

func TestCloseSVMWindow(t *testing.T) {
	m, err := NewCloseSVMWindow(vSender)
	if err != nil || m.Sender != vSender {
		t.Fatal(err)
	}
	if any, _ := PackAny(m); any.TypeUrl != "/qorechain.pqc.v1.MsgCloseSVMWindow" {
		t.Fatalf("type url %s", any.TypeUrl)
	}
	_, err = NewCloseSVMWindow(strings.ToUpper(vSender))
	wantErr329(t, err, "canonical")
}

func TestSVMWindowLimitsNotice(t *testing.T) {
	if n := SVMWindowLimitsNotice(nil); len(n) != 2 {
		t.Fatalf("default scope: %d lines", len(n))
	}
	if n := SVMWindowLimitsNotice([]string{SPLToken2022ProgramID}); len(n) != 1 || !strings.Contains(n[0], "outlive the window") {
		t.Fatalf("token scope: %v", n)
	}
	if n := SVMWindowLimitsNotice([]string{"11111111111111111111111111111111"}); n == nil || len(n) != 0 {
		t.Fatalf("other scope: %v", n)
	}
}

func TestSolanaTransactionMsg(t *testing.T) {
	m := Svm.SolanaTransaction(vSender, []byte{1, 2, 3})
	any, err := PackAny(m)
	if err != nil || any.TypeUrl != "/qorechain.svm.v1.MsgSolanaTransaction" {
		t.Fatalf("%v %v", any, err)
	}
	var decoded sdk.Msg
	if err := DefaultProtoCodec().UnpackAny(any, &decoded); err != nil {
		t.Fatal(err)
	}
	if back := decoded.(*svmv1.MsgSolanaTransaction); back.Relayer != vSender || !bytes.Equal(back.Transaction, []byte{1, 2, 3}) {
		t.Fatalf("%+v", back)
	}
}

func TestToQCBHex32(t *testing.T) {
	if h, err := ToQCBHex32("0x" + strings.Repeat("AB", 32)); err != nil || h != strings.Repeat("ab", 32) {
		t.Fatalf("%s %v", h, err)
	}
	if h, _ := ToQCBHex32("0X" + strings.Repeat("11", 20)); h != strings.Repeat("0", 24)+strings.Repeat("11", 20) {
		t.Fatalf("pad: %s", h)
	}
	if h, _ := QCBHex32FromBytes(bytes.Repeat([]byte{0xcd}, 32)); h != strings.Repeat("cd", 32) {
		t.Fatalf("bytes: %s", h)
	}
	_, err := ToQCBHex32("0x1234")
	wantErr329(t, err, "32 bytes")
	_, err = ToQCBHex32("zz" + strings.Repeat("00", 31))
	wantErr329(t, err, "not hex")
}

func TestQCBMessages(t *testing.T) {
	w, err := NewQCBWithdraw(QCBWithdrawParams{
		Sender: vSender, Route: "ethereum",
		Token: "0x" + strings.Repeat("22", 20), Recipient: "0x" + strings.Repeat("33", 20), Amount: "5",
	})
	if err != nil {
		t.Fatal(err)
	}
	if w.Route != "ethereum" || w.Amount != "5" || w.Recipient != strings.Repeat("0", 24)+strings.Repeat("33", 20) ||
		w.Token != strings.Repeat("0", 24)+strings.Repeat("22", 20) {
		t.Fatalf("%+v", w)
	}
	any, err := PackAny(w)
	if err != nil || any.TypeUrl != "/qorechain.bridge.v1.MsgQCBWithdraw" {
		t.Fatalf("%v %v", any, err)
	}
	var decoded sdk.Msg
	if err := DefaultProtoCodec().UnpackAny(any, &decoded); err != nil {
		t.Fatal(err)
	}
	if back := decoded.(*bridgev1.MsgQCBWithdraw); *back != *w {
		t.Fatalf("round trip %+v", back)
	}

	base := QCBWithdrawParams{Sender: vSender, Route: "ethereum", Token: w.Token, Recipient: w.Recipient, Amount: "5"}
	for _, c := range []struct {
		mod  func(*QCBWithdrawParams)
		want string
	}{
		{func(p *QCBWithdrawParams) { p.Amount = "0" }, "positive"},
		{func(p *QCBWithdrawParams) { p.Amount = "x" }, "not an integer"},
		{func(p *QCBWithdrawParams) { p.Route = "" }, "route is required"},
		{func(p *QCBWithdrawParams) { p.Sender = strings.ToUpper(vSender) }, "canonical"},
		{func(p *QCBWithdrawParams) { p.Recipient = "0x12" }, "32 bytes"},
	} {
		p := base
		c.mod(&p)
		_, err := NewQCBWithdraw(p)
		wantErr329(t, err, c.want)
	}

	c, err := NewQCBCancelWithdrawal(vSender, strings.Repeat("FF", 32))
	if err != nil || c.Subject != strings.Repeat("ff", 32) {
		t.Fatalf("%+v %v", c, err)
	}
	if any, _ := PackAny(c); any.TypeUrl != "/qorechain.bridge.v1.MsgQCBCancelWithdrawal" {
		t.Fatalf("type url %s", any.TypeUrl)
	}
	_, err = NewQCBCancelWithdrawal("", strings.Repeat("ff", 32))
	wantErr329(t, err, "signer must be")
}

func TestAssertSVMWritesAllowed(t *testing.T) {
	if err := AssertSVMWritesAllowed(vChainID); err != nil {
		t.Fatal(err)
	}
	wantErr329(t, AssertSVMWritesAllowed("qorechain-vladi"), "the SVM lane is not open on qorechain-vladi; SVM windows and Solana transactions are refused there")
}
