package query

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/url"

	"cosmossdk.io/math"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

// SVM authorisation window reads (chain v3.2.9). See messages.NewOpenSVMWindow
// for the write side and messages.SVMWindowKeyProofSignBytes for the key
// proof.

// SVMWindowStatus is the decoded answer of
// GET {rest}/qorechain/pqc/v1/svm_window/{address} (or svm_window_by_key/{key}).
//
// The route answers Found=false when there is no window. Numbers arrive as
// JSON strings; value fields are uqor amounts kept as math.Int and decode to
// zero when absent.
type SVMWindowStatus struct {
	Found     bool
	Address   string
	SVMPubkey string
	Live      bool
	// OpenedHeight and ExpiryHeight bound the window's lifetime.
	OpenedHeight uint64
	ExpiryHeight uint64
	MaxTxs       uint64
	UsedTxs      uint64
	MaxValue     math.Int
	UsedValue    math.Int
	// RemainingBlocks, RemainingTxs and RemainingValue say which bound is
	// closest to running out.
	RemainingBlocks uint64
	RemainingTxs    uint64
	RemainingValue  math.Int
	// AllowedPrograms are the base58 program ids the window is narrowed to;
	// empty admits any program.
	AllowedPrograms  []string
	KeyProven        bool
	KeyProofRequired bool
	// KeyUsable reports whether the bound key can sign through the window
	// right now.
	KeyUsable bool
	// KeyProofNonce is the next proof nonce for the bound key.
	KeyProofNonce uint64
	// The EVM bridge budget (chain v3.2.10; zero when the window has none).
	BridgeMaxTxs    uint64
	BridgeUsedTxs   uint64
	BridgeMaxValue  math.Int
	BridgeUsedValue math.Int
	// BridgeRemainingTxs and BridgeRemainingValue are what the bridge budget
	// still admits, floored at zero.
	BridgeRemainingTxs   uint64
	BridgeRemainingValue math.Int
}

// SVMWindowPath is the REST route for one account's SVM window.
func SVMWindowPath(address string) string {
	return "/qorechain/pqc/v1/svm_window/" + url.PathEscape(address)
}

// SVMWindowByKeyPath is the REST route for the SVM window bound to a Solana
// key (base58).
func SVMWindowByKeyPath(svmPubkeyBase58 string) string {
	return "/qorechain/pqc/v1/svm_window_by_key/" + url.PathEscape(svmPubkeyBase58)
}

// SVMWindowKeyProofPath is the REST route for a Solana key's next proof nonce.
func SVMWindowKeyProofPath(svmPubkeyBase58 string) string {
	return "/qorechain/pqc/v1/svm_window_key_proof/" + url.PathEscape(svmPubkeyBase58)
}

// GetSVMWindowStatus returns the decoded SVM window of an account. A missing
// window is not an error: it answers Found=false.
func (c *RestClient) GetSVMWindowStatus(address string) (*SVMWindowStatus, error) {
	raw, err := c.Get(SVMWindowPath(address), nil)
	if err != nil {
		return nil, err
	}
	return ParseSVMWindowStatus(raw)
}

// GetSVMWindowStatusByKey returns the decoded SVM window bound to a Solana key
// (32 raw bytes).
func (c *RestClient) GetSVMWindowStatusByKey(svmPubkey []byte) (*SVMWindowStatus, error) {
	key, err := messages.SVMPubkeyBase58(svmPubkey)
	if err != nil {
		return nil, err
	}
	raw, err := c.Get(SVMWindowByKeyPath(key), nil)
	if err != nil {
		return nil, err
	}
	return ParseSVMWindowStatus(raw)
}

// ParseSVMWindowStatus decodes an svm_window (or svm_window_by_key) REST body.
// Numbers may be JSON strings (as the chain sends them) or bare numbers.
func ParseSVMWindowStatus(raw []byte) (*SVMWindowStatus, error) {
	const route = "svm_window"
	f, err := decodeFields(raw, route)
	if err != nil {
		return nil, err
	}
	r := &fieldReader{f: f, route: route}
	out := &SVMWindowStatus{
		Found:            r.boolean("found"),
		Address:          r.str("address"),
		SVMPubkey:        r.str("svm_pubkey"),
		Live:             r.boolean("live"),
		OpenedHeight:     r.u64("opened_height"),
		ExpiryHeight:     r.u64("expiry_height"),
		MaxTxs:           r.u64("max_txs"),
		UsedTxs:          r.u64("used_txs"),
		MaxValue:         r.amount("max_value"),
		UsedValue:        r.amount("used_value"),
		RemainingBlocks:  r.u64("remaining_blocks"),
		RemainingTxs:     r.u64("remaining_txs"),
		RemainingValue:   r.amount("remaining_value"),
		KeyProven:        r.boolean("key_proven"),
		KeyProofRequired: r.boolean("key_proof_required"),
		KeyUsable:        r.boolean("key_usable"),
		KeyProofNonce:    r.u64("key_proof_nonce"),
		BridgeMaxTxs:     r.u64("bridge_max_txs"),
		BridgeUsedTxs:    r.u64("bridge_used_txs"),
		BridgeMaxValue:   r.amount("bridge_max_value"),
		BridgeUsedValue:  r.amount("bridge_used_value"),
	}
	if r.err != nil {
		return nil, r.err
	}
	if out.BridgeMaxTxs > out.BridgeUsedTxs {
		out.BridgeRemainingTxs = out.BridgeMaxTxs - out.BridgeUsedTxs
	}
	out.BridgeRemainingValue = math.ZeroInt()
	if out.BridgeMaxValue.GT(out.BridgeUsedValue) {
		out.BridgeRemainingValue = out.BridgeMaxValue.Sub(out.BridgeUsedValue)
	}
	if progs, ok := f["allowed_programs"]; ok && string(progs) != "null" {
		if err := json.Unmarshal(progs, &out.AllowedPrograms); err != nil {
			return nil, fmt.Errorf("%s: field allowed_programs: %w", route, err)
		}
	}
	return out, nil
}

// SVMWindowKeyProofInfo is the node's answer to the key-proof nonce query.
type SVMWindowKeyProofInfo struct {
	SVMPubkey string
	// Nonce is the next nonce N the proof must sign.
	Nonce            uint64
	KeyProofRequired bool
	// SignBytes is the node's copy of the sign bytes (only with a sender); a
	// cross-check only, never signed.
	SignBytes string
	ChainID   string
}

// GetSVMWindowKeyProof reads a Solana key's next proof nonce
// (GET /qorechain/pqc/v1/svm_window_key_proof/{svm_pubkey}?sender=). sender
// may be empty.
func (c *RestClient) GetSVMWindowKeyProof(svmPubkey []byte, sender string) (*SVMWindowKeyProofInfo, error) {
	key, err := messages.SVMPubkeyBase58(svmPubkey)
	if err != nil {
		return nil, err
	}
	var q map[string]string
	if sender != "" {
		q = map[string]string{"sender": sender}
	}
	raw, err := c.Get(SVMWindowKeyProofPath(key), q)
	if err != nil {
		return nil, err
	}
	info, err := ParseSVMWindowKeyProof(raw)
	if err != nil {
		return nil, err
	}
	if info.SVMPubkey == "" {
		info.SVMPubkey = key
	}
	return info, nil
}

// ParseSVMWindowKeyProof decodes an svm_window_key_proof REST body.
func ParseSVMWindowKeyProof(raw []byte) (*SVMWindowKeyProofInfo, error) {
	const route = "svm_window_key_proof"
	f, err := decodeFields(raw, route)
	if err != nil {
		return nil, err
	}
	r := &fieldReader{f: f, route: route}
	out := &SVMWindowKeyProofInfo{
		SVMPubkey:        r.str("svm_pubkey"),
		Nonce:            r.u64("nonce"),
		KeyProofRequired: r.boolean("key_proof_required"),
		SignBytes:        r.str("sign_bytes"),
		ChainID:          r.str("chain_id"),
	}
	if r.err != nil {
		return nil, r.err
	}
	return out, nil
}

// PreparedSVMWindowKeyProof is what PrepareSVMWindowKeyProof returns: the
// params to sign (messages.SignSVMWindowKeyProof) or the bytes to hand a
// wallet's signMessage.
type PreparedSVMWindowKeyProof struct {
	Params    messages.SVMWindowKeyProofParams
	SignBytes []byte
	Info      *SVMWindowKeyProofInfo
}

// PrepareSVMWindowKeyProof reads the key's nonce, builds the sign bytes
// locally and checks them against the node's copy (and the node's chain id
// against chainID). It never signs the node's bytes: it refuses when the node
// reports another chain id or, when it returns sign bytes, other ones.
func (c *RestClient) PrepareSVMWindowKeyProof(chainID, sender string, svmPubkey []byte) (*PreparedSVMWindowKeyProof, error) {
	info, err := c.GetSVMWindowKeyProof(svmPubkey, sender)
	if err != nil {
		return nil, err
	}
	if info.ChainID != "" && info.ChainID != chainID {
		return nil, fmt.Errorf("the node at %s is on %s, not %s", c.baseURL, info.ChainID, chainID)
	}
	params := messages.SVMWindowKeyProofParams{ChainID: chainID, Sender: sender, SVMPubkey: svmPubkey, Nonce: info.Nonce}
	signBytes, err := messages.SVMWindowKeyProofSignBytes(params)
	if err != nil {
		return nil, err
	}
	if info.SignBytes != "" && !bytes.Equal([]byte(info.SignBytes), signBytes) {
		return nil, fmt.Errorf("the node's key-proof sign bytes differ from the ones built locally; not signing")
	}
	return &PreparedSVMWindowKeyProof{Params: params, SignBytes: signBytes, Info: info}, nil
}

// SVMFlatFee is the SVM flat fee in uqor for a compute_budget_max:
// max(1, computeBudgetMax / 1000).
func SVMFlatFee(computeBudgetMax uint64) uint64 {
	fee := computeBudgetMax / 1000
	if fee < 1 {
		return 1
	}
	return fee
}

// GetSVMFlatFee reads /qorechain/svm/v1/params and returns the SVM flat fee in
// uqor, max(1, compute_budget_max / 1000). Size OnBehalfMaxValue with it.
func (c *RestClient) GetSVMFlatFee() (uint64, error) {
	params, err := c.GetSvmParams()
	if err != nil {
		return 0, err
	}
	return SVMFlatFee(params.ComputeBudgetMax), nil
}
