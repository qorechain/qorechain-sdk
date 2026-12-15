package query

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestGetPQCKeyStatusSendsQorForEVMAddress(t *testing.T) {
	cases := map[string]string{
		"0xd0bb69f341ef7a25bfd1141df1b4215bf29c5023": "qor16zaknu6paaazt073zswlrdppt0efc5prfajezj",
		"0XD0BB69F341EF7A25BFD1141DF1B4215BF29C5023": "qor16zaknu6paaazt073zswlrdppt0efc5prfajezj",
		"qor16zaknu6paaazt073zswlrdppt0efc5prfajezj": "qor16zaknu6paaazt073zswlrdppt0efc5prfajezj",
	}
	for in, want := range cases {
		var sent []any
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			b, _ := io.ReadAll(r.Body)
			var req struct {
				Params []any `json:"params"`
			}
			_ = json.Unmarshal(b, &req)
			sent = req.Params
			_, _ = w.Write([]byte(`{"jsonrpc":"2.0","id":1,"result":{}}`))
		}))
		if _, err := NewQorClient(srv.URL, nil).GetPQCKeyStatus(in); err != nil {
			t.Fatalf("%s: %v", in, err)
		}
		srv.Close()
		if len(sent) != 1 || sent[0] != want {
			t.Errorf("%s: sent %v, want [%s]", in, sent, want)
		}
	}
}

func TestGetPQCKeyStatusRefusesInvalidEVMAddress(t *testing.T) {
	called := false
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		_, _ = w.Write([]byte(`{"jsonrpc":"2.0","id":1,"result":{}}`))
	}))
	defer srv.Close()
	for _, in := range []string{"0xzz", "0x1234"} {
		if _, err := NewQorClient(srv.URL, nil).GetPQCKeyStatus(in); err == nil {
			t.Errorf("%s: expected an error", in)
		}
	}
	if called {
		t.Error("an invalid address must not reach the node")
	}
}
