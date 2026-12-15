package client

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/networks"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
)

func TestCreateClientTestnetDefault(t *testing.T) {
	c, err := CreateClient(Options{})
	if err != nil {
		t.Fatal(err)
	}
	if c.Network.Name != "testnet" {
		t.Errorf("network = %q, want testnet", c.Network.Name)
	}
	if c.Network.ChainID != "qorechain-diana" {
		t.Errorf("chain id = %q", c.Network.ChainID)
	}
	if c.REST == nil || c.Qor == nil || c.Fees == nil {
		t.Error("client surfaces should be populated")
	}
}

func TestCreateClientMainnetDefault(t *testing.T) {
	c, err := CreateClient(Options{Network: "mainnet"})
	if err != nil {
		t.Fatal(err)
	}
	if c.Network.Name != "mainnet" {
		t.Errorf("network = %q, want mainnet", c.Network.Name)
	}
	if c.Network.ChainID != "qorechain-vladi" {
		t.Errorf("chain id = %q, want qorechain-vladi", c.Network.ChainID)
	}
	if c.Network.Endpoints.REST != networks.Networks["mainnet"].Endpoints.REST {
		t.Errorf("rest = %q", c.Network.Endpoints.REST)
	}
}

func TestCreateClientLocalnet(t *testing.T) {
	c, err := CreateClient(Options{Network: "localnet"})
	if err != nil {
		t.Fatal(err)
	}
	if c.Network.Endpoints.REST != "http://localhost:1317" || c.Network.Endpoints.GRPC != "http://localhost:9090" {
		t.Errorf("localnet endpoints = %+v", *c.Network.Endpoints)
	}
	if got, err := c.GRPCEndpoint(); err != nil || got != "http://localhost:9090" {
		t.Errorf("grpc = %q, %v", got, err)
	}
}

func TestMissingEndpointsAreNotConfiguredNotLocalhost(t *testing.T) {
	c, err := CreateClient(Options{Network: "mainnet"})
	if err != nil {
		t.Fatal(err)
	}
	for name, get := range map[string]func() (string, error){
		"grpc": c.GRPCEndpoint, "evm ws": c.EVMWSEndpoint, "svm rpc": c.SVMRPCEndpoint,
	} {
		v, err := get()
		var nc *networks.EndpointNotConfiguredError
		if !errors.As(err, &nc) || v != "" {
			t.Errorf("%s: got %q, %v", name, v, err)
		}
	}
	if _, err := c.NewGRPCClient(); err == nil || !strings.Contains(err.Error(), "not configured for the mainnet preset") {
		t.Errorf("NewGRPCClient err = %v", err)
	}
	// An explicit override is used as before.
	c, err = CreateClient(Options{Network: "mainnet", Endpoints: EndpointOverrides{GRPC: "https://grpc.example:443", EVMWS: "wss://ws.example"}})
	if err != nil {
		t.Fatal(err)
	}
	if v, err := c.GRPCEndpoint(); err != nil || v != "https://grpc.example:443" {
		t.Errorf("grpc override = %q, %v", v, err)
	}
	if v, err := c.EVMWSEndpoint(); err != nil || v != "wss://ws.example" {
		t.Errorf("ws override = %q, %v", v, err)
	}
	// testnet has a public EVM WebSocket.
	c, _ = CreateClient(Options{Network: "testnet"})
	if v, err := c.EVMWSEndpoint(); err != nil || v != networks.Networks["testnet"].Endpoints.EVMWS {
		t.Errorf("testnet ws = %q, %v", v, err)
	}
}

func TestCreateClientMainnetWithEndpoints(t *testing.T) {
	c, err := CreateClient(Options{
		Network: "mainnet",
		Endpoints: EndpointOverrides{
			REST:   "https://rest.example",
			EVMRPC: "https://evm.example",
		},
		ChainID: "qorechain-1",
	})
	if err != nil {
		t.Fatal(err)
	}
	if c.Network.ChainID != "qorechain-1" {
		t.Errorf("chain id = %q", c.Network.ChainID)
	}
	if c.Network.Endpoints.REST != "https://rest.example" {
		t.Errorf("rest = %q", c.Network.Endpoints.REST)
	}
}

func TestCreateClientOverrideApplied(t *testing.T) {
	c, err := CreateClient(Options{
		Endpoints: EndpointOverrides{REST: "https://custom.rest"},
	})
	if err != nil {
		t.Fatal(err)
	}
	if c.Network.Endpoints.REST != "https://custom.rest" {
		t.Errorf("override not applied: %q", c.Network.Endpoints.REST)
	}
	// Non-overridden endpoint keeps its default.
	if c.Network.Endpoints.EVMRPC != networks.Networks["testnet"].Endpoints.EVMRPC {
		t.Errorf("default lost: %q", c.Network.Endpoints.EVMRPC)
	}
}

func TestUnknownNetwork(t *testing.T) {
	_, err := CreateClient(Options{Network: "nope"})
	if err == nil {
		t.Fatal("expected error for unknown network")
	}
}

func TestFeesEstimateMakesNoRequest(t *testing.T) {
	requests := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests++
		_, _ = w.Write([]byte(`{"suggested_fee":"500uqor","node_local":true}`))
	}))
	defer srv.Close()
	c, err := CreateClient(Options{
		Endpoints:  EndpointOverrides{REST: srv.URL, EVMRPC: srv.URL},
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatal(err)
	}
	raw, err := c.Fees.Estimate("fast")
	if err != nil {
		t.Fatal(err)
	}
	if requests != 0 {
		t.Errorf("Estimate made %d requests, want 0", requests)
	}
	var fee struct {
		Amount []struct {
			Denom  string `json:"denom"`
			Amount string `json:"amount"`
		} `json:"amount"`
		Gas string `json:"gas"`
	}
	if err := json.Unmarshal(raw, &fee); err != nil {
		t.Fatal(err)
	}
	if len(fee.Amount) != 1 || fee.Amount[0].Amount != "30000" || fee.Amount[0].Denom != "uqor" {
		t.Errorf("fee = %+v", fee)
	}
	if fee.Gas != "200000" {
		t.Errorf("gas = %q", fee.Gas)
	}
}

func TestFeesEstimateFallback(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "down", http.StatusServiceUnavailable)
	}))
	defer srv.Close()
	c, err := CreateClient(Options{
		Endpoints:  EndpointOverrides{REST: srv.URL, EVMRPC: srv.URL},
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatal(err)
	}
	raw, err := c.Fees.Estimate("")
	if err != nil {
		t.Fatal(err)
	}
	var fee struct {
		Amount []struct {
			Amount string `json:"amount"`
		} `json:"amount"`
		Gas string `json:"gas"`
	}
	if err := json.Unmarshal(raw, &fee); err != nil {
		t.Fatal(err)
	}
	// ceil(200000 * 0.15) = 30000
	if fee.Amount[0].Amount != "30000" {
		t.Errorf("fallback fee = %q, want 30000", fee.Amount[0].Amount)
	}
}

func TestComputeCeilFee(t *testing.T) {
	cases := []struct {
		gas, price, want string
	}{
		{"200000", "0.025", "5000"},
		{"100000", "0.0001", "10"},
		{"1", "0.025", "1"},   // ceil(0.025) = 1
		{"3", "0.025", "1"},   // ceil(0.075) = 1
		{"1000", "1", "1000"}, // no fractional part
	}
	for _, c := range cases {
		got, err := computeCeilFee(c.gas, c.price)
		if err != nil {
			t.Fatal(err)
		}
		if got != c.want {
			t.Errorf("computeCeilFee(%s,%s) = %s, want %s", c.gas, c.price, got, c.want)
		}
	}
}

func chainIDNode(t *testing.T, network string) string {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/cosmos/base/tendermint/v1beta1/node_info" {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(`{"default_node_info":{"network":"` + network + `"}}`))
	}))
	t.Cleanup(srv.Close)
	return srv.URL
}

func TestClientCheckChainIDMatch(t *testing.T) {
	c, err := CreateClient(Options{Network: "testnet", Endpoints: EndpointOverrides{REST: chainIDNode(t, "qorechain-diana")}})
	if err != nil {
		t.Fatal(err)
	}
	if err := c.CheckChainID(context.Background()); err != nil {
		t.Fatal(err)
	}
}

func TestClientCheckChainIDMismatch(t *testing.T) {
	c, err := CreateClient(Options{Network: "mainnet", Endpoints: EndpointOverrides{REST: chainIDNode(t, "qorechain-diana")}})
	if err != nil {
		t.Fatal(err)
	}
	err = c.CheckChainID(context.Background())
	var mm *query.ChainIDMismatchError
	if !errors.As(err, &mm) || mm.Expected != "qorechain-vladi" || mm.Reported != "qorechain-diana" {
		t.Fatalf("want a mismatch vladi/diana, got %v", err)
	}
}

func TestClientCheckChainIDUsesOverride(t *testing.T) {
	c, err := CreateClient(Options{Network: "localnet", ChainID: "my-chain-1", Endpoints: EndpointOverrides{REST: chainIDNode(t, "my-chain-1")}})
	if err != nil {
		t.Fatal(err)
	}
	if err := c.CheckChainID(context.Background()); err != nil {
		t.Fatal(err)
	}
}
