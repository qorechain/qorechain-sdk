package pqcdx

import (
	"context"
	"errors"
	"fmt"
	"strings"

	sdk "github.com/cosmos/cosmos-sdk/types"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/networks"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/tx"
)

// MsgProvePQCKeyPossessionTypeURL is the type URL of the message that proves
// possession of an account's already registered PQC key.
const MsgProvePQCKeyPossessionTypeURL = "/qorechain.pqc.v1.MsgProvePQCKeyPossession"

// ProveOptions tune EnsurePQCPossessionProven.
type ProveOptions struct {
	// ChainID names the chain in the proof. Empty uses Signer.ChainID, and
	// when that is empty too, the chain id the node at Signer.RestURL reports.
	// When Signer.RestURL is a public preset endpoint (mainnet or testnet),
	// that answer must be the preset's chain id, else nothing is sent and the
	// error is a *query.ChainIDMismatchError.
	ChainID string
	// IncludePQCPublicKey embeds the Dilithium public key in the hybrid
	// signature extension (see MigrateToHybridOptions).
	IncludePQCPublicKey bool
}

// ProveResult reports the outcome of EnsurePQCPossessionProven.
type ProveResult struct {
	// AlreadyProven is true when the registered key was already marked
	// possession_proven and no transaction was sent.
	AlreadyProven bool
	// TxHash is the hash of the MsgProvePQCKeyPossession transaction. Empty
	// when AlreadyProven is true.
	TxHash string
	// Result is the confirmed transaction result, when one was sent.
	Result *tx.TxResult
}

// EnsurePQCPossessionProven makes sure the account's registered PQC key is
// marked possession_proven on chain. Keys registered before proofs were
// required carry possession_proven=false; a later governance cutoff may
// restrict such keys to proving, rotating or migrating only.
//
// It reads the account over REST (Signer.RestURL, required), uncached:
//   - no registered key: an error pointing to EnsurePQCRegistered, nothing sent;
//   - possession_proven true: AlreadyProven, nothing sent;
//   - otherwise the registered key must be Signer.PQCKeypair's (a
//     *PQCKeyMismatchError if not, nothing sent), and the network must have
//     the "pqc-possession-proof" protocol feature switch on (an error if it
//     is off, not listed, or cannot be read, nothing sent). Then it signs the
//     proof with BuildProvePQCKeyPossessionMsg and sends
//     MsgProvePQCKeyPossession as an ordinary hybrid transaction from the
//     account (Signer.Sequence, Signer.Fee). A refusal is a *tx.QoreTxError,
//     except the chain's "already proven" refusal (the key was proven
//     meanwhile), which returns AlreadyProven.
func (c *Client) EnsurePQCPossessionProven(opts ProveOptions) (ProveResult, error) {
	rest := strings.TrimRight(strings.TrimSpace(c.signer.RestURL), "/")
	if rest == "" {
		return ProveResult{}, errors.New("pqcdx: Signer.RestURL is required to read the account's key and send the proof")
	}
	addr := c.signer.Account.Address
	// The status cache keeps possession_proven from an earlier read: ask again.
	forgetStatus(rest, addr)
	s, err := FetchPQCStatus(rest, addr)
	forgetStatus(rest, addr)
	if err != nil {
		return ProveResult{}, err
	}
	if !s.Registered {
		return ProveResult{}, fmt.Errorf("pqcdx: %s has no registered PQC key, so there is nothing to prove; "+
			"register it with EnsurePQCRegistered (the registration carries its own proof). Nothing was sent", addr)
	}
	if s.PossessionProven != nil && *s.PossessionProven {
		return ProveResult{AlreadyProven: true}, nil
	}
	match, known := IsRegisteredPQCKey(s, c.signer.PQCKeypair.PublicKey)
	if !known {
		return ProveResult{}, fmt.Errorf("pqcdx: the answer for %s carries no readable registered key, so it cannot be "+
			"checked against this keypair. Nothing was sent", addr)
	}
	if !match {
		return ProveResult{}, &PQCKeyMismatchError{
			Address:             addr,
			RegisteredPublicKey: PQCStatusPublicKey(s),
			PublicKey:           c.signer.PQCKeypair.PublicKey,
		}
	}
	st, err := query.FetchProtocolFeatureStatus(context.Background(), possessionHTTP, rest, query.FeaturePossessionProof)
	switch st {
	case query.FeatureStatusEnabled:
	case query.FeatureStatusDisabled, query.FeatureStatusNotServed:
		return ProveResult{}, fmt.Errorf("pqcdx: the network at %s does not take MsgProvePQCKeyPossession yet "+
			"(protocol feature %q is %s); nothing was sent", rest, query.FeaturePossessionProof, st)
	default:
		return ProveResult{}, fmt.Errorf("pqcdx: the network at %s could not be asked whether it takes "+
			"MsgProvePQCKeyPossession (%v); nothing was sent", rest, err)
	}
	chainID := opts.ChainID
	if chainID == "" {
		chainID = c.signer.ChainID
	}
	if chainID == "" {
		if chainID, err = fetchChainID(rest); err != nil {
			return ProveResult{}, err
		}
	}
	msg, err := messages.BuildProvePQCKeyPossessionMsg(addr, c.signer.PQCKeypair, chainID)
	if err != nil {
		return ProveResult{}, fmt.Errorf("pqcdx: %w", err)
	}
	out, err := tx.BroadcastHybridAndWait(tx.BroadcastHybridParams{
		Build: tx.BuildHybridMessagesParams{
			Account:             c.signer.Account,
			PQCKeypair:          c.signer.PQCKeypair,
			Messages:            []sdk.Msg{msg},
			Fee:                 c.signer.Fee,
			ChainID:             chainID,
			AccountNumber:       c.signer.AccountNumber,
			Sequence:            c.signer.Sequence,
			IncludePQCPublicKey: opts.IncludePQCPublicKey,
			SignBytesVersion:    c.signer.SignBytesVersion,
		},
		RestURL:       rest,
		Mode:          c.signer.Mode,
		Wait:          c.signer.Wait,
		Resolver:      c.signer.SignBytesResolver,
		GasPrice:      c.signer.GasPrice,
		GasMultiplier: c.signer.GasMultiplier,
	})
	forgetStatus(rest, addr)
	if err != nil {
		// Proven between the read and the broadcast (another client, a
		// retry): the chain refuses the proof as already proven.
		if tx.IsPQCPossessionAlreadyProven(err) {
			return ProveResult{AlreadyProven: true}, nil
		}
		return ProveResult{}, err
	}
	res := ProveResult{Result: out.Result}
	if out.Result != nil {
		res.TxHash = out.Result.TxHash
	}
	return res, nil
}

// fetchChainID reads the chain id the node reports
// (/cosmos/base/tendermint/v1beta1/node_info). When rest is a public preset
// REST endpoint (networks.PublicPresetForREST), the answer must be that
// preset's chain id, else a *query.ChainIDMismatchError.
func fetchChainID(rest string) (string, error) {
	reported, err := query.FetchChainID(context.Background(), possessionHTTP, rest)
	if err != nil {
		return "", fmt.Errorf("pqcdx: reading the chain id from %s: %w", rest, err)
	}
	if preset, ok := networks.PublicPresetForREST(rest); ok && reported != preset.ChainID {
		return "", &query.ChainIDMismatchError{Expected: preset.ChainID, Reported: reported}
	}
	return reported, nil
}
