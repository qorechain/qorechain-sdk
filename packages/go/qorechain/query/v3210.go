package query

import (
	"fmt"
	"net/url"
	"strings"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

// REST reads added for chain v3.2.10: the EVM bridge to SVM programs. See
// messages.BridgeSVMAllowlistEntry and messages.NewCrossVMUpdateParamsWithOptions
// for the governance side.

// BridgeSVMProgramPath is the REST route that describes an SVM program for the
// EVM bridge allowlist.
func BridgeSVMProgramPath(program string) string {
	return "/qorechain/crossvm/v1/bridge_svm_program/" + url.PathEscape(program)
}

// GetBridgeSVMProgram reads what a governance proposal needs to list program
// (canonical base58) on the EVM bridge (chain v3.2.10). A node answers an error
// for a large program whose code hash no transaction has recorded yet; retry
// after one does.
func (c *RestClient) GetBridgeSVMProgram(program string) (*messages.BridgeSVMProgram, error) {
	if _, err := messages.BridgeSVMTarget(program); err != nil {
		return nil, err
	}
	raw, err := c.Get(BridgeSVMProgramPath(program), nil)
	if err != nil {
		return nil, fmt.Errorf("bridge SVM program query: %w", err)
	}
	return ParseBridgeSVMProgram(raw)
}

// ParseBridgeSVMProgram decodes a bridge_svm_program REST body. deploy_slot may
// be a JSON string (as the chain sends it) or a bare number; code_hash is
// returned lower-case.
func ParseBridgeSVMProgram(raw []byte) (*messages.BridgeSVMProgram, error) {
	const route = "bridge_svm_program"
	f, err := decodeFields(raw, route)
	if err != nil {
		return nil, err
	}
	r := &fieldReader{f: f, route: route}
	out := &messages.BridgeSVMProgram{
		Found:            r.boolean("found"),
		Builtin:          r.boolean("builtin"),
		UpgradeAuthority: r.str("upgrade_authority"),
		CodeHash:         strings.ToLower(r.str("code_hash")),
		DeploySlot:       r.u64("deploy_slot"),
		UnpinnedAllowed:  r.boolean("unpinned_allowed"),
		Target:           r.str("target"),
		ABI:              r.str("abi"),
	}
	if r.err != nil {
		return nil, r.err
	}
	return out, nil
}

// IsCrossVMBridgeSVMEnabled reports whether the network admits svm: bridge
// entries (chain v3.2.10). The protocol switch FeatureCrossVMBridgeSVM decides
// (a network may skip straight to a later release); only when the node does
// not list it does this fall back to the exact plan ChainUpgradeV3_2_10. An
// error means the network could not be asked: nothing is guessed.
func (c *RestClient) IsCrossVMBridgeSVMEnabled() (bool, error) {
	st, err := c.ProtocolFeatureStatus(FeatureCrossVMBridgeSVM)
	switch st {
	case FeatureStatusEnabled:
		return true, nil
	case FeatureStatusDisabled:
		return false, nil
	case FeatureStatusNotServed:
		return c.IsUpgradeApplied(ChainUpgradeV3_2_10)
	default:
		if err == nil {
			err = fmt.Errorf("protocol_features: no answer")
		}
		return false, fmt.Errorf("cannot tell whether %s is on at %s: %w", FeatureCrossVMBridgeSVM, c.baseURL, err)
	}
}

// GetCrossVMStrictDelisted returns the entries taken off the bridge allowlist
// while in strict CPI mode (bridge_svm_strict_delisted, chain v3.2.10), from
// GET /qorechain/crossvm/v1/params. Not part of MsgUpdateParams.
func (c *RestClient) GetCrossVMStrictDelisted() ([]string, error) {
	p, err := c.GetCrossVMParams()
	if err != nil {
		return nil, err
	}
	return append([]string{}, p.BridgeSvmStrictDelisted...), nil
}
