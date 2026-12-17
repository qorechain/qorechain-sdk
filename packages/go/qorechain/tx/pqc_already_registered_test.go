package tx

import (
	"strings"
	"testing"
)

const alreadyRegisteredText = "PQC account already registered"

func TestDecodePQCKeyAlreadyRegistered(t *testing.T) {
	e := DecodeTxError(7, "pqc", "failed to execute message; "+alreadyRegisteredText)
	if e == nil || e.Reason != PQCKeyAlreadyRegisteredReason {
		t.Fatalf("7: %+v", e)
	}
	if want := "this account already has a post-quantum key registered; use rotation to change it"; e.Reason != want {
		t.Fatalf("7 reason: %q", e.Reason)
	}
	if KindPQCKeyAlreadyRegistered != "pqc_key_already_registered" {
		t.Fatal(KindPQCKeyAlreadyRegistered)
	}
	if !strings.Contains(e.Error(), alreadyRegisteredText) {
		t.Fatalf("error text lacks the chain's text: %q", e.Error())
	}
}

func TestDecodePQCKeyAlreadyRegisteredFromText(t *testing.T) {
	e := DecodeRefusalText("rpc error: " + alreadyRegisteredText + " [abc]")
	if e == nil || e.Codespace != "pqc" || e.Code != 7 || e.Reason != PQCKeyAlreadyRegisteredReason {
		t.Fatalf("refusal: %+v", e)
	}
}
