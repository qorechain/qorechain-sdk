package authenticator

import (
	"encoding/json"
	"fmt"
	"strings"

	dcrsecp "github.com/decred/dcrd/dcrec/secp256k1/v4"
	dcrecdsa "github.com/decred/dcrd/dcrec/secp256k1/v4/ecdsa"
	"golang.org/x/crypto/sha3"
)

// The EIP-712 form of the readable authorization (eth_signTypedData_v4), the
// alternative a 20-byte address key (MetaMask) may sign instead of the
// personal_sign text under the network's FeatureEthSignReadable switch:
//
//	domain:  EIP712Domain(string name,string version), name "QoreChain",
//	         version "1" (no chainId: the chain id is a field of the message,
//	         so the wallet signs it on any network)
//	primary: QoreChainAuthorization(string action,string chain,string account,string details,bytes32 digest)
//
// details is the detail lines of the readable text joined by "\n", and digest
// the same 32-byte digest the text ends with.
const (
	AuthorizationTypedDomainName    = "QoreChain"
	AuthorizationTypedDomainVersion = "1"
	AuthorizationTypedPrimaryType   = "QoreChainAuthorization"
)

const (
	authorizationTypedDomainType = "EIP712Domain(string name,string version)"
	authorizationTypedStructType = "QoreChainAuthorization(string action,string chain,string account,string details,bytes32 digest)"
)

// AuthorizationTypedData is the message of the EIP-712 readable authorization.
type AuthorizationTypedData struct {
	Action  string
	Chain   string
	Account string
	// Details is the detail lines joined by "\n" (for example
	// "to: qor1...\namount: 1000uqor\nnonce: 3").
	Details string
	Digest  [32]byte
}

func keccak(parts ...[]byte) [32]byte {
	h := sha3.NewLegacyKeccak256()
	for _, p := range parts {
		h.Write(p)
	}
	var out [32]byte
	copy(out[:], h.Sum(nil))
	return out
}

func keccakString(s string) []byte {
	h := keccak([]byte(s))
	return h[:]
}

// Hash is the EIP-712 hash keccak256(0x19 0x01 ‖ domainSeparator ‖
// hashStruct(message)) that eth_signTypedData_v4 signs, as the chain
// recomputes it.
func (td AuthorizationTypedData) Hash() [32]byte {
	domain := keccak(keccakString(authorizationTypedDomainType), keccakString(AuthorizationTypedDomainName),
		keccakString(AuthorizationTypedDomainVersion))
	structHash := keccak(keccakString(authorizationTypedStructType), keccakString(td.Action), keccakString(td.Chain),
		keccakString(td.Account), keccakString(td.Details), td.Digest[:])
	return keccak([]byte{0x19, 0x01}, domain[:], structHash[:])
}

// JSON is the eth_signTypedData_v4 payload (domain, types, primaryType,
// message) for a wallet: MetaMask's eth_signTypedData_v4 takes it as is.
func (td AuthorizationTypedData) JSON() ([]byte, error) {
	type field struct {
		Name string `json:"name"`
		Type string `json:"type"`
	}
	return json.Marshal(map[string]any{
		"domain": map[string]string{"name": AuthorizationTypedDomainName, "version": AuthorizationTypedDomainVersion},
		"types": map[string][]field{
			"EIP712Domain": {{"name", "string"}, {"version", "string"}},
			AuthorizationTypedPrimaryType: {
				{"action", "string"}, {"chain", "string"}, {"account", "string"}, {"details", "string"}, {"digest", "bytes32"},
			},
		},
		"primaryType": AuthorizationTypedPrimaryType,
		"message": map[string]string{
			"action": td.Action, "chain": td.Chain, "account": td.Account, "details": td.Details,
			"digest": "0x" + hexLower(td.Digest[:]),
		},
	})
}

// typedDataFromText splits a readable authorization text (authorizationText)
// back into its typed-data fields.
func typedDataFromText(text string, digest [32]byte) AuthorizationTypedData {
	lines := strings.Split(text, "\n")
	// header, action, chain, account, details..., digest
	td := AuthorizationTypedData{
		Action:  strings.TrimPrefix(lines[1], "action: "),
		Chain:   strings.TrimPrefix(lines[2], "chain: "),
		Account: strings.TrimPrefix(lines[3], "account: "),
		Details: strings.Join(lines[4:len(lines)-1], "\n"),
		Digest:  digest,
	}
	return td
}

// CosmosAuthorizationTypedData is the EIP-712 form of CosmosAuthorizationText
// (a MsgExecuteCosmos): the same fields and digest.
func CosmosAuthorizationTypedData(chainID, account, to, amount string, nonce uint64, digest [32]byte) AuthorizationTypedData {
	return typedDataFromText(CosmosAuthorizationText(chainID, account, to, amount, nonce, digest), digest)
}

// EVMAuthorizationTypedData is the EIP-712 form of EVMAuthorizationText (a
// MsgExecuteEVM): the same fields and digest.
func EVMAuthorizationTypedData(chainID, account, to, value string, data []byte, gasLimit, nonce uint64, digest [32]byte) (AuthorizationTypedData, error) {
	text, err := EVMAuthorizationText(chainID, account, to, value, data, gasLimit, nonce, digest)
	if err != nil {
		return AuthorizationTypedData{}, err
	}
	return typedDataFromText(text, digest), nil
}

// EthPersonalSignHash is the EIP-191 personal_sign hash of msg, the hash a
// 20-byte address key signs for the readable authorization text.
func EthPersonalSignHash(msg []byte) [32]byte {
	var out [32]byte
	copy(out[:], eip191Digest(msg))
	return out
}

// SignAuthorizationTypedData signs td the way MetaMask eth_signTypedData_v4
// does, for a linked key that is the 20-byte Ethereum address of privateKey.
// It returns the address and the 65-byte r||s||v signature (v = 27 or 28),
// the signature MsgExecuteCosmos / MsgExecuteEVM carry.
func SignAuthorizationTypedData(privateKey []byte, td AuthorizationTypedData) (ethAddress, signature []byte, err error) {
	if len(privateKey) != 32 {
		return nil, nil, fmt.Errorf("authenticator: secp256k1 private key must be 32 bytes, got %d", len(privateKey))
	}
	priv := dcrsecp.PrivKeyFromBytes(privateKey)
	h := td.Hash()
	compact := dcrecdsa.SignCompact(priv, h[:], false) // [27+recid] || r || s
	out := make([]byte, 65)
	copy(out[:64], compact[1:])
	out[64] = compact[0]
	return ethAddressOf(priv.PubKey()), out, nil
}
