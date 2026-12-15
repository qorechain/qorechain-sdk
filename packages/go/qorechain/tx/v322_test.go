package tx

import (
	"fmt"
	"testing"
)

func TestDecodeTxErrorV322(t *testing.T) {
	log := "sender qor1abc has sent 600 transactions in the last 30 blocks, at the configured limit of 600 per minute"
	if e := DecodeTxError(3, "ai", log); e.Reason != RateLimitedReason {
		t.Fatalf("rate limit: %q", e.Reason)
	}
	if e := DecodeTxError(3, "", log); e.Reason != RateLimitedReason {
		t.Fatalf("rate limit without codespace: %q", e.Reason)
	}
	if e := DecodeTxError(3, "ai", "transaction rejected by AI engine"); e.Reason == RateLimitedReason {
		t.Fatal("other ai 3 rejection classified as rate limit")
	}
	if e := DecodeTxError(2, "ai", log); e.Reason == RateLimitedReason {
		t.Fatal("ai 2 (anomaly) classified as rate limit")
	}
	if e := DecodeTxError(60, "pqc", ""); e.Reason != "no post-quantum consent for this EIP-7702 delegation" {
		t.Fatalf("60: %q", e.Reason)
	}
}

func TestClassifyEVMDelegation(t *testing.T) {
	if got := ClassifyEVMDelegationError(fmt.Errorf("no post-quantum consent for this EIP-7702 delegation: authority 0xabc")); got != EVMDelegationNoConsent {
		t.Fatalf("text: %q", got)
	}
	if got := ClassifyEVMDelegationError(DecodeTxError(61, "pqc", "")); got != EVMDelegationInvalid {
		t.Fatalf("code: %q", got)
	}
	if got := ClassifyEVMDelegationFailure(26, "pqc", ""); got != "" {
		t.Fatalf("window code must not classify as delegation: %q", got)
	}
}

func TestDecodeTxErrorV323(t *testing.T) {
	for code, want := range map[uint32]string{
		230: "PQC public key gives no post-quantum protection",
		231: "PQC proof of possession missing or invalid - sign it with the key being registered (an SDK version that sends no proof must be upgraded); a key registered before proofs were required is proven with pqcdx EnsurePQCPossessionProven",
		232: "PQC key was used by this account before",
		234: "PQC key maintenance from a keyed account needs the hybrid signature",
	} {
		if got := DecodeTxError(code, "pqc", "").Reason; got != want {
			t.Errorf("%d: %q", code, got)
		}
	}
}

func TestDecodePQCKeyRequirement(t *testing.T) {
	for _, c := range []struct {
		code uint32
		log  string
		want string
	}{
		{8, "account has no PQC key and classical fallback is disabled", PQCKeyRequiredReason},
		{8, "", PQCKeyRequiredReason},
		{20, "account qor1abc has no registered PQC key, so its hybrid extension cannot be verified; register the key first (hybrid mode: required)", PQCKeyRequiredReason},
		{20, "account qor1abc must include a PQC hybrid signature extension (hybrid mode: required)", PQCKeyRequiredReason},
		{20, "account qor1abc has a registered PQC key and must include the hybrid signature extension (hybrid mode: required)", HybridSignatureRequiredReason},
	} {
		if got := DecodeTxError(c.code, "pqc", c.log).Reason; got != c.want {
			t.Errorf("%d %q: %q", c.code, c.log, got)
		}
	}
	if got := DecodeTxError(20, "pqc", "").Reason; got == PQCKeyRequiredReason || got == HybridSignatureRequiredReason {
		t.Fatalf("bare pqc 20 must not be guessed: %q", got)
	}
}
