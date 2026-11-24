package evm

import (
	"fmt"
	"math/big"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

// The cross-VM bridge precompile 0x0901:
// executeCrossVMCall(uint8 targetVM, string targetContract, bytes payload) returns (bytes).
//
// Target VM 1 is CosmWasm. From chain v3.2.10, target VM 2 is the SVM: an EVM
// contract (acting as itself) or an account (within its SVM window's bridge
// budget, messages.OpenSVMWindowParams.BridgeMaxTxs) calls a program on the
// crossvm allowlist. The payload is an SVM instruction with its accounts
// (messages.EncodeCrossVMSVMInstruction); the answer is the program's return
// data as ABI bytes (DecodeBridgeAnswer). A refusal reverts with an
// Error(string) reason.
//
// The call is synchronous, carries no value, and may not be a STATICCALL or a
// DELEGATECALL. An account caller also needs a live EVM window that lists
// 0x0901.

// Bridge target VM numbers.
const (
	BridgeTargetVMCosmWasm uint8 = 1
	BridgeTargetVMSVM      uint8 = messages.CrossVMBridgeTargetVMSVM
)

// ExecuteCrossVMCallSignature is the bridge precompile's function signature.
const ExecuteCrossVMCallSignature = "executeCrossVMCall(uint8,string,bytes)"

// EncodeExecuteCrossVMCall returns the calldata of
// executeCrossVMCall(targetVM, targetContract, payload).
func EncodeExecuteCrossVMCall(targetVM uint8, targetContract string, payload []byte) []byte {
	str := []byte(targetContract)
	strTail := append(encodeUint(big.NewInt(int64(len(str)))), rightPad32(str)...)
	out := make([]byte, 0, 4+3*wordSize+len(strTail)+wordSize+len(rightPad32(payload)))
	out = append(out, selector(ExecuteCrossVMCallSignature)...)
	out = append(out, encodeUint(big.NewInt(int64(targetVM)))...)
	out = append(out, encodeUint(big.NewInt(3*wordSize))...)                     // offset of the string
	out = append(out, encodeUint(big.NewInt(int64(3*wordSize+len(strTail))))...) // offset of the bytes
	out = append(out, strTail...)
	out = append(out, encodeUint(big.NewInt(int64(len(payload))))...)
	out = append(out, rightPad32(payload)...)
	return out
}

// BridgeSVMCallData returns the calldata of executeCrossVMCall(2, program,
// payload) for a call into the SVM program program (canonical base58) with the
// given accounts and instruction data (chain v3.2.10).
func BridgeSVMCallData(program string, accounts []messages.SVMInstructionAccount, data []byte) ([]byte, error) {
	if !messages.IsCanonicalSVMProgram(program) {
		return nil, fmt.Errorf("%q is not the canonical base58 spelling of a 32-byte program address", program)
	}
	payload, err := messages.EncodeCrossVMSVMInstruction(accounts, data)
	if err != nil {
		return nil, err
	}
	return EncodeExecuteCrossVMCall(BridgeTargetVMSVM, program, payload), nil
}

// BridgeSVMCallMsg returns a call to the bridge precompile for a direct bridge
// call from an account (from may be empty): to 0x0901, no value (the bridge
// refuses one). Contracts call
// IQoreCrossVM(0x0901).executeCrossVMCall(2, program, payload) with the payload
// from messages.EncodeCrossVMSVMInstruction.
func BridgeSVMCallMsg(from, program string, accounts []messages.SVMInstructionAccount, data []byte) (CallMsg, error) {
	calldata, err := BridgeSVMCallData(program, accounts, data)
	if err != nil {
		return CallMsg{}, err
	}
	return CallMsg{From: from, To: normalizeHexAddr(CrossVMBridgeAddress), Data: calldata, Value: big.NewInt(0)}, nil
}

// DecodeBridgeAnswer decodes the bridge's answer (ABI bytes) to the callee's
// raw return data.
func DecodeBridgeAnswer(ret []byte) ([]byte, error) {
	off, err := decodeUint(ret, 0)
	if err != nil {
		return nil, fmt.Errorf("decode bridge answer: %w", err)
	}
	if !off.IsInt64() || off.Int64()%wordSize != 0 || off.Int64() > int64(len(ret)) {
		return nil, fmt.Errorf("decode bridge answer: bad offset %s", off)
	}
	at := int(off.Int64()) / wordSize
	n, err := decodeUint(ret, at)
	if err != nil {
		return nil, fmt.Errorf("decode bridge answer: %w", err)
	}
	start := (at + 1) * wordSize
	if !n.IsInt64() || n.Int64() > int64(len(ret)-start) {
		return nil, fmt.Errorf("decode bridge answer: length %s exceeds the return data", n)
	}
	return append([]byte{}, ret[start:start+int(n.Int64())]...), nil
}
