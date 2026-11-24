package messages

import (
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"regexp"
	"strings"

	"github.com/mr-tron/base58"

	crossvmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/crossvm/v1"
)

// Cross-VM calls into SVM programs.
//
// Two pieces:
//
//   - The payload format of a call into an SVM program, used both by a native
//     MsgCrossVMCall with target_vm "svm" and, from chain v3.2.10, by an EVM
//     contract or account calling the bridge precompile 0x0901 with target VM 2
//     (evm.BridgeSVMCallData):
//
//     BE64(n) || n x [ address(32) || flags(1) ] || BE64(len(data)) || data
//
//     with flags = 1 (signer) | 2 (writable). The chain refuses unknown flag
//     bits, short or trailing bytes. Only the caller's own address may be a
//     signer; the chain checks that, not this encoder.
//
//   - The governance side of the chain v3.2.10 EVM bridge to the SVM: the
//     bridge calls only programs on the crossvm allowlist ("svm:<program>"),
//     each pinned to its code hash and last deploy slot unless the program may
//     be listed unpinned. query.RestClient.GetBridgeSVMProgram reads what a
//     proposal needs and BridgeSVMAllowlistEntry turns it into the allowlist
//     entry and pin.

// CrossVMBridgeTargetVMSVM is the bridge precompile's target VM number for the
// SVM (executeCrossVMCall(2, program, payload)).
const CrossVMBridgeTargetVMSVM = 2

// SVM account flags in a cross-VM instruction payload.
const (
	SVMAccountFlagSigner   byte = 1
	SVMAccountFlagWritable byte = 2
)

// SVMBridgeBuiltinPrograms are the programs the SVM runtime runs natively
// (System, SPL Token, associated token, Memo, address lookup tables). The
// bridge lists them unpinned only, and the chain refuses them in strict CPI
// mode.
var SVMBridgeBuiltinPrograms = []string{
	"11111111111111111111111111111111",
	"TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
	"ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL",
	"MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr",
	"AddressLookupTab1e1111111111111111111111111",
}

// IsSVMBridgeBuiltinProgram reports whether program (base58) is one of
// SVMBridgeBuiltinPrograms.
func IsSVMBridgeBuiltinProgram(program string) bool {
	for _, p := range SVMBridgeBuiltinPrograms {
		if p == program {
			return true
		}
	}
	return false
}

// SVMInstructionAccount is one account an SVM instruction may touch. To encode,
// give the address as 32 raw bytes (Address) or base58 (AddressBase58), or
// both when they agree. A decoded account carries both forms.
type SVMInstructionAccount struct {
	Address       []byte
	AddressBase58 string
	IsSigner      bool
	IsWritable    bool
}

func (a SVMInstructionAccount) flags() byte {
	var f byte
	if a.IsSigner {
		f |= SVMAccountFlagSigner
	}
	if a.IsWritable {
		f |= SVMAccountFlagWritable
	}
	return f
}

// EncodeCrossVMSVMInstruction encodes the payload of a cross-VM call into an
// SVM program (the chain's EncodeCrossVMInstruction).
func EncodeCrossVMSVMInstruction(accounts []SVMInstructionAccount, data []byte) ([]byte, error) {
	out := make([]byte, 8, 8+len(accounts)*33+8+len(data))
	binary.BigEndian.PutUint64(out, uint64(len(accounts)))
	for i, a := range accounts {
		addr, err := svmAddress32(a.Address, a.AddressBase58)
		if err != nil {
			return nil, fmt.Errorf("accounts[%d]: %w", i, err)
		}
		out = append(out, addr...)
		out = append(out, a.flags())
	}
	out = binary.BigEndian.AppendUint64(out, uint64(len(data)))
	return append(out, data...), nil
}

// EncodeCrossVMSVMInstructionHex is EncodeCrossVMSVMInstruction as 0x hex.
func EncodeCrossVMSVMInstructionHex(accounts []SVMInstructionAccount, data []byte) (string, error) {
	p, err := EncodeCrossVMSVMInstruction(accounts, data)
	if err != nil {
		return "", err
	}
	return "0x" + hex.EncodeToString(p), nil
}

// DecodeCrossVMSVMInstruction decodes a payload the way the chain does: every
// length checked against what remains, unknown flag bits and trailing bytes
// refused.
func DecodeCrossVMSVMInstruction(payload []byte) ([]SVMInstructionAccount, []byte, error) {
	if len(payload) < 8 {
		return nil, nil, fmt.Errorf("payload too short for the account count")
	}
	n := binary.BigEndian.Uint64(payload)
	rest := len(payload) - 8
	if n > uint64(rest/33) {
		return nil, nil, fmt.Errorf("payload declares %d accounts but carries at most %d", n, rest/33)
	}
	accounts := make([]SVMInstructionAccount, 0, n)
	at := 8
	for i := 0; i < int(n); i++ {
		flags := payload[at+32]
		if flags&^(SVMAccountFlagSigner|SVMAccountFlagWritable) != 0 {
			return nil, nil, fmt.Errorf("account %d has unknown flag bits set: %08b", i, flags)
		}
		addr := append([]byte(nil), payload[at:at+32]...)
		accounts = append(accounts, SVMInstructionAccount{
			Address:       addr,
			AddressBase58: base58.Encode(addr),
			IsSigner:      flags&SVMAccountFlagSigner != 0,
			IsWritable:    flags&SVMAccountFlagWritable != 0,
		})
		at += 33
	}
	if len(payload)-at < 8 {
		return nil, nil, fmt.Errorf("payload too short for the data length")
	}
	length := binary.BigEndian.Uint64(payload[at:])
	at += 8
	if length != uint64(len(payload)-at) {
		return nil, nil, fmt.Errorf("payload declares %d data bytes but carries %d", length, len(payload)-at)
	}
	return accounts, append([]byte{}, payload[at:]...), nil
}

// svmAddress32 resolves an SVM address given raw, as base58, or both.
func svmAddress32(raw []byte, b58 string) ([]byte, error) {
	if b58 == "" {
		if len(raw) != 32 {
			return nil, fmt.Errorf("an SVM address is 32 bytes, got %d", len(raw))
		}
		return raw, nil
	}
	dec, err := base58.Decode(b58)
	if err != nil {
		return nil, fmt.Errorf("SVM address %q is not base58", b58)
	}
	if len(dec) != 32 {
		return nil, fmt.Errorf("an SVM address is 32 bytes, got %d", len(dec))
	}
	if len(raw) > 0 && string(raw) != string(dec) {
		return nil, fmt.Errorf("the raw and base58 forms name different addresses")
	}
	return dec, nil
}

// IsCanonicalSVMProgram reports whether program is the canonical base58
// spelling of a 32-byte address.
func IsCanonicalSVMProgram(program string) bool {
	b, err := base58.Decode(program)
	return err == nil && len(b) == 32 && base58.Encode(b) == program
}

// BridgeSVMTarget returns the allowlist entry of an SVM program,
// "svm:<canonical base58>".
func BridgeSVMTarget(program string) (string, error) {
	if !IsCanonicalSVMProgram(program) {
		return "", fmt.Errorf("%q is not the canonical base58 spelling of a 32-byte program address", program)
	}
	return "svm:" + program, nil
}

// BridgeSVMProgram is what GET /qorechain/crossvm/v1/bridge_svm_program/{program}
// answers (chain v3.2.10); see query.RestClient.GetBridgeSVMProgram.
type BridgeSVMProgram struct {
	Found bool
	// Builtin marks a built-in program (System, SPL Token, ATA, Memo): listed
	// unpinned only.
	Builtin bool
	// UpgradeAuthority is base58; empty when the program is immutable.
	UpgradeAuthority string
	// CodeHash is the SHA-256 of the program's runnable code, lower-case hex.
	CodeHash   string
	DeploySlot uint64
	// UnpinnedAllowed reports whether the program may be listed without a pin.
	UnpinnedAllowed bool
	// Target is the allowlist entry, "svm:<program>".
	Target string
	// ABI is "builtin", "solana" or "legacy". A legacy-ABI program cannot be
	// listed.
	ABI string
}

// BridgeSVMPinMode chooses whether BridgeSVMAllowlistEntry pins the program.
type BridgeSVMPinMode string

const (
	// BridgeSVMPinAuto (also the empty value) pins every program except a
	// built-in one.
	BridgeSVMPinAuto BridgeSVMPinMode = "auto"
	// BridgeSVMPinned forces a pin.
	BridgeSVMPinned BridgeSVMPinMode = "pinned"
	// BridgeSVMUnpinned lists the program without a pin.
	BridgeSVMUnpinned BridgeSVMPinMode = "unpinned"
)

var codeHashHex = regexp.MustCompile(`^[0-9a-f]{64}$`)

// BridgeSVMAllowlistEntry turns a bridge program query answer into the
// allowlist entry and, unless the program is listed unpinned, its pin (nil
// otherwise). It refuses what the chain would refuse: a program that does not
// exist, a legacy-ABI program, a pinned built-in, an unpinned program that may
// not be listed unpinned.
func BridgeSVMAllowlistEntry(info BridgeSVMProgram, mode BridgeSVMPinMode) (string, *crossvmv1.BridgeTargetPin, error) {
	if !info.Found {
		return "", nil, fmt.Errorf("the address names no deployed or built-in SVM program")
	}
	if info.ABI == "legacy" {
		return "", nil, fmt.Errorf("%s: a legacy-ABI program cannot be listed on the bridge", info.Target)
	}
	var pinned bool
	switch mode {
	case "", BridgeSVMPinAuto:
		pinned = !info.Builtin
	case BridgeSVMPinned:
		pinned = true
	case BridgeSVMUnpinned:
		pinned = false
	default:
		return "", nil, fmt.Errorf("unknown pin mode %q (auto, pinned or unpinned)", mode)
	}
	if !pinned {
		if !info.UnpinnedAllowed {
			return "", nil, fmt.Errorf("%s: may not be listed unpinned (upgradable by a key other than governance)", info.Target)
		}
		return info.Target, nil, nil
	}
	if info.Builtin {
		return "", nil, fmt.Errorf("%s: a built-in program is listed unpinned only", info.Target)
	}
	h := strings.ToLower(info.CodeHash)
	if !codeHashHex.MatchString(h) {
		return "", nil, fmt.Errorf("%s: the query returned no 32-byte code hash", info.Target)
	}
	hash, _ := hex.DecodeString(h)
	return info.Target, &crossvmv1.BridgeTargetPin{
		Target:        info.Target,
		CodeID:        0,
		HistoryLen:    0,
		SVMCodeHash:   hash,
		SVMDeploySlot: info.DeploySlot,
	}, nil
}
