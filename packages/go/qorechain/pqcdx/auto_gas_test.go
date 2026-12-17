package pqcdx

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	sdktx "github.com/cosmos/cosmos-sdk/types/tx"
	"github.com/cosmos/gogoproto/proto"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/tx"
)

// gasServer is a fake REST endpoint that simulates every tx at 100000 gas,
// accepts broadcasts (kept) and reports every polled tx included.
type gasServer struct {
	*httptest.Server
	mu         sync.Mutex
	account    string
	simulates  int
	broadcasts []string
}

func newGasServer(t *testing.T, account string) *gasServer {
	t.Helper()
	ClearPQCStatusCache()
	gs := &gasServer{account: account}
	gs.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gs.mu.Lock()
		defer gs.mu.Unlock()
		switch {
		case strings.HasPrefix(r.URL.Path, "/qorechain/pqc/v1/account/"):
			_, _ = w.Write([]byte(gs.account))
		case r.URL.Path == query.ProtocolFeaturesPath:
			_, _ = w.Write([]byte(`{"features":[{"name":"pqc-possession-proof","enabled":true,"known":true},{"name":"pqc-possession-flag","enabled":true,"known":true},{"name":"pqc-sign-bytes-v2","enabled":true,"known":true}],"height":"9"}`))
		case r.URL.Path == "/cosmos/tx/v1beta1/simulate":
			gs.simulates++
			_, _ = w.Write([]byte(`{"gas_info":{"gas_wanted":"0","gas_used":"100000"}}`))
		case r.URL.Path == "/cosmos/tx/v1beta1/txs" && r.Method == http.MethodPost:
			b, _ := io.ReadAll(r.Body)
			gs.broadcasts = append(gs.broadcasts, string(b))
			_, _ = w.Write([]byte(`{"tx_response":{"txhash":"GAS1","code":0}}`))
		case strings.HasPrefix(r.URL.Path, "/cosmos/tx/v1beta1/txs/"):
			_, _ = w.Write([]byte(`{"tx_response":{"txhash":"GAS1","code":0,"height":"10"}}`))
		case strings.HasPrefix(r.URL.Path, "/cosmos/upgrade/v1beta1/applied_plan/"):
			_, _ = w.Write([]byte(`{"plan":null}`))
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(gs.Close)
	return gs
}

// sentFee decodes the fee of the one broadcast transaction.
func (gs *gasServer) sentFee(t *testing.T) (gasLimit uint64, amount string) {
	t.Helper()
	gs.mu.Lock()
	defer gs.mu.Unlock()
	if len(gs.broadcasts) != 1 {
		t.Fatalf("broadcasts = %d, want 1", len(gs.broadcasts))
	}
	var req struct {
		TxBytes []byte `json:"tx_bytes"`
	}
	if err := json.Unmarshal([]byte(gs.broadcasts[0]), &req); err != nil {
		t.Fatal(err)
	}
	var raw sdktx.TxRaw
	if err := proto.Unmarshal(req.TxBytes, &raw); err != nil {
		t.Fatal(err)
	}
	var ai sdktx.AuthInfo
	if err := proto.Unmarshal(raw.AuthInfoBytes, &ai); err != nil {
		t.Fatal(err)
	}
	return ai.Fee.GasLimit, ai.Fee.Amount.String()
}

// The registration takes the automatic fee the other Go builders take:
// simulate, then gas * DefaultGasMultiplier priced at GasPrice.
func TestEnsureRegisteredWithAutomaticGas(t *testing.T) {
	gs := newGasServer(t, `{"found":false,"account":null}`)
	signer := restSigner(t, gs.URL)
	signer.Fee = tx.Fee{Gas: tx.GasAuto}
	signer.GasPrice = "0.2uqor"
	res, err := New(signer, Options{}).EnsurePQCRegistered(RegisterOptions{SkipProofOfPossession: true})
	if err != nil {
		t.Fatalf("automatic gas refused: %v", err)
	}
	if res.TxHash != "GAS1" {
		t.Fatalf("%+v", res)
	}
	if gs.simulates != 1 {
		t.Fatalf("simulates = %d, want 1", gs.simulates)
	}
	gas, amount := gs.sentFee(t)
	if gas != 140000 || amount != "28000uqor" {
		t.Fatalf("fee = %d gas / %s, want 140000 / 28000uqor", gas, amount)
	}
}

// GasMultiplier replaces the default multiplier.
func TestEnsureRegisteredAutomaticGasMultiplier(t *testing.T) {
	gs := newGasServer(t, `{"found":false,"account":null}`)
	signer := restSigner(t, gs.URL)
	signer.Fee = tx.Fee{Gas: tx.GasAuto}
	signer.GasMultiplier = 1.25
	if _, err := New(signer, Options{}).EnsurePQCRegistered(RegisterOptions{SkipProofOfPossession: true}); err != nil {
		t.Fatal(err)
	}
	if gas, _ := gs.sentFee(t); gas != 125000 {
		t.Fatalf("gas = %d, want 125000", gas)
	}
}

// Automatic gas needs a REST URL to simulate.
func TestBuildRegisterAutomaticGasNeedsRest(t *testing.T) {
	signer := testSigner(t)
	signer.Fee = tx.Fee{Gas: tx.GasAuto}
	if _, err := New(signer, Options{}).BuildRegister(RegisterOptions{}); err == nil || !strings.Contains(err.Error(), "RestURL") {
		t.Fatalf("err = %v", err)
	}
}

// The possession proof takes the automatic fee too, priced at GasPrice.
func TestProvePossessionWithAutomaticGas(t *testing.T) {
	gs := newGasServer(t, accountAnswer(seededKeypair(2).PublicKey, boolPtr(false)))
	signer := proveSigner(t, gs.URL)
	signer.Fee = tx.Fee{Gas: tx.GasAuto}
	signer.GasPrice = "0.2uqor"
	signer.GasMultiplier = 1.5
	res, err := New(signer, Options{}).EnsurePQCPossessionProven(ProveOptions{})
	if err != nil {
		t.Fatalf("automatic gas refused: %v", err)
	}
	if res.TxHash != "GAS1" {
		t.Fatalf("%+v", res)
	}
	gas, amount := gs.sentFee(t)
	if gas != 150000 || amount != "30000uqor" {
		t.Fatalf("fee = %d gas / %s, want 150000 / 30000uqor", gas, amount)
	}
}
