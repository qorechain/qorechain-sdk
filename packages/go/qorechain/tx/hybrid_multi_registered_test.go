package tx

import (
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"
)

// registeredKeysServer answers the PQC account route from an address -> key map.
func registeredKeysServer(t *testing.T, registered map[string][]byte) (*httptest.Server, *int32) {
	t.Helper()
	var calls int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		const prefix = "/qorechain/pqc/v1/account/"
		if !strings.HasPrefix(r.URL.Path, prefix) {
			http.NotFound(w, r)
			return
		}
		atomic.AddInt32(&calls, 1)
		key := registered[strings.TrimPrefix(r.URL.Path, prefix)]
		var body map[string]any
		if len(key) == 0 {
			body = map[string]any{"found": false, "account": nil}
		} else {
			body = map[string]any{"found": true, "account": map[string]any{"public_key": base64.StdEncoding.EncodeToString(key)}}
		}
		_ = json.NewEncoder(w).Encode(body)
	}))
	t.Cleanup(srv.Close)
	return srv, &calls
}

func (f *multiFixture) buildChecked(t *testing.T, keys, registered []*pqc.Keypair, allowKeyless, skip bool) (*BuiltMultiSignerHybridTx, *int32, error) {
	t.Helper()
	reg := map[string][]byte{}
	signers := make([]MultiSigner, len(keys))
	for i, k := range keys {
		signers[i] = MultiSigner{Account: f.accs[i], AccountNumber: uint64(i), Sequence: uint64(i), PQCKeypair: k}
		if registered[i] != nil {
			reg[f.accs[i].Address] = registered[i].PublicKey
		}
	}
	srv, calls := registeredKeysServer(t, reg)
	built, err := BuildMultiSignerHybridTx(BuildMultiSignerHybridTxParams{
		Signers:                signers,
		Messages:               f.msgs[:len(keys)],
		Fee:                    sampleFee(),
		ChainID:                testChainID,
		SignBytesVersion:       signbytes.V2,
		AllowKeylessSigners:    allowKeyless,
		RestURL:                srv.URL + "/",
		SkipRegisteredKeyCheck: skip,
	})
	return built, calls, err
}

func TestMultiSignerRegisteredKeysMatch(t *testing.T) {
	f := newMultiFixture(t, 3)
	built, calls, err := f.buildChecked(t, []*pqc.Keypair{&f.k0, &f.k1, &f.k0}, []*pqc.Keypair{&f.k0, &f.k1, &f.k0}, false, false)
	if err != nil {
		t.Fatal(err)
	}
	if len(built.PQCSignatures) != 2 || *calls != 3 {
		t.Fatalf("signatures %d, calls %d", len(built.PQCSignatures), *calls)
	}
	// A keyless signer with nothing registered passes when keyless signers are allowed.
	if _, _, err := f.buildChecked(t, []*pqc.Keypair{&f.k0, nil}, []*pqc.Keypair{&f.k0, nil}, true, false); err != nil {
		t.Fatal(err)
	}
}

func TestMultiSignerRegisteredKeysRefusals(t *testing.T) {
	f := newMultiFixture(t, 2)
	cases := []struct {
		name         string
		keys, reg    []*pqc.Keypair
		allowKeyless bool
		want         string
	}{
		{"differs", []*pqc.Keypair{&f.k0, &f.k1}, []*pqc.Keypair{&f.k0, &f.k0}, false, "differs from the key registered"},
		{"none registered", []*pqc.Keypair{&f.k0, &f.k1}, []*pqc.Keypair{&f.k0, nil}, false, "has no registered post-quantum key"},
		{"none supplied", []*pqc.Keypair{&f.k0, nil}, []*pqc.Keypair{&f.k0, &f.k1}, true, "has a registered post-quantum key"},
	}
	for _, c := range cases {
		_, _, err := f.buildChecked(t, c.keys, c.reg, c.allowKeyless, false)
		if err == nil || !strings.Contains(err.Error(), c.want) || !strings.Contains(err.Error(), f.accs[1].Address) {
			t.Fatalf("%s: got %v", c.name, err)
		}
	}
}

func TestMultiSignerRegisteredKeysSkip(t *testing.T) {
	f := newMultiFixture(t, 2)
	_, calls, err := f.buildChecked(t, []*pqc.Keypair{&f.k0, &f.k1}, []*pqc.Keypair{&f.k0, &f.k0}, false, true)
	if err != nil {
		t.Fatal(err)
	}
	if *calls != 0 {
		t.Fatalf("the skipped check made %d calls", *calls)
	}
}

func TestCheckMultiSignerRegisteredKeysDistributed(t *testing.T) {
	f := newMultiFixture(t, 2)
	srv, _ := registeredKeysServer(t, map[string][]byte{f.accs[0].Address: f.k0.PublicKey, f.accs[1].Address: f.k1.PublicKey})
	ok := []MultiSignerRegisteredKey{
		{Address: f.accs[0].Address, PQCPublicKey: f.k0.PublicKey},
		{Address: f.accs[1].Address, PQCPublicKey: f.k1.PublicKey},
	}
	if err := CheckMultiSignerRegisteredKeys(srv.URL, ok); err != nil {
		t.Fatal(err)
	}
	bad := []MultiSignerRegisteredKey{ok[0], {Address: f.accs[1].Address, PQCPublicKey: f.k0.PublicKey}}
	if err := CheckMultiSignerRegisteredKeys(srv.URL, bad); err == nil || !strings.Contains(err.Error(), "differs") {
		t.Fatalf("got %v", err)
	}
	// An unreadable answer is an error, never "not registered".
	broken := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusInternalServerError)
	}))
	defer broken.Close()
	err := CheckMultiSignerRegisteredKeys(broken.URL, ok[:1])
	if err == nil || !strings.Contains(err.Error(), "cannot read the registered post-quantum key of "+f.accs[0].Address) {
		t.Fatalf("got %v", err)
	}
}
