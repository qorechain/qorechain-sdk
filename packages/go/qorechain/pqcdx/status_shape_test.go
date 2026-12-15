package pqcdx

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/address"
)

// The registered testnet account and its EVM form (same 20 bytes).
const (
	liveQorAddr = "qor16zaknu6paaazt073zswlrdppt0efc5prfajezj"
	liveEVMAddr = "0xd0bb69f341ef7a25bfd1141df1b4215bf29c5023"
)

// liveShape is the answer qor_getPQCKeyStatus gives for a registered key.
func liveShape(pub []byte) json.RawMessage {
	return json.RawMessage(`{"found":true,"account":{"address":"` + liveQorAddr + `","public_key":"` +
		base64.StdEncoding.EncodeToString(pub) + `","algorithm_id":1,"algorithm_name":"dilithium5",` +
		`"ecdsa_pubkey":"A5u9tC5ljKQayAevNV8lmHaPUmIYDGOapedwNY+DDB8w","key_type":"hybrid",` +
		`"created_at_height":11870182,"classical_key_source":"auth_account","possession_proven":true}}`)
}

func TestGetPQCStatusFoundAccountShape(t *testing.T) {
	pub := seededKeypair(7).PublicKey
	q := &fakeQor{resp: liveShape(pub)}
	s, err := GetPQCStatus(q, liveQorAddr)
	if err != nil {
		t.Fatalf("GetPQCStatus: %v", err)
	}
	if !s.Registered || s.AlgorithmID != 1 || !bytes.Equal(s.Pubkey, pub) {
		t.Fatalf("decode wrong: registered=%v alg=%d keylen=%d", s.Registered, s.AlgorithmID, len(s.Pubkey))
	}
	if s.PossessionProven == nil || !*s.PossessionProven {
		t.Errorf("PossessionProven = %v, want true", s.PossessionProven)
	}
	if match, known := IsRegisteredPQCKey(s, pub); !match || !known {
		t.Errorf("IsRegisteredPQCKey = %v,%v", match, known)
	}
}

func TestGetPQCStatusFoundBase64BeforeHex(t *testing.T) {
	// "AAAA" is valid hex too; in the found/account shape it is base64.
	q := &fakeQor{resp: json.RawMessage(`{"found":true,"account":{"public_key":"AAAA"}}`)}
	s, err := GetPQCStatus(q, liveQorAddr)
	if err != nil {
		t.Fatalf("GetPQCStatus: %v", err)
	}
	if !bytes.Equal(s.Pubkey, []byte{0, 0, 0}) {
		t.Errorf("Pubkey = %x, want 000000 (base64)", s.Pubkey)
	}
}

func TestGetPQCStatusEmptyObjectIsNotRegistered(t *testing.T) {
	s, err := GetPQCStatus(&fakeQor{resp: json.RawMessage(`{}`)}, liveQorAddr)
	if err != nil {
		t.Fatalf("GetPQCStatus: %v", err)
	}
	if s.Registered || s.Pubkey != nil {
		t.Errorf("want unregistered, got %+v", s)
	}
}

func TestGetPQCStatusFoundFalse(t *testing.T) {
	s, err := GetPQCStatus(&fakeQor{resp: json.RawMessage(`{"found":false}`)}, liveQorAddr)
	if err != nil {
		t.Fatalf("GetPQCStatus: %v", err)
	}
	if s.Registered {
		t.Errorf("want unregistered, got %+v", s)
	}
}

func TestGetPQCStatusConvertsEVMAddress(t *testing.T) {
	want, err := address.HexToBech32(liveEVMAddr, "qor")
	if err != nil || want != liveQorAddr {
		t.Fatalf("address pair: %q %v", want, err)
	}
	for _, in := range []string{liveEVMAddr, "0X" + strings.ToUpper(liveEVMAddr[2:])} {
		q := &fakeQor{resp: liveShape([]byte{1, 2, 3})}
		s, err := GetPQCStatus(q, in)
		if err != nil {
			t.Fatalf("GetPQCStatus(%s): %v", in, err)
		}
		if q.called != liveQorAddr {
			t.Errorf("sent %q, want %q", q.called, liveQorAddr)
		}
		if !s.Registered {
			t.Error("expected registered")
		}
	}
}

func TestGetPQCStatusRefusesInvalidEVMAddress(t *testing.T) {
	for _, in := range []string{"0xzz", "0x1234"} {
		q := &fakeQor{resp: json.RawMessage(`{}`)}
		if _, err := GetPQCStatus(q, in); err == nil {
			t.Errorf("%s: expected an error", in)
		}
		if q.called != "" {
			t.Errorf("%s: should not call the node, sent %q", in, q.called)
		}
	}
}

func TestGetPQCStatusRefusesMalformedAnswers(t *testing.T) {
	for _, raw := range []string{
		`null`,
		`[]`,
		`[{"found":true}]`,
		`"registered"`,
		`42`,
		`{"found":"yes"}`,
		`{"found":null}`,
		`{"found":true}`,
		`{"found":true,"account":null}`,
		`{"found":true,"account":"x"}`,
		`{"found":true,"account":{}}`,
		`{"found":true,"account":{"public_key":""}}`,
		`{"found":true,"account":{"public_key":"!!not base64!!"}}`,
		`{"found":true,"account":{"public_key":42}}`,
		`{"status":"ok"}`,
	} {
		if s, err := GetPQCStatus(&fakeQor{resp: json.RawMessage(raw)}, liveQorAddr); err == nil {
			t.Errorf("%s: expected an error, got %+v", raw, s)
		} else if !strings.Contains(err.Error(), "cannot tell") {
			t.Errorf("%s: error %q should say it cannot tell", raw, err)
		}
	}
}

func TestFetchPQCStatusConvertsEVMAddress(t *testing.T) {
	ClearPQCStatusCache()
	defer ClearPQCStatusCache()
	var path string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		path = r.URL.Path
		_, _ = w.Write([]byte(`{"found":false}`))
	}))
	defer srv.Close()
	if _, err := FetchPQCStatus(srv.URL, liveEVMAddr); err != nil {
		t.Fatalf("FetchPQCStatus: %v", err)
	}
	if path != "/qorechain/pqc/v1/account/"+liveQorAddr {
		t.Errorf("path = %q", path)
	}
}
