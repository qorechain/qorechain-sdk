package tx

import "testing"

func TestDecodeInvalidPQCKeyLength(t *testing.T) {
	text := "Query failed with (6): rpc error: code = Unknown desc = dilithium pubkey required for hybrid or pqc_only key type: invalid PQC key length [qorechain/x/pqc/types/errors.go:12] with gas used: '1159': unknown request"
	e := DecodeRefusalText(text)
	if e == nil || e.Codespace != "pqc" || e.Code != 3 || e.Reason != PQCKeyInvalidLengthReason || e.RawLog != text {
		t.Fatalf("refusal: %+v", e)
	}
	if KindPQCKeyInvalidLength != "pqc_key_invalid_length" {
		t.Fatal(KindPQCKeyInvalidLength)
	}
	if d := DecodeTxError(3, "pqc", "invalid PQC key length"); d.Reason != PQCKeyInvalidLengthReason {
		t.Fatalf("code: %+v", d)
	}
}
