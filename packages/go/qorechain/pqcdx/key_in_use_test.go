package pqcdx

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/tx"
)

// A key another account holds is refused (pqc 417): EnsurePQCRegistered returns
// the decoded refusal and never treats it as "already registered".
func TestEnsureSurfacesKeyInUse(t *testing.T) {
	ClearPQCStatusCache()
	fakePQCFound = false
	defer func() { fakePQCFound = true }()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/qorechain/pqc/v1/account/") {
			writePQCStatus(w)
			return
		}
		_, _ = w.Write([]byte(`{"tx_response":{"txhash":"AB","code":417,"codespace":"pqc","raw_log":"post-quantum public key already registered for another account"}}`))
	}))
	defer srv.Close()
	signer := testSigner(t)
	signer.RestURL = srv.URL
	res, err := New(signer, Options{}).EnsurePQCRegistered(RegisterOptions{})
	var txErr *tx.QoreTxError
	if !errors.As(err, &txErr) || txErr.Codespace != "pqc" || txErr.Code != 417 || txErr.Reason != tx.PQCKeyInUseReason {
		t.Fatalf("%+v %v", res, err)
	}
	if res.AlreadyRegistered {
		t.Fatal("417 counted as already registered")
	}
}
