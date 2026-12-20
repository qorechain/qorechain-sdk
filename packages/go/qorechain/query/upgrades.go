package query

import (
	"encoding/json"
	"fmt"
	"net/url"
	"sync"
	"time"
)

// ChainUpgradeV3_2_2 is the plan that brings EIP-7702 delegation consent, the
// measured EVM spending policy, the ecdsa_pubkey check on PQC registration and
// the new bridge, multilayer and RDK messages. Plan names are the same on every
// network.
const ChainUpgradeV3_2_2 = "v3.2.2"

// ChainUpgradeV3_2_3 is the plan that brings PQC registration integrity and
// proof_of_possession, hybrid-only key maintenance for keyed accounts, the EVM
// window scope (native_only, allowed_targets), the abstract-account v2 digest
// and MsgUpdateAuthority.
const ChainUpgradeV3_2_3 = "v3.2.3"

// ChainUpgradeV3_2_4 is the plan that brings staking tiers, the authenticator
// nonce and protocol-feature queries, possession_proven on PQC accounts, and
// the bridge validator's proof of possession.
const ChainUpgradeV3_2_4 = "v3.2.4"

// ChainUpgradeV3_2_5 is the plan that brings the KEM key registry
// (MsgRegisterKEMKey / MsgRemoveKEMKey), simulation that includes the
// post-quantum verification gas (so a hybrid transaction's gas can be set
// exactly; see tx.HybridGasWanted), the spending-rule bounds checked when a
// rule is saved, abstractaccount MsgUpdateConfig, and the crossvm and rdk
// MsgUpdateParams.
const ChainUpgradeV3_2_5 = "v3.2.5"

// ChainUpgradeV3_2_10 is the plan that opens the EVM bridge precompile to
// allowlisted SVM programs ("svm:" allowlist entries pinned to code hash and
// deploy slot, strict CPI mode, the SVM window's bridge budget). Read the
// protocol switch FeatureCrossVMBridgeSVM first; this plan name is only the
// fallback for a node that does not list it.
const ChainUpgradeV3_2_10 = "v3.2.10"

// ChainUpgradeV3_3_0 is the v3.3.0 plan. What it brings for clients:
//   - a new post-quantum key registration must carry its proof of possession
//     (MsgRegisterPQCKeyV2); keys registered earlier keep working;
//   - hybrid signing is mandatory: a keyless account may only send its key
//     registration;
//   - the EVM transaction gas cap is 16,777,216 (eth_estimateGas above it
//     answers "gas required exceeds allowance");
//   - the cross-VM callback method executeCrossVMCallWithCallback (selector
//     0xe152b7a0) on the bridge precompile 0x0901; targetVM with bit 0x80 on
//     executeCrossVMCall is refused;
//   - linked wallet keys sign the readable authorization text or EIP-712,
//     never a bare digest;
//   - the KEM key registry accepts post-quantum multisig accounts;
//   - a transaction carries at most one post-quantum hybrid signature
//     extension (one transaction per post-quantum signer, or a post-quantum
//     multisig account);
//   - tx_search and block_search refuse a query matching more than 100,000
//     transactions or blocks: query by height range.
//
// Some features ship in the binary closed and open on mainnet step by step
// through governance (the bridge precompile 0x0901 among them).
const ChainUpgradeV3_3_0 = "v3.3.0"

// Nodes do not report their binary version (node_info application_version is
// empty on purpose), so feature detection asks applied_plan by plan name, and
// asks EVERY plan name that brings the feature (mainnet and testnet did not
// always use the same plan for a feature). The human-readable version of a
// network is in its release manifest, https://download.qore.host/<net>/latest.json
// (the "version" field).
//
// A release adds message fields, and a node below it does not know them: the
// transaction decoder refuses a message carrying an unknown field, so setting
// a release's new OPTIONAL field before the upgrade gets the whole transaction
// refused. Set such fields only after the network has applied the release.
// Each release switches its features on at its plan height, which the upgrade
// module reports. From chain v3.2.4 the switches can also be read by name
// (RestClient.GetProtocolFeatures / IsProtocolFeatureEnabled).

// notAppliedTTL is how long a "not applied yet" answer is trusted. An applied
// plan stays applied and is cached for the life of the process.
const notAppliedTTL = time.Minute

var upgradeCache sync.Map // key: restURL|plan -> upgradeAnswer

type upgradeAnswer struct {
	height uint64
	at     time.Time
}

// AppliedPlanPath is the REST route of the applied_plan query.
func AppliedPlanPath(plan string) string {
	return "/cosmos/upgrade/v1beta1/applied_plan/" + url.PathEscape(plan)
}

// UpgradeAppliedHeight returns the height at which plan was applied, or 0 if it
// has not been. An error means the node could not be asked: never read it as
// "not applied", which sends the wrong wire format to the network.
func (c *RestClient) UpgradeAppliedHeight(plan string) (uint64, error) {
	key := c.baseURL + "|" + plan
	if v, ok := upgradeCache.Load(key); ok {
		a := v.(upgradeAnswer)
		if a.height > 0 || time.Since(a.at) < notAppliedTTL {
			return a.height, nil
		}
	}
	raw, err := c.Get(AppliedPlanPath(plan), nil)
	if err != nil {
		return 0, err
	}
	var body struct {
		Height json.RawMessage `json:"height"`
	}
	if err := json.Unmarshal(raw, &body); err != nil {
		return 0, fmt.Errorf("applied_plan: decoding response: %w", err)
	}
	// Mainnet answers {"height":"0"} for a plan it has not applied: parse the
	// number, never test the field for presence.
	h, err := windowUint(body.Height, "height")
	if err != nil {
		return 0, err
	}
	upgradeCache.Store(key, upgradeAnswer{height: h, at: time.Now()})
	return h, nil
}

// IsUpgradeApplied reports whether the network has applied plan.
func (c *RestClient) IsUpgradeApplied(plan string) (bool, error) {
	h, err := c.UpgradeAppliedHeight(plan)
	return h > 0, err
}

// RequireUpgradeApplied refuses to set what (a release's new fields) on a
// network that has not applied plan.
func (c *RestClient) RequireUpgradeApplied(plan, what string) error {
	ok, err := c.IsUpgradeApplied(plan)
	if err != nil {
		return err
	}
	if !ok {
		return fmt.Errorf("%s needs chain %s, which this network has not applied yet; a node below %s refuses the whole transaction when the field is set, so leave it unset until the upgrade", what, plan, plan)
	}
	return nil
}

// ClearUpgradeCache forgets cached answers (tests, network switches).
func ClearUpgradeCache() {
	upgradeCache.Range(func(k, _ any) bool { upgradeCache.Delete(k); return true })
}
