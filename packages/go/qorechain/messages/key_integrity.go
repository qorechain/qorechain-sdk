package messages

import (
	"encoding/hex"
	"errors"
	"fmt"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
)

// PQC key registration integrity (chain v3.2.3).
//
// From v3.2.3 the chain refuses a registration that protects nothing, and
// accepts proof that the registrant holds the key's secret:
//   - key_type "classical_only" registers no post-quantum key, and the account
//     could then never sign a transaction again;
//   - an empty public key;
//   - a degenerate ML-DSA-87 key, whose t1 part (every byte after the 32-byte
//     rho) is zero: anyone can forge signatures for it;
//   - proof_of_possession (optional now, to become mandatory): the key's own
//     ML-DSA signature over
//     "qorechain-pqc-pop-v1|<chain-id>|<algorithm>|<account>|<hex(public key)>",
//     lower-case hex, deterministic, empty context.
//
// Also from v3.2.3 an account that already has a key must send register /
// migrate with the hybrid signature (pqcdx.Client.MigratePQCKeyHybrid), a
// rotation or migration to a key the account used before is refused, and none
// of the key-management messages may travel inside authz MsgExec.
//
// proof_of_possession is a new field: a node that does not read it refuses the
// whole transaction when it is set. Set it only once the network reads it:
// pqcdx.ProofOfPossessionWanted asks the protocol feature switch
// "pqc-possession-flag" first and the v3.2.3 applied plan only when the node
// says the switches cannot say.
const (
	// MLDSA87PublicKeyLength is the size of an ML-DSA-87 public key.
	MLDSA87PublicKeyLength = 2592
	// KeyTypeClassicalOnly is the key type the chain refuses from v3.2.3.
	KeyTypeClassicalOnly = "classical_only"
	// ProofOfPossessionDomain prefixes the proof-of-possession sign-bytes.
	ProofOfPossessionDomain = "qorechain-pqc-pop-v1"
)

// IsDegeneratePQCPublicKey reports whether publicKey is an ML-DSA-87 key
// nobody needs a secret for: right length, every byte after rho zero. Keys of
// another length are not judged. It is pqc.IsDegeneratePQCPublicKey.
func IsDegeneratePQCPublicKey(publicKey []byte) bool {
	return pqc.IsDegeneratePQCPublicKey(publicKey)
}

// ValidateRegisteredPQCKey refuses a registration the chain refuses from
// v3.2.3, and a key that fails the chain's key structure rule
// (pqc.HasWeakKeyStructureV2). Not network-gated: such a registration protects nothing, or locks the
// account, on any network.
func ValidateRegisteredPQCKey(keyType string, publicKey []byte) error {
	if keyType == KeyTypeClassicalOnly {
		return fmt.Errorf(`key_type "classical_only" registers no post-quantum key; the account would be unable to sign any transaction afterwards`)
	}
	if len(publicKey) == 0 {
		return fmt.Errorf("a post-quantum public key is required")
	}
	if IsDegeneratePQCPublicKey(publicKey) {
		return fmt.Errorf("the key's t1 part is all zero, so anyone can forge its signatures")
	}
	if pqc.HasWeakKeyStructureV2(pqc.AlgorithmDilithium5, publicKey) {
		return fmt.Errorf("%s", pqc.ErrWeakKeyStructureMsg)
	}
	return nil
}

// ProofOfPossessionSignBytes is what the key being registered signs to prove
// its owner holds the secret. It names the chain, the algorithm, the account
// and the key, so a proof made for one account or chain proves nothing for
// another.
func ProofOfPossessionSignBytes(chainID string, algorithmID uint32, account string, publicKey []byte) ([]byte, error) {
	if chainID == "" {
		return nil, fmt.Errorf("proof of possession: chain id is required")
	}
	if account == "" {
		return nil, fmt.Errorf("proof of possession: account is required")
	}
	return []byte(fmt.Sprintf("%s|%s|%d|%s|%s", ProofOfPossessionDomain, chainID, algorithmID, account, hex.EncodeToString(publicKey))), nil
}

// SignProofOfPossession signs the proof of possession with the key being
// registered (deterministic ML-DSA-87). Set the result as
// MsgRegisterPQCKeyV2.ProofOfPossession - only on a network that has applied
// v3.2.3.
func SignProofOfPossession(chainID, account string, keypair pqc.Keypair) ([]byte, error) {
	bz, err := ProofOfPossessionSignBytes(chainID, uint32(pqc.AlgorithmDilithium5), account, keypair.PublicKey)
	if err != nil {
		return nil, err
	}
	return pqc.PQCSign(keypair.SecretKey, bz)
}

// VerifyProofOfPossession verifies a proof of possession locally, as the chain
// will.
func VerifyProofOfPossession(chainID, account string, publicKey, proof []byte) bool {
	bz, err := ProofOfPossessionSignBytes(chainID, uint32(pqc.AlgorithmDilithium5), account, publicKey)
	if err != nil {
		return false
	}
	return pqc.PQCVerify(publicKey, bz, proof)
}

// ErrProofOfPossessionMismatch is returned (wrapped) when a proof of
// possession does not verify under the key being registered over the
// proof-of-possession bytes for this chain and this account, the message's
// sender: a proof made for another account, chain or key, a proof over other
// bytes (a multisig member's, any other domain) or a corrupted proof. The
// chain would charge the fee and refuse it in the block, so nothing is sent.
// Kind: "pqc_proof_of_possession_mismatch".
var ErrProofOfPossessionMismatch = errors.New("the proof of possession is not for this account, key and message; nothing was sent")

// KindProofOfPossessionMismatch is the stable kind of ErrProofOfPossessionMismatch.
const KindProofOfPossessionMismatch = "pqc_proof_of_possession_mismatch"

// AssertProofOfPossession checks a proof of possession locally, exactly as the
// chain will, before it is sent: it must verify under publicKey over
// ProofOfPossessionSignBytes(chainID, ML-DSA-87, account, publicKey), where
// account is the sender of the message carrying it. It returns an error
// wrapping ErrProofOfPossessionMismatch when it does not.
func AssertProofOfPossession(chainID, account string, publicKey, proof []byte) error {
	if !VerifyProofOfPossession(chainID, account, publicKey, proof) {
		return fmt.Errorf("%w (chain %q, account %s)", ErrProofOfPossessionMismatch, chainID, account)
	}
	return nil
}

// BuildProvePQCKeyPossessionMsg builds MsgProvePQCKeyPossession for address:
// keypair, the account's REGISTERED key, signs the proof-of-possession sign
// bytes (chain chainID, algorithm ML-DSA-87, account address, its own public
// key), the same proof MsgRegisterPQCKeyV2 carries. The chain then marks the
// key possession_proven. It refuses an empty address or chain id and an
// empty or degenerate key. Send the message hybrid-signed by the account.
func BuildProvePQCKeyPossessionMsg(address string, keypair pqc.Keypair, chainID string) (*pqcv1.MsgProvePQCKeyPossession, error) {
	if address == "" {
		return nil, fmt.Errorf("prove key possession: the account address is required")
	}
	if chainID == "" {
		return nil, fmt.Errorf("prove key possession: the chain id is required")
	}
	if err := ValidateRegisteredPQCKey("", keypair.PublicKey); err != nil {
		return nil, fmt.Errorf("prove key possession: %w", err)
	}
	if len(keypair.SecretKey) == 0 {
		return nil, fmt.Errorf("prove key possession: the keypair's secret key is required to sign the proof")
	}
	proof, err := SignProofOfPossession(chainID, address, keypair)
	if err != nil {
		return nil, fmt.Errorf("prove key possession: %w", err)
	}
	// Checked as the chain will: a keypair whose secret key is not its
	// public key's makes a proof the block refuses after charging the fee.
	if err := AssertProofOfPossession(chainID, address, keypair.PublicKey, proof); err != nil {
		return nil, fmt.Errorf("prove key possession: %w", err)
	}
	return Pqc.ProvePQCKeyPossession(address, proof), nil
}
