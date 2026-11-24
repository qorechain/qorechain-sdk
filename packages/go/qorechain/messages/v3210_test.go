package messages

import (
	"bytes"
	"encoding/hex"
	"errors"
	"strings"
	"testing"

	crossvmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/crossvm/v1"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
)

const (
	v3210System = "11111111111111111111111111111111"
	v3210Prog   = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj"
	v3210Gov    = "qor10d07y265gmmuvt4z0w9aw880jnsr700jx6rch9"
	// Produced by the chain's EncodeCrossVMInstruction (x/svm/types/crossvm_payload.go).
	v3210Vector = "0000000000000002" +
		"0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20" + "03" +
		"fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0" + "02" +
		"000000000000000c" + "0200000040420f0000000000"
)

var v3210Data = []byte{2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0}

func v3210AB() ([]byte, []byte) {
	a, b := make([]byte, 32), make([]byte, 32)
	for i := range a {
		a[i] = byte(i + 1)
		b[i] = byte(0xff - i)
	}
	return a, b
}

func mustErr(t *testing.T, err error, want string) {
	t.Helper()
	if err == nil || !strings.Contains(err.Error(), want) {
		t.Fatalf("err = %v, want one containing %q", err, want)
	}
}

func TestCrossVMSVMInstructionVector(t *testing.T) {
	a, b := v3210AB()
	p, err := EncodeCrossVMSVMInstruction([]SVMInstructionAccount{
		{Address: a, IsSigner: true, IsWritable: true},
		{Address: b, IsWritable: true},
	}, v3210Data)
	if err != nil {
		t.Fatal(err)
	}
	if hex.EncodeToString(p) != v3210Vector {
		t.Fatalf("payload = %x", p)
	}
	empty, err := EncodeCrossVMSVMInstructionHex(nil, nil)
	if err != nil || empty != "0x"+strings.Repeat("00", 16) {
		t.Fatalf("empty = %q, %v", empty, err)
	}
	// Base58 addresses, leading zero bytes included.
	p, err = EncodeCrossVMSVMInstruction([]SVMInstructionAccount{{AddressBase58: v3210System, IsWritable: true}}, []byte{1})
	if err != nil || hex.EncodeToString(p) != "0000000000000001"+strings.Repeat("00", 32)+"02"+"0000000000000001"+"01" {
		t.Fatalf("base58 payload = %x, %v", p, err)
	}
	_, err = EncodeCrossVMSVMInstruction([]SVMInstructionAccount{{Address: make([]byte, 31)}}, v3210Data)
	mustErr(t, err, "32 bytes")
	_, err = EncodeCrossVMSVMInstruction([]SVMInstructionAccount{{Address: a, AddressBase58: v3210System}}, nil)
	mustErr(t, err, "different addresses")
}

func TestCrossVMSVMInstructionDecode(t *testing.T) {
	raw, _ := hex.DecodeString(v3210Vector)
	accounts, data, err := DecodeCrossVMSVMInstruction(raw)
	if err != nil {
		t.Fatal(err)
	}
	a, b := v3210AB()
	if len(accounts) != 2 || !accounts[0].IsSigner || !accounts[0].IsWritable || accounts[1].IsSigner || !accounts[1].IsWritable ||
		!bytes.Equal(accounts[0].Address, a) || !bytes.Equal(accounts[1].Address, b) || !bytes.Equal(data, v3210Data) {
		t.Fatalf("decoded %+v %x", accounts, data)
	}
	_, _, err = DecodeCrossVMSVMInstruction(append(append([]byte{}, raw...), 0))
	mustErr(t, err, "declares 12 data bytes but carries 13")
	bad, _ := hex.DecodeString(v3210Vector[:16+64] + "04" + v3210Vector[16+66:])
	_, _, err = DecodeCrossVMSVMInstruction(bad)
	mustErr(t, err, "unknown flag bits")
	ff, _ := hex.DecodeString("00000000000000ff")
	_, _, err = DecodeCrossVMSVMInstruction(ff)
	mustErr(t, err, "declares 255 accounts")
	_, _, err = DecodeCrossVMSVMInstruction([]byte{0, 0, 0})
	mustErr(t, err, "too short for the account count")
	_, _, err = DecodeCrossVMSVMInstruction(make([]byte, 8))
	mustErr(t, err, "too short for the data length")
}

func TestBridgeSVMTarget(t *testing.T) {
	got, err := BridgeSVMTarget(v3210System)
	if err != nil || got != "svm:"+v3210System {
		t.Fatalf("target = %q, %v", got, err)
	}
	if IsCanonicalSVMProgram("abc") || IsCanonicalSVMProgram("0OIl") {
		t.Fatal("non-canonical program accepted")
	}
	_, err = BridgeSVMTarget("1" + v3210System)
	mustErr(t, err, "canonical")
}

func v3210Answer() BridgeSVMProgram {
	return BridgeSVMProgram{
		Found: true, UpgradeAuthority: "8NfyW2mBxZ8UMmspqXgX2Fs6fYxkZ3a3t7z5DkJ2s4ab",
		CodeHash: strings.Repeat("ab", 32), DeploySlot: 12345, Target: "svm:" + v3210Prog, ABI: "solana",
	}
}

func TestBridgeSVMAllowlistEntry(t *testing.T) {
	info := v3210Answer()
	target, pin, err := BridgeSVMAllowlistEntry(info, "")
	if err != nil {
		t.Fatal(err)
	}
	if target != "svm:"+v3210Prog || pin == nil || pin.Target != target || pin.CodeID != 0 || pin.HistoryLen != 0 ||
		pin.SVMDeploySlot != 12345 || hex.EncodeToString(pin.SVMCodeHash) != strings.Repeat("ab", 32) {
		t.Fatalf("entry %q pin %+v", target, pin)
	}
	_, _, err = BridgeSVMAllowlistEntry(info, BridgeSVMUnpinned)
	mustErr(t, err, "unpinned")
	legacy := info
	legacy.ABI = "legacy"
	_, _, err = BridgeSVMAllowlistEntry(legacy, BridgeSVMPinAuto)
	mustErr(t, err, "legacy-ABI")
	missing := info
	missing.Found = false
	_, _, err = BridgeSVMAllowlistEntry(missing, BridgeSVMPinAuto)
	mustErr(t, err, "no deployed")
	noHash := info
	noHash.CodeHash = "abcd"
	_, _, err = BridgeSVMAllowlistEntry(noHash, BridgeSVMPinned)
	mustErr(t, err, "32-byte code hash")

	builtin := BridgeSVMProgram{Found: true, Builtin: true, UnpinnedAllowed: true, ABI: "builtin", Target: "svm:" + v3210System,
		CodeHash: strings.Repeat("ab", 32)}
	target, pin, err = BridgeSVMAllowlistEntry(builtin, BridgeSVMPinAuto)
	if err != nil || target != "svm:"+v3210System || pin != nil {
		t.Fatalf("builtin entry %q pin %+v err %v", target, pin, err)
	}
	_, _, err = BridgeSVMAllowlistEntry(builtin, BridgeSVMPinned)
	mustErr(t, err, "built-in")
}

func v3210Params(t *testing.T) CrossVMParams {
	t.Helper()
	p := fullCrossVMParams(t)
	p.BridgeAllowedTargets = &[]string{"svm:" + v3210Prog}
	p.BridgeTargetPins = &[]crossvmv1.BridgeTargetPin{}
	return p
}

var svmOn = CrossVMValidateOptions{SVMBridge: true}

func TestCrossVMUpdateParamsSVMEntries(t *testing.T) {
	p := v3210Params(t)
	_, err := NewCrossVMUpdateParams(v3210Gov, p)
	mustErr(t, err, "need chain v3.2.10")
	if _, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn); err != nil {
		t.Fatal(err)
	}
	p.BridgeAllowedTargets = &[]string{"svm:abc"}
	_, err = NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	mustErr(t, err, "invalid program address")
}

func TestCrossVMUpdateParamsSVMPins(t *testing.T) {
	target := "svm:" + v3210Prog
	good := crossvmv1.BridgeTargetPin{Target: target, SVMCodeHash: make([]byte, 32), SVMDeploySlot: 7}
	p := v3210Params(t)
	p.BridgeTargetPins = &[]crossvmv1.BridgeTargetPin{good}
	msg, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	if err != nil || msg.BridgeTargetPins[0].SVMDeploySlot != 7 {
		t.Fatalf("msg %+v err %v", msg, err)
	}
	withCode := good
	withCode.CodeID = 3
	p.BridgeTargetPins = &[]crossvmv1.BridgeTargetPin{withCode}
	_, err = NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	mustErr(t, err, "cannot carry a CosmWasm code")
	shortHash := good
	shortHash.SVMCodeHash = make([]byte, 31)
	p.BridgeTargetPins = &[]crossvmv1.BridgeTargetPin{shortHash}
	_, err = NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	mustErr(t, err, "32-byte SVM code hash")

	// A CosmWasm pin carries no SVM fields.
	cw := fullCrossVMParams(t)
	pins := *cw.BridgeTargetPins
	pins[0].SVMDeploySlot = 1
	_, err = NewCrossVMUpdateParamsWithOptions(v3210Gov, cw, svmOn)
	mustErr(t, err, "cannot carry an SVM code hash")
}

func TestCrossVMUpdateParamsStrictCpi(t *testing.T) {
	target := "svm:" + v3210Prog
	p := v3210Params(t)
	p.BridgeSvmStrictCpi = &[]string{"svm:other"}
	_, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	mustErr(t, err, "names no listed svm: entry")

	p.BridgeSvmStrictCpi = &[]string{target}
	_, err = NewCrossVMUpdateParams(v3210Gov, p)
	mustErr(t, err, "v3.2.10")
	p.BridgeSvmStrictCpi = &[]string{target, target}
	_, err = NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	mustErr(t, err, "listed twice")

	p.BridgeSvmStrictCpi = &[]string{}
	withCur := CrossVMValidateOptions{SVMBridge: true, CurrentStrictCpi: []string{target}}
	_, err = NewCrossVMUpdateParamsWithOptions(v3210Gov, p, withCur)
	mustErr(t, err, "out of strict CPI mode")
	p.ClearBridgeSvmStrictCpi = Ptr(true)
	msg, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, withCur)
	if err != nil || !msg.ClearBridgeSvmStrictCpi {
		t.Fatalf("clear flag: msg %+v err %v", msg, err)
	}
	cw := fullCrossVMParams(t)
	cw.ClearBridgeSvmStrictCpi = Ptr(true)
	_, err = NewCrossVMUpdateParams(v3210Gov, cw)
	mustErr(t, err, "clear_bridge_svm_strict_cpi needs chain v3.2.10")

	// Delisting needs no flag.
	p = v3210Params(t)
	p.BridgeAllowedTargets = &[]string{}
	if _, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, withCur); err != nil {
		t.Fatalf("delisting refused: %v", err)
	}
}

func TestCrossVMUpdateParamsStrictBuiltin(t *testing.T) {
	sys := "svm:" + v3210System
	p := v3210Params(t)
	p.BridgeAllowedTargets = &[]string{sys}
	p.BridgeSvmStrictCpi = &[]string{sys}
	_, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, svmOn)
	mustErr(t, err, "built-in")
}

func TestCrossVMUpdateParamsStrictDelisted(t *testing.T) {
	target := "svm:" + v3210Prog
	opts := CrossVMValidateOptions{SVMBridge: true, CurrentStrictDelisted: []string{target}}
	p := v3210Params(t)
	_, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, opts)
	mustErr(t, err, "taken off the allowlist while in strict CPI mode")
	p.BridgeSvmStrictCpi = &[]string{target}
	if _, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, opts); err != nil {
		t.Fatal(err)
	}
	p = v3210Params(t)
	p.ClearBridgeSvmStrictCpi = Ptr(true)
	if _, err := NewCrossVMUpdateParamsWithOptions(v3210Gov, p, opts); err != nil {
		t.Fatal(err)
	}
}

type fakeCrossVMDetect struct {
	resp *crossvmv1.QueryParamsResponse
	on   bool
	err  error
}

func (f fakeCrossVMDetect) GetCrossVMParams() (*crossvmv1.QueryParamsResponse, error) {
	return f.resp, nil
}
func (f fakeCrossVMDetect) IsCrossVMBridgeSVMEnabled() (bool, error) { return f.on, f.err }

func v3210Current() *crossvmv1.QueryParamsResponse {
	target := "svm:" + v3210Prog
	return &crossvmv1.QueryParamsResponse{
		MaxMessageSize: 1024, MaxQueueSize: 100, QueueTimeoutBlocks: 100, Enabled: true,
		BridgeAllowedTargets: []string{target},
		BridgeTargetPins: []crossvmv1.BridgeTargetPin{
			{Target: target, SVMCodeHash: bytes.Repeat([]byte{7}, 32), SVMDeploySlot: 9},
		},
		BridgeSvmStrictCpi: []string{target},
	}
}

func TestCrossVMUpdateParamsFromCurrentSVM(t *testing.T) {
	target := "svm:" + v3210Prog
	msg, err := CrossVMUpdateParamsFromCurrent(fakeCrossVMDetect{resp: v3210Current(), on: true}, v3210Gov, CrossVMParams{})
	if err != nil {
		t.Fatal(err)
	}
	if msg.BridgeTargetPins[0].SVMDeploySlot != 9 || !bytes.Equal(msg.BridgeTargetPins[0].SVMCodeHash, bytes.Repeat([]byte{7}, 32)) ||
		len(msg.BridgeSvmStrictCpi) != 1 || msg.BridgeSvmStrictCpi[0] != target || msg.ClearBridgeSvmStrictCpi {
		t.Fatalf("msg = %+v", msg)
	}
	_, err = CrossVMUpdateParamsFromCurrent(fakeCrossVMDetect{resp: v3210Current(), on: true}, v3210Gov,
		CrossVMParams{BridgeSvmStrictCpi: &[]string{}})
	mustErr(t, err, "out of strict CPI mode")

	// The network says the switch is off: svm: entries are refused.
	_, err = CrossVMUpdateParamsFromCurrent(fakeCrossVMDetect{resp: v3210Current(), on: false}, v3210Gov, CrossVMParams{})
	mustErr(t, err, "need chain v3.2.10")
	// The network cannot be asked: nothing is guessed.
	_, err = CrossVMUpdateParamsFromCurrent(fakeCrossVMDetect{resp: v3210Current(), err: errors.New("boom")}, v3210Gov, CrossVMParams{})
	mustErr(t, err, "boom")
	// An explicit answer is not asked again.
	if _, err := CrossVMUpdateParamsFromCurrentWithOptions(fakeCrossVMDetect{resp: v3210Current(), err: errors.New("boom")}, v3210Gov,
		CrossVMParams{}, CrossVMFromCurrentOptions{SVMBridge: Ptr(true)}); err != nil {
		t.Fatal(err)
	}

	// Strict-delisted entries in force are checked on relisting.
	cur := v3210Current()
	cur.BridgeSvmStrictCpi = nil
	cur.BridgeSvmStrictDelisted = []string{target}
	_, err = CrossVMUpdateParamsFromCurrent(fakeCrossVMDetect{resp: cur, on: true}, v3210Gov, CrossVMParams{})
	mustErr(t, err, "taken off the allowlist")
}

func v3210Window() OpenSVMWindowParams {
	return OpenSVMWindowParams{
		Sender:          "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d",
		SVMPubkeyBase58: v3210Prog,
		Blocks:          100,
		MaxTxs:          5,
		MaxValue:        "1000000",
		SVMKeyProof:     bytes.Repeat([]byte{1}, 64),
	}
}

func TestOpenSVMWindowBridgeBudget(t *testing.T) {
	p := v3210Window()
	p.BridgeMaxTxs = 3
	p.BridgeMaxValue = "50000"
	msg, err := NewOpenSVMWindow(p)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := msg.Marshal()
	if err != nil {
		t.Fatal(err)
	}
	var back pqcv1.MsgOpenSVMWindow
	if err := back.Unmarshal(raw); err != nil {
		t.Fatal(err)
	}
	if back.BridgeMaxTxs != 3 || back.BridgeMaxValue == nil || back.BridgeMaxValue.String() != "50000" {
		t.Fatalf("decoded %+v", back)
	}

	plain, err := NewOpenSVMWindow(v3210Window())
	if err != nil {
		t.Fatal(err)
	}
	if plain.BridgeMaxValue != nil || plain.BridgeMaxTxs != 0 {
		t.Fatalf("plain window carries a bridge budget: %+v", plain)
	}
	pr, _ := plain.Marshal()
	// Ends with field 7 (the 64-byte proof): tag 0x3a, length 0x40.
	if pr[len(pr)-66] != 0x3a || pr[len(pr)-65] != 0x40 {
		t.Fatalf("plain window does not end with the proof: %x", pr[len(pr)-70:])
	}
}

func TestOpenSVMWindowBridgeFlatFee(t *testing.T) {
	p := v3210Window()
	p.BridgeMaxTxs = 3
	p.BridgeMaxValue = "4000"
	p.SVMFlatFee = 1400
	_, err := NewOpenSVMWindow(p)
	mustErr(t, err, "4200 uqor")
	p.BridgeMaxValue = ""
	_, err = NewOpenSVMWindow(p)
	mustErr(t, err, "4200 uqor")
	p.BridgeMaxValue = "4200"
	if _, err := NewOpenSVMWindow(p); err != nil {
		t.Fatal(err)
	}
	p.BridgeMaxValue = "-1"
	_, err = NewOpenSVMWindow(p)
	mustErr(t, err, "negative")
}
