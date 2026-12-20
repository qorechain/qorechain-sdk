package evm

import (
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/utils"
)

func TestCrossVMSelectorsAreKeccak(t *testing.T) {
	if got := hex.EncodeToString(utils.Keccak256([]byte("executeCrossVMCall(uint8,string,bytes)"))[:4]); got != "3c11078c" {
		t.Fatalf("executeCrossVMCall selector = %s", got)
	}
	if got := hex.EncodeToString(utils.Keccak256([]byte("executeCrossVMCallWithCallback(uint8,string,bytes)"))[:4]); got != "e152b7a0" {
		t.Fatalf("executeCrossVMCallWithCallback selector = %s", got)
	}
	if hex.EncodeToString(ExecuteCrossVMCallSelector) != "3c11078c" || hex.EncodeToString(ExecuteCrossVMCallWithCallbackSelector) != "e152b7a0" {
		t.Fatal("exported selectors differ")
	}
}

// executeCrossVMCall(1, "qor1abc", 0x7b7d) and the callback form.
const crossVMTail = "" +
	"0000000000000000000000000000000000000000000000000000000000000001" +
	"0000000000000000000000000000000000000000000000000000000000000060" +
	"00000000000000000000000000000000000000000000000000000000000000a0" +
	"0000000000000000000000000000000000000000000000000000000000000007" +
	"716f723161626300000000000000000000000000000000000000000000000000" +
	"0000000000000000000000000000000000000000000000000000000000000002" +
	"7b7d000000000000000000000000000000000000000000000000000000000000"

func TestEncodeCrossVMCall(t *testing.T) {
	got, err := EncodeCrossVMCall(BridgeTargetVMCosmWasm, "qor1abc", []byte("{}"))
	if err != nil || hex.EncodeToString(got) != "3c11078c"+crossVMTail {
		t.Fatalf("calldata = %x, %v", got, err)
	}
	got, err = EncodeCrossVMCallWithCallback(BridgeTargetVMCosmWasm, "qor1abc", []byte("{}"))
	if err != nil || hex.EncodeToString(got) != "e152b7a0"+crossVMTail {
		t.Fatalf("callback calldata = %x, %v", got, err)
	}
}

func TestEncodeCrossVMCallRefusesCallbackBit(t *testing.T) {
	for _, vm := range []uint8{0x80, 0x81, 0x82, 0xff} {
		_, err := EncodeCrossVMCall(vm, "qor1abc", nil)
		var te *CrossVMTargetVMError
		if !errors.As(err, &te) || te.Kind != CrossVMKindCallbackBit || te.TargetVM != vm {
			t.Fatalf("vm %#x: %v", vm, err)
		}
		if !strings.Contains(err.Error(), "executeCrossVMCallWithCallback") {
			t.Fatalf("message does not name the callback method: %v", err)
		}
	}
}

func TestEncodeCrossVMCallWithCallbackTargets(t *testing.T) {
	for _, vm := range []uint8{0, 3, 0x81, 0x82} {
		_, err := EncodeCrossVMCallWithCallback(vm, "x", nil)
		var te *CrossVMTargetVMError
		if !errors.As(err, &te) || te.Kind != CrossVMKindCallbackTargetVM {
			t.Fatalf("vm %#x: %v", vm, err)
		}
	}
	if _, err := EncodeCrossVMCallWithCallback(BridgeTargetVMSVM, "x", nil); err != nil {
		t.Fatal(err)
	}
}

func TestBridgeSVMCallbackData(t *testing.T) {
	data := []byte{2, 0, 0, 0, 0x40, 0x42, 0x0f, 0, 0, 0, 0, 0}
	got, err := BridgeSVMCallbackData(bridgeSystem, []messages.SVMInstructionAccount{bridgeAccount()}, data)
	if err != nil {
		t.Fatal(err)
	}
	if hex.EncodeToString(got) != "e152b7a0"+bridgeCallVector[8:] {
		t.Fatalf("calldata = %x", got)
	}
	msg, err := BridgeSVMCallbackMsg("", bridgeSystem, []messages.SVMInstructionAccount{bridgeAccount()}, data)
	if err != nil || hex.EncodeToString(msg.Data) != hex.EncodeToString(got) || msg.Value.Sign() != 0 {
		t.Fatalf("msg = %+v, %v", msg, err)
	}
}

func TestEthEstimateGasCapExceeded(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		if !strings.Contains(string(body), "eth_estimateGas") {
			t.Errorf("unexpected request %s", body)
		}
		_, _ = w.Write([]byte(`{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"gas required exceeds allowance (16777216)"}}`))
	}))
	defer srv.Close()
	_, err := NewClient(srv.URL, nil).EthEstimateGas(CallMsg{To: CrossVMBridgeAddress})
	var ge *EVMGasCapExceededError
	if !errors.As(err, &ge) || ge.Kind != EVMGasCapExceededKind {
		t.Fatalf("err = %v", err)
	}
	if !strings.Contains(err.Error(), "16,777,216") || !strings.Contains(err.Error(), "balance") {
		t.Fatalf("message = %v", err)
	}
	if !strings.Contains(ge.NodeMessage, "gas required exceeds allowance") {
		t.Fatalf("node message = %q", ge.NodeMessage)
	}
	if AsEVMGasCapExceeded(errors.New("execution reverted")) != nil {
		t.Fatal("unrelated error classified")
	}
}
