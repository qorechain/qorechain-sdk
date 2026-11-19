package tx

import (
	"errors"
	"strings"
	"testing"

	sdk "github.com/cosmos/cosmos-sdk/types"

	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
	svmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/svm/v1"
)

const svmClosedText = "the SVM lane is not open on qorechain-vladi; SVM windows, programs and Solana transactions are refused there"

func TestRequireSVMWritesAllowed(t *testing.T) {
	for _, u := range []string{
		"/qorechain.svm.v1.MsgSolanaTransaction",
		"/qorechain.svm.v1.MsgExecuteProgram",
		"/qorechain.svm.v1.MsgDeployProgram",
		"/qorechain.svm.v1.MsgCreateAccount",
		"/qorechain.pqc.v1.MsgOpenSVMWindow",
	} {
		err := RequireSVMWritesAllowed("qorechain-vladi", []string{"/cosmos.bank.v1beta1.MsgSend", u})
		if err == nil || err.Error() != svmClosedText || !errors.Is(err, ErrSVMLaneClosed) {
			t.Fatalf("%s: got %v", u, err)
		}
		if err := RequireSVMWritesAllowed("qorechain-diana", []string{u}); err != nil {
			t.Fatalf("%s on testnet: %v", u, err)
		}
	}
	// Closing a window, and non-SVM messages, stay allowed on mainnet.
	if err := RequireSVMWritesAllowed("qorechain-vladi", []string{"/qorechain.pqc.v1.MsgCloseSVMWindow", "/qorechain.svm.v1.MsgRegisterSVMPQCKey"}); err != nil {
		t.Fatal(err)
	}
}

func TestSigningPathsRefuseSVMWritesOnMainnet(t *testing.T) {
	acc := mustAccount(t)
	solana := &svmv1.MsgSolanaTransaction{Relayer: acc.Address, Transaction: []byte{1}}
	fee := Fee{Amount: []Coin{{Denom: "uqor", Amount: "1000"}}, Gas: "200000"}

	_, err := SendMessages(SendMessagesParams{Account: acc, Messages: []sdk.Msg{solana}, Fee: fee, ChainID: "qorechain-vladi"})
	if !errors.Is(err, ErrSVMLaneClosed) {
		t.Fatalf("SendMessages: %v", err)
	}
	_, err = BuildHybridMessages(BuildHybridMessagesParams{
		Account: acc, Messages: []sdk.Msg{&pqcv1.MsgOpenSVMWindow{Sender: acc.Address}}, Fee: fee, ChainID: "qorechain-vladi",
	})
	if !errors.Is(err, ErrSVMLaneClosed) {
		t.Fatalf("BuildHybridMessages: %v", err)
	}
	_, err = BroadcastHybridAndWait(BroadcastHybridParams{
		Build:   BuildHybridMessagesParams{Account: acc, Messages: []sdk.Msg{solana}, Fee: fee, ChainID: "qorechain-vladi"},
		RestURL: "http://127.0.0.1:1",
	})
	if !errors.Is(err, ErrSVMLaneClosed) || err.Error() != svmClosedText {
		t.Fatalf("BroadcastHybridAndWait: %v", err)
	}
	// The same message signs on the testnet.
	if _, err := SendMessages(SendMessagesParams{Account: acc, Messages: []sdk.Msg{solana}, Fee: fee, ChainID: "qorechain-diana"}); err != nil {
		t.Fatalf("testnet: %v", err)
	}
}

func TestClassifySVMWindowRefusal(t *testing.T) {
	if got := ClassifySVMWindowRefusal(errors.New("svm window: cannot approve a delegate: the grant would outlive the window")); got != SVMWindowGrantRefusedText {
		t.Fatalf("got %q", got)
	}
	txErr := &QoreTxError{Code: 5, Codespace: "svm", RawLog: "Cannot leave extension authorities on new mint"}
	if got := ClassifySVMWindowRefusal(txErr); got != SVMWindowGrantRefusedText {
		t.Fatalf("got %q", got)
	}
	if got := ClassifySVMWindowRefusal(errors.New("insufficient funds")); got != "" {
		t.Fatalf("got %q", got)
	}
	if ClassifySVMWindowRefusal(nil) != "" || ClassifySVMWindowRefusalText("") != "" {
		t.Fatal("empty input classified")
	}
	if !strings.Contains(SVMWindowGrantRefusedText, "own signature") {
		t.Fatal("text")
	}
}
