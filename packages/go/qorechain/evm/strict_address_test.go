package evm

import "testing"

func TestToHexAddressStrict(t *testing.T) {
	got, err := toHexAddress("qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7")
	if err != nil || got != "0x0102030405060708090a0b0c0d0e0f1011121314" {
		t.Fatalf("toHexAddress: %q %v", got, err)
	}
	if got, err := toHexAddress("0xAbCd"); err != nil || got != "0xAbCd" {
		t.Fatalf("0x pass-through changed: %q %v", got, err)
	}
	for _, bad := range []string{
		"qor1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0skm0f0x", // 32 bytes
		"qorvaloper1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5hv3hws",              // validator
		"cosmos1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5lzv7xu",                  // other chain
	} {
		if _, err := toHexAddress(bad); err == nil {
			t.Errorf("toHexAddress(%q) accepted", bad)
		}
	}
}
