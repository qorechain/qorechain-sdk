package pqcdx

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"

	sdktx "github.com/cosmos/cosmos-sdk/types/tx"
	"github.com/cosmos/gogoproto/proto"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"
)

const (
	proofFeatureOn  = `{"features":[{"name":"pqc-possession-proof","enabled":true,"known":true,"staged":false}],"height":"9"}`
	proofFeatureOff = `{"features":[{"name":"pqc-possession-proof","enabled":false,"known":true,"staged":false}],"height":"9"}`
	proofFeatureNo  = `{"features":[{"name":"pqc-sign-bytes-v2","enabled":true,"known":true,"staged":false}],"height":"9"}`
)

// proveServer is a fake REST endpoint: the account route answers account
// (a JSON body), protocol_features answers features, node_info names
// "qorechain-diana", and broadcasts succeed and are kept.
type proveServer struct {
	*httptest.Server
	mu         sync.Mutex
	account    string
	features   string
	reads      int
	broadcasts []string
	// answer replaces the broadcast answer when set.
	answer string
}

func newProveServer(t *testing.T, account, features string) *proveServer {
	t.Helper()
	ClearPQCStatusCache()
	ps := &proveServer{account: account, features: features}
	ps.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ps.mu.Lock()
		defer ps.mu.Unlock()
		switch {
		case strings.HasPrefix(r.URL.Path, "/qorechain/pqc/v1/account/"):
			ps.reads++
			_, _ = w.Write([]byte(ps.account))
		case r.URL.Path == query.ProtocolFeaturesPath:
			_, _ = w.Write([]byte(ps.features))
		case r.URL.Path == "/cosmos/base/tendermint/v1beta1/node_info":
			_, _ = w.Write([]byte(`{"default_node_info":{"network":"qorechain-diana"}}`))
		case r.URL.Path == "/cosmos/tx/v1beta1/txs" && r.Method == http.MethodPost:
			b, _ := io.ReadAll(r.Body)
			ps.broadcasts = append(ps.broadcasts, string(b))
			if ps.answer != "" {
				_, _ = w.Write([]byte(ps.answer))
				return
			}
			_, _ = w.Write([]byte(`{"tx_response":{"txhash":"PROVE1","code":0}}`))
		default:
			_, _ = w.Write([]byte(`{"tx_response":{"txhash":"PROVE1","code":0,"height":"10"}}`))
		}
	}))
	t.Cleanup(ps.Close)
	return ps
}

func accountAnswer(key []byte, proven *bool) string {
	acct := map[string]any{"public_key": base64.StdEncoding.EncodeToString(key), "algorithm_id": 1}
	if proven != nil {
		acct["possession_proven"] = *proven
	}
	b, _ := json.Marshal(map[string]any{"found": true, "account": acct})
	return string(b)
}

func boolPtr(b bool) *bool { return &b }

func proveSigner(t *testing.T, url string) Signer {
	t.Helper()
	s := restSigner(t, url)
	s.SignBytesVersion = signbytes.V2
	return s
}

// sentProve decodes the single message of the one broadcast transaction.
func (ps *proveServer) sentProve(t *testing.T) *pqcv1.MsgProvePQCKeyPossession {
	t.Helper()
	ps.mu.Lock()
	defer ps.mu.Unlock()
	if len(ps.broadcasts) != 1 {
		t.Fatalf("broadcasts = %d, want 1", len(ps.broadcasts))
	}
	var req struct {
		TxBytes []byte `json:"tx_bytes"`
	}
	if err := json.Unmarshal([]byte(ps.broadcasts[0]), &req); err != nil {
		t.Fatalf("broadcast body: %v", err)
	}
	var raw sdktx.TxRaw
	if err := proto.Unmarshal(req.TxBytes, &raw); err != nil {
		t.Fatalf("tx raw: %v", err)
	}
	var body sdktx.TxBody
	if err := proto.Unmarshal(raw.BodyBytes, &body); err != nil {
		t.Fatalf("body: %v", err)
	}
	if len(body.Messages) != 1 || body.Messages[0].TypeUrl != MsgProvePQCKeyPossessionTypeURL {
		t.Fatalf("messages: %v", body.Messages)
	}
	if len(body.ExtensionOptions) == 0 {
		t.Fatal("the proof must be sent hybrid-signed (no PQC extension)")
	}
	var m pqcv1.MsgProvePQCKeyPossession
	if err := proto.Unmarshal(body.Messages[0].Value, &m); err != nil {
		t.Fatalf("msg: %v", err)
	}
	return &m
}

func (ps *proveServer) sent() int {
	ps.mu.Lock()
	defer ps.mu.Unlock()
	return len(ps.broadcasts)
}

func TestEnsurePossessionProvenAlreadyProven(t *testing.T) {
	ps := newProveServer(t, accountAnswer(mineKP.PublicKey, boolPtr(true)), proofFeatureOn)
	res, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err != nil {
		t.Fatal(err)
	}
	if !res.AlreadyProven || res.TxHash != "" {
		t.Fatalf("result %+v", res)
	}
	if ps.sent() != 0 {
		t.Fatal("nothing may be sent for a proven key")
	}
}

func TestEnsurePossessionProvenSendsProof(t *testing.T) {
	for name, proven := range map[string]*bool{"false": boolPtr(false), "absent": nil} {
		t.Run(name, func(t *testing.T) {
			ps := newProveServer(t, accountAnswer(mineKP.PublicKey, proven), proofFeatureOn)
			signer := proveSigner(t, ps.URL)
			// A cached "registered" answer must not hide the flag: the helper reads fresh.
			if _, err := FetchPQCStatus(ps.URL, signer.Account.Address); err != nil {
				t.Fatal(err)
			}
			res, err := New(signer, Options{}).EnsurePQCPossessionProven(ProveOptions{})
			if err != nil {
				t.Fatal(err)
			}
			if res.AlreadyProven || res.TxHash != "PROVE1" || res.Result == nil {
				t.Fatalf("result %+v", res)
			}
			m := ps.sentProve(t)
			if m.Sender != signer.Account.Address {
				t.Fatalf("sender %q", m.Sender)
			}
			if !messages.VerifyProofOfPossession(signer.ChainID, signer.Account.Address, mineKP.PublicKey, m.ProofOfPossession) {
				t.Fatal("the proof does not verify against the registered key")
			}
			if ps.reads < 2 {
				t.Fatalf("account reads = %d: the helper must bypass the cache", ps.reads)
			}
		})
	}
}

func TestEnsurePossessionProvenChainIDFromNode(t *testing.T) {
	ps := newProveServer(t, accountAnswer(mineKP.PublicKey, boolPtr(false)), proofFeatureOn)
	signer := proveSigner(t, ps.URL)
	signer.ChainID = ""
	if _, err := New(signer, Options{}).EnsurePQCPossessionProven(ProveOptions{}); err != nil {
		t.Fatal(err)
	}
	m := ps.sentProve(t)
	if !messages.VerifyProofOfPossession("qorechain-diana", signer.Account.Address, mineKP.PublicKey, m.ProofOfPossession) {
		t.Fatal("the proof does not name the node's chain")
	}
}

func TestEnsurePossessionProvenMismatch(t *testing.T) {
	ps := newProveServer(t, accountAnswer(otherKP.PublicKey, boolPtr(false)), proofFeatureOn)
	_, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	var mm *PQCKeyMismatchError
	if !errors.As(err, &mm) {
		t.Fatalf("expected *PQCKeyMismatchError, got %v", err)
	}
	if ps.sent() != 0 {
		t.Fatal("nothing may be sent on a key mismatch")
	}
}

func TestEnsurePossessionProvenNoReadableKey(t *testing.T) {
	ps := newProveServer(t, `{"found":true,"account":{"possession_proven":false}}`, proofFeatureOn)
	_, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err == nil || ps.sent() != 0 {
		t.Fatalf("err %v, sent %d", err, ps.sent())
	}
}

func TestEnsurePossessionProvenNotRegistered(t *testing.T) {
	ps := newProveServer(t, `{"found":false,"account":null}`, proofFeatureOn)
	_, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err == nil || !strings.Contains(err.Error(), "EnsurePQCRegistered") {
		t.Fatalf("err = %v", err)
	}
	if ps.sent() != 0 {
		t.Fatal("nothing may be sent for an account without a key")
	}
}

func TestEnsurePossessionProvenFeatureOff(t *testing.T) {
	for name, body := range map[string]string{"disabled": proofFeatureOff, "not listed": proofFeatureNo, "unreadable": `<html>`} {
		t.Run(name, func(t *testing.T) {
			ps := newProveServer(t, accountAnswer(mineKP.PublicKey, boolPtr(false)), body)
			_, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
			if err == nil {
				t.Fatal("expected an error")
			}
			if name != "unreadable" && !strings.Contains(err.Error(), "nothing was sent") {
				t.Fatalf("err = %v", err)
			}
			if ps.sent() != 0 {
				t.Fatal("nothing may be sent")
			}
		})
	}
}

func TestEnsurePossessionProvenNeedsRest(t *testing.T) {
	_, err := New(testSigner(t), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err == nil || !strings.Contains(err.Error(), "RestURL") {
		t.Fatalf("err = %v", err)
	}
}

func TestEnsurePossessionProvenUnreadableAccount(t *testing.T) {
	ps := newProveServer(t, `{"oops":1}`, proofFeatureOn)
	_, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err == nil || ps.sent() != 0 {
		t.Fatalf("err %v, sent %d", err, ps.sent())
	}
}

// redirectTransport sends every request to target, whatever host it names,
// so a preset URL can be answered by a local test server.
type redirectTransport struct{ target string }

func (rt redirectTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	u := *r.URL
	t, _ := url.Parse(rt.target)
	u.Scheme, u.Host = t.Scheme, t.Host
	r2 := r.Clone(r.Context())
	r2.URL = &u
	r2.Host = t.Host
	return http.DefaultTransport.RoundTrip(r2)
}

func withNodeChainID(t *testing.T, network string) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"default_node_info":{"network":"` + network + `"}}`))
	}))
	t.Cleanup(srv.Close)
	old := possessionHTTP
	possessionHTTP = &http.Client{Transport: redirectTransport{target: srv.URL}}
	t.Cleanup(func() { possessionHTTP = old })
}

func TestFetchChainIDPresetMustMatch(t *testing.T) {
	cases := []struct {
		rest, reported string
		mismatch       bool
	}{
		{"https://api-testnet.qore.host", "qorechain-diana", false},
		{"https://api-testnet.qore.host/", "qorechain-vladi", true},
		{"https://api.qore.host", "qorechain-vladi", false},
		{"https://api.qore.host", "qorechain-diana", true},
		{"https://api.qore.host", "some-other-chain", true},
		// Not a public preset: whatever the node reports is used.
		{"https://my-node.example.com", "some-other-chain", false},
	}
	for _, tc := range cases {
		t.Run(tc.rest+"/"+tc.reported, func(t *testing.T) {
			withNodeChainID(t, tc.reported)
			got, err := fetchChainID(strings.TrimRight(tc.rest, "/"))
			var mm *query.ChainIDMismatchError
			if tc.mismatch {
				if !errors.As(err, &mm) || mm.Reported != tc.reported {
					t.Fatalf("want a *query.ChainIDMismatchError, got %q, %v", got, err)
				}
				return
			}
			if err != nil || got != tc.reported {
				t.Fatalf("got %q, %v", got, err)
			}
		})
	}
}

func TestEnsurePossessionProvenConfiguredChainIDNotChecked(t *testing.T) {
	// A configured chain id is used as is: node_info is never asked.
	ps := newProveServer(t, accountAnswer(mineKP.PublicKey, boolPtr(false)), proofFeatureOn)
	signer := proveSigner(t, ps.URL)
	signer.ChainID = "my-chain-1"
	if _, err := New(signer, Options{}).EnsurePQCPossessionProven(ProveOptions{}); err != nil {
		t.Fatal(err)
	}
	m := ps.sentProve(t)
	if !messages.VerifyProofOfPossession("my-chain-1", signer.Account.Address, mineKP.PublicKey, m.ProofOfPossession) {
		t.Fatal("the proof must name the configured chain")
	}
}

// Proven between the read and the broadcast: the chain refuses the proof as
// already proven, which is the outcome the helper was asked for.
func TestEnsurePossessionProvenRefusedAsAlreadyProven(t *testing.T) {
	ps := newProveServer(t, accountAnswer(mineKP.PublicKey, boolPtr(false)), proofFeatureOn)
	ps.answer = `{"tx_response":{"txhash":"PROVE1","code":231,"codespace":"pqc","raw_log":"PQC proof of possession does not verify: the key of qor1x is already proven"}}`
	res, err := New(proveSigner(t, ps.URL), Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err != nil || !res.AlreadyProven {
		t.Fatalf("res %+v, err %v", res, err)
	}
	if ps.sent() != 1 {
		t.Fatalf("broadcasts = %d", ps.sent())
	}
}
