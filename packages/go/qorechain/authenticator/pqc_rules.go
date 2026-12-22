package authenticator

// The two official rules that derive an account's ML-DSA-87 key from a
// recovery phrase, and the resolver that finds which one an account uses.
//
// Rule 1, the phrase rule (qorechain:pqc:v1), for wallets that hold the
// phrase words:
//
//	generation 0:      seed = SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)
//	generation 1..32:  seed = SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)
//
// Rule 2, the path rule (qorechain:pqc:path:v1), for wallets that get BIP-32
// nodes but never the phrase:
//
//	node = BIP-32 (secp256k1) from the BIP-39 seed (empty passphrase), path m/44'/118'/0'/20561'/i'
//	seed = SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || privkey(node), 32)
//	       generation 0..32
//
// In both, address is the account's qor1 address as lower-case bech32 text (a
// 0x address is read as its qor1 form), phrase is the canonical BIP-39
// spelling (NFKD, single spaces, lower case) and n is written in decimal.
//
// Rule 2 is defined only for the address of the classical key
// m/44'/118'/0'/0/i, in Cosmos form (RIPEMD160(SHA256(compressed key))) or
// eth-style form (last 20 bytes of Keccak-256 of the uncompressed key).
//
// Two older kinds of key are recognised by the resolver but never created: the
// legacy key, SHAKE-256(phrase as stored, 32), and the raw-spelling keys, rule
// 1 generations 0..32 over the phrase exactly as stored (before canonical
// form).
//
// Generation 32 is the last one of either rule: past it, move the funds to a
// new account with a new recovery phrase (NextPQCKeyRotation).

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"

	"golang.org/x/crypto/ripemd160" //nolint:staticcheck // ripemd160 is required by the QoreChain Native address scheme.
	"golang.org/x/crypto/sha3"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/accounts"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/unified"
)

// PQCKeyRule names the rule that produced a PQC key: the phrase rule (rule 1),
// the path rule (rule 2), or one of the two older keys that are recognised but
// never created (legacy, raw-spelling).
type PQCKeyRule string

const (
	// PQCRulePhrase is rule 1, the phrase rule (qorechain:pqc:v1).
	PQCRulePhrase PQCKeyRule = "phrase"
	// PQCRulePath is rule 2, the path rule (qorechain:pqc:path:v1).
	PQCRulePath PQCKeyRule = "path"
	// PQCRuleLegacy is the legacy key, SHAKE-256(phrase as stored): recognised,
	// never created.
	PQCRuleLegacy PQCKeyRule = "legacy"
	// PQCRuleRawSpelling is the raw-spelling keys: rule 1 generations 0..32
	// over the phrase exactly as stored (not put in canonical form).
	// Recognised, never created.
	PQCRuleRawSpelling PQCKeyRule = "raw-spelling"
)

// PQCMaxGeneration is the highest generation of either rule and of the
// raw-spelling keys (generations are 0..32).
const PQCMaxGeneration = 32

// PQCPathRuleBranch is the hardened BIP-32 branch of the path rule: 20561 =
// 0x5051.
const PQCPathRuleBranch uint32 = 20561

// PQCKeyRuleMatch is a rule and generation: what ResolvePQCKey matched, and
// what a PQCKeyRuleCache keeps.
type PQCKeyRuleMatch struct {
	Rule PQCKeyRule `json:"rule"`
	// Generation is 0..32 for the phrase rule, the path rule and the
	// raw-spelling keys, always 0 for the legacy key.
	Generation int `json:"generation"`
}

// ResolvedPQCKey is the key ResolvePQCKey found: the rule, the generation and
// the keypair.
type ResolvedPQCKey struct {
	Rule       PQCKeyRule
	Generation int
	Keypair    pqc.Keypair
}

// PQCKeyRuleCache keeps the matched rule and generation per address (the
// lower-case qor1 form). It only holds the rule and generation, never key
// material.
//
// A cached entry is tried first. When the key registered on chain for the
// address differs from the key of the cached rule and generation (the key was
// rotated, or replaced), or the entry is malformed, the entry is deleted before
// the full search runs; a new match is stored again. The entry is also deleted
// when the account no longer has a registered key, or when nothing matches.
type PQCKeyRuleCache interface {
	Get(address string) (PQCKeyRuleMatch, bool)
	Set(address string, match PQCKeyRuleMatch)
	Delete(address string)
}

// PQCKeyRuleMemoryCache is an in-memory PQCKeyRuleCache, safe for concurrent
// use. The zero value is ready to use.
type PQCKeyRuleMemoryCache struct {
	mu sync.Mutex
	m  map[string]PQCKeyRuleMatch
}

// NewPQCKeyRuleMemoryCache returns an empty in-memory PQCKeyRuleCache.
func NewPQCKeyRuleMemoryCache() *PQCKeyRuleMemoryCache { return &PQCKeyRuleMemoryCache{} }

// Get returns the cached match for address.
func (c *PQCKeyRuleMemoryCache) Get(address string) (PQCKeyRuleMatch, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	m, ok := c.m[address]
	return m, ok
}

// Set stores the match for address.
func (c *PQCKeyRuleMemoryCache) Set(address string, match PQCKeyRuleMatch) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.m == nil {
		c.m = make(map[string]PQCKeyRuleMatch)
	}
	c.m[address] = match
}

// Delete drops the entry for address, if any.
func (c *PQCKeyRuleMemoryCache) Delete(address string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	delete(c.m, address)
}

// KindPQCKeyNotFound is PQCKeyNotFoundError's Kind.
const KindPQCKeyNotFound = "pqc_key_not_found"

// PQCKeyNotFoundReason tells why PQCKeyNotFoundError was returned.
type PQCKeyNotFoundReason string

const (
	// PQCKeyNoMatch: a key is registered but no candidate equals it.
	PQCKeyNoMatch PQCKeyNotFoundReason = "no-match"
	// PQCKeyNotRegistered: the account has no key on chain.
	PQCKeyNotRegistered PQCKeyNotFoundReason = "not-registered"
)

// ErrPQCKeyNotFound matches every PQCKeyNotFoundError with errors.Is.
var ErrPQCKeyNotFound = errors.New(KindPQCKeyNotFound)

// PQCKeyNotFoundError is returned by ResolvePQCKey and ResolvePQCKeyOffline
// when no candidate of either rule (nor the legacy or raw-spelling keys) is
// the registered key, or when the account has no registered key. Do not sign:
// the network refuses a hybrid signature from any other key. The message
// never contains the phrase.
//
// When, in addition, the address is not derived from the phrase at the given
// account index, the resolvers return *PQCAccountIndexMismatchError instead;
// it also matches ErrPQCKeyNotFound with errors.Is.
type PQCKeyNotFoundError struct {
	// Address is the account (lower-case qor1 form).
	Address string
	// Reason is PQCKeyNoMatch or PQCKeyNotRegistered.
	Reason PQCKeyNotFoundReason
}

// Kind is a short stable identifier for the error (KindPQCKeyNotFound).
func (e *PQCKeyNotFoundError) Kind() string { return KindPQCKeyNotFound }

func (e *PQCKeyNotFoundError) Error() string {
	if e.Reason == PQCKeyNotRegistered {
		return e.Address + " has no registered PQC key: there is nothing to match"
	}
	return "no PQC key derived from this phrase is the key registered for " + e.Address +
		" (tried the phrase rule, generations 0..32, the path rule, generations 0..32, the legacy key and the raw-spelling keys). " +
		"Do not sign with it."
}

// Is reports whether target is ErrPQCKeyNotFound.
func (e *PQCKeyNotFoundError) Is(target error) bool { return target == ErrPQCKeyNotFound }

// KindPQCAccountIndexMismatch is PQCAccountIndexMismatchError's Kind.
const KindPQCAccountIndexMismatch = "pqc_account_index_mismatch"

// ErrPQCAccountIndexMismatch matches every PQCAccountIndexMismatchError with
// errors.Is.
var ErrPQCAccountIndexMismatch = errors.New(KindPQCAccountIndexMismatch)

// PQCAccountIndexMismatchError is returned by ResolvePQCKey and
// ResolvePQCKeyOffline when no candidate is the registered key and the address
// is not derived from the phrase at the account index given (default 0): it is
// neither the m/44'/118'/0'/0/i address (Cosmos or eth-style form) nor the
// eth-native m/44'/60'/0'/0/i address. Usually the account index is wrong
// (pass the index of this address), or the phrase is not the one of this
// account. Do not sign. The message never contains the phrase.
//
// It matches both ErrPQCAccountIndexMismatch and ErrPQCKeyNotFound with
// errors.Is, and errors.As with a *PQCKeyNotFoundError target gives a
// PQCKeyNoMatch error for the same address, so code written for
// PQCKeyNotFoundError keeps working.
type PQCAccountIndexMismatchError struct {
	// Address is the account (lower-case qor1 form).
	Address string
	// AccountIndex is the account index that was tried.
	AccountIndex uint32
}

// Kind is a short stable identifier for the error (KindPQCAccountIndexMismatch).
func (e *PQCAccountIndexMismatchError) Kind() string { return KindPQCAccountIndexMismatch }

func (e *PQCAccountIndexMismatchError) Error() string {
	return fmt.Sprintf("no PQC key derived from this phrase is the key registered for %s, and %s "+
		"is not derived from this phrase at account index %d "+
		"(m/44'/118'/0'/0/i in Cosmos or eth-style form, or m/44'/60'/0'/0/i): "+
		"pass the account index of this address, or check that the phrase is the one of this account. "+
		"Do not sign with it.", e.Address, e.Address, e.AccountIndex)
}

// Is reports whether target is ErrPQCAccountIndexMismatch or ErrPQCKeyNotFound.
func (e *PQCAccountIndexMismatchError) Is(target error) bool {
	return target == ErrPQCAccountIndexMismatch || target == ErrPQCKeyNotFound
}

// As sets a **PQCKeyNotFoundError target to a PQCKeyNoMatch error for the same
// address.
func (e *PQCAccountIndexMismatchError) As(target any) bool {
	if t, ok := target.(**PQCKeyNotFoundError); ok {
		*t = &PQCKeyNotFoundError{Address: e.Address, Reason: PQCKeyNoMatch}
		return true
	}
	return false
}

// KindPQCGenerationExhausted is PQCGenerationExhaustedError's Kind.
const KindPQCGenerationExhausted = "pqc_generation_exhausted"

// ErrPQCGenerationExhausted matches every PQCGenerationExhaustedError with
// errors.Is.
var ErrPQCGenerationExhausted = errors.New(KindPQCGenerationExhausted)

// PQCGenerationExhaustedError is returned by NextPQCKeyRotation and
// DerivePQCNextRotation for a key at generation 32, the last one of either
// rule. There is no generation 33 and no wrap-around: move the funds to a new
// account with a new recovery phrase instead of rotating again.
type PQCGenerationExhaustedError struct {
	// Rule is the rule of the current key.
	Rule PQCKeyRule
	// Generation is the current generation (32).
	Generation int
}

// Kind is a short stable identifier for the error (KindPQCGenerationExhausted).
func (e *PQCGenerationExhaustedError) Kind() string { return KindPQCGenerationExhausted }

func (e *PQCGenerationExhaustedError) Error() string {
	return fmt.Sprintf("the %s rule key is at generation %d, the last one (%d): it cannot be rotated again. "+
		"Move the funds to a new account with a new recovery phrase.", e.Rule, e.Generation, PQCMaxGeneration)
}

// Is reports whether target is ErrPQCGenerationExhausted.
func (e *PQCGenerationExhaustedError) Is(target error) bool {
	return target == ErrPQCGenerationExhausted
}

func checkGeneration(generation int) error {
	if generation < 0 || generation > PQCMaxGeneration {
		return fmt.Errorf("generation must be an integer in 0..%d, got %d", PQCMaxGeneration, generation)
	}
	return nil
}

// PQCPathRuleHDPath returns the BIP-32 path of the path rule's node:
// m/44'/118'/0'/20561'/i'. It refuses an account index above
// accounts.MaxAccountIndex.
func PQCPathRuleHDPath(accountIndex uint32) (string, error) {
	if err := accounts.CheckAccountIndex(accountIndex); err != nil {
		return "", err
	}
	return fmt.Sprintf("m/44'/118'/0'/%d'/%d'", PQCPathRuleBranch, accountIndex), nil
}

// DerivePQCPhraseRule is rule 1, the phrase rule, at any generation.
// Generation 0 is DerivePQCCanonical; generation n (1..32) seeds ML-DSA-87
// keygen from SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" +
// phrase, 32). It returns "invalid mnemonic" if the phrase is not a valid
// BIP-39 phrase once put in canonical form, and an error for an invalid
// account or a generation outside 0..32.
func DerivePQCPhraseRule(account, mnemonic string, generation int) (pqc.Keypair, error) {
	seed, err := phraseRuleSeed(account, mnemonic, generation)
	if err != nil {
		return pqc.Keypair{}, err
	}
	return pqcFromSeed(seed)
}

func phraseRuleSeed(account, mnemonic string, generation int) ([]byte, error) {
	if err := checkGeneration(generation); err != nil {
		return nil, err
	}
	address, err := toCosmos(account)
	if err != nil {
		return nil, err
	}
	phrase, err := CanonicalMnemonic(mnemonic)
	if err != nil {
		return nil, err
	}
	if generation == 0 {
		return shake256([]byte("qorechain:pqc:v1|"+address+"|"+phrase), 32), nil
	}
	return shake256([]byte("qorechain:pqc:rotate:v1|"+address+"|"+strconv.Itoa(generation)+"|"+phrase), 32), nil
}

// PQCPathRuleNodeKey returns the 32-byte private key of the path rule's node,
// m/44'/118'/0'/20561'/i', from the BIP-39 seed of the canonical phrase (empty
// passphrase). A wallet that gets BIP-32 nodes but never the phrase asks its
// host for this node and passes the key to DerivePQCPathRuleFromNodeKey.
func PQCPathRuleNodeKey(mnemonic string, accountIndex uint32) ([]byte, error) {
	if err := accounts.CheckAccountIndex(accountIndex); err != nil {
		return nil, err
	}
	phrase, err := CanonicalMnemonic(mnemonic)
	if err != nil {
		return nil, err
	}
	h := accounts.HardenedOffset
	key, err := accounts.Secp256k1PrivateKeyAtPath(phrase, []uint32{
		44 + h, 118 + h, 0 + h, PQCPathRuleBranch + h, accountIndex + h,
	})
	if err != nil {
		return nil, fmt.Errorf("failed to derive the path rule node: %w", err)
	}
	return key, nil
}

// DerivePQCPathRuleFromNodeKey is rule 2, the path rule, from the node's
// private key: ML-DSA-87 keygen seeded with
// SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || nodeKey, 32).
// It returns an error if nodeKey is not 32 bytes, account is not a valid
// account address, or generation is outside 0..32.
func DerivePQCPathRuleFromNodeKey(account string, nodeKey []byte, generation int) (pqc.Keypair, error) {
	seed, err := pathRuleSeed(account, nodeKey, generation)
	if err != nil {
		return pqc.Keypair{}, err
	}
	return pqcFromSeed(seed)
}

func pathRuleSeed(account string, nodeKey []byte, generation int) ([]byte, error) {
	if err := checkGeneration(generation); err != nil {
		return nil, err
	}
	if len(nodeKey) != 32 {
		return nil, fmt.Errorf("the path rule node key must be 32 bytes, got %d", len(nodeKey))
	}
	address, err := toCosmos(account)
	if err != nil {
		return nil, err
	}
	prefix := []byte("qorechain:pqc:path:v1|" + address + "|" + strconv.Itoa(generation) + "|")
	input := make([]byte, 0, len(prefix)+len(nodeKey))
	input = append(input, prefix...)
	input = append(input, nodeKey...)
	return shake256(input, 32), nil
}

// DerivePQCPathRule is rule 2, the path rule, from the phrase: the node
// m/44'/118'/0'/20561'/i' (PQCPathRuleNodeKey) fed to
// DerivePQCPathRuleFromNodeKey. It returns "invalid mnemonic" if the phrase
// is not a valid BIP-39 phrase once put in canonical form, and an error for
// an invalid account, an account index above 2^31 - 1, or a generation
// outside 0..32.
func DerivePQCPathRule(account, mnemonic string, accountIndex uint32, generation int) (pqc.Keypair, error) {
	if err := checkGeneration(generation); err != nil {
		return pqc.Keypair{}, err
	}
	nodeKey, err := PQCPathRuleNodeKey(mnemonic, accountIndex)
	if err != nil {
		return pqc.Keypair{}, err
	}
	defer zero(nodeKey)
	return DerivePQCPathRuleFromNodeKey(account, nodeKey, generation)
}

// rawSpellingRuleSeed is rule 1 at generation (0..32) over the phrase exactly
// as given, not its canonical form: the seed of a raw-spelling key.
func rawSpellingRuleSeed(account, mnemonic string, generation int) ([]byte, error) {
	if err := checkGeneration(generation); err != nil {
		return nil, err
	}
	address, err := toCosmos(account)
	if err != nil {
		return nil, err
	}
	if _, err := CanonicalMnemonic(mnemonic); err != nil {
		return nil, err
	}
	if generation == 0 {
		return shake256([]byte("qorechain:pqc:v1|"+address+"|"+mnemonic), 32), nil
	}
	return shake256([]byte("qorechain:pqc:rotate:v1|"+address+"|"+strconv.Itoa(generation)+"|"+mnemonic), 32), nil
}

// DerivePQCKeyByRule returns the key of one rule and generation. accountIndex
// is used by the path rule only. For the legacy and raw-spelling keys the
// phrase is used as given (it is never put in canonical form, though it must
// still be a valid BIP-39 phrase once canonicalised). The legacy key has
// generation 0 only; the raw-spelling keys have generations 0..32 (generation
// 0 is DerivePQCRawSpelling, generation n is rule 1's rotate seed over the
// phrase as given).
func DerivePQCKeyByRule(account, mnemonic string, match PQCKeyRuleMatch, accountIndex uint32) (pqc.Keypair, error) {
	switch match.Rule {
	case PQCRulePhrase:
		return DerivePQCPhraseRule(account, mnemonic, match.Generation)
	case PQCRulePath:
		return DerivePQCPathRule(account, mnemonic, accountIndex, match.Generation)
	case PQCRuleLegacy:
		if match.Generation != 0 {
			return pqc.Keypair{}, fmt.Errorf("the legacy key has generation 0 only, got %d", match.Generation)
		}
		if _, err := CanonicalMnemonic(mnemonic); err != nil {
			return pqc.Keypair{}, err
		}
		return DerivePQCLegacy(mnemonic)
	case PQCRuleRawSpelling:
		seed, err := rawSpellingRuleSeed(account, mnemonic, match.Generation)
		if err != nil {
			return pqc.Keypair{}, err
		}
		return pqcFromSeed(seed)
	default:
		return pqc.Keypair{}, fmt.Errorf("unknown PQC key rule %q (use phrase|path|legacy|raw-spelling)", string(match.Rule))
	}
}

// PQCKeySearchOrder returns the official search order: rule 1 generation 0,
// rule 1 generations 1..32, rule 2 generations 0..32, the legacy key, the
// raw-spelling keys, generations 0..32 (100 candidates). The resolvers skip
// the rule 2 entries when the address is not the m/44'/118'/0'/0/i address,
// and the raw-spelling entries when the phrase is already in canonical form.
func PQCKeySearchOrder() []PQCKeyRuleMatch {
	order := make([]PQCKeyRuleMatch, 0, 3*(PQCMaxGeneration+1)+1)
	for n := 0; n <= PQCMaxGeneration; n++ {
		order = append(order, PQCKeyRuleMatch{Rule: PQCRulePhrase, Generation: n})
	}
	for n := 0; n <= PQCMaxGeneration; n++ {
		order = append(order, PQCKeyRuleMatch{Rule: PQCRulePath, Generation: n})
	}
	order = append(order, PQCKeyRuleMatch{Rule: PQCRuleLegacy, Generation: 0})
	for n := 0; n <= PQCMaxGeneration; n++ {
		order = append(order, PQCKeyRuleMatch{Rule: PQCRuleRawSpelling, Generation: n})
	}
	return order
}

// NextPQCKeyRotation returns the rule and generation the next rotation moves
// to. Rotation continues within the rule of the current key: phrase n to
// phrase n+1, path n to path n+1. A legacy or raw-spelling key (neither is
// ever created) rotates to the canonical rule 1 key of the same generation:
// legacy to phrase 0, raw-spelling n to phrase n.
//
// It returns *PQCGenerationExhaustedError for a phrase or path key at
// generation 32, the last one: move the funds to a new account.
func NextPQCKeyRotation(current PQCKeyRuleMatch) (PQCKeyRuleMatch, error) {
	switch current.Rule {
	case PQCRuleLegacy:
		return PQCKeyRuleMatch{Rule: PQCRulePhrase, Generation: 0}, nil
	case PQCRuleRawSpelling:
		if err := checkGeneration(current.Generation); err != nil {
			return PQCKeyRuleMatch{}, err
		}
		return PQCKeyRuleMatch{Rule: PQCRulePhrase, Generation: current.Generation}, nil
	case PQCRulePhrase, PQCRulePath:
		if err := checkGeneration(current.Generation); err != nil {
			return PQCKeyRuleMatch{}, err
		}
		if current.Generation >= PQCMaxGeneration {
			return PQCKeyRuleMatch{}, &PQCGenerationExhaustedError{Rule: current.Rule, Generation: current.Generation}
		}
		return PQCKeyRuleMatch{Rule: current.Rule, Generation: current.Generation + 1}, nil
	default:
		return PQCKeyRuleMatch{}, fmt.Errorf("unknown PQC key rule %q", string(current.Rule))
	}
}

// DerivePQCNextRotation returns the keypair of the next rotation of the key
// current (NextPQCKeyRotation), with its rule and generation. accountIndex is
// used by the path rule only. It returns *PQCGenerationExhaustedError past
// generation 32.
func DerivePQCNextRotation(account, mnemonic string, current PQCKeyRuleMatch, accountIndex uint32) (ResolvedPQCKey, error) {
	next, err := NextPQCKeyRotation(current)
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	kp, err := DerivePQCKeyByRule(account, mnemonic, next, accountIndex)
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	return ResolvedPQCKey{Rule: next.Rule, Generation: next.Generation, Keypair: kp}, nil
}

// ResolvePQCKeyOfflineOptions are the options of ResolvePQCKeyOffline.
type ResolvePQCKeyOfflineOptions struct {
	// AccountIndex is the account index i of the address (default 0). It is
	// not searched: pass the index of the address. The path rule is tried
	// only when the address is the m/44'/118'/0'/0/i address (Cosmos or
	// eth-style form) at this index; when nothing matches and the address is
	// not derived from the phrase at this index, the resolvers return
	// *PQCAccountIndexMismatchError.
	AccountIndex uint32
	// Cache, if set, keeps the matched rule and generation per address.
	Cache PQCKeyRuleCache
}

// ResolvePQCKeyOptions are the options of ResolvePQCKey.
type ResolvePQCKeyOptions struct {
	// REST is the network's REST (LCD) base URL. Required.
	REST string
	// HTTPClient is the client for the REST call (default http.DefaultClient).
	HTTPClient *http.Client
	// AccountIndex is the account index i of the address (default 0). It is
	// not searched: pass the index of the address. The path rule is tried
	// only when the address is the m/44'/118'/0'/0/i address (Cosmos or
	// eth-style form) at this index; when nothing matches and the address is
	// not derived from the phrase at this index, the resolvers return
	// *PQCAccountIndexMismatchError.
	AccountIndex uint32
	// Cache, if set, keeps the matched rule and generation per address.
	Cache PQCKeyRuleCache
}

// ResolvePQCKeyOffline finds which rule and generation of phrase produced
// registeredPublicKey, without the network. Search order: the cached match
// (if any), then rule 1 generation 0, rule 1 generations 1..32, rule 2
// generations 0..32, the legacy key, the raw-spelling keys (rule 1
// generations 0..32 over the phrase exactly as stored). Rule 2 is tried only
// when address is the m/44'/118'/0'/0/i address, in Cosmos or eth-style form,
// for the account index given; the raw-spelling keys only when the phrase as
// given is not already in canonical form. A cached entry whose key is not
// registeredPublicKey is deleted before the search; the match found is stored.
//
// It returns *PQCAccountIndexMismatchError when nothing matches and the
// address is not derived from the phrase at the account index given,
// *PQCKeyNotFoundError (PQCKeyNoMatch) when nothing else matches, "invalid
// mnemonic" for a phrase that is not valid BIP-39 in canonical form, and an
// error for an invalid address or account index.
func ResolvePQCKeyOffline(address, phrase string, registeredPublicKey []byte, opts ResolvePQCKeyOfflineOptions) (ResolvedPQCKey, error) {
	account, err := toCosmos(address)
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	canonical, err := CanonicalMnemonic(phrase)
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	if err := accounts.CheckAccountIndex(opts.AccountIndex); err != nil {
		return ResolvedPQCKey{}, err
	}
	rawDiffers := phrase != canonical

	var addrs *phraseAddressSet
	addresses := func() (*phraseAddressSet, error) {
		if addrs == nil {
			a, err := phraseAddresses(canonical, opts.AccountIndex)
			if err != nil {
				return nil, err
			}
			addrs = a
		}
		return addrs, nil
	}
	pathApplies := func() (bool, error) {
		a, err := addresses()
		if err != nil {
			return false, err
		}
		return account == a.cosmos || account == a.ethStyle, nil
	}

	var nodeKey []byte
	defer func() { zero(nodeKey) }()
	// candidate returns ok == false for a candidate the spec does not define
	// here: rule 2 for an address that is not m/44'/118'/0'/0/i, or a
	// raw-spelling key of a phrase already in canonical form.
	candidate := func(m PQCKeyRuleMatch) (kp pqc.Keypair, ok bool, err error) {
		switch m.Rule {
		case PQCRulePath:
		case PQCRuleRawSpelling:
			if !rawDiffers {
				return pqc.Keypair{}, false, nil
			}
			fallthrough
		default:
			kp, err := DerivePQCKeyByRule(account, phrase, m, opts.AccountIndex)
			return kp, err == nil, err
		}
		if err := checkGeneration(m.Generation); err != nil {
			return pqc.Keypair{}, false, err
		}
		applies, err := pathApplies()
		if err != nil || !applies {
			return pqc.Keypair{}, false, err
		}
		if nodeKey == nil {
			k, err := PQCPathRuleNodeKey(phrase, opts.AccountIndex)
			if err != nil {
				return pqc.Keypair{}, false, err
			}
			nodeKey = k
		}
		kp, err = DerivePQCPathRuleFromNodeKey(account, nodeKey, m.Generation)
		return kp, err == nil, err
	}
	found := func(m PQCKeyRuleMatch, kp pqc.Keypair) ResolvedPQCKey {
		if opts.Cache != nil {
			opts.Cache.Set(account, PQCKeyRuleMatch{Rule: m.Rule, Generation: m.Generation})
		}
		return ResolvedPQCKey{Rule: m.Rule, Generation: m.Generation, Keypair: kp}
	}

	if opts.Cache != nil {
		if cached, ok := opts.Cache.Get(account); ok {
			if kp, ok, err := candidate(cached); err == nil && ok && sameKey(kp.PublicKey, registeredPublicKey) {
				return found(cached, kp), nil
			}
			// The registered key is not the cached one (or the entry is
			// malformed): drop the entry, then search.
			opts.Cache.Delete(account)
		}
	}

	for _, m := range PQCKeySearchOrder() {
		kp, ok, err := candidate(m)
		if err != nil {
			return ResolvedPQCKey{}, err
		}
		if ok && sameKey(kp.PublicKey, registeredPublicKey) {
			return found(m, kp), nil
		}
	}
	a, err := addresses()
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	if account != a.cosmos && account != a.ethStyle && account != a.ethNative {
		return ResolvedPQCKey{}, &PQCAccountIndexMismatchError{Address: account, AccountIndex: opts.AccountIndex}
	}
	return ResolvedPQCKey{}, &PQCKeyNotFoundError{Address: account, Reason: PQCKeyNoMatch}
}

// phraseAddressSet holds the addresses of a phrase at one account index.
type phraseAddressSet struct {
	// cosmos and ethStyle are the m/44'/118'/0'/0/i address in Cosmos and
	// eth-style form: the addresses the path rule is defined for.
	cosmos, ethStyle string
	// ethNative is the eth-native m/44'/60'/0'/0/i address.
	ethNative string
}

// phraseAddresses returns the qor1 addresses of a canonical phrase at
// accountIndex (empty passphrase).
func phraseAddresses(canonical string, accountIndex uint32) (*phraseAddressSet, error) {
	h := accounts.HardenedOffset
	compressed, uncompressed, err := accounts.Secp256k1PublicKeyAtPath(canonical, []uint32{44 + h, 118 + h, 0 + h, 0, accountIndex})
	if err != nil {
		return nil, err
	}
	_, uncompressed60, err := accounts.Secp256k1PublicKeyAtPath(canonical, []uint32{44 + h, 60 + h, 0 + h, 0, accountIndex})
	if err != nil {
		return nil, err
	}
	sha := sha256.Sum256(compressed)
	r := ripemd160.New()
	r.Write(sha[:])
	cosmos, err := qorFromBytes(r.Sum(nil))
	if err != nil {
		return nil, err
	}
	ethStyle, err := qorFromBytes(keccakAddress(uncompressed))
	if err != nil {
		return nil, err
	}
	ethNative, err := qorFromBytes(keccakAddress(uncompressed60))
	if err != nil {
		return nil, err
	}
	return &phraseAddressSet{cosmos: cosmos, ethStyle: ethStyle, ethNative: ethNative}, nil
}

// keccakAddress is the last 20 bytes of Keccak-256 of an uncompressed
// secp256k1 key without its 0x04 prefix.
func keccakAddress(uncompressed []byte) []byte {
	k := sha3.NewLegacyKeccak256()
	k.Write(uncompressed[1:])
	d := k.Sum(nil)
	return d[len(d)-20:]
}

func qorFromBytes(addr []byte) (string, error) {
	enc, err := unified.QoreAddresses("", "0x"+hex.EncodeToString(addr), "")
	if err != nil {
		return "", err
	}
	return enc.Cosmos, nil
}

// ResolvePQCKey reads the key registered for address
// (GET {REST}/qorechain/pqc/v1/account/{address}) and finds which rule and
// generation of phrase produced it (ResolvePQCKeyOffline).
//
// The REST answer is {"found": false} for an account without a key, which
// returns *PQCKeyNotFoundError (PQCKeyNotRegistered). Anything else that is not
// readable (an HTTP error, no "found", no key) is retried once, then returned
// as an error: it is never read as "not registered".
func ResolvePQCKey(ctx context.Context, address, phrase string, opts ResolvePQCKeyOptions) (ResolvedPQCKey, error) {
	account, err := toCosmos(address)
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	if _, err := CanonicalMnemonic(phrase); err != nil {
		return ResolvedPQCKey{}, err
	}
	registered, err := FetchRegisteredPQCPublicKey(ctx, opts.REST, account, opts.HTTPClient)
	if err != nil {
		return ResolvedPQCKey{}, err
	}
	if registered == nil {
		if opts.Cache != nil {
			opts.Cache.Delete(account)
		}
		return ResolvedPQCKey{}, &PQCKeyNotFoundError{Address: account, Reason: PQCKeyNotRegistered}
	}
	return ResolvePQCKeyOffline(account, phrase, registered, ResolvePQCKeyOfflineOptions{
		AccountIndex: opts.AccountIndex,
		Cache:        opts.Cache,
	})
}

// FetchRegisteredPQCPublicKey returns the ML-DSA public key registered for
// address (GET {rest}/qorechain/pqc/v1/account/{address}), or nil with no
// error when the account has none ({"found": false}). A 0x address is read as
// its qor1 form. Unreadable answers are retried once, then returned as an
// error. httpClient may be nil (http.DefaultClient).
func FetchRegisteredPQCPublicKey(ctx context.Context, rest, address string, httpClient *http.Client) ([]byte, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	account, err := toCosmos(address)
	if err != nil {
		return nil, err
	}
	if strings.TrimSpace(rest) == "" {
		return nil, errors.New("a REST base URL is required to read the registered PQC key")
	}
	if httpClient == nil {
		httpClient = http.DefaultClient
	}
	u := strings.TrimRight(rest, "/") + "/qorechain/pqc/v1/account/" + url.PathEscape(account)
	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		if ctx.Err() != nil {
			if lastErr == nil {
				lastErr = ctx.Err()
			}
			break
		}
		pk, registered, err := fetchRegisteredOnce(ctx, httpClient, u)
		if err == nil {
			if !registered {
				return nil, nil
			}
			return pk, nil
		}
		lastErr = err
	}
	return nil, fmt.Errorf("cannot read the registered PQC key of %s: %w", account, lastErr)
}

func fetchRegisteredOnce(ctx context.Context, client *http.Client, u string) ([]byte, bool, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, false, err
	}
	req.Header.Set("Accept", "application/json")
	res, err := client.Do(req)
	if err != nil {
		return nil, false, err
	}
	defer res.Body.Close()
	body, err := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	if err != nil {
		return nil, false, err
	}
	if res.StatusCode < 200 || res.StatusCode > 299 {
		return nil, false, fmt.Errorf("HTTP %d from %s", res.StatusCode, u)
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(body, &obj); err != nil || obj == nil {
		return nil, false, fmt.Errorf(`no "found" field in the answer from %s`, u)
	}
	var found bool
	if raw, ok := obj["found"]; !ok || json.Unmarshal(raw, &found) != nil || bytes.Equal(bytes.TrimSpace(raw), []byte("null")) {
		return nil, false, fmt.Errorf(`no "found" field in the answer from %s`, u)
	}
	if !found {
		return nil, false, nil
	}
	var acct struct {
		PublicKey      *string `json:"public_key"`
		PublicKeyCamel *string `json:"publicKey"`
	}
	if raw, ok := obj["account"]; ok {
		_ = json.Unmarshal(raw, &acct)
	}
	pkText := ""
	switch {
	case acct.PublicKey != nil:
		pkText = *acct.PublicKey
	case acct.PublicKeyCamel != nil:
		pkText = *acct.PublicKeyCamel
	}
	if pkText == "" {
		return nil, false, fmt.Errorf("the answer from %s carries no public key", u)
	}
	pk, err := decodeBase64Any(pkText)
	if err != nil {
		return nil, false, fmt.Errorf("the public key in the answer from %s is not base64", u)
	}
	return pk, true, nil
}

// decodeBase64Any decodes standard or URL-safe base64, padded or not.
func decodeBase64Any(s string) ([]byte, error) {
	std := strings.TrimRight(strings.NewReplacer("-", "+", "_", "/").Replace(s), "=")
	b, err := base64.RawStdEncoding.DecodeString(std)
	if err != nil || len(b) == 0 {
		return nil, errors.New("not base64")
	}
	return b, nil
}

func sameKey(a, b []byte) bool {
	return len(a) == len(b) && subtle.ConstantTimeCompare(a, b) == 1
}

func zero(b []byte) {
	for i := range b {
		b[i] = 0
	}
}
