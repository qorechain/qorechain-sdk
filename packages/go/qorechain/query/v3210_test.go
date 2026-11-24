package query

import (
	"bytes"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

const v3210Prog = "9C6hybhQ6Aycep9jaUnP6uL9ZYvDjUp1aSkFWPUFJtpj"

func TestGetBridgeSVMProgram(t *testing.T) {
	var uri string
	srv := v329Server(t, 200, `{"found":true,"builtin":false,"upgrade_authority":"8NfyW2mBxZ8UMmspqXgX2Fs6fYxkZ3a3t7z5DkJ2s4ab",
		"code_hash":"`+strings.Repeat("AB", 32)+`","deploy_slot":"12345","unpinned_allowed":false,
		"target":"svm:`+v3210Prog+`","abi":"solana"}`, &uri)
	info, err := NewRestClient(srv.URL+"/", srv.Client()).GetBridgeSVMProgram(v3210Prog)
	if err != nil {
		t.Fatal(err)
	}
	if uri != "/qorechain/crossvm/v1/bridge_svm_program/"+v3210Prog {
		t.Fatalf("uri = %s", uri)
	}
	if !info.Found || info.DeploySlot != 12345 || info.CodeHash != strings.Repeat("ab", 32) || info.ABI != "solana" {
		t.Fatalf("info = %+v", info)
	}
	target, pin, err := messages.BridgeSVMAllowlistEntry(*info, messages.BridgeSVMPinAuto)
	if err != nil || target != "svm:"+v3210Prog || pin == nil || pin.SVMDeploySlot != 12345 {
		t.Fatalf("entry %q %+v %v", target, pin, err)
	}
	// A bare-number slot reads too.
	p, err := ParseBridgeSVMProgram([]byte(`{"found":true,"deploy_slot":7}`))
	if err != nil || p.DeploySlot != 7 {
		t.Fatalf("p = %+v, %v", p, err)
	}
	if _, err := NewRestClient(srv.URL, srv.Client()).GetBridgeSVMProgram("1" + v3210Prog); err == nil {
		t.Fatal("non-canonical program queried")
	}
	bad := v329Server(t, 500, `boom`, nil)
	if _, err := NewRestClient(bad.URL, bad.Client()).GetBridgeSVMProgram(v3210Prog); err == nil {
		t.Fatal("HTTP 500 not reported")
	}
}

func TestSVMWindowBridgeBudget(t *testing.T) {
	w, err := ParseSVMWindowStatus([]byte(`{"found":true,"bridge_max_txs":"3","bridge_used_txs":"1","bridge_max_value":"5000","bridge_used_value":"1400"}`))
	if err != nil {
		t.Fatal(err)
	}
	if w.BridgeMaxTxs != 3 || w.BridgeUsedTxs != 1 || w.BridgeRemainingTxs != 2 || w.BridgeRemainingValue.Int64() != 3600 {
		t.Fatalf("w = %+v", w)
	}
	over, err := ParseSVMWindowStatus([]byte(`{"found":true,"bridge_max_txs":"1","bridge_used_txs":"2","bridge_max_value":"5","bridge_used_value":"9"}`))
	if err != nil || over.BridgeRemainingTxs != 0 || !over.BridgeRemainingValue.IsZero() {
		t.Fatalf("over = %+v, %v", over, err)
	}
	none, err := ParseSVMWindowStatus([]byte(`{"found":true}`))
	if err != nil || none.BridgeMaxTxs != 0 || !none.BridgeMaxValue.IsZero() || !none.BridgeRemainingValue.IsZero() {
		t.Fatalf("none = %+v, %v", none, err)
	}
}

// v3210Node serves protocol_features and applied_plan answers.
func v3210Node(t *testing.T, features string, featStatus int, planHeight string, urls *[]string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if urls != nil {
			*urls = append(*urls, r.URL.Path)
		}
		switch {
		case r.URL.Path == ProtocolFeaturesPath:
			w.WriteHeader(featStatus)
			_, _ = w.Write([]byte(features))
		case strings.HasPrefix(r.URL.Path, "/cosmos/upgrade/v1beta1/applied_plan/"):
			h := "0"
			if strings.HasSuffix(r.URL.Path, "/"+ChainUpgradeV3_2_10) {
				h = planHeight
			}
			_, _ = w.Write([]byte(`{"height":"` + h + `"}`))
		default:
			w.WriteHeader(404)
		}
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestIsCrossVMBridgeSVMEnabled(t *testing.T) {
	ClearUpgradeCache()
	t.Cleanup(ClearUpgradeCache)
	on := v3210Node(t, `{"features":[{"name":"crossvm-bridge-svm","enabled":true}]}`, 200, "0", nil)
	if ok, err := NewRestClient(on.URL, on.Client()).IsCrossVMBridgeSVMEnabled(); err != nil || !ok {
		t.Fatalf("switch on: %v %v", ok, err)
	}
	// The switch decides even when the plan is applied.
	off := v3210Node(t, `{"features":[{"name":"crossvm-bridge-svm","enabled":false}]}`, 200, "123", nil)
	if ok, err := NewRestClient(off.URL, off.Client()).IsCrossVMBridgeSVMEnabled(); err != nil || ok {
		t.Fatalf("switch off: %v %v", ok, err)
	}
	var urls []string
	fallback := v3210Node(t, `{"features":[]}`, 200, "123", &urls)
	if ok, err := NewRestClient(fallback.URL, fallback.Client()).IsCrossVMBridgeSVMEnabled(); err != nil || !ok {
		t.Fatalf("fallback: %v %v", ok, err)
	}
	if urls[len(urls)-1] != "/cosmos/upgrade/v1beta1/applied_plan/v3.2.10" {
		t.Fatalf("urls = %v", urls)
	}
	notYet := v3210Node(t, `{"features":[]}`, 200, "0", nil)
	if ok, err := NewRestClient(notYet.URL, notYet.Client()).IsCrossVMBridgeSVMEnabled(); err != nil || ok {
		t.Fatalf("not applied: %v %v", ok, err)
	}
	urls = nil
	down := v3210Node(t, `boom`, 500, "123", &urls)
	if _, err := NewRestClient(down.URL, down.Client()).IsCrossVMBridgeSVMEnabled(); err == nil {
		t.Fatal("a 500 was read as an answer")
	}
	for _, u := range urls {
		if strings.Contains(u, "applied_plan") {
			t.Fatal("fell back to applied_plan after a 500")
		}
	}
}

func TestCrossVMParamsSVMFieldsOverREST(t *testing.T) {
	ClearUpgradeCache()
	t.Cleanup(ClearUpgradeCache)
	target := "svm:" + v3210Prog
	hash := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{7}, 32))
	params := `{"max_message_size":"1024","max_queue_size":100,"queue_timeout_blocks":"100","enabled":true,
		"bridge_allowed_targets":["` + target + `"],
		"bridge_target_pins":[{"target":"` + target + `","code_id":"0","history_len":"0","svm_code_hash":"` + hash + `","svm_deploy_slot":"9"}],
		"bridge_svm_strict_cpi":["` + target + `"],"bridge_svm_strict_delisted":["svm:11111111111111111111111111111111"]}`
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case CrossVMParamsPath:
			_, _ = w.Write([]byte(params))
		case ProtocolFeaturesPath:
			_, _ = w.Write([]byte(`{"features":[{"name":"crossvm-bridge-svm","enabled":true}]}`))
		default:
			w.WriteHeader(404)
		}
	}))
	t.Cleanup(srv.Close)
	c := NewRestClient(srv.URL, srv.Client())
	delisted, err := c.GetCrossVMStrictDelisted()
	if err != nil || len(delisted) != 1 || delisted[0] != "svm:11111111111111111111111111111111" {
		t.Fatalf("delisted = %v, %v", delisted, err)
	}
	msg, err := messages.CrossVMUpdateParamsFromCurrent(c, "qor10d07y265gmmuvt4z0w9aw880jnsr700jx6rch9", messages.CrossVMParams{})
	if err != nil {
		t.Fatal(err)
	}
	if msg.BridgeTargetPins[0].SVMDeploySlot != 9 || !bytes.Equal(msg.BridgeTargetPins[0].SVMCodeHash, bytes.Repeat([]byte{7}, 32)) ||
		len(msg.BridgeSvmStrictCpi) != 1 || msg.BridgeSvmStrictCpi[0] != target {
		t.Fatalf("msg = %+v", msg)
	}
	_, err = messages.CrossVMUpdateParamsFromCurrent(c, "qor10d07y265gmmuvt4z0w9aw880jnsr700jx6rch9",
		messages.CrossVMParams{BridgeSvmStrictCpi: &[]string{}})
	if err == nil || !strings.Contains(err.Error(), "out of strict CPI mode") {
		t.Fatalf("silent strict drop: %v", err)
	}
}
