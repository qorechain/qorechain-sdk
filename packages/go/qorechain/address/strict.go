package address

import (
	"encoding/hex"
	"fmt"

	"github.com/btcsuite/btcd/btcutil/bech32"
)

// The bech32 human-readable prefixes QoreChain uses for each address kind.
const (
	// AccountPrefix is the prefix of account addresses ("qor1...").
	AccountPrefix = "qor"
	// ValidatorPrefix is the prefix of validator operator addresses
	// ("qorvaloper1...").
	ValidatorPrefix = "qorvaloper"
	// ConsensusPrefix is the prefix of validator consensus addresses
	// ("qorvalcons1...").
	ConsensusPrefix = "qorvalcons"
)

// decodeStrict decodes a BIP-173 bech32 string (bech32 checksum, not
// bech32m; all lower or all upper case) and checks its prefix and payload
// length. kind names the address kind in errors.
func decodeStrict(addr, kind, prefix string, lengths ...int) ([]byte, error) {
	want := fmt.Sprint(lengths[0])
	if len(lengths) == 2 {
		want = fmt.Sprintf("%d or %d", lengths[0], lengths[1])
	}
	hrp, words, version, err := bech32.DecodeGeneric(addr)
	if err == nil && version != bech32.Version0 {
		err = fmt.Errorf("not a bech32 checksum")
	}
	if err != nil {
		return nil, fmt.Errorf("invalid %s address %q: want bech32 with prefix %q: %v", kind, addr, prefix, err)
	}
	data, err := bech32.ConvertBits(words, 5, 8, false)
	if err != nil {
		return nil, fmt.Errorf("invalid %s address %q: bad bech32 payload: %v", kind, addr, err)
	}
	if hrp != prefix {
		return nil, fmt.Errorf("invalid %s address %q: want prefix %q, got prefix %q (%d bytes)", kind, addr, prefix, hrp, len(data))
	}
	for _, n := range lengths {
		if len(data) == n {
			return data, nil
		}
	}
	return nil, fmt.Errorf("invalid %s address %q: want prefix %q and %s bytes, got %d bytes", kind, addr, prefix, want, len(data))
}

// ValidateAccountAddress checks that addr is a bech32 account address
// ("qor1...", all lower or all upper case, valid checksum) whose payload is 20
// bytes (a key-derived account) or 32 bytes (a CosmWasm contract or other
// module-derived account). It returns the payload bytes.
func ValidateAccountAddress(addr string) ([]byte, error) {
	return decodeStrict(addr, "account", AccountPrefix, 20, 32)
}

// ValidateValidatorAddress checks that addr is a bech32 validator operator
// address ("qorvaloper1...") with a 20-byte payload and returns the payload.
func ValidateValidatorAddress(addr string) ([]byte, error) {
	return decodeStrict(addr, "validator", ValidatorPrefix, 20)
}

// ValidateConsensusAddress checks that addr is a bech32 validator consensus
// address ("qorvalcons1...") with a 20-byte payload and returns the payload.
func ValidateConsensusAddress(addr string) ([]byte, error) {
	return decodeStrict(addr, "consensus", ConsensusPrefix, 20)
}

// IsValidAccountAddress reports whether ValidateAccountAddress accepts addr.
func IsValidAccountAddress(addr string) bool {
	_, err := ValidateAccountAddress(addr)
	return err == nil
}

// IsValidValidatorAddress reports whether ValidateValidatorAddress accepts
// addr.
func IsValidValidatorAddress(addr string) bool {
	_, err := ValidateValidatorAddress(addr)
	return err == nil
}

// IsValidConsensusAddress reports whether ValidateConsensusAddress accepts
// addr.
func IsValidConsensusAddress(addr string) bool {
	_, err := ValidateConsensusAddress(addr)
	return err == nil
}

// QorToEvm converts a "qor1..." account address with a 20-byte payload to
// the matching lower-case "0x" EVM address (the same 20 bytes). A 32-byte
// account (such as a CosmWasm contract) has no EVM form and is refused.
func QorToEvm(addr string) (string, error) {
	data, err := decodeStrict(addr, "account", AccountPrefix, 20)
	if err != nil {
		return "", err
	}
	return "0x" + hex.EncodeToString(data), nil
}

// EvmToQor converts a 20-byte EVM address (40 hex digits, with or without
// "0x", any case) to the matching "qor1..." account address.
func EvmToQor(evmAddr string) (string, error) {
	body := stripHexPrefix(evmAddr)
	b, err := hex.DecodeString(body)
	if err != nil || body == "" {
		return "", fmt.Errorf("invalid EVM address %q: not hex", evmAddr)
	}
	if len(b) != 20 {
		return "", fmt.Errorf("invalid EVM address %q: want 20 bytes, got %d", evmAddr, len(b))
	}
	return BytesToBech32(b, AccountPrefix)
}
