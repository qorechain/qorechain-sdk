package authenticator

import (
	"encoding/hex"
	"encoding/json"
	"os"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
)

func TestAuthorizationTextsMatchTheChainVectors(t *testing.T) {
	raw, err := os.ReadFile("testdata/readable-authorization.json")
	if err != nil {
		t.Fatal(err)
	}
	var vectors []struct{ Name, Chain, Account, Digest, Text string }
	if err := json.Unmarshal(raw, &vectors); err != nil {
		t.Fatal(err)
	}
	const to = "0x00000000000000000000000000000000000000aa"
	checked := 0
	for _, v := range vectors {
		b, err := hex.DecodeString(strings.TrimPrefix(v.Digest, "0x"))
		if err != nil {
			t.Fatal(err)
		}
		d := [32]byte(b)
		var got string
		switch v.Name {
		case "cosmos send":
			got = CosmosAuthorizationText(v.Chain, v.Account, "qor1recipient", "1500000uqor", 4, d)
		case "evm call":
			got, err = EVMAuthorizationText(v.Chain, v.Account, to, "1500000000000000000", []byte{0xa9, 0x05, 0x9c, 0xbb, 1, 2}, 50000, 2, d)
		case "evm call, no value or data":
			got, err = EVMAuthorizationText(v.Chain, v.Account, to, "", nil, 21000, 0, d)
		case "evm deploy":
			got, err = EVMAuthorizationText(v.Chain, v.Account, "", "0", []byte{0x60, 0x80}, 3000000, 1, d)
		default:
			continue
		}
		if err != nil || got != v.Text {
			t.Errorf("%s %s: err %v\ngot  %q\nwant %q", v.Chain, v.Name, err, got, v.Text)
		}
		checked++
	}
	if checked != 8 {
		t.Fatalf("checked %d vectors, want 8", checked)
	}
}

func TestFormatWeiAsQOR(t *testing.T) {
	for in, want := range map[string]string{
		"1":                      "0.000000000000000001 QOR (1 wei)",
		"0010000000000000000000": "10 QOR (10000000000000000000 wei)",
	} {
		if got, err := FormatWeiAsQOR(in); err != nil || got != want {
			t.Errorf("%s: %q, %v", in, got, err)
		}
	}
	for _, bad := range []string{"-1", "0x1", "1.5"} {
		if _, err := FormatWeiAsQOR(bad); err == nil {
			t.Errorf("%s accepted", bad)
		}
	}
}

func TestAuthorizationIsReadable(t *testing.T) {
	ds := newDigestServer(t, 200, `{"features":[{"name":"aa-eth-sign-typed","enabled":true},{"name":"aa-ed25519-sign-readable","enabled":false}],"height":"1"}`, "0")
	rest := query.NewRestClient(ds.URL, nil)
	ask := func(scheme string, n int, want, wantErr bool) {
		t.Helper()
		got, err := AuthorizationIsReadable(rest, scheme, make([]byte, n))
		if got != want || (err != nil) != wantErr {
			t.Errorf("%s/%d: %v, %v", scheme, n, got, err)
		}
	}
	ask("secp256k1", 20, true, false)
	ask("ed25519", 32, false, false)
	ask("secp256k1", 33, false, false)
	ask("secp256k1", 5, false, true)
	ds.body.Store(`{"features":[],"height":"1"}`)
	ask("secp256k1", 20, false, false)
	ds.status.Store(503)
	ask("secp256k1", 20, false, true)
}
