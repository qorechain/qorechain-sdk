package evm

import (
	"bytes"
	"encoding/hex"
	"math/big"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

const bridgeSystem = "11111111111111111111111111111111"

// Produced by viem's encodeFunctionData for IQoreCrossVM.executeCrossVMCall.
const bridgeCallVector = "3c11078c" +
	"0000000000000000000000000000000000000000000000000000000000000002" +
	"0000000000000000000000000000000000000000000000000000000000000060" +
	"00000000000000000000000000000000000000000000000000000000000000a0" +
	"0000000000000000000000000000000000000000000000000000000000000020" +
	"3131313131313131313131313131313131313131313131313131313131313131" +
	"000000000000000000000000000000000000000000000000000000000000003d" +
	"00000000000000010102030405060708090a0b0c0d0e0f101112131415161718" +
	"191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000"

func bridgeAccount() messages.SVMInstructionAccount {
	a := make([]byte, 32)
	for i := range a {
		a[i] = byte(i + 1)
	}
	return messages.SVMInstructionAccount{Address: a, IsSigner: true, IsWritable: true}
}

func TestBridgeSVMCallData(t *testing.T) {
	data := []byte{2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0}
	got, err := BridgeSVMCallData(bridgeSystem, []messages.SVMInstructionAccount{bridgeAccount()}, data)
	if err != nil {
		t.Fatal(err)
	}
	if hex.EncodeToString(got) != bridgeCallVector {
		t.Fatalf("calldata = %x", got)
	}
	msg, err := BridgeSVMCallMsg("", bridgeSystem, []messages.SVMInstructionAccount{bridgeAccount()}, data)
	if err != nil || msg.To != strings.ToLower(CrossVMBridgeAddress) || msg.Value.Sign() != 0 || !bytes.Equal(msg.Data, got) {
		t.Fatalf("msg = %+v, %v", msg, err)
	}
	if _, err := BridgeSVMCallData("1"+bridgeSystem, nil, nil); err == nil || !strings.Contains(err.Error(), "canonical") {
		t.Fatalf("non-canonical program: %v", err)
	}
	if _, err := BridgeSVMCallData("0OIl", nil, nil); err == nil {
		t.Fatal("invalid base58 accepted")
	}
	if _, err := BridgeSVMCallData(bridgeSystem, []messages.SVMInstructionAccount{{Address: make([]byte, 31)}}, nil); err == nil ||
		!strings.Contains(err.Error(), "32 bytes") {
		t.Fatalf("short address: %v", err)
	}
}

func TestDecodeBridgeAnswer(t *testing.T) {
	ret := append(encodeUint(bigInt(32)), encodeUint(bigInt(3))...)
	ret = append(ret, rightPad32([]byte{1, 2, 3})...)
	got, err := DecodeBridgeAnswer(ret)
	if err != nil || !bytes.Equal(got, []byte{1, 2, 3}) {
		t.Fatalf("got %x, %v", got, err)
	}
	if _, err := DecodeBridgeAnswer(ret[:40]); err == nil {
		t.Fatal("truncated answer accepted")
	}
	bad := append(encodeUint(bigInt(32)), encodeUint(bigInt(99))...)
	if _, err := DecodeBridgeAnswer(bad); err == nil {
		t.Fatal("overlong length accepted")
	}
}

func bigInt(n int64) *big.Int { return big.NewInt(n) }

// Golden calldata produced by @qorechain/evm bridgeSvmCallData for the same input.
func TestBridgeSVMCallDataMatchesTypeScript(t *testing.T) {
	a := make([]byte, 32)
	for i := range a {
		a[i] = byte(i + 1)
	}
	data, _ := hex.DecodeString("0200000040420f0000000000")
	got, err := BridgeSVMCallData("11111111111111111111111111111111",
		[]messages.SVMInstructionAccount{{Address: a, IsSigner: true, IsWritable: true}}, data)
	if err != nil {
		t.Fatal(err)
	}
	if want := "3c11078c0000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000"; hex.EncodeToString(got) != want {
		t.Fatalf("calldata differs from the TypeScript SDK:\n got %x\nwant %s", got, want)
	}
}
