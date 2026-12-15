package query

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func nodeInfoServer(t *testing.T, status int, body string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != NodeInfoPath {
			http.NotFound(w, r)
			return
		}
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestFetchChainIDReadsNodeInfo(t *testing.T) {
	srv := nodeInfoServer(t, 200, `{"default_node_info":{"network":"qorechain-diana"}}`)
	got, err := FetchChainID(context.Background(), nil, srv.URL+"/")
	if err != nil {
		t.Fatal(err)
	}
	if got != "qorechain-diana" {
		t.Fatalf("chain id = %q", got)
	}
}

func TestFetchChainIDRefusesEmptyOrBadAnswer(t *testing.T) {
	for name, tc := range map[string]struct {
		status int
		body   string
	}{
		"no network": {200, `{"default_node_info":{}}`},
		"not json":   {200, `nope`},
		"http error": {500, `{"code":2}`},
	} {
		t.Run(name, func(t *testing.T) {
			srv := nodeInfoServer(t, tc.status, tc.body)
			if id, err := FetchChainID(context.Background(), nil, srv.URL); err == nil {
				t.Fatalf("want an error, got chain id %q", id)
			}
		})
	}
}

func TestCheckChainIDMatch(t *testing.T) {
	srv := nodeInfoServer(t, 200, `{"default_node_info":{"network":"qorechain-vladi"}}`)
	if err := CheckChainID(context.Background(), nil, srv.URL, "qorechain-vladi"); err != nil {
		t.Fatal(err)
	}
}

func TestCheckChainIDMismatchIsTyped(t *testing.T) {
	srv := nodeInfoServer(t, 200, `{"default_node_info":{"network":"qorechain-diana"}}`)
	err := CheckChainID(context.Background(), nil, srv.URL, "qorechain-vladi")
	var mm *ChainIDMismatchError
	if !errors.As(err, &mm) {
		t.Fatalf("want *ChainIDMismatchError, got %T %v", err, err)
	}
	if mm.Expected != "qorechain-vladi" || mm.Reported != "qorechain-diana" {
		t.Fatalf("fields %+v", mm)
	}
	want := `node reports chain id "qorechain-diana", client configured for "qorechain-vladi"`
	if err.Error() != want {
		t.Fatalf("text = %q, want %q", err.Error(), want)
	}
}

func TestCheckChainIDNeedsExpected(t *testing.T) {
	srv := nodeInfoServer(t, 200, `{"default_node_info":{"network":"qorechain-diana"}}`)
	err := CheckChainID(context.Background(), nil, srv.URL, "  ")
	if err == nil || !strings.Contains(err.Error(), "expected chain id") {
		t.Fatalf("want an error about the expected chain id, got %v", err)
	}
}

func TestCheckChainIDPassesFetchError(t *testing.T) {
	srv := nodeInfoServer(t, 200, `{}`)
	err := CheckChainID(context.Background(), nil, srv.URL, "qorechain-diana")
	var mm *ChainIDMismatchError
	if err == nil || errors.As(err, &mm) {
		t.Fatalf("an unreadable answer is an error but not a mismatch, got %v", err)
	}
}

func TestRestClientChainIDHelpers(t *testing.T) {
	srv := nodeInfoServer(t, 200, `{"default_node_info":{"network":"qorechain-diana"}}`)
	rc := NewRestClient(srv.URL, nil)
	id, err := rc.ChainID(context.Background())
	if err != nil || id != "qorechain-diana" {
		t.Fatalf("ChainID = %q, %v", id, err)
	}
	if err := rc.CheckChainID(context.Background(), "qorechain-diana"); err != nil {
		t.Fatal(err)
	}
	var mm *ChainIDMismatchError
	if err := rc.CheckChainID(context.Background(), "qorechain-vladi"); !errors.As(err, &mm) {
		t.Fatalf("want a mismatch, got %v", err)
	}
}
