package messages

import (
	"bytes"
	"strings"
	"testing"

	"cosmossdk.io/math"
	gogoproto "github.com/cosmos/gogoproto/proto"
)

const (
	senderLower = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
	senderMixed = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
)

var senderUpper = strings.ToUpper(senderLower)

type senderBuilder struct {
	name  string
	build func(sender string) (gogoproto.Message, error)
}

func evmSenderBuilders() []senderBuilder {
	const delegate = "0x00000000000000000000000000000000000000aa"
	scope := EVMWindowScope{NativeOnly: true}
	return []senderBuilder{
		{"NewOpenEVMWindow", func(s string) (gogoproto.Message, error) {
			return NewOpenEVMWindow(s, 300, 5, "2000000", scope)
		}},
		{"NewOpenEVMWindowWithScope", func(s string) (gogoproto.Message, error) {
			return NewOpenEVMWindowWithScope(s, 300, 5, "2000000", scope)
		}},
		{"NewOpenEVMWindowScoped", func(s string) (gogoproto.Message, error) {
			return NewOpenEVMWindowScoped(s, 300, 5, "2000000", true, nil)
		}},
		{"NewCloseEVMWindow", func(s string) (gogoproto.Message, error) {
			return NewCloseEVMWindow(s)
		}},
		{"NewAuthorizeEVMDelegation", func(s string) (gogoproto.Message, error) {
			return NewAuthorizeEVMDelegation(s, delegate, 100)
		}},
		{"NewClearEVMDelegation", func(s string) (gogoproto.Message, error) {
			return NewClearEVMDelegation(s)
		}},
	}
}

func encodeMsg(t *testing.T, m gogoproto.Message) []byte {
	t.Helper()
	any, err := PackAny(m)
	if err != nil {
		t.Fatalf("pack any: %v", err)
	}
	b, err := any.Marshal()
	if err != nil {
		t.Fatalf("marshal any: %v", err)
	}
	return b
}

// An all upper-case bech32 sender is sent lower-cased: the chain compares the
// sender string exactly.
func TestEVMSenderUpperCaseIsLowerCased(t *testing.T) {
	for _, b := range evmSenderBuilders() {
		lower, err := b.build(senderLower)
		if err != nil {
			t.Fatalf("%s lower: %v", b.name, err)
		}
		upper, err := b.build(senderUpper)
		if err != nil {
			t.Fatalf("%s upper: %v", b.name, err)
		}
		if !bytes.Equal(encodeMsg(t, lower), encodeMsg(t, upper)) {
			t.Fatalf("%s: upper-case sender gives different message bytes", b.name)
		}
	}
}

func TestEVMSenderMixedCaseRefused(t *testing.T) {
	for _, b := range evmSenderBuilders() {
		_, err := b.build(senderMixed)
		if err == nil || !strings.Contains(err.Error(), "mixed case") {
			t.Fatalf("%s: mixed-case sender not refused as mixed case: %v", b.name, err)
		}
	}
}

func TestEVMSenderMustBeAccount(t *testing.T) {
	for _, b := range evmSenderBuilders() {
		for _, s := range []string{"", "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5ulgwxy", "QOR1QYPQXPQ9QCRSSZG2PVXQ6RS0ZQG3YYC5TFMAN8"} {
			if _, err := b.build(s); err == nil {
				t.Fatalf("%s: sender %q accepted", b.name, s)
			}
		}
	}
}

// The plain composers lower-case an all upper-case sender too, so a message
// built through them matches the validated builders.
func TestPqcComposersLowerCaseUpperSender(t *testing.T) {
	pairs := []struct {
		name         string
		lower, upper gogoproto.Message
	}{
		{"OpenEVMWindow", Pqc.OpenEVMWindow(senderLower, 300, 5, math.NewInt(7)), Pqc.OpenEVMWindow(senderUpper, 300, 5, math.NewInt(7))},
		{"CloseEVMWindow", Pqc.CloseEVMWindow(senderLower), Pqc.CloseEVMWindow(senderUpper)},
		{"AuthorizeEVMDelegation", Pqc.AuthorizeEVMDelegation(senderLower, EVMDelegationClear, 9), Pqc.AuthorizeEVMDelegation(senderUpper, EVMDelegationClear, 9)},
		{"ClearEVMDelegation", Pqc.ClearEVMDelegation(senderLower), Pqc.ClearEVMDelegation(senderUpper)},
	}
	for _, p := range pairs {
		if !bytes.Equal(encodeMsg(t, p.lower), encodeMsg(t, p.upper)) {
			t.Fatalf("%s: upper-case sender gives different message bytes", p.name)
		}
	}
}
