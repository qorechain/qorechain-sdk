// Package authenticator rebuilds - BYTE-FOR-BYTE - the sign-bytes that
// QoreChain's x/abstractaccount and x/pqc modules re-derive on-chain for the
// v3.1.85 authenticator lanes and same-algorithm PQC key rotation.
//
// v3.1.84 introduced the SVM authenticator lane; v3.1.85 adds two more lanes so a
// linked external key (a Phantom ed25519 key or an EVM secp256k1 key) can spend
// from the ONE unified PQC-required account under least-privilege, spend-limited,
// revocable terms - via a relayer, WITHOUT the external key ever producing an
// ML-DSA co-signature:
//
//   - EVM lane - MsgExecuteEVM:    an EVM call/transfer from the account's 0x addr.
//   - Native lane - MsgExecuteCosmos: a bank send from the account (Cosmos).
//
// The relayer submits + pays fees (its own hybrid-PQC signature satisfies the ante
// on the envelope); the authenticator's signature over the domain-separated,
// replay-bound sign-bytes IS the authorization. The digests here are rebuilt
// byte-for-byte from the chain (x/abstractaccount/types/{evm,cosmos}_sign.go) - a
// mismatch is rejected on-chain (codespace abstractaccount, code 11 replay / 10
// permission / 5 spending-limit / 6 session-expired).
//
// The composers that carry these signatures live in the messages package
// (messages.AbstractAccount.ExecuteEVM / ExecuteCosmos, messages.Pqc.RotatePQCKey).
package authenticator

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/cloudflare/circl/sign/mldsa/mldsa87"
	"golang.org/x/crypto/sha3"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/accounts"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/unified"
)

// Sign-bytes domain-separation prefixes (must match the chain byte-for-byte).
const (
	evmAuthPrefix    = "qorechain-evm-auth-v1"
	evmAuthPrefixV2  = "qorechain-evm-auth-v2"
	cosmosAuthPrefix = "qorechain-cosmos-auth-v1"
	rotatePrefix     = "qorechain-pqc-rotate-v1"
)

// Derivation scheme identifiers for RotatePQCKeyMsgFromMnemonic.
const (
	// DerivationCanonical is the SDK/wallet-adapter address-bound derivation:
	// ML-DSA-87 seeded keygen of shake256("qorechain:pqc:v1|"+account+"|"+mnemonic).
	DerivationCanonical = "adapter"
	// DerivationLegacy is the chain-bridge/faucet-api derivation: ML-DSA-87 seeded
	// keygen of shake256(mnemonic, 32).
	DerivationLegacy = "bridge"
	// DerivationRawSpelling is the address-bound derivation over the phrase
	// exactly as typed (no case or spacing normalisation): ML-DSA-87 seeded
	// keygen of shake256("qorechain:pqc:v1|"+account+"|"+phraseAsTyped). It is
	// only valid as the OLD key of a rotation (see RotateRawSpellingToCanonical).
	DerivationRawSpelling = "raw-spelling"
)

// be64 returns the 8-byte big-endian encoding of n (chain's binary.BigEndian).
func be64(n uint64) []byte {
	b := make([]byte, 8)
	binary.BigEndian.PutUint64(b, n)
	return b
}

// lp returns the length-prefixed field BE64(len(b)) ‖ b.
func lp(b []byte) []byte {
	out := make([]byte, 0, 8+len(b))
	out = append(out, be64(uint64(len(b)))...)
	out = append(out, b...)
	return out
}

func hexLower(b []byte) string { return hex.EncodeToString(b) }

// EVMAuthSignBytes rebuilds the 32-byte digest the chain re-derives for a
// MsgExecuteEVM (types.EVMAuthSignBytes):
//
//	sha256( "qorechain-evm-auth-v1"
//	        ‖ LP(chainID) ‖ LP(account) ‖ LP(pubkey)
//	        ‖ LP(to) ‖ LP(value) ‖ LP(data) ‖ BE64(nonce) )
//
// to is the 0x-hex recipient string, value the decimal wei (aqor) string, data
// the raw calldata, pubkey the authenticator's raw public key (32 bytes for
// ed25519). Returns the 32-byte digest the wallet signs.
//
// NONCE: the per-authenticator sequence for (account, pubkey), a counter the chain
// keeps for each linked key, starting at 0 and incremented by each successful
// MsgExecuteEVM. It is NOT the account's EVM nonce or Cosmos sequence (the chain
// checks this counter since v3.2.0). Read it with query.RestClient.GetAuthNonce
// (chain v3.2.4); a mismatch is refused with abstractaccount code 11.
func EVMAuthSignBytes(chainID, account string, pubkey []byte, to, value string, data []byte, nonce uint64) [32]byte {
	body := make([]byte, 0, 256)
	body = append(body, []byte(evmAuthPrefix)...)
	body = append(body, lp([]byte(chainID))...)
	body = append(body, lp([]byte(account))...)
	body = append(body, lp(pubkey)...)
	body = append(body, lp([]byte(to))...)
	body = append(body, lp([]byte(value))...)
	body = append(body, lp(data)...)
	body = append(body, be64(nonce)...)
	return sha256.Sum256(body)
}

// EVMAuthSignBytesV2 is the v2 digest of a MsgExecuteEVM (chain v3.2.3,
// abstractaccount-hardening): EVMAuthSignBytes under its own domain tag with
// the call's gas limit appended,
//
//	sha256( "qorechain-evm-auth-v2"
//	        ‖ LP(chainID) ‖ LP(account) ‖ LP(pubkey)
//	        ‖ LP(to) ‖ LP(value) ‖ LP(data) ‖ BE64(nonce) ‖ BE64(gasLimit) )
//
// v1 left the gas limit to whoever relayed the message. The chain verifies
// exactly one form per block: v1 before the abstractaccount-hardening switch
// is on (the v3.2.3 upgrade on mainnet and testnet), v2 from it (see
// EVMAuthDigestVersion). gasLimit must be non-zero: the chain refuses 0.
func EVMAuthSignBytesV2(chainID, account string, pubkey []byte, to, value string, data []byte, nonce, gasLimit uint64) ([32]byte, error) {
	if gasLimit == 0 {
		return [32]byte{}, errors.New("authenticator: gasLimit must be set (non-zero): the v2 digest binds it and the chain refuses 0")
	}
	body := make([]byte, 0, 264)
	body = append(body, []byte(evmAuthPrefixV2)...)
	body = append(body, lp([]byte(chainID))...)
	body = append(body, lp([]byte(account))...)
	body = append(body, lp(pubkey)...)
	body = append(body, lp([]byte(to))...)
	body = append(body, lp([]byte(value))...)
	body = append(body, lp(data)...)
	body = append(body, be64(nonce)...)
	body = append(body, be64(gasLimit)...)
	return sha256.Sum256(body), nil
}

// UpgradeChecker reports whether a network has applied an upgrade plan; a
// *query.RestClient satisfies it.
type UpgradeChecker interface {
	IsUpgradeApplied(plan string) (bool, error)
}

// FeatureChecker reads one protocol feature switch of a network; a
// *query.RestClient satisfies it.
type FeatureChecker interface {
	ProtocolFeatureStatus(name string) (query.FeatureStatus, error)
}

// FeatureEVMAuthV2 is the protocol feature switch that moves MsgExecuteEVM to
// the v2 digest (EVMAuthSignBytesV2).
const FeatureEVMAuthV2 = query.FeatureAbstractAccountHardening

// EVMAuthDigest versions, as EVMAuthDigestVersion returns them.
const (
	EVMAuthDigestV1 = "v1"
	EVMAuthDigestV2 = "v2"
)

// EVMAuthDigestTTL is how long a network's digest answer is trusted, per REST
// URL. Only answers are cached, never errors.
const EVMAuthDigestTTL = 60 * time.Second

type evmDigestEntry struct {
	version string
	expires time.Time
}

var (
	evmDigestMu    sync.Mutex
	evmDigestCache = map[string]evmDigestEntry{}
	// evmDigestNow is the clock of the cache (tests).
	evmDigestNow = time.Now
)

// ClearEVMAuthDigestCache forgets every cached digest answer (tests, network
// switches).
func ClearEVMAuthDigestCache() {
	evmDigestMu.Lock()
	evmDigestCache = map[string]evmDigestEntry{}
	evmDigestMu.Unlock()
}

// EVMAuthDigestVersion returns the MsgExecuteEVM digest the network verifies
// now, EVMAuthDigestV1 or EVMAuthDigestV2.
//
//   - When rest also reads protocol feature switches (FeatureChecker, as a
//     *query.RestClient does), FeatureEVMAuthV2 decides first: listed and
//     enabled is v2, listed and disabled is v1, with no applied_plan request.
//     This covers a fork, a fresh devnet or a fest chain that runs the new
//     rules with no upgrade plan applied.
//   - When the node answers definitively that the switches cannot say (HTTP
//     404, HTTP 501 / gateway code 12, an empty list, or the switch not
//     listed), or rest reads no switches: v2 once the network has applied
//     v3.2.3, v1 before.
//   - Any other failure of the features query (transport error, timeout,
//     HTTP 429 or 5xx other than 501, a body that is not the expected JSON)
//     is an error, with no applied_plan request: the network could not be
//     asked, and the other form is refused, so nothing is guessed. Pass an
//     explicit version to ResolveEVMAuthDigestVersion instead.
//
// When rest has a BaseURL (a *query.RestClient does), a successful answer is
// cached per REST URL for EVMAuthDigestTTL; errors are never cached.
func EVMAuthDigestVersion(rest UpgradeChecker) (string, error) {
	key := ""
	if b, ok := rest.(interface{ BaseURL() string }); ok {
		key = strings.TrimRight(b.BaseURL(), "/")
	}
	if key != "" {
		evmDigestMu.Lock()
		e, ok := evmDigestCache[key]
		evmDigestMu.Unlock()
		if ok && evmDigestNow().Before(e.expires) {
			return e.version, nil
		}
	}
	v, err := evmDigestVersion(rest)
	if err != nil {
		return "", err
	}
	if key != "" {
		evmDigestMu.Lock()
		evmDigestCache[key] = evmDigestEntry{version: v, expires: evmDigestNow().Add(EVMAuthDigestTTL)}
		evmDigestMu.Unlock()
	}
	return v, nil
}

func evmDigestVersion(rest UpgradeChecker) (string, error) {
	if fc, ok := rest.(FeatureChecker); ok {
		st, err := fc.ProtocolFeatureStatus(FeatureEVMAuthV2)
		switch st {
		case query.FeatureStatusEnabled:
			return EVMAuthDigestV2, nil
		case query.FeatureStatusDisabled:
			return EVMAuthDigestV1, nil
		case query.FeatureStatusNotServed:
			// Fall back to the applied plan below.
		default:
			if err == nil {
				err = errors.New("protocol_features: no answer")
			}
			return "", fmt.Errorf("authenticator: the network could not be asked which MsgExecuteEVM digest "+
				"it verifies (%v); nothing is guessed: retry, or pass an explicit version (%q or %q) "+
				"to ResolveEVMAuthDigestVersion", err, EVMAuthDigestV1, EVMAuthDigestV2)
		}
	}
	ok, err := rest.IsUpgradeApplied(query.ChainUpgradeV3_2_3)
	if err != nil {
		return "", err
	}
	if ok {
		return EVMAuthDigestV2, nil
	}
	return EVMAuthDigestV1, nil
}

// ResolveEVMAuthDigestVersion returns requested when it is EVMAuthDigestV1
// or EVMAuthDigestV2, with no network access. Empty or "auto" asks the node
// at restURL with EVMAuthDigestVersion (features first, cached answers). A
// nil httpClient uses the query package's default client.
func ResolveEVMAuthDigestVersion(restURL, requested string, httpClient *http.Client) (string, error) {
	switch strings.ToLower(strings.TrimSpace(requested)) {
	case EVMAuthDigestV1:
		return EVMAuthDigestV1, nil
	case EVMAuthDigestV2:
		return EVMAuthDigestV2, nil
	case "", "auto":
	default:
		return "", fmt.Errorf("authenticator: unknown MsgExecuteEVM digest version %q (want %q, %q or auto)",
			requested, EVMAuthDigestV1, EVMAuthDigestV2)
	}
	if strings.TrimSpace(restURL) == "" {
		return "", fmt.Errorf("authenticator: no REST URL to ask which MsgExecuteEVM digest the network verifies; "+
			"pass %q or %q explicitly", EVMAuthDigestV1, EVMAuthDigestV2)
	}
	return EVMAuthDigestVersion(query.NewRestClient(strings.TrimSpace(restURL), httpClient))
}

// CosmosAuthSignBytes rebuilds the 32-byte digest the chain re-derives for a
// MsgExecuteCosmos (types.CosmosAuthSignBytes):
//
//	sha256( "qorechain-cosmos-auth-v1"
//	        ‖ LP(chainID) ‖ LP(account) ‖ LP(pubkey)
//	        ‖ LP(to) ‖ LP(amount) ‖ BE64(nonce) )
//
// to is the bech32 recipient, amount the canonical sdk.Coins string (sorted, e.g.
// "100uqor"). Returns the 32-byte digest.
//
// NONCE: the per-authenticator sequence for (account, pubkey) - a store counter
// distinct from the account's own sequence, incremented on each Native-lane spend.
// Read it with query.RestClient.GetAuthNonce (chain v3.2.4).
func CosmosAuthSignBytes(chainID, account string, pubkey []byte, to, amount string, nonce uint64) [32]byte {
	body := make([]byte, 0, 256)
	body = append(body, []byte(cosmosAuthPrefix)...)
	body = append(body, lp([]byte(chainID))...)
	body = append(body, lp([]byte(account))...)
	body = append(body, lp(pubkey)...)
	body = append(body, lp([]byte(to))...)
	body = append(body, lp([]byte(amount))...)
	body = append(body, be64(nonce)...)
	return sha256.Sum256(body)
}

// RotationSignBytes returns the domain-separated STRING both the old and the new
// key sign for a MsgRotatePQCKey (types.RotationSignBytes):
//
//	"qorechain-pqc-rotate-v1|<chainID>|<algorithmID>|<account>|<oldHex>|<newHex>"
//
// oldPub/newPub are rendered as lowercase hex. Sign utf8(this string).
func RotationSignBytes(chainID string, algorithmID uint32, account string, oldPub, newPub []byte) string {
	return rotatePrefix + "|" + chainID + "|" + strconv.FormatUint(uint64(algorithmID), 10) + "|" +
		account + "|" + hexLower(oldPub) + "|" + hexLower(newPub)
}

// RotationResult is the output of RotatePQCKeyMsgFromMnemonic: the dual-signed
// MsgRotatePQCKey plus both derived keypairs (the new keypair is what the wallet
// signs with AFTER the rotation lands). Treat the SecretKeys as secrets.
type RotationResult struct {
	Msg        *pqcv1.MsgRotatePQCKey
	OldKeypair pqc.Keypair
	NewKeypair pqc.Keypair
}

// RotatePQCKeyMsgFromMnemonic builds a MsgRotatePQCKey that rotates an account's
// ML-DSA-87 key (SAME algorithm) from one derivation to another - the canonical
// use is migrating a LEGACY chain-bridge key (shake256(mnemonic)) to the canonical
// address-bound key (shake256("qorechain:pqc:v1|"+account+"|"+mnemonic)), so a
// wallet whose key was registered by a backend can move to the standard
// derivation. Both keys dual-sign the domain-separated rotation bytes.
//
// The returned message must be broadcast BY the account, hybrid-cosigned with the
// OLD key (still the registered key until the rotation lands). oldDerivation /
// newDerivation are DerivationLegacy ("bridge"), DerivationRawSpelling
// ("raw-spelling", old key only) or DerivationCanonical ("adapter").
func RotatePQCKeyMsgFromMnemonic(account, mnemonic, chainID string, algorithmID uint32, oldDerivation, newDerivation string) (RotationResult, error) {
	// The sender and the account in the rotation sign-bytes use the canonical
	// lower-case bech32 form too, so an upper-case or 0x input builds the same
	// message the canonical input does (and a 0x sender is never emitted).
	account, err := toCosmos(account)
	if err != nil {
		return RotationResult{}, err
	}
	// The legacy derivation is deprecated for NEW keys (as in the chain CLI); it
	// stays valid as the OLD key of a rotation.
	if newDerivation == DerivationLegacy || newDerivation == "mnemonic-only" {
		return RotationResult{}, fmt.Errorf("the legacy (bridge) derivation is deprecated for new keys: rotate to the address-bound derivation (%q); a legacy key can still be the OLD key of a rotation", DerivationCanonical)
	}
	if newDerivation == DerivationRawSpelling {
		return RotationResult{}, fmt.Errorf("the raw-spelling derivation cannot be the new key: rotate to the canonical derivation (%q)", DerivationCanonical)
	}
	oldKp, err := derivePQCByScheme(oldDerivation, account, mnemonic)
	if err != nil {
		return RotationResult{}, err
	}
	newKp, err := derivePQCByScheme(newDerivation, account, mnemonic)
	if err != nil {
		return RotationResult{}, err
	}
	if hexLower(oldKp.PublicKey) == hexLower(newKp.PublicKey) {
		return RotationResult{}, errors.New("old and new derivations produce the same key - rotation would be a no-op")
	}
	sb := []byte(RotationSignBytes(chainID, algorithmID, account, oldKp.PublicKey, newKp.PublicKey))
	oldSig, err := pqc.PQCSign(oldKp.SecretKey, sb)
	if err != nil {
		return RotationResult{}, fmt.Errorf("sign with old key: %w", err)
	}
	newSig, err := pqc.PQCSign(newKp.SecretKey, sb)
	if err != nil {
		return RotationResult{}, fmt.Errorf("sign with new key: %w", err)
	}
	msg := messages.Pqc.RotatePQCKey(account, oldKp.PublicKey, newKp.PublicKey, oldSig, newSig)
	return RotationResult{Msg: msg, OldKeypair: oldKp, NewKeypair: newKp}, nil
}

// DerivePQCLegacy exposes the LEGACY (chain-bridge) PQC derivation for a mnemonic:
// ML-DSA-87 seeded keygen of shake256([]byte(mnemonic), 32).
//
// Deprecated: for new keys. It is not bound to the account, so one mnemonic
// yields one key for every account. Keep using it only to recover, or rotate
// away from, a key that was registered this way (RotatePQCKeyMsgFromMnemonic).
func DerivePQCLegacy(mnemonic string) (pqc.Keypair, error) {
	return pqcFromSeed(shake256([]byte(mnemonic), 32))
}

// derivePQCByScheme resolves the requested derivation. Canonical ("adapter", "")
// is the SDK's address-bound derivation; legacy ("bridge", "mnemonic-only") is the
// chain-bridge derivation.
func derivePQCByScheme(scheme, account, mnemonic string) (pqc.Keypair, error) {
	switch scheme {
	case DerivationLegacy, "mnemonic-only":
		return DerivePQCLegacy(mnemonic)
	case DerivationCanonical, "":
		return derivePQCCanonical(account, mnemonic)
	case DerivationRawSpelling:
		return DerivePQCRawSpelling(account, mnemonic)
	default:
		return pqc.Keypair{}, fmt.Errorf("unknown derivation %q (use adapter|bridge|raw-spelling)", scheme)
	}
}

// DerivePQCCanonical returns the account's recoverable ML-DSA-87 keypair: the
// address-bound derivation the SDKs and the wallet adapter use, from the same
// mnemonic as the account. This is the key to register with pqcdx.
func DerivePQCCanonical(account, mnemonic string) (pqc.Keypair, error) {
	return derivePQCCanonical(account, mnemonic)
}

// derivePQCCanonical is the SDK/wallet-adapter address-bound derivation. It
// resolves account (any of the three address encodings) to its canonical bech32
// form, then seeds ML-DSA-87 keygen from shake256("qorechain:pqc:v1|"+cosmos+"|"+mnemonic),
// matching qorechain/unified.DeriveUnifiedAccount.
func derivePQCCanonical(account, mnemonic string) (pqc.Keypair, error) {
	cosmos, err := toCosmos(account)
	if err != nil {
		return pqc.Keypair{}, err
	}
	phrase, err := CanonicalMnemonic(mnemonic)
	if err != nil {
		return pqc.Keypair{}, err
	}
	return pqcFromSeed(shake256([]byte("qorechain:pqc:v1|"+cosmos+"|"+phrase), 32))
}

// DerivePQCRawSpelling returns the PQC keypair an account got when it was
// created from the phrase exactly as typed, before the SDK put the phrase in
// its canonical form: ML-DSA-87 seeded keygen of
// shake256("qorechain:pqc:v1|"+account+"|"+mnemonic) over the raw string, with
// no case, spacing or Unicode normalisation. The classical address is the same
// either way. Use it only to recover, or rotate away from, such a key
// (RotateRawSpellingToCanonical); new keys use DerivePQCCanonical.
//
// The phrase must still be a valid BIP-39 phrase once canonicalised, so a
// mistyped phrase is refused. account may be a bech32 or 0x address, as in
// DerivePQCCanonical.
func DerivePQCRawSpelling(account, mnemonic string) (pqc.Keypair, error) {
	cosmos, err := toCosmos(account)
	if err != nil {
		return pqc.Keypair{}, err
	}
	if _, err := CanonicalMnemonic(mnemonic); err != nil {
		return pqc.Keypair{}, err
	}
	return pqcFromSeed(shake256([]byte("qorechain:pqc:v1|"+cosmos+"|"+mnemonic), 32))
}

// DetectedDerivation names the derivation that produced a registered PQC key
// (DetectPQCDerivation's answer).
type DetectedDerivation string

// DetectPQCDerivation answers.
const (
	// DetectedCanonical: the registered key is DerivePQCCanonical's key.
	DetectedCanonical DetectedDerivation = "canonical"
	// DetectedRawSpelling: the registered key is DerivePQCRawSpelling's key
	// (rotate it with RotateRawSpellingToCanonical).
	DetectedRawSpelling DetectedDerivation = "raw-spelling"
	// DetectedLegacy: the registered key is DerivePQCLegacy's key (rotate it
	// with RotatePQCKeyMsgFromMnemonic from DerivationLegacy).
	DetectedLegacy DetectedDerivation = "legacy"
	// DetectedUnknown: none of the derivations from this phrase gives the key.
	DetectedUnknown DetectedDerivation = "unknown"
)

// DetectPQCDerivation tells which derivation of mnemonic (the phrase as the
// user typed it) produced registered, the PQC public key registered on chain
// for account. The canonical key is checked first, then the raw-spelling key,
// then the legacy key; DetectedUnknown means none of them matches. An invalid
// phrase or account returns an error.
func DetectPQCDerivation(registered []byte, account, mnemonic string) (DetectedDerivation, error) {
	canonical, err := derivePQCCanonical(account, mnemonic)
	if err != nil {
		return DetectedUnknown, err
	}
	if bytes.Equal(registered, canonical.PublicKey) {
		return DetectedCanonical, nil
	}
	raw, err := DerivePQCRawSpelling(account, mnemonic)
	if err != nil {
		return DetectedUnknown, err
	}
	if bytes.Equal(registered, raw.PublicKey) {
		return DetectedRawSpelling, nil
	}
	legacy, err := DerivePQCLegacy(mnemonic)
	if err != nil {
		return DetectedUnknown, err
	}
	if bytes.Equal(registered, legacy.PublicKey) {
		return DetectedLegacy, nil
	}
	return DetectedUnknown, nil
}

// RotateRawSpellingToCanonical builds the MsgRotatePQCKey that moves an account
// from the key derived from the phrase exactly as typed (DerivePQCRawSpelling)
// to the canonical key (DerivePQCCanonical). It is RotatePQCKeyMsgFromMnemonic
// from DerivationRawSpelling to DerivationCanonical, so both keys dual-sign
// the rotation bytes and the message must be broadcast by the account,
// hybrid-cosigned with the old (raw-spelling) key. It refuses a phrase that is
// already in canonical form, because both keys are then the same.
func RotateRawSpellingToCanonical(account, mnemonic, chainID string, algorithmID uint32) (RotationResult, error) {
	phrase, err := CanonicalMnemonic(mnemonic)
	if err != nil {
		return RotationResult{}, err
	}
	if phrase == mnemonic {
		return RotationResult{}, errors.New("the phrase is already in canonical form, so the raw-spelling key is the canonical key: nothing to rotate")
	}
	return RotatePQCKeyMsgFromMnemonic(account, mnemonic, chainID, algorithmID, DerivationRawSpelling, DerivationCanonical)
}

// CanonicalMnemonic returns the one form of a BIP-39 phrase the PQC derivation
// hashes: Unicode NFKD, lower case, words separated by single spaces, no leading
// or trailing whitespace. It is checked against the English wordlist and
// checksum, so a phrase typed with different case or spacing gives the same key
// as in the TypeScript, Python, Java and Rust SDKs, and a mistyped one is
// refused instead of giving a different key. The phrase is never put in the
// error.
//
// It is accounts.CanonicalMnemonic.
func CanonicalMnemonic(mnemonic string) (string, error) {
	return accounts.CanonicalMnemonic(mnemonic)
}

// toCosmos normalizes an account address (bech32 "qor1…" or 0x EVM) to its
// canonical bech32 cosmos form so the canonical derivation domain matches the
// unified account. A 0x EVM address is re-encoded to its bech32 form; any other
// form is validated (and normalized) through unified.QoreAddresses.
func toCosmos(account string) (string, error) {
	if len(account) >= 2 && (account[:2] == "0x" || account[:2] == "0X") {
		enc, err := unified.QoreAddresses("", account, "")
		if err != nil {
			return "", err
		}
		return enc.Cosmos, nil
	}
	enc, err := unified.QoreAddresses(account, "", "")
	if err != nil {
		return "", fmt.Errorf("cannot resolve account %q to a bech32 cosmos address: %w", account, err)
	}
	return enc.Cosmos, nil
}

// pqcFromSeed runs ML-DSA-87 (Dilithium-5) seeded keygen from a 32-byte seed -
// identical to qorechain/unified.pqcFromSeed.
func pqcFromSeed(seed []byte) (pqc.Keypair, error) {
	if len(seed) != mldsa87.SeedSize {
		return pqc.Keypair{}, fmt.Errorf("pqc seed must be %d bytes, got %d", mldsa87.SeedSize, len(seed))
	}
	var s [mldsa87.SeedSize]byte
	copy(s[:], seed)
	pub, priv := mldsa87.NewKeyFromSeed(&s)
	pubBytes, err := pub.MarshalBinary()
	if err != nil {
		return pqc.Keypair{}, err
	}
	privBytes, err := priv.MarshalBinary()
	if err != nil {
		return pqc.Keypair{}, err
	}
	return pqc.Keypair{PublicKey: pubBytes, SecretKey: privBytes}, nil
}

func shake256(data []byte, n int) []byte {
	out := make([]byte, n)
	sha3.ShakeSum256(out, data)
	return out
}
