package authenticator

import (
	"errors"
	"fmt"
	"math/big"
	"strconv"
	"strings"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
)

// AuthorizationTextHeader is the first line of every readable authorization.
const AuthorizationTextHeader = "QoreChain authorization v1"

// Protocol feature switches under which a linked key signs the readable
// authorization instead of the bare digest.
const (
	// FeatureEthSignReadable covers a 20-byte address key (MetaMask).
	FeatureEthSignReadable = "aa-eth-sign-typed"
	// FeatureEd25519SignReadable covers an ed25519 key (Phantom).
	FeatureEd25519SignReadable = "aa-ed25519-sign-readable"
)

var weiPerQOR = new(big.Int).Exp(big.NewInt(10), big.NewInt(18), nil)

// FormatWeiAsQOR renders a decimal wei string (empty is 0) as
// "<QOR> QOR (<wei> wei)", e.g. "1.5 QOR (1500000000000000000 wei)".
func FormatWeiAsQOR(value string) (string, error) {
	wei := new(big.Int)
	if value != "" {
		if _, ok := wei.SetString(value, 10); !ok || wei.Sign() < 0 {
			return "", fmt.Errorf("authenticator: value %q is not a decimal wei amount", value)
		}
	}
	whole, frac := new(big.Int).QuoRem(wei, weiPerQOR, new(big.Int))
	s := whole.String()
	if frac.Sign() != 0 {
		digits := frac.String()
		s += "." + strings.TrimRight(strings.Repeat("0", 18-len(digits))+digits, "0")
	}
	return s + " QOR (" + wei.String() + " wei)", nil
}

func authorizationText(action, chainID, account string, details []string, digest [32]byte) string {
	lines := append([]string{
		AuthorizationTextHeader,
		"action: " + action,
		"chain: " + chainID,
		"account: " + account,
	}, details...)
	return strings.Join(append(lines, "digest: 0x"+hexLower(digest[:])), "\n")
}

// CosmosAuthorizationText is the readable authorization for a MsgExecuteCosmos,
// byte for byte as the chain rebuilds it. account is the account the key is
// linked to, amount the canonical coins string, and digest the
// CosmosAuthSignBytes of the same fields. A MetaMask key signs it with
// personal_sign.
func CosmosAuthorizationText(chainID, account, to, amount string, nonce uint64, digest [32]byte) string {
	return authorizationText("send", chainID, account, []string{
		"to: " + to,
		"amount: " + amount,
		"nonce: " + strconv.FormatUint(nonce, 10),
	}, digest)
}

// EVMAuthorizationText is the readable authorization for a MsgExecuteEVM, byte
// for byte as the chain rebuilds it. to is the message's string (empty for a
// contract creation), value decimal wei, and digest the EVM digest of the same
// fields in the version the network verifies (EVMAuthDigestVersion).
func EVMAuthorizationText(chainID, account, to, value string, data []byte, gasLimit, nonce uint64, digest [32]byte) (string, error) {
	shown, err := FormatWeiAsQOR(value)
	if err != nil {
		return "", err
	}
	action, toLine := "evm call", to
	if to == "" {
		action, toLine = "evm deploy", "none (contract creation)"
	}
	dataLine := "none"
	if n := len(data); n > 0 {
		dataLine = fmt.Sprintf("%d bytes, starts 0x%s", n, hexLower(data[:min(n, 4)]))
	}
	return authorizationText(action, chainID, account, []string{
		"to: " + toLine,
		"value: " + shown,
		"data: " + dataLine,
		"gas limit: " + strconv.FormatUint(gasLimit, 10),
		"nonce: " + strconv.FormatUint(nonce, 10),
	}, digest), nil
}

// AuthorizationIsReadable reports whether the network asks this linked key to
// sign the readable authorization; false means the bare 32-byte digest. A
// network refuses the form it does not ask for, so when it cannot be asked the
// result is an error and nothing is guessed. A 33-byte secp256k1 key always
// signs the digest.
func AuthorizationIsReadable(rest FeatureChecker, scheme string, pubkey []byte) (bool, error) {
	var name string
	switch {
	case scheme == "secp256k1" && len(pubkey) == 33:
		return false, nil
	case scheme == "secp256k1" && len(pubkey) == 20:
		name = FeatureEthSignReadable
	case scheme == "ed25519" && len(pubkey) == 32:
		name = FeatureEd25519SignReadable
	default:
		return false, fmt.Errorf("authenticator: unknown linked key: scheme %q, %d bytes", scheme, len(pubkey))
	}
	st, err := rest.ProtocolFeatureStatus(name)
	switch st {
	case query.FeatureStatusEnabled:
		return true, nil
	case query.FeatureStatusDisabled, query.FeatureStatusNotServed:
		return false, nil
	}
	if err == nil {
		err = errors.New("protocol_features: no answer")
	}
	return false, fmt.Errorf("authenticator: the network could not be asked what a linked key must sign: %w", err)
}
