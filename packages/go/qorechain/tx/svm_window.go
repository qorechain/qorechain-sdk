package tx

import (
	"errors"
	"fmt"
	"strings"

	sdk "github.com/cosmos/cosmos-sdk/types"
	"github.com/cosmos/gogoproto/proto"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

// SVMWriteTypeURLs are the messages that write to the SVM lane. On a network
// whose SVM lane is off (mainnet, see messages.SVMDisabledChainIDs) every
// signing path of this package (SendMessages, BuildHybridTx and
// BroadcastHybridAndWait) refuses them before signing.
var SVMWriteTypeURLs = map[string]bool{
	"/qorechain.svm.v1.MsgSolanaTransaction": true,
	"/qorechain.svm.v1.MsgExecuteProgram":    true,
	"/qorechain.svm.v1.MsgDeployProgram":     true,
	"/qorechain.svm.v1.MsgCreateAccount":     true,
	"/qorechain.pqc.v1.MsgOpenSVMWindow":     true,
}

// ErrSVMLaneClosed is wrapped by RequireSVMWritesAllowed when an SVM write is
// signed for a network whose SVM lane is off.
var ErrSVMLaneClosed = errors.New("SVM lane closed on this network")

type svmLaneClosedError struct{ msg string }

func (e *svmLaneClosedError) Error() string        { return e.msg }
func (e *svmLaneClosedError) Is(target error) bool { return target == ErrSVMLaneClosed }

// RequireSVMWritesAllowed refuses, before anything is signed, an SVM write
// message (SVMWriteTypeURLs) on a network whose SVM lane is off. typeURLs are
// the type URLs of the transaction's top-level messages.
func RequireSVMWritesAllowed(chainID string, typeURLs []string) error {
	if !messages.IsSVMLaneDisabled(chainID) {
		return nil
	}
	for _, u := range typeURLs {
		if SVMWriteTypeURLs[u] {
			return &svmLaneClosedError{msg: fmt.Sprintf(
				"the SVM lane is not open on %s; SVM windows, programs and Solana transactions are refused there", chainID)}
		}
	}
	return nil
}

func sdkTypeURLs(msgs []sdk.Msg) []string {
	out := make([]string, 0, len(msgs))
	for _, m := range msgs {
		out = append(out, "/"+proto.MessageName(m))
	}
	return out
}

func messageTypeURLs(msgs []Message) []string {
	out := make([]string, 0, len(msgs))
	for _, m := range msgs {
		out = append(out, m.TypeURL)
	}
	return out
}

// SVMWindowGrantRefusedText is the text to show for a lasting grant refused by
// a default-scope SVM window.
const SVMWindowGrantRefusedText = "This action needs your own signature (or a window that allows the token program)."

var svmWindowGrantRefusals = []string{
	"cannot approve a delegate",
	"cannot hand over the ownership",
	"cannot hand over the close authority",
	"cannot change the mint or freeze authority",
	"cannot change the extension authorities",
	"cannot leave a delegate on new token account",
	"cannot leave a close authority other than its owner on new token account",
	"cannot leave a mint or freeze authority it does not hold on new mint",
	"cannot leave extension authorities on new mint",
}

// ClassifySVMWindowRefusal maps a refused window-signed Solana transaction to
// user text. It returns SVMWindowGrantRefusedText for a lasting token grant the
// window may not make, otherwise "". A *QoreTxError is read from its raw log.
func ClassifySVMWindowRefusal(err error) string {
	if err == nil {
		return ""
	}
	text := err.Error()
	var txErr *QoreTxError
	if errors.As(err, &txErr) && txErr.RawLog != "" {
		text = txErr.RawLog
	}
	return ClassifySVMWindowRefusalText(text)
}

// ClassifySVMWindowRefusalText is ClassifySVMWindowRefusal for a raw log or
// message text.
func ClassifySVMWindowRefusalText(text string) string {
	lower := strings.ToLower(text)
	if lower == "" {
		return ""
	}
	if strings.Contains(lower, "the grant would outlive the window") {
		return SVMWindowGrantRefusedText
	}
	for _, r := range svmWindowGrantRefusals {
		if strings.Contains(lower, r) {
			return SVMWindowGrantRefusedText
		}
	}
	return ""
}
