package messages

import (
	"bytes"
	"crypto/ed25519"
	"fmt"
	"strconv"
	"strings"

	"cosmossdk.io/math"
	"github.com/mr-tron/base58"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/address"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
)

// The SVM authorisation window (chain v3.2.9).
//
// The SVM counterpart of the EVM window: a Cosmos-lane message, signed with
// the account's hybrid (post-quantum) signature, lets ONE ed25519 (Solana) key
// sign Solana-format transactions for the account, bounded by blocks,
// transaction count and total native outflow, and optionally narrowed to
// listed programs.
//
// Opening a window needs a proof that the account holds the Solana key
// (svm_key_proof): the key's own ed25519 signature over
// SVMWindowKeyProofSignBytes. The bytes name a per-key nonce, so read it first
// (query.RestClient.GetSVMWindowKeyProof, or let
// query.RestClient.PrepareSVMWindowKeyProof do it). The SDK always builds the
// bytes itself and only compares them with the node's copy; it never signs
// bytes a node handed it.
//
// Show SVMWindowLimitsNotice wherever a window is opened: token amounts are not
// counted in max_value.

// SVMWindowKeyProofPrefix is the fixed prefix of the key-proof sign bytes.
const SVMWindowKeyProofPrefix = "qorechain-svm-window-key-v1"

// SPLTokenProgramID is the SPL Token program. Naming it in AllowedPrograms lets
// the window make lasting token grants.
const SPLTokenProgramID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"

// SPLToken2022ProgramID is the Token-2022 program.
const SPLToken2022ProgramID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"

// SVMDisabledChainIDs lists the networks whose SVM lane is off (mainnet), so
// SVM writes are refused locally there.
var SVMDisabledChainIDs = []string{"qorechain-vladi"}

// IsSVMLaneDisabled reports whether chainID is a network whose SVM lane is off.
func IsSVMLaneDisabled(chainID string) bool {
	for _, id := range SVMDisabledChainIDs {
		if id == chainID {
			return true
		}
	}
	return false
}

// AssertSVMWritesAllowed refuses SVM writes on a network whose SVM lane is off
// (mainnet).
func AssertSVMWritesAllowed(chainID string) error {
	if IsSVMLaneDisabled(chainID) {
		return fmt.Errorf("the SVM lane is not open on %s; SVM windows and Solana transactions are refused there", chainID)
	}
	return nil
}

// ParseSVMPubkey decodes a base58 (Bitcoin alphabet) Solana public key to its
// 32 raw bytes.
func ParseSVMPubkey(b58 string) ([]byte, error) {
	b, err := base58.Decode(strings.TrimSpace(b58))
	if err != nil {
		return nil, fmt.Errorf("svm pubkey %q is not base58: %w", b58, err)
	}
	if len(b) != 32 {
		return nil, fmt.Errorf("svm pubkey must be 32 bytes, got %d", len(b))
	}
	return b, nil
}

// SVMPubkeyBase58 is the base58 (Bitcoin alphabet) form Solana prints for a
// 32-byte public key.
func SVMPubkeyBase58(pub []byte) (string, error) {
	if len(pub) != 32 {
		return "", fmt.Errorf("svm pubkey must be 32 bytes, got %d", len(pub))
	}
	return base58.Encode(pub), nil
}

// resolveSVMPubkey takes a key given as raw bytes, as base58, or both (they
// must then agree) and returns the 32 raw bytes.
func resolveSVMPubkey(raw []byte, b58 string) ([]byte, error) {
	switch {
	case len(raw) == 0 && b58 == "":
		return nil, fmt.Errorf("svm pubkey is required")
	case b58 == "":
		if len(raw) != 32 {
			return nil, fmt.Errorf("svm pubkey must be 32 bytes, got %d", len(raw))
		}
		return raw, nil
	}
	dec, err := ParseSVMPubkey(b58)
	if err != nil {
		return nil, err
	}
	if len(raw) > 0 && !bytes.Equal(raw, dec) {
		return nil, fmt.Errorf("svm pubkey: the raw and base58 forms name different keys")
	}
	return dec, nil
}

// requireCanonicalSender checks a bech32 address in its canonical (lower-case)
// spelling.
func requireCanonicalSender(addr, what string) error {
	if addr == "" || addr != strings.ToLower(addr) || !address.IsValidBech32(addr, "") {
		return fmt.Errorf("%s must be a canonical (lower-case) bech32 address", what)
	}
	return nil
}

// SVMWindowKeyProofParams is what the key proof binds.
type SVMWindowKeyProofParams struct {
	// ChainID is the chain id exactly as in the transaction, e.g.
	// "qorechain-diana".
	ChainID string
	// Sender is the bech32 address (lower case) exactly as in
	// MsgOpenSVMWindow.sender.
	Sender string
	// SVMPubkey is the 32-byte Solana key the window binds. Give it here or as
	// SVMPubkeyBase58 (or both, when they agree).
	SVMPubkey []byte
	// SVMPubkeyBase58 is the same key in base58.
	SVMPubkeyBase58 string
	// Nonce is the key's window-proof nonce N (0 for its first window).
	Nonce uint64
}

// SVMWindowKeyProofSignBytes returns the exact UTF-8 bytes the Solana key
// signs: "qorechain-svm-window-key-v1|<chain id>|<sender>|<base58 pubkey>"
// and, for N > 0 only, "|<N>" in decimal.
func SVMWindowKeyProofSignBytes(p SVMWindowKeyProofParams) ([]byte, error) {
	if p.ChainID == "" {
		return nil, fmt.Errorf("chainId is required")
	}
	if err := requireCanonicalSender(p.Sender, "sender"); err != nil {
		return nil, err
	}
	pub, err := resolveSVMPubkey(p.SVMPubkey, p.SVMPubkeyBase58)
	if err != nil {
		return nil, err
	}
	parts := []string{SVMWindowKeyProofPrefix, p.ChainID, p.Sender, base58.Encode(pub)}
	if p.Nonce > 0 {
		parts = append(parts, strconv.FormatUint(p.Nonce, 10))
	}
	return []byte(strings.Join(parts, "|")), nil
}

// SignSVMWindowKeyProof signs the key proof with the Solana key's 32-byte
// ed25519 seed (pure Ed25519, RFC 8032). A wallet (Phantom and the like)
// produces the same thing with signMessage(SVMWindowKeyProofSignBytes(...));
// pass that result as SVMKeyProof instead.
//
// It refuses a seed that does not belong to the key in p.
func SignSVMWindowKeyProof(seed []byte, p SVMWindowKeyProofParams) ([]byte, error) {
	if len(seed) != ed25519.SeedSize {
		return nil, fmt.Errorf("ed25519 seed must be 32 bytes, got %d", len(seed))
	}
	priv := ed25519.NewKeyFromSeed(seed)
	want, err := resolveSVMPubkey(p.SVMPubkey, p.SVMPubkeyBase58)
	if err != nil {
		return nil, err
	}
	if !bytes.Equal(priv.Public().(ed25519.PublicKey), want) {
		return nil, fmt.Errorf("the ed25519 seed does not match svmPubkey")
	}
	msg, err := SVMWindowKeyProofSignBytes(p)
	if err != nil {
		return nil, err
	}
	return ed25519.Sign(priv, msg), nil
}

// VerifySVMWindowKeyProof checks a key proof locally before broadcasting.
func VerifySVMWindowKeyProof(proof []byte, p SVMWindowKeyProofParams) bool {
	if len(proof) != ed25519.SignatureSize {
		return false
	}
	pub, err := resolveSVMPubkey(p.SVMPubkey, p.SVMPubkeyBase58)
	if err != nil {
		return false
	}
	msg, err := SVMWindowKeyProofSignBytes(p)
	if err != nil {
		return false
	}
	return ed25519.Verify(ed25519.PublicKey(pub), msg, proof)
}

// OpenSVMWindowParams are the inputs to NewOpenSVMWindow.
type OpenSVMWindowParams struct {
	// Sender is the account (canonical lower-case bech32).
	Sender string
	// SVMPubkey is the 32-byte Solana key the window binds; or give
	// SVMPubkeyBase58 (or both, when they agree).
	SVMPubkey       []byte
	SVMPubkeyBase58 string
	// Blocks is how many blocks the window stays open (at least 1).
	Blocks uint64
	// MaxTxs is how many Solana transactions it admits (at least 1).
	MaxTxs uint64
	// MaxValue is the total native outflow, fees included, in uqor, as a
	// decimal integer string (empty means 0). Token amounts are NOT counted.
	MaxValue string
	// AllowedPrograms are base58 program ids (32 bytes each); empty admits any
	// program (see SVMWindowLimitsNotice).
	AllowedPrograms []string
	// SVMKeyProof is the 64-byte ed25519 key proof (required from v3.2.9).
	SVMKeyProof []byte
	// OnBehalfMaxTxs is how many executions sent in the account's name under an
	// authz grant the window admits (0 = none).
	OnBehalfMaxTxs uint64
	// OnBehalfMaxValue is their total outflow in uqor, as a decimal integer
	// string. Empty leaves field 9 unset, so the message encodes exactly as a
	// window without an on-behalf budget.
	OnBehalfMaxValue string
	// SVMFlatFee is the SVM flat fee in uqor (max(1, compute_budget_max /
	// 1000), see query.RestClient.GetSVMFlatFee). When non-zero and
	// OnBehalfMaxTxs > 0, OnBehalfMaxValue must cover OnBehalfMaxTxs x the fee.
	SVMFlatFee uint64
	// BridgeMaxTxs is how many calls into the SVM through the EVM bridge
	// precompile 0x0901 for this account (its own EVM-lane key, or code it
	// delegated to with EIP-7702) the window admits (chain v3.2.10). 0 (the
	// default) admits none. A separate budget from MaxTxs and the on-behalf
	// budget. Refused by a network below v3.2.10, even as 0 with
	// BridgeMaxValue set.
	BridgeMaxTxs uint64
	// BridgeMaxValue is the total outflow in uqor those bridge calls may
	// cause, the SVM flat fee each one pays included (checked when SVMFlatFee
	// is non-zero), as a decimal integer string. Empty leaves field 11 unset,
	// so the message encodes exactly as a window without a bridge budget.
	// Token changes need AllowedPrograms to name the token program.
	BridgeMaxValue string
	// ChainID, when given, is refused locally on networks whose SVM lane is off.
	ChainID string
}

func nonNegInt(name, v string) (math.Int, error) {
	if v == "" {
		return math.ZeroInt(), nil
	}
	n, ok := math.NewIntFromString(strings.TrimSpace(v))
	if !ok {
		return math.Int{}, fmt.Errorf("%s %q is not an integer", name, v)
	}
	if n.IsNegative() {
		return math.Int{}, fmt.Errorf("%s must not be negative", name)
	}
	return n, nil
}

// NewOpenSVMWindow builds MsgOpenSVMWindow, checking first the bounds the chain
// enforces.
func NewOpenSVMWindow(p OpenSVMWindowParams) (*pqcv1.MsgOpenSVMWindow, error) {
	if p.ChainID != "" {
		if err := AssertSVMWritesAllowed(p.ChainID); err != nil {
			return nil, err
		}
	}
	if err := requireCanonicalSender(p.Sender, "sender"); err != nil {
		return nil, err
	}
	pub, err := resolveSVMPubkey(p.SVMPubkey, p.SVMPubkeyBase58)
	if err != nil {
		return nil, err
	}
	maxValue, err := nonNegInt("maxValue", p.MaxValue)
	if err != nil {
		return nil, err
	}
	if p.Blocks == 0 {
		return nil, fmt.Errorf("blocks must be at least 1")
	}
	if p.MaxTxs == 0 {
		return nil, fmt.Errorf("maxTxs must be at least 1")
	}
	if len(p.SVMKeyProof) != ed25519.SignatureSize {
		return nil, fmt.Errorf("svmKeyProof must be the 64-byte ed25519 signature (see SignSVMWindowKeyProof)")
	}
	programs := make([]string, 0, len(p.AllowedPrograms))
	for _, id := range p.AllowedPrograms {
		b, derr := base58.Decode(id)
		if derr != nil || len(b) != 32 {
			return nil, fmt.Errorf("allowedPrograms: %s is not a 32-byte base58 id", id)
		}
		programs = append(programs, id)
	}
	var onBehalfValue *math.Int
	if p.OnBehalfMaxValue != "" {
		v, verr := nonNegInt("onBehalfMaxValue", p.OnBehalfMaxValue)
		if verr != nil {
			return nil, verr
		}
		onBehalfValue = &v
	}
	if p.OnBehalfMaxTxs > 0 && p.SVMFlatFee > 0 {
		minValue := math.NewIntFromUint64(p.OnBehalfMaxTxs).Mul(math.NewIntFromUint64(p.SVMFlatFee))
		have := math.ZeroInt()
		if onBehalfValue != nil {
			have = *onBehalfValue
		}
		if have.LT(minValue) {
			return nil, fmt.Errorf("onBehalfMaxValue must be at least onBehalfMaxTxs x the SVM flat fee (%s uqor), plus what the grantee is meant to move", minValue.String())
		}
	}
	var bridgeValue *math.Int
	if p.BridgeMaxValue != "" {
		v, verr := nonNegInt("bridgeMaxValue", p.BridgeMaxValue)
		if verr != nil {
			return nil, verr
		}
		bridgeValue = &v
	}
	if p.BridgeMaxTxs > 0 && p.SVMFlatFee > 0 {
		minValue := math.NewIntFromUint64(p.BridgeMaxTxs).Mul(math.NewIntFromUint64(p.SVMFlatFee))
		have := math.ZeroInt()
		if bridgeValue != nil {
			have = *bridgeValue
		}
		if have.LT(minValue) {
			return nil, fmt.Errorf("bridgeMaxValue must be at least bridgeMaxTxs x the SVM flat fee (%s uqor), plus what the bridge calls are meant to move", minValue.String())
		}
	}
	msg := Pqc.OpenSVMWindow(p.Sender, pub, p.Blocks, p.MaxTxs, maxValue, programs, p.SVMKeyProof)
	msg.OnBehalfMaxTxs = p.OnBehalfMaxTxs
	// Nullable on chain: nil keeps the encoding of a window without an
	// on-behalf budget.
	msg.OnBehalfMaxValue = onBehalfValue
	// Chain v3.2.10. Zero / nil encode as nothing, so a window without a
	// bridge budget is the same message an older network accepts.
	msg.BridgeMaxTxs = p.BridgeMaxTxs
	msg.BridgeMaxValue = bridgeValue
	return msg, nil
}

// NewCloseSVMWindow builds MsgCloseSVMWindow; the revocation takes effect at
// once.
func NewCloseSVMWindow(sender string) (*pqcv1.MsgCloseSVMWindow, error) {
	if err := requireCanonicalSender(sender, "sender"); err != nil {
		return nil, err
	}
	return Pqc.CloseSVMWindow(sender), nil
}

// SVMWindowLimitsNotice returns the user-facing limits to show when opening a
// window with the given allowed programs (from the chain's SDK note).
func SVMWindowLimitsNotice(allowedPrograms []string) []string {
	for _, id := range allowedPrograms {
		if id == SPLTokenProgramID || id == SPLToken2022ProgramID {
			return []string{
				"Grants made under an explicit token scope outlive the window. Delegates and authority changes made through the window stay in place after it closes, expires, or the post-quantum key is rotated. Revoke them with the account's own signature.",
			}
		}
	}
	if len(allowedPrograms) > 0 {
		return []string{}
	}
	return []string{
		"Token amounts are not counted in the window's value limit, which counts native QOR only. With the default scope the authorised Solana key can transfer and burn this account's SPL tokens, and mint with a mint authority the account holds, for the transaction fee alone.",
		"The default scope refuses lasting grants: approving a delegate, changing a token account's owner or close authority, or changing a mint or freeze authority. These need the account's own post-quantum signature, or a window whose allowed programs name the token program.",
	}
}
