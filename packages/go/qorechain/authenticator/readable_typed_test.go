package authenticator

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"os"
	"strings"
	"testing"

	dcrsecp "github.com/decred/dcrd/dcrec/secp256k1/v4"
	dcrecdsa "github.com/decred/dcrd/dcrec/secp256k1/v4/ecdsa"
)

type typedVector struct {
	Name, Action, Chain, Account, Details, Digest string
	TypedDataHash                                 string `json:"typed_data_hash"`
	PersonalSignHash                              string `json:"personal_sign_hash"`
	Text                                          string
}

func loadTypedVectors(t *testing.T) []typedVector {
	t.Helper()
	raw, err := os.ReadFile("testdata/readable-authorization.json")
	if err != nil {
		t.Fatal(err)
	}
	var v []typedVector
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	return v
}

func unhex(t *testing.T, s string) []byte {
	t.Helper()
	b, err := hex.DecodeString(strings.TrimPrefix(s, "0x"))
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestAuthorizationTypedDataHashMatchesTheChainVectors(t *testing.T) {
	vs := loadTypedVectors(t)
	if len(vs) != 10 {
		t.Fatalf("%d vectors", len(vs))
	}
	const to = "0x00000000000000000000000000000000000000aa"
	for _, v := range vs {
		d := [32]byte(unhex(t, v.Digest))
		td := AuthorizationTypedData{Action: v.Action, Chain: v.Chain, Account: v.Account, Details: v.Details, Digest: d}
		if got := td.Hash(); hex.EncodeToString(got[:]) != strings.TrimPrefix(v.TypedDataHash, "0x") {
			t.Errorf("%s %s: typed data hash %x", v.Chain, v.Name, got)
		}
		if got := EthPersonalSignHash([]byte(v.Text)); hex.EncodeToString(got[:]) != strings.TrimPrefix(v.PersonalSignHash, "0x") {
			t.Errorf("%s %s: personal_sign hash %x", v.Chain, v.Name, got)
		}
		var built AuthorizationTypedData
		var err error
		switch v.Name {
		case "cosmos send":
			built = CosmosAuthorizationTypedData(v.Chain, v.Account, "qor1recipient", "1500000uqor", 4, d)
		case "evm call":
			built, err = EVMAuthorizationTypedData(v.Chain, v.Account, to, "1500000000000000000", []byte{0xa9, 0x05, 0x9c, 0xbb, 1, 2}, 50000, 2, d)
		case "evm call, no value or data":
			built, err = EVMAuthorizationTypedData(v.Chain, v.Account, to, "", nil, 21000, 0, d)
		case "evm deploy":
			built, err = EVMAuthorizationTypedData(v.Chain, v.Account, "", "0", []byte{0x60, 0x80}, 3000000, 1, d)
		default:
			continue
		}
		if err != nil || built != td {
			t.Errorf("%s %s: built %+v, %v", v.Chain, v.Name, built, err)
		}
	}
}

func TestAuthorizationTypedDataJSON(t *testing.T) {
	td := AuthorizationTypedData{Action: "send", Chain: "qorechain-diana", Account: "qor1a", Details: "to: qor1b\nnonce: 1"}
	td.Digest[31] = 1
	raw, err := td.JSON()
	if err != nil {
		t.Fatal(err)
	}
	var got map[string]any
	if err := json.Unmarshal(raw, &got); err != nil {
		t.Fatal(err)
	}
	if got["primaryType"] != "QoreChainAuthorization" {
		t.Fatalf("primaryType %v", got["primaryType"])
	}
	dom := got["domain"].(map[string]any)
	if dom["name"] != "QoreChain" || dom["version"] != "1" || len(dom) != 2 {
		t.Fatalf("domain %v (no chainId)", dom)
	}
	types := got["types"].(map[string]any)
	if len(types["EIP712Domain"].([]any)) != 2 || len(types["QoreChainAuthorization"].([]any)) != 5 {
		t.Fatalf("types %v", types)
	}
	msg := got["message"].(map[string]any)
	if msg["digest"] != "0x"+strings.Repeat("00", 31)+"01" || msg["details"] != "to: qor1b\nnonce: 1" || msg["chain"] != "qorechain-diana" {
		t.Fatalf("message %v", msg)
	}
}

func TestSignAuthorizationTypedData(t *testing.T) {
	key := bytes.Repeat([]byte{7}, 32)
	td := CosmosAuthorizationTypedData("qorechain-diana", "qor1a", "qor1b", "1000uqor", 3, [32]byte{1})
	addr, sig, err := SignAuthorizationTypedData(key, td)
	if err != nil || len(sig) != 65 || (sig[64] != 27 && sig[64] != 28) || len(addr) != 20 {
		t.Fatalf("sig %x, addr %x, %v", sig, addr, err)
	}
	h := td.Hash()
	compact := append([]byte{sig[64]}, sig[:64]...)
	pub, _, err := dcrecdsa.RecoverCompact(compact, h[:])
	if err != nil || !bytes.Equal(ethAddressOf(pub), addr) {
		t.Fatalf("recovered %v", err)
	}
	if !bytes.Equal(addr, ethAddressOf(dcrsecp.PrivKeyFromBytes(key).PubKey())) {
		t.Fatal("address is not the key's")
	}
	if _, _, err := SignAuthorizationTypedData(key[:31], td); err == nil {
		t.Fatal("short key accepted")
	}
}
