package tx

import "testing"

func TestDecodePQCKeyInUse(t *testing.T) {
	e := DecodeTxError(417, "pqc", "")
	if e == nil || e.Reason != PQCKeyInUseReason {
		t.Fatalf("417: %+v", e)
	}
	if want := "this post-quantum key is already used by another account; generate a new key"; len(e.Reason) < len(want) || e.Reason[:len(want)] != want {
		t.Fatalf("417 reason: %q", e.Reason)
	}
	if KindPQCKeyInUse != "pqc_key_in_use" {
		t.Fatal(KindPQCKeyInUse)
	}
}

func TestDecodePQCKeyInUseFromText(t *testing.T) {
	text := "failed to execute message; message index: 0: post-quantum public key already registered for another account"
	named, ok := ErrorFromText(text)
	if !ok || named.Codespace != "pqc" || named.Code != 417 {
		t.Fatalf("text: %+v %v", named, ok)
	}
	e := DecodeRefusalText(text)
	if e == nil || e.Codespace != "pqc" || e.Code != 417 || e.Reason != PQCKeyInUseReason {
		t.Fatalf("refusal: %+v", e)
	}
	// The account's own key registered again is still pqc 7.
	if same := DecodeRefusalText("PQC account already registered"); same == nil || same.Code != 7 {
		t.Fatalf("pqc 7: %+v", same)
	}
}
