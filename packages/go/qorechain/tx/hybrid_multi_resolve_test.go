package tx

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"
)

// A node of a legacy chain (diana) that lists the v2 sign-bytes switch on.
func v2FeatureNode(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == query.ProtocolFeaturesPath {
			_, _ = w.Write([]byte(`{"features":[{"name":"pqc-sign-bytes-v2","enabled":true,"known":true,"staged":false}],"height":"9"}`))
			return
		}
		http.NotFound(w, r)
	}))
	t.Cleanup(srv.Close)
	return srv
}

// With RestURL set and no explicit version, the multi-signer builder asks the
// network which sign-bytes form it verifies, as the TypeScript SDK does.
func TestMultiSignerResolvesSignBytesFromTheNetwork(t *testing.T) {
	signbytes.ClearCache()
	defer signbytes.ClearCache()
	srv := v2FeatureNode(t)
	f := newMultiFixture(t, 1)
	built, err := BuildMultiSignerHybridTx(BuildMultiSignerHybridTxParams{
		Signers:                []MultiSigner{{Account: f.accs[0], AccountNumber: 10, PQCKeypair: &f.k0}},
		Messages:               f.msgs[:1],
		Fee:                    sampleFee(),
		ChainID:                "qorechain-diana",
		RestURL:                srv.URL,
		SkipRegisteredKeyCheck: true,
	})
	if err != nil {
		t.Fatalf("auto sign-bytes on diana with a REST URL: %v", err)
	}
	if built.SignBytesVersion != signbytes.V2 {
		t.Fatalf("version = %q, want v2", built.SignBytesVersion)
	}
}

// Without a REST URL the form of a legacy chain cannot be decided: an error,
// never a panic.
func TestMultiSignerUnresolvedSignBytesIsAnError(t *testing.T) {
	f := newMultiFixture(t, 1)
	defer func() {
		if r := recover(); r != nil {
			t.Fatalf("panicked: %v", r)
		}
	}()
	_, err := BuildMultiSignerHybridTx(BuildMultiSignerHybridTxParams{
		Signers:  []MultiSigner{{Account: f.accs[0], AccountNumber: 10, PQCKeypair: &f.k0}},
		Messages: f.msgs[:1],
		Fee:      sampleFee(),
		ChainID:  "qorechain-diana",
	})
	if !errors.Is(err, signbytes.ErrUnresolvedVersion) {
		t.Fatalf("err = %v, want ErrUnresolvedVersion", err)
	}
}

// A signer entry without a post-quantum keypair where one is needed, or a
// keypair without its secret key, is an error, never a panic.
func TestMultiSignerBadSignerIsAnErrorNotAPanic(t *testing.T) {
	f := newMultiFixture(t, 2)
	defer func() {
		if r := recover(); r != nil {
			t.Fatalf("panicked: %v", r)
		}
	}()
	pubOnly := f.k0
	pubOnly.SecretKey = nil
	_, err := BuildMultiSignerHybridTx(BuildMultiSignerHybridTxParams{
		Signers:          []MultiSigner{{Account: f.accs[0], AccountNumber: 10, PQCKeypair: &pubOnly}},
		Messages:         f.msgs[:1],
		Fee:              sampleFee(),
		ChainID:          "qorechain-diana",
		SignBytesVersion: signbytes.V2,
	})
	if err == nil {
		t.Fatal("a keypair without its secret key was accepted")
	}
}
