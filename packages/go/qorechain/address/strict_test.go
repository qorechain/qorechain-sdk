package address

import (
	"bytes"
	"strings"
	"testing"
)

// Fixtures: payload bytes 0x01..0x14 (20 bytes) or 0x00..0x1f (32 bytes).
const (
	fxAcc20      = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
	fxAcc32      = "qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x"
	fxAcc21      = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5wh9dcc"
	fxAcc19      = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yych96wtu"
	fxAcc33      = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5z5tpwxqergd3c8g7ruszzpuh7xn"
	fxVal20      = "qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws"
	fxVal32      = "qorvaloper1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0sqge8sq"
	fxCons20     = "qorvalcons1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5rlztz3"
	fxCosmos20   = "cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu"
	fxAcc20M     = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc574t3ku" // bech32m checksum
	fxAcc20BadCk = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman8"
	fxAcc20Mixed = "Qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"
	fxEvm20      = "0x0102030405060708090a0b0c0d0e0f1011121314"
)

func seq(n int, start byte) []byte {
	b := make([]byte, n)
	for i := range b {
		b[i] = start + byte(i)
	}
	return b
}

func TestPrefixConstants(t *testing.T) {
	if AccountPrefix != "qor" || ValidatorPrefix != "qorvaloper" || ConsensusPrefix != "qorvalcons" {
		t.Fatalf("prefixes: %q %q %q", AccountPrefix, ValidatorPrefix, ConsensusPrefix)
	}
}

func TestValidateAccountAddress(t *testing.T) {
	got, err := ValidateAccountAddress(fxAcc20)
	if err != nil || !bytes.Equal(got, seq(20, 1)) {
		t.Fatalf("acc20: %x %v", got, err)
	}
	got, err = ValidateAccountAddress(fxAcc32)
	if err != nil || !bytes.Equal(got, seq(32, 0)) {
		t.Fatalf("acc32: %x %v", got, err)
	}
	got, err = ValidateAccountAddress(strings.ToUpper(fxAcc20))
	if err != nil || !bytes.Equal(got, seq(20, 1)) {
		t.Fatalf("upper acc20: %x %v", got, err)
	}
	for _, bad := range []string{fxAcc19, fxAcc21, fxAcc33, fxVal20, fxCons20, fxCosmos20, fxAcc20M, fxAcc20BadCk, fxAcc20Mixed, "", "qor1", fxEvm20} {
		if _, err := ValidateAccountAddress(bad); err == nil {
			t.Errorf("ValidateAccountAddress(%q) accepted", bad)
		}
		if IsValidAccountAddress(bad) {
			t.Errorf("IsValidAccountAddress(%q) = true", bad)
		}
	}
	if !IsValidAccountAddress(fxAcc20) || !IsValidAccountAddress(fxAcc32) {
		t.Error("IsValidAccountAddress refused a valid address")
	}
}

func TestStrictErrorsNameAddressPrefixAndLength(t *testing.T) {
	_, err := ValidateAccountAddress(fxAcc21)
	if err == nil {
		t.Fatal("want error")
	}
	msg := err.Error()
	for _, want := range []string{fxAcc21, `"qor"`, "21"} {
		if !strings.Contains(msg, want) {
			t.Errorf("error %q lacks %q", msg, want)
		}
	}
	_, err = ValidateValidatorAddress(fxAcc20)
	if err == nil {
		t.Fatal("want error")
	}
	msg = err.Error()
	for _, want := range []string{fxAcc20, `"qorvaloper"`, "20"} {
		if !strings.Contains(msg, want) {
			t.Errorf("error %q lacks %q", msg, want)
		}
	}
}

func TestValidateValidatorAddress(t *testing.T) {
	got, err := ValidateValidatorAddress(fxVal20)
	if err != nil || !bytes.Equal(got, seq(20, 1)) {
		t.Fatalf("val20: %x %v", got, err)
	}
	if _, err := ValidateValidatorAddress(strings.ToUpper(fxVal20)); err != nil {
		t.Fatalf("upper val20: %v", err)
	}
	for _, bad := range []string{fxVal32, fxAcc20, fxCons20, fxAcc32, ""} {
		if _, err := ValidateValidatorAddress(bad); err == nil {
			t.Errorf("ValidateValidatorAddress(%q) accepted", bad)
		}
		if IsValidValidatorAddress(bad) {
			t.Errorf("IsValidValidatorAddress(%q) = true", bad)
		}
	}
	if !IsValidValidatorAddress(fxVal20) {
		t.Error("IsValidValidatorAddress refused a valid address")
	}
}

func TestValidateConsensusAddress(t *testing.T) {
	got, err := ValidateConsensusAddress(fxCons20)
	if err != nil || !bytes.Equal(got, seq(20, 1)) {
		t.Fatalf("cons20: %x %v", got, err)
	}
	for _, bad := range []string{fxVal20, fxAcc20, ""} {
		if _, err := ValidateConsensusAddress(bad); err == nil {
			t.Errorf("ValidateConsensusAddress(%q) accepted", bad)
		}
		if IsValidConsensusAddress(bad) {
			t.Errorf("IsValidConsensusAddress(%q) = true", bad)
		}
	}
	if !IsValidConsensusAddress(fxCons20) {
		t.Error("IsValidConsensusAddress refused a valid address")
	}
}

func TestQorToEvm(t *testing.T) {
	got, err := QorToEvm(fxAcc20)
	if err != nil || got != fxEvm20 {
		t.Fatalf("QorToEvm: %q %v", got, err)
	}
	got, err = QorToEvm(strings.ToUpper(fxAcc20))
	if err != nil || got != fxEvm20 {
		t.Fatalf("QorToEvm upper: %q %v", got, err)
	}
	for _, bad := range []string{fxAcc32, fxAcc21, fxVal20, fxCosmos20, fxAcc20M, fxAcc20BadCk, fxAcc20Mixed, fxEvm20, ""} {
		if _, err := QorToEvm(bad); err == nil {
			t.Errorf("QorToEvm(%q) accepted", bad)
		}
	}
}

func TestEvmToQor(t *testing.T) {
	for _, in := range []string{fxEvm20, strings.TrimPrefix(fxEvm20, "0x"), "0X" + strings.ToUpper(fxEvm20[2:])} {
		got, err := EvmToQor(in)
		if err != nil || got != fxAcc20 {
			t.Fatalf("EvmToQor(%q): %q %v", in, got, err)
		}
	}
	for _, bad := range []string{"0x0102", fxEvm20 + "15", "0x" + strings.Repeat("00", 32), "0xzz02030405060708090a0b0c0d0e0f1011121314", "", "0x", fxAcc20} {
		if _, err := EvmToQor(bad); err == nil {
			t.Errorf("EvmToQor(%q) accepted", bad)
		}
	}
}

func TestGenericPrimitivesUnchanged(t *testing.T) {
	// The generic helpers still accept any prefix and any payload length.
	if !IsValidBech32(fxAcc21, "") || !IsValidBech32(fxCosmos20, "cosmos") || !IsValidBech32(fxVal32, "qorvaloper") {
		t.Error("IsValidBech32 became strict")
	}
	if h, err := Bech32ToHex(fxAcc33); err != nil || len(h) != 2+66 {
		t.Errorf("Bech32ToHex(33 bytes): %q %v", h, err)
	}
	if a, err := HexToBech32("0x0102", "cosmos"); err != nil || !strings.HasPrefix(a, "cosmos1") {
		t.Errorf("HexToBech32: %q %v", a, err)
	}
}
