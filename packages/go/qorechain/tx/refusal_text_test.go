package tx

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestDecodeRefusalTextExplicitCodespaceAndCode(t *testing.T) {
	cases := []struct {
		text      string
		codespace string
		code      uint32
	}{
		{"failed to execute message; message index: 0: proof missing [codespace: pqc code: 231]", "pqc", 231},
		{"tx refused: codespace: pqc, code: 8, log: no key", "pqc", 8},
		{"Query failed with (6): rpc error: code = Unknown desc = something odd codespace: stakingtier code: 9", "stakingtier", 9},
		{`{"codespace":"pqc","code":234,"message":"x"}`, "pqc", 234},
	}
	for _, c := range cases {
		e := DecodeRefusalText(c.text)
		if e == nil || e.Codespace != c.codespace || e.Code != c.code || e.RawLog != c.text {
			t.Fatalf("%q: %+v", c.text, e)
		}
	}
	// The ABCI query code in "Query failed with (6)" is not the refusal's code.
	e := DecodeRefusalText("Query failed with (6): rpc error: code = Unknown desc = PQC account already registered")
	if e == nil || e.Codespace != "pqc" || e.Code != 7 {
		t.Fatalf("query wrapper: %+v", e)
	}
	if DecodeRefusalText("Query failed with (6): nothing we know") != nil {
		t.Fatal("unnamed refusal decoded")
	}
}

func TestEstimateGasExplicitCodespaceIsTyped(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"code":3,"message":"Query failed with (6): rpc error: code = Unknown desc = codespace: pqc code: 231: proof required","details":[]}`))
	}))
	defer srv.Close()
	_, err := EstimateGas(srv.URL, []byte{1}, nil)
	var qe *QoreTxError
	if !errors.As(err, &qe) || qe.Codespace != "pqc" || qe.Code != 231 || !strings.Contains(qe.Reason, "proof of possession") {
		t.Fatalf("err = %v", err)
	}
}

func TestBroadcastAndWaitCheckTxRefusalIsTyped(t *testing.T) {
	// A sync broadcast answer with a non-zero code.
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			t.Error("polled after a refusal")
		}
		_, _ = w.Write([]byte(`{"tx_response":{"txhash":"AB","code":231,"codespace":"pqc","raw_log":"PQC proof of possession does not verify: missing"}}`))
	}))
	defer srv.Close()
	_, err := BroadcastAndWait(BroadcastAndWaitParams{RestURL: srv.URL, TxBytes: []byte{1}, Mode: BroadcastSync, Wait: fastWait})
	var qe *QoreTxError
	if !errors.As(err, &qe) || qe.Codespace != "pqc" || qe.Code != 231 || qe.TxHash != "AB" {
		t.Fatalf("err = %v", err)
	}
	// A refusal arriving as an HTTP 4xx body is decoded too.
	srv4 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"code":3,"message":"codespace: pqc code: 8: classical fallback not allowed"}`))
	}))
	defer srv4.Close()
	_, err = BroadcastAndWait(BroadcastAndWaitParams{RestURL: srv4.URL, TxBytes: []byte{1}, Mode: BroadcastSync, Wait: fastWait})
	if !errors.As(err, &qe) || qe.Codespace != "pqc" || qe.Code != 8 || qe.Reason != PQCKeyRequiredReason {
		t.Fatalf("4xx: %v", err)
	}
}

func TestDecodePossessionAlreadyProven(t *testing.T) {
	log := "PQC proof of possession does not verify: the key of qor1abc is already proven"
	e := DecodeTxError(231, "pqc", log)
	if e == nil || e.Reason != PQCPossessionAlreadyProvenReason || KindPQCPossessionAlreadyProven != "pqc_possession_already_proven" {
		t.Fatalf("231: %+v", e)
	}
	if PQCPossessionAlreadyProvenReason != "this key's possession is already proven; nothing to send" {
		t.Fatal(PQCPossessionAlreadyProvenReason)
	}
	if !IsPQCPossessionAlreadyProven(e) {
		t.Fatal("IsPQCPossessionAlreadyProven = false")
	}
	if r := DecodeRefusalText("simulate: " + log); r == nil || r.Code != 231 || r.Reason != PQCPossessionAlreadyProvenReason {
		t.Fatalf("text: %+v", r)
	}
	// A plain 231 keeps its own reason; a bridge "already proven" is not this.
	if e := DecodeTxError(231, "pqc", "PQC proof of possession does not verify"); e.Reason == PQCPossessionAlreadyProvenReason {
		t.Fatal("plain 231 named already proven")
	}
	if e := DecodeTxError(5, "bridge", "deposit d1 is already proven"); e.Reason == PQCPossessionAlreadyProvenReason {
		t.Fatal("bridge duplicate named already proven")
	}
}
