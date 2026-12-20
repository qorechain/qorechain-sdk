package query

import "testing"

func TestChainUpgradeV3_3_0(t *testing.T) {
	if ChainUpgradeV3_3_0 != "v3.3.0" {
		t.Fatalf("plan = %q", ChainUpgradeV3_3_0)
	}
}
