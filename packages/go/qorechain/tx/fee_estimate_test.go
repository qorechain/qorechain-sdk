package tx

import (
	"encoding/json"
	"testing"
)

func TestFeeFromEstimateRefusesBadAmounts(t *testing.T) {
	for _, body := range []string{
		`{"suggested_fee_uqor":"-5000"}`,
		`{"suggested_fee_uqor":-5000}`,
		`{"suggested_fee_uqor":"abc"}`,
		`{"suggested_fee_uqor":"0x10"}`,
		`{"suggested_fee_uqor":"0100"}`,
		`{"suggested_fee_uqor":"+100"}`,
		`{"suggested_fee_uqor":" 100"}`,
		`{"suggested_fee_uqor":"100uqor"}`,
		`{"suggested_fee_uqor":"1.5"}`,
		`{"suggested_fee_uqor":1e3}`,
		`{"suggested_fee_uqor":true}`,
		`{"suggested_fee_uqor":{"a":1}}`,
		`{"suggested_fee_uqor":"00"}`,
	} {
		if fee, err := FeeFromEstimate(json.RawMessage(body), "200000"); err == nil {
			t.Errorf("%s: accepted as %+v", body, fee)
		}
	}
}

func TestFeeFromEstimateCapsTheAmount(t *testing.T) {
	// The cap is ceil(gas * FeeEstimateMaxGasPrice) = 200000 * 1.5 = 300000.
	if FeeEstimateMaxGasPrice != "1.5" {
		t.Fatalf("FeeEstimateMaxGasPrice = %q", FeeEstimateMaxGasPrice)
	}
	if _, err := FeeFromEstimate(json.RawMessage(`{"suggested_fee_uqor":"300000"}`), "200000"); err != nil {
		t.Errorf("amount at the cap refused: %v", err)
	}
	for _, amount := range []string{"300001", "99999999999999999999999999999"} {
		if _, err := FeeFromEstimate(json.RawMessage(`{"suggested_fee_uqor":"`+amount+`"}`), "200000"); err == nil {
			t.Errorf("amount %s above the cap accepted", amount)
		}
	}
}

func TestFeeFromEstimateRefusesBadGas(t *testing.T) {
	for _, gas := range []string{"", "0", "-1", "abc", "1.5", "60000000"} {
		if _, err := FeeFromEstimate(json.RawMessage(`{"suggested_fee_uqor":"1"}`), gas); err == nil {
			t.Errorf("gas %q accepted", gas)
		}
	}
}
