package tx

// Several hybrid signers in one transaction.
//
// From chain v3.3.0 a transaction carries at most one post-quantum hybrid
// signature extension, so signers that each sign with their own post-quantum
// key cannot share a transaction: the builders here refuse two or more
// distinct keys with a *PQCSingleHybridExtensionError before anything is
// signed. Send one transaction per post-quantum signer, or use a post-quantum
// multisig account for joint control. Signers that share one key (one
// extension) are still built.
//
// The rule the network applies:
//
//   - The transaction carries one PQCHybridSignature extension per DISTINCT
//     registered post-quantum key among its signers, in the order each key is
//     first seen among the signers. The signer order is the order of the
//     messages' signers with repeats removed (the order of the signer infos and
//     of TxRaw.Signatures).
//   - Signers that share a key share one extension.
//   - Every extension signs the SAME bytes: the hybrid sign-bytes the single
//     signer path signs (v1 or v2, whichever the network verifies), over the
//     body with every hybrid extension removed and the full auth info (every
//     signer info and the fee).
//   - With two or more extensions, no extension may carry a public key.
//   - A signer without a registered key takes no extension. The network refuses
//     such a signer when hybrid signatures are required, so the builders here
//     refuse it unless AllowKeylessSigners is set (only for a network in
//     optional mode).
//   - The classical SIGN_MODE_DIRECT signatures (one per signer, each with its
//     own account number) are over the FINAL body, the one WITH the extensions.
//
// With one distinct key the result is exactly BuildHybridTx's transaction.
//
// BuildMultiSignerHybridTx builds when every key is local. For distributed
// signing, MultiSignerHybridSignBytesFor gives the bytes to sign and the
// ordered distinct keys, AttachMultiSignerHybridSignatures checks the
// signatures and returns the final body, and every signer then signs it
// classically (MultiSignerAuthInfoBytes builds the auth info).
//
// Before signing, BuildMultiSignerHybridTx compares each signer's key with the
// key the network has registered for it whenever RestURL is set (opt out with
// SkipRegisteredKeyCheck). The distributed flow runs the same check with
// CheckMultiSignerRegisteredKeys.

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	codectypes "github.com/cosmos/cosmos-sdk/codec/types"
	"github.com/cosmos/cosmos-sdk/crypto/keys/secp256k1"
	sdktx "github.com/cosmos/cosmos-sdk/types/tx"
	signingtypes "github.com/cosmos/cosmos-sdk/types/tx/signing"
	"github.com/cosmos/gogoproto/proto"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/accounts"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"
)

// PQCHybridMultiSignerFeature is the network protocol feature that admits
// several hybrid signature extensions in one transaction.
const PQCHybridMultiSignerFeature = "pqc-hybrid-multi-signer"

// MultiSigner is one signer of BuildMultiSignerHybridTx.
type MultiSigner struct {
	// Account is the classical secp256k1 signer.
	Account accounts.Secp256k1Account
	// AccountNumber is the signer's on-chain account number.
	AccountNumber uint64
	// Sequence is the signer's current account sequence.
	Sequence uint64
	// PQCKeypair is the signer's registered ML-DSA-87 keypair, or nil for a
	// signer without a registered post-quantum key.
	PQCKeypair *pqc.Keypair
}

// BuildMultiSignerHybridTxParams are the inputs to BuildMultiSignerHybridTx.
type BuildMultiSignerHybridTxParams struct {
	// Signers in the transaction's signer order: the order of the messages'
	// signers with repeats removed. The first signer pays the fee.
	Signers []MultiSigner
	// Messages are the tx messages.
	Messages []Message
	// Fee is the fee to pay.
	Fee Fee
	// ChainID is the chain id.
	ChainID string
	// Memo is an optional tx memo.
	Memo string
	// TimeoutHeight is an optional tx timeout height (0 = none).
	TimeoutHeight uint64
	// SignBytesVersion is the hybrid sign-bytes form (see
	// BuildHybridTxParams.SignBytesVersion). Empty / signbytes.Auto with
	// RestURL set asks the network which form it verifies (Resolver), as the
	// TypeScript SDK does; without RestURL a chain whose form depends on an
	// upgrade (mainnet, testnet) returns signbytes.ErrUnresolvedVersion.
	SignBytesVersion signbytes.Version
	// Resolver decides an Auto SignBytesVersion against RestURL. Nil uses
	// signbytes.DefaultResolver.
	Resolver *signbytes.Resolver
	// AllowKeylessSigners admits signers without a post-quantum key. Only for a
	// network where hybrid signatures are optional: under the required mode the
	// network refuses such a transaction.
	AllowKeylessSigners bool
	// RestURL is the network's REST base URL. When set, each signer's key is
	// compared with the key registered for its address before signing
	// (CheckMultiSignerRegisteredKeys).
	RestURL string
	// SkipRegisteredKeyCheck turns off the registered key check RestURL enables.
	SkipRegisteredKeyCheck bool
}

// BuiltMultiSignerHybridTx is the result of BuildMultiSignerHybridTx.
type BuiltMultiSignerHybridTx struct {
	// TxRaw is the assembled transaction.
	TxRaw *sdktx.TxRaw
	// TxRawBytes is the encoded TxRaw, ready to broadcast.
	TxRawBytes []byte
	// BodyBytes is the final body (with the hybrid extensions).
	BodyBytes []byte
	// AuthInfoBytes is the auth info (every signer info and the fee).
	AuthInfoBytes []byte
	// PQCSignedMessage is the bytes every post-quantum signature covers.
	PQCSignedMessage []byte
	// PQCPublicKeys are the distinct post-quantum keys, in extension order.
	PQCPublicKeys [][]byte
	// PQCSignatures are the post-quantum signatures, in extension order.
	PQCSignatures [][]byte
	// SignerKeyIndex gives, for each signer, the index of its key in
	// PQCPublicKeys, or -1 for a keyless signer.
	SignerKeyIndex []int
	// SignBytesVersion is the sign-bytes form signed.
	SignBytesVersion signbytes.Version
}

// MultiSignerHybridSignBytesParams are the inputs to
// MultiSignerHybridSignBytesFor and AttachMultiSignerHybridSignatures.
type MultiSignerHybridSignBytesParams struct {
	// BodyBytes is the unsigned body. Any hybrid extension in it is ignored,
	// as the network ignores it when computing what was signed.
	BodyBytes []byte
	// AuthInfoBytes is the final auth info: every signer info and the fee.
	AuthInfoBytes []byte
	// ChainID is the chain id.
	ChainID string
	// SignBytesVersion is the sign-bytes form the network verifies;
	// signbytes.Auto is decided offline from ChainID, as in BuildHybridTx.
	SignBytesVersion signbytes.Version
	// SignerPQCPublicKeys holds each signer's registered post-quantum public
	// key, in signer order; nil for a signer without one.
	SignerPQCPublicKeys [][]byte
	// AllowKeylessSigners admits signers without a key (optional mode only).
	AllowKeylessSigners bool
}

// MultiSignerHybridSignBytes is what each key holder signs.
type MultiSignerHybridSignBytes struct {
	// SignBytes is what every key signs (pure ML-DSA-87, empty context).
	SignBytes []byte
	// Keys are the distinct keys, in the order their signatures are attached.
	Keys [][]byte
	// SignerKeyIndex gives, for each signer, the index of its key in Keys, or
	// -1 for a keyless signer.
	SignerKeyIndex []int
	// SignBytesVersion is the form used.
	SignBytesVersion signbytes.Version
}

// AttachMultiSignerHybridSignaturesParams are the inputs to
// AttachMultiSignerHybridSignatures.
type AttachMultiSignerHybridSignaturesParams struct {
	MultiSignerHybridSignBytesParams
	// Signatures holds one ML-DSA-87 signature per distinct key, in the order
	// of MultiSignerHybridSignBytes.Keys.
	Signatures [][]byte
}

// orderPQCKeys returns the distinct keys in first-seen order and each signer's
// key index (-1 keyless). It refuses a malformed or degenerate key, and a
// keyless signer unless allowed.
func orderPQCKeys(keys [][]byte, allowKeyless bool) ([][]byte, []int, error) {
	if len(keys) == 0 {
		return nil, nil, errors.New("a multi-signer hybrid transaction needs at least one signer")
	}
	var out [][]byte
	index := make([]int, 0, len(keys))
	for i, key := range keys {
		if len(key) == 0 {
			if !allowKeyless {
				return nil, nil, fmt.Errorf("signer %d has no post-quantum key: a network that requires hybrid signatures refuses the transaction (set AllowKeylessSigners only for a network in optional mode)", i)
			}
			index = append(index, -1)
			continue
		}
		if len(key) != pqc.MLDSA87PublicKeyLength {
			return nil, nil, fmt.Errorf("signer %d's post-quantum key must be %d bytes, got %d", i, pqc.MLDSA87PublicKeyLength, len(key))
		}
		if pqc.IsDegeneratePQCPublicKey(key) {
			return nil, nil, fmt.Errorf("signer %d's post-quantum key: its t1 part is all zero, so anyone can forge its signatures", i)
		}
		idx := -1
		for j, k := range out {
			if bytes.Equal(k, key) {
				idx = j
				break
			}
		}
		if idx < 0 {
			idx = len(out)
			out = append(out, key)
		}
		index = append(index, idx)
	}
	if len(out) == 0 {
		return nil, nil, errors.New("no signer holds a post-quantum key: build a classical transaction instead")
	}
	if len(out) > 1 {
		return nil, nil, &PQCSingleHybridExtensionError{Kind: KindPQCSingleHybridExtension, DistinctKeys: len(out)}
	}
	return out, index, nil
}

// splitHybridBody decodes a body and removes its hybrid extensions, keeping
// every other extension in order; it returns the body and how many it removed.
func splitHybridBody(bodyBytes []byte) (*sdktx.TxBody, int, error) {
	var body sdktx.TxBody
	if err := proto.Unmarshal(bodyBytes, &body); err != nil {
		return nil, 0, fmt.Errorf("decode tx body: %w", err)
	}
	var kept []*codectypes.Any
	removed := 0
	for _, opt := range body.ExtensionOptions {
		if opt != nil && opt.TypeUrl == pqc.HybridSigTypeURL {
			removed++
			continue
		}
		kept = append(kept, opt)
	}
	body.ExtensionOptions = kept
	return &body, removed, nil
}

// MultiSignerHybridSignBytesFor is distributed step 1: the bytes every
// post-quantum key signs, and the distinct keys in the order their signatures
// go into the transaction. Each key holder signs SignBytes with pqc.PQCSign.
func MultiSignerHybridSignBytesFor(params MultiSignerHybridSignBytesParams) (*MultiSignerHybridSignBytes, error) {
	keys, index, err := orderPQCKeys(params.SignerPQCPublicKeys, params.AllowKeylessSigners)
	if err != nil {
		return nil, err
	}
	version, err := signbytes.ResolveOffline(params.ChainID, params.SignBytesVersion)
	if err != nil {
		return nil, fmt.Errorf("MultiSignerHybridSignBytesFor: %w", err)
	}
	body, _, err := splitHybridBody(params.BodyBytes)
	if err != nil {
		return nil, err
	}
	b0, err := proto.Marshal(body)
	if err != nil {
		return nil, fmt.Errorf("marshal base TxBody: %w", err)
	}
	signBytes, err := signbytes.Hybrid(version, params.ChainID, b0, params.AuthInfoBytes)
	if err != nil {
		return nil, err
	}
	return &MultiSignerHybridSignBytes{SignBytes: signBytes, Keys: keys, SignerKeyIndex: index, SignBytesVersion: version}, nil
}

// AttachMultiSignerHybridSignatures is distributed step 2: it checks the
// post-quantum signatures and returns the final body bytes with one extension
// per distinct key, none carrying a public key. Every signer then signs
// SignDoc(finalBody, AuthInfoBytes, ChainID, its account number).
//
// It refuses a body that already carries a hybrid extension, the wrong number
// of signatures, a repeated signature, and a signature that does not verify
// against its key over the sign-bytes.
func AttachMultiSignerHybridSignatures(params AttachMultiSignerHybridSignaturesParams) ([]byte, error) {
	prep, err := MultiSignerHybridSignBytesFor(params.MultiSignerHybridSignBytesParams)
	if err != nil {
		return nil, err
	}
	body, removed, err := splitHybridBody(params.BodyBytes)
	if err != nil {
		return nil, err
	}
	if removed > 0 {
		return nil, fmt.Errorf("the body already carries %d hybrid signature extension(s)", removed)
	}
	if len(params.Signatures) != len(prep.Keys) {
		return nil, fmt.Errorf("expected %d post-quantum signature(s), one per distinct key in first-seen signer order, got %d",
			len(prep.Keys), len(params.Signatures))
	}
	for i, sig := range params.Signatures {
		for j := 0; j < i; j++ {
			if bytes.Equal(sig, params.Signatures[j]) {
				return nil, fmt.Errorf("post-quantum signature %d repeats signature %d", i, j)
			}
		}
		if !pqc.PQCVerify(prep.Keys[i], prep.SignBytes, sig) {
			return nil, fmt.Errorf("post-quantum signature %d does not verify against key %d over the hybrid sign-bytes", i, i)
		}
	}
	exts, err := hybridExtensions(params.Signatures)
	if err != nil {
		return nil, err
	}
	body.ExtensionOptions = append(body.ExtensionOptions, exts...)
	return proto.Marshal(body)
}

func hybridExtensions(sigs [][]byte) ([]*codectypes.Any, error) {
	out := make([]*codectypes.Any, 0, len(sigs))
	for _, sig := range sigs {
		v, err := pqc.EncodeHybridSignatureExtension(pqc.AlgorithmDilithium5, sig, nil)
		if err != nil {
			return nil, fmt.Errorf("build hybrid extension: %w", err)
		}
		out = append(out, &codectypes.Any{TypeUrl: pqc.HybridSigTypeURL, Value: v})
	}
	return out, nil
}

// MultiSignerRegisteredKey is one signer of CheckMultiSignerRegisteredKeys.
type MultiSignerRegisteredKey struct {
	// Address is the signer's qor1... address.
	Address string
	// PQCPublicKey is the ML-DSA-87 public key the signer will sign with, or
	// nil for none.
	PQCPublicKey []byte
}

// fetchRegisteredPQCKey reads the key registered for address, nil when it has
// none. An answer that cannot be read is retried once, then returned as an
// error; it is never read as "no key".
func fetchRegisteredPQCKey(client *query.RestClient, address string) ([]byte, error) {
	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		raw, err := client.GetPQCAccount(address)
		if err != nil {
			lastErr = err
			continue
		}
		var body struct {
			Found   *bool `json:"found"`
			Account *struct {
				PublicKey string `json:"public_key"`
			} `json:"account"`
		}
		if err := json.Unmarshal(raw, &body); err != nil || body.Found == nil {
			lastErr = errors.New(`no "found" field in the answer`)
			continue
		}
		if !*body.Found {
			return nil, nil
		}
		if body.Account == nil || body.Account.PublicKey == "" {
			lastErr = errors.New("the answer carries no public key")
			continue
		}
		key, err := base64.StdEncoding.DecodeString(body.Account.PublicKey)
		if err != nil {
			lastErr = fmt.Errorf("the public key is not base64: %w", err)
			continue
		}
		return key, nil
	}
	return nil, fmt.Errorf("cannot read the registered post-quantum key of %s: %w", address, lastErr)
}

// CheckMultiSignerRegisteredKeys compares each signer's post-quantum key with
// the key the network has registered for its address
// (GET {restURL}/qorechain/pqc/v1/account/{address}). Run it before signing:
// the network refuses a transaction whose hybrid signatures do not come from
// the registered keys.
//
// It returns an error naming the signer's address when its key differs from
// the registered one, when it supplies a key but has none registered, when it
// supplies no key but has one registered, or when the registration cannot be
// read.
func CheckMultiSignerRegisteredKeys(restURL string, signers []MultiSignerRegisteredKey) error {
	client := query.NewRestClient(strings.TrimRight(restURL, "/"), nil)
	for _, s := range signers {
		registered, err := fetchRegisteredPQCKey(client, s.Address)
		if err != nil {
			return err
		}
		supplied := len(s.PQCPublicKey) > 0
		switch {
		case supplied && registered == nil:
			return fmt.Errorf("signer %s has no registered post-quantum key: register it first, or sign without one", s.Address)
		case !supplied && registered != nil:
			return fmt.Errorf("signer %s has a registered post-quantum key but none was supplied: the network expects its signature", s.Address)
		case supplied && !bytes.Equal(s.PQCPublicKey, registered):
			return fmt.Errorf("signer %s's post-quantum key differs from the key registered on the network", s.Address)
		}
	}
	return nil
}

// MultiSignerAuthInfoBytes builds the SIGN_MODE_DIRECT auth info of a
// transaction with several signers: one signer info per compressed secp256k1
// public key with its sequence, in signer order, and the fee.
func MultiSignerAuthInfoBytes(compressedPubKeys [][]byte, sequences []uint64, fee Fee) ([]byte, error) {
	if len(compressedPubKeys) == 0 || len(compressedPubKeys) != len(sequences) {
		return nil, fmt.Errorf("need one sequence per public key, got %d keys and %d sequences", len(compressedPubKeys), len(sequences))
	}
	infos := make([]*sdktx.SignerInfo, 0, len(compressedPubKeys))
	for i, pk := range compressedPubKeys {
		pubAny, err := codectypes.NewAnyWithValue(&secp256k1.PubKey{Key: pk})
		if err != nil {
			return nil, fmt.Errorf("pack pubkey: %w", err)
		}
		infos = append(infos, &sdktx.SignerInfo{
			PublicKey: pubAny,
			ModeInfo: &sdktx.ModeInfo{
				Sum: &sdktx.ModeInfo_Single_{
					Single: &sdktx.ModeInfo_Single{Mode: signingtypes.SignMode_SIGN_MODE_DIRECT},
				},
			},
			Sequence: sequences[i],
		})
	}
	feeProto, err := feeToProto(fee)
	if err != nil {
		return nil, err
	}
	authInfoBytes, err := proto.Marshal(&sdktx.AuthInfo{SignerInfos: infos, Fee: feeProto})
	if err != nil {
		return nil, fmt.Errorf("marshal AuthInfo: %w", err)
	}
	return authInfoBytes, nil
}

// BuildMultiSignerHybridTx builds a fully signed transaction for several
// signers whose post-quantum keys may differ, when every key is local. See the
// rule at the top of this file.
//
// With RestURL set, each signer's key is first compared with its registered
// key (CheckMultiSignerRegisteredKeys) unless SkipRegisteredKeyCheck is set.
func BuildMultiSignerHybridTx(params BuildMultiSignerHybridTxParams) (*BuiltMultiSignerHybridTx, error) {
	if err := RequireSVMWritesAllowed(params.ChainID, messageTypeURLs(params.Messages)); err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	pubs := make([][]byte, 0, len(params.Signers))
	seqs := make([]uint64, 0, len(params.Signers))
	pqcKeys := make([][]byte, 0, len(params.Signers))
	for _, s := range params.Signers {
		if seen[s.Account.Address] {
			return nil, fmt.Errorf("signer %s is listed twice", s.Account.Address)
		}
		seen[s.Account.Address] = true
		pubs = append(pubs, s.Account.PublicKey)
		seqs = append(seqs, s.Sequence)
		var k []byte
		if s.PQCKeypair != nil {
			k = s.PQCKeypair.PublicKey
		}
		pqcKeys = append(pqcKeys, k)
	}
	keys, index, err := orderPQCKeys(pqcKeys, params.AllowKeylessSigners)
	if err != nil {
		return nil, err
	}
	if params.RestURL != "" && !params.SkipRegisteredKeyCheck {
		check := make([]MultiSignerRegisteredKey, len(params.Signers))
		for i, s := range params.Signers {
			check[i] = MultiSignerRegisteredKey{Address: s.Account.Address, PQCPublicKey: pqcKeys[i]}
		}
		if err := CheckMultiSignerRegisteredKeys(params.RestURL, check); err != nil {
			return nil, err
		}
	}
	version := params.SignBytesVersion
	if version.IsAuto() && params.RestURL != "" {
		resolver := params.Resolver
		if resolver == nil {
			resolver = signbytes.DefaultResolver
		}
		if version, err = resolver.Resolve(context.Background(), params.RestURL, params.ChainID, version); err != nil {
			return nil, fmt.Errorf("BuildMultiSignerHybridTx: %w", err)
		}
	}
	encoded, err := encodeMessages(params.Messages)
	if err != nil {
		return nil, err
	}
	b0, err := proto.Marshal(&sdktx.TxBody{Messages: encoded, Memo: params.Memo, TimeoutHeight: params.TimeoutHeight})
	if err != nil {
		return nil, fmt.Errorf("marshal base TxBody: %w", err)
	}
	authInfoBytes, err := MultiSignerAuthInfoBytes(pubs, seqs, params.Fee)
	if err != nil {
		return nil, err
	}
	prep, err := MultiSignerHybridSignBytesFor(MultiSignerHybridSignBytesParams{
		BodyBytes:           b0,
		AuthInfoBytes:       authInfoBytes,
		ChainID:             params.ChainID,
		SignBytesVersion:    version,
		SignerPQCPublicKeys: pqcKeys,
		AllowKeylessSigners: params.AllowKeylessSigners,
	})
	if err != nil {
		return nil, err
	}

	// One signature per distinct key, made by the first signer holding it.
	sigs := make([][]byte, len(keys))
	for i, s := range params.Signers {
		k := index[i]
		if k < 0 || sigs[k] != nil {
			continue
		}
		sig, err := pqc.PQCSign(s.PQCKeypair.SecretKey, prep.SignBytes)
		if err != nil {
			return nil, fmt.Errorf("PQC sign: %w", err)
		}
		if !pqc.PQCVerify(keys[k], prep.SignBytes, sig) {
			return nil, errors.New("a post-quantum keypair's secret key does not match its public key")
		}
		sigs[k] = sig
	}
	exts, err := hybridExtensions(sigs)
	if err != nil {
		return nil, err
	}
	bodyBytes, err := proto.Marshal(&sdktx.TxBody{
		Messages:         encoded,
		Memo:             params.Memo,
		TimeoutHeight:    params.TimeoutHeight,
		ExtensionOptions: exts,
	})
	if err != nil {
		return nil, fmt.Errorf("marshal final TxBody: %w", err)
	}

	classical := make([][]byte, 0, len(params.Signers))
	for _, s := range params.Signers {
		sig, err := signDirect(s.Account.PrivateKey, bodyBytes, authInfoBytes, params.ChainID, s.AccountNumber)
		if err != nil {
			return nil, err
		}
		classical = append(classical, sig)
	}
	txRaw := &sdktx.TxRaw{BodyBytes: bodyBytes, AuthInfoBytes: authInfoBytes, Signatures: classical}
	txRawBytes, err := proto.Marshal(txRaw)
	if err != nil {
		return nil, fmt.Errorf("marshal TxRaw: %w", err)
	}
	return &BuiltMultiSignerHybridTx{
		TxRaw:            txRaw,
		TxRawBytes:       txRawBytes,
		BodyBytes:        bodyBytes,
		AuthInfoBytes:    authInfoBytes,
		PQCSignedMessage: prep.SignBytes,
		PQCPublicKeys:    keys,
		PQCSignatures:    sigs,
		SignerKeyIndex:   index,
		SignBytesVersion: prep.SignBytesVersion,
	}, nil
}
