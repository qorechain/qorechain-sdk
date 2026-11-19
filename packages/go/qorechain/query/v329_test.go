package query

import (
	"encoding/hex"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"cosmossdk.io/math"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

const (
	v329ChainID = "qorechain-diana"
	v329Sender  = "qor1zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg34kqp8d"
	v329Pub58   = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj"
	v329PubHex  = "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664"
	v329Seed    = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
	v329Sig1    = "73cbac750db584e0d58e112c79e176e2b74ce3bab4553ceb004585e8cdac2a0eff59d609362be8dd12831cf697fd488085ff1f842196e4c274e72ea12e122403"
)

// v329Server answers one JSON body and records the request URI.
func v329Server(t *testing.T, status int, body string, gotURI *string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if gotURI != nil {
			*gotURI = r.URL.RequestURI()
		}
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func v329Pub(t *testing.T) []byte {
	b, err := hex.DecodeString(v329PubHex)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestSVMWindowStatusByKey(t *testing.T) {
	var uri string
	srv := v329Server(t, 200, `{"found":true,"address":"`+v329Sender+`","svm_pubkey":"`+v329Pub58+`","live":true,
		"opened_height":"10","expiry_height":"110","max_txs":"5","used_txs":"1","max_value":"1000","used_value":"7",
		"remaining_blocks":"90","remaining_txs":"4","remaining_value":"9007199254740993",
		"allowed_programs":["`+messages.SPLTokenProgramID+`"],"key_proven":true,"key_proof_required":true,
		"key_usable":true,"key_proof_nonce":"2"}`, &uri)
	w, err := NewRestClient(srv.URL+"/", nil).GetSVMWindowStatusByKey(v329Pub(t))
	if err != nil {
		t.Fatal(err)
	}
	if uri != "/qorechain/pqc/v1/svm_window_by_key/"+v329Pub58 {
		t.Fatalf("uri %s", uri)
	}
	want, _ := math.NewIntFromString("9007199254740993")
	if !w.Found || !w.Live || w.Address != v329Sender || w.SVMPubkey != v329Pub58 || w.OpenedHeight != 10 ||
		w.ExpiryHeight != 110 || w.MaxTxs != 5 || w.UsedTxs != 1 || !w.MaxValue.Equal(math.NewInt(1000)) ||
		!w.UsedValue.Equal(math.NewInt(7)) || w.RemainingBlocks != 90 || w.RemainingTxs != 4 ||
		!w.RemainingValue.Equal(want) || len(w.AllowedPrograms) != 1 || !w.KeyProven || !w.KeyProofRequired ||
		!w.KeyUsable || w.KeyProofNonce != 2 {
		t.Fatalf("%+v", w)
	}
}

func TestSVMWindowStatusNotFound(t *testing.T) {
	var uri string
	srv := v329Server(t, 200, `{"found":false}`, &uri)
	w, err := NewRestClient(srv.URL, nil).GetSVMWindowStatus(v329Sender)
	if err != nil {
		t.Fatal(err)
	}
	if uri != "/qorechain/pqc/v1/svm_window/"+v329Sender || w.Found || w.Live || !w.MaxValue.IsZero() || w.AllowedPrograms != nil {
		t.Fatalf("%s %+v", uri, w)
	}
	if _, err := ParseSVMWindowStatus([]byte(`{"max_txs":"x"}`)); err == nil {
		t.Fatal("bad number accepted")
	}
}

func TestPrepareSVMWindowKeyProof(t *testing.T) {
	text, err := messages.SVMWindowKeyProofSignBytes(messages.SVMWindowKeyProofParams{
		ChainID: v329ChainID, Sender: v329Sender, SVMPubkeyBase58: v329Pub58, Nonce: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	var uri string
	srv := v329Server(t, 200, `{"svm_pubkey":"`+v329Pub58+`","nonce":"1","key_proof_required":true,"sign_bytes":"`+
		string(text)+`","chain_id":"`+v329ChainID+`"}`, &uri)
	r, err := NewRestClient(srv.URL, nil).PrepareSVMWindowKeyProof(v329ChainID, v329Sender, v329Pub(t))
	if err != nil {
		t.Fatal(err)
	}
	if uri != "/qorechain/pqc/v1/svm_window_key_proof/"+v329Pub58+"?sender="+v329Sender {
		t.Fatalf("uri %s", uri)
	}
	if r.Info.Nonce != 1 || !r.Info.KeyProofRequired || string(r.SignBytes) != string(text) {
		t.Fatalf("%+v", r.Info)
	}
	seed, _ := hex.DecodeString(v329Seed)
	sig, err := messages.SignSVMWindowKeyProof(seed, r.Params)
	if err != nil || hex.EncodeToString(sig) != v329Sig1 {
		t.Fatalf("sig %x %v", sig, err)
	}
}

func TestPrepareSVMWindowKeyProofRefusals(t *testing.T) {
	srv := v329Server(t, 200, `{"nonce":"0","sign_bytes":"other","chain_id":"`+v329ChainID+`"}`, nil)
	_, err := NewRestClient(srv.URL, nil).PrepareSVMWindowKeyProof(v329ChainID, v329Sender, v329Pub(t))
	if err == nil || !strings.Contains(err.Error(), "differ") {
		t.Fatalf("got %v", err)
	}
	srv = v329Server(t, 200, `{"nonce":"0","chain_id":"qorechain-vladi"}`, nil)
	_, err = NewRestClient(srv.URL, nil).PrepareSVMWindowKeyProof(v329ChainID, v329Sender, v329Pub(t))
	if err == nil || !strings.Contains(err.Error(), "not qorechain-diana") {
		t.Fatalf("got %v", err)
	}
	// Empty node sign bytes (no sender cross-check) are fine.
	srv = v329Server(t, 200, `{"nonce":"0","chain_id":"`+v329ChainID+`"}`, nil)
	if _, err := NewRestClient(srv.URL, nil).PrepareSVMWindowKeyProof(v329ChainID, v329Sender, v329Pub(t)); err != nil {
		t.Fatal(err)
	}
	srv = v329Server(t, 500, `{}`, nil)
	_, err = NewRestClient(srv.URL, nil).GetSVMWindowKeyProof(v329Pub(t), "")
	var he *HTTPError
	if !errors.As(err, &he) || he.Status != 500 {
		t.Fatalf("got %v", err)
	}
}

func TestSVMFlatFee(t *testing.T) {
	srv := v329Server(t, 200, `{"params":{"compute_budget_max":"1400000"}}`, nil)
	if fee, err := NewRestClient(srv.URL, nil).GetSVMFlatFee(); err != nil || fee != 1400 {
		t.Fatalf("%d %v", fee, err)
	}
	srv = v329Server(t, 200, `{"params":{"compute_budget_max":"10"}}`, nil)
	if fee, err := NewRestClient(srv.URL, nil).GetSVMFlatFee(); err != nil || fee != 1 {
		t.Fatalf("%d %v", fee, err)
	}
	if SVMFlatFee(0) != 1 || SVMFlatFee(2999) != 2 {
		t.Fatal("SVMFlatFee")
	}
}

func TestEVMWindowScopeLists(t *testing.T) {
	s, err := ParseEVMWindowStatus([]byte(`{"found":true,"live":true,"validators":["0xabc"],
		"staking_validators":["qorvaloper1x"],"ibc_receivers":["channel-0/cosmos1y"]}`))
	if err != nil {
		t.Fatal(err)
	}
	if len(s.Validators) != 1 || s.Validators[0] != "0xabc" || len(s.StakingValidators) != 1 ||
		s.StakingValidators[0] != "qorvaloper1x" || len(s.IBCReceivers) != 1 || s.IBCReceivers[0] != "channel-0/cosmos1y" {
		t.Fatalf("%+v", s)
	}
	s, _ = ParseEVMWindowStatus([]byte(`{"found":false}`))
	if s.Validators != nil || s.StakingValidators != nil || s.IBCReceivers != nil {
		t.Fatalf("%+v", s)
	}
}

func TestV329RestReads(t *testing.T) {
	var uri string
	srv := v329Server(t, 200, `{"ok":true}`, &uri)
	c := NewRestClient(srv.URL, nil)
	cases := []struct {
		call func() (interface{}, error)
		want string
	}{
		{func() (interface{}, error) { return c.GetXqoreTotals() }, "/qorechain/xqore/v1/totals"},
		{func() (interface{}, error) { return c.GetXqoreParams() }, "/qorechain/xqore/v1/params"},
		{func() (interface{}, error) { return c.GetQCAPool("qorvaloper1v") }, "/qorechain/qca/v1/pool/qorvaloper1v"},
		{func() (interface{}, error) { return c.GetSuggestedRollupProfile("gaming dex") }, "/qorechain/rdk/v1/suggest_profile/gaming%20dex"},
		{func() (interface{}, error) { return c.GetBabylonPositions(v329Sender, "", 0) }, "/qorechain/babylon/v1/positions/" + v329Sender},
		{func() (interface{}, error) { return c.GetBabylonPositions(v329Sender, "a+b=", 50) },
			"/qorechain/babylon/v1/positions/" + v329Sender + "?pagination.key=a%2Bb%3D&pagination.limit=50"},
		{func() (interface{}, error) { return c.GetFairblockConfig() }, "/qorechain/fairblock/v1/config"},
		{func() (interface{}, error) { return c.GetQCBParams() }, "/qorechain/bridge/v1/qcb/params"},
		{func() (interface{}, error) { return c.GetQCBRoutes() }, "/qorechain/bridge/v1/qcb/routes"},
		{func() (interface{}, error) { return c.GetQCBAssets("ethereum") }, "/qorechain/bridge/v1/qcb/assets/ethereum"},
		{func() (interface{}, error) { return c.GetQCBDeposit("7") }, "/qorechain/bridge/v1/qcb/deposit/7"},
		{func() (interface{}, error) { return c.GetQCBWithdrawal("8") }, "/qorechain/bridge/v1/qcb/withdrawal/8"},
		{func() (interface{}, error) { return c.GetQCBWithdrawals("base", "k", 10) },
			"/qorechain/bridge/v1/qcb/withdrawals/base?pagination.key=k&pagination.limit=10"},
	}
	for _, tc := range cases {
		if _, err := tc.call(); err != nil {
			t.Fatalf("%s: %v", tc.want, err)
		}
		if uri != tc.want {
			t.Fatalf("got %s, want %s", uri, tc.want)
		}
	}
}
