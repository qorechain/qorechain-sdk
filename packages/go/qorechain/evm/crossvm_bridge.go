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
//
// From chain v3.3.0 a contract that wants to be called back by the chain below
// its call (a swap or flash-loan callback from a CosmWasm contract or an SVM
// program) uses its own selector,
// executeCrossVMCallWithCallback(uint8 targetVM, string targetContract, bytes payload)
// (selector 0xe152b7a0, same arguments and answer, targetVM 1 or 2). Setting
// bit 0x80 in targetVM on executeCrossVMCall (0x81, 0x82) is refused there as an
// unknown VM, so EncodeCrossVMCall refuses it too. Use the callback selector
// only from a contract written to be reentered.
//
// The precompile answers only once governance opens it: it is closed on
// mainnet at the v3.3.0 upgrade and opens through a separate governance vote.

// Bridge target VM numbers.
const (
	BridgeTargetVMCosmWasm uint8 = 1
	BridgeTargetVMSVM      uint8 = messages.CrossVMBridgeTargetVMSVM
)

// ExecuteCrossVMCallSignature is the bridge precompile's function signature.
const ExecuteCrossVMCallSignature = "executeCrossVMCall(uint8,string,bytes)"

// ExecuteCrossVMCallWithCallbackSignature is the bridge's callback method
// (chain v3.3.0).
const ExecuteCrossVMCallWithCallbackSignature = "executeCrossVMCallWithCallback(uint8,string,bytes)"

// The bridge selectors: 0x3c11078c and 0xe152b7a0.
var (
	ExecuteCrossVMCallSelector             = selector(ExecuteCrossVMCallSignature)
	ExecuteCrossVMCallWithCallbackSelector = selector(ExecuteCrossVMCallWithCallbackSignature)
)

// CrossVMTargetVMBitCallback is the bit older callers set in targetVM to ask
// for a callback. From chain v3.3.0 it is refused on executeCrossVMCall.
const CrossVMTargetVMBitCallback uint8 = 0x80

// Kinds of CrossVMTargetVMError.
const (
	// CrossVMKindCallbackBit: targetVM has bit 0x80 set on executeCrossVMCall.
	CrossVMKindCallbackBit = "crossvm_callback_bit"
	// CrossVMKindCallbackTargetVM: the callback method takes targetVM 1 or 2 only.
	CrossVMKindCallbackTargetVM = "crossvm_callback_target_vm"
)

// CrossVMTargetVMError is returned by EncodeCrossVMCall and
// EncodeCrossVMCallWithCallback for a target VM the network refuses.
type CrossVMTargetVMError struct {
	// Kind is CrossVMKindCallbackBit or CrossVMKindCallbackTargetVM.
	Kind     string
	TargetVM uint8
}

func (e *CrossVMTargetVMError) Error() string {
	if e.Kind == CrossVMKindCallbackBit {
		return fmt.Sprintf("targetVM %#x sets bit 0x80, which the network refuses on executeCrossVMCall from v3.3.0; "+
			"call executeCrossVMCallWithCallback with targetVM 1 (CosmWasm) or 2 (SVM) instead", e.TargetVM)
	}
	return fmt.Sprintf("executeCrossVMCallWithCallback takes targetVM 1 (CosmWasm) or 2 (SVM), got %#x", e.TargetVM)
}

// EncodeCrossVMCall returns the calldata of executeCrossVMCall(targetVM,
// targetContract, payload). It refuses a targetVM with bit 0x80 set
// (CrossVMKindCallbackBit): a callback is asked for with
// EncodeCrossVMCallWithCallback.
func EncodeCrossVMCall(targetVM uint8, targetContract string, payload []byte) ([]byte, error) {
	if targetVM&CrossVMTargetVMBitCallback != 0 {
		return nil, &CrossVMTargetVMError{Kind: CrossVMKindCallbackBit, TargetVM: targetVM}
	}
	return encodeBridgeCall(ExecuteCrossVMCallSelector, targetVM, targetContract, payload), nil
}

// EncodeCrossVMCallWithCallback returns the calldata of
// executeCrossVMCallWithCallback(targetVM, targetContract, payload) (chain
// v3.3.0, selector 0xe152b7a0). targetVM is 1 (CosmWasm) or 2 (SVM). Below the
// network's callback switch the selector is refused as an unknown method.
func EncodeCrossVMCallWithCallback(targetVM uint8, targetContract string, payload []byte) ([]byte, error) {
	if targetVM != BridgeTargetVMCosmWasm && targetVM != BridgeTargetVMSVM {
		return nil, &CrossVMTargetVMError{Kind: CrossVMKindCallbackTargetVM, TargetVM: targetVM}
	}
	return encodeBridgeCall(ExecuteCrossVMCallWithCallbackSelector, targetVM, targetContract, payload), nil
}

// EncodeExecuteCrossVMCall returns the calldata of
// executeCrossVMCall(targetVM, targetContract, payload) without checking
// targetVM. Prefer EncodeCrossVMCall, which refuses the callback bit 0x80 the
// network refuses from v3.3.0.
func EncodeExecuteCrossVMCall(targetVM uint8, targetContract string, payload []byte) []byte {
	return encodeBridgeCall(ExecuteCrossVMCallSelector, targetVM, targetContract, payload)
}

func encodeBridgeCall(sel []byte, targetVM uint8, targetContract string, payload []byte) []byte {
	str := []byte(targetContract)
	strTail := append(encodeUint(big.NewInt(int64(len(str)))), rightPad32(str)...)
	out := make([]byte, 0, 4+3*wordSize+len(strTail)+wordSize+len(rightPad32(payload)))
	out = append(out, sel...)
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
	return bridgeSVMData(ExecuteCrossVMCallSelector, program, accounts, data)
}

// BridgeSVMCallbackData is BridgeSVMCallData for
// executeCrossVMCallWithCallback(2, program, payload) (chain v3.3.0): the
// calling contract may be called back by the program below its call.
func BridgeSVMCallbackData(program string, accounts []messages.SVMInstructionAccount, data []byte) ([]byte, error) {
	return bridgeSVMData(ExecuteCrossVMCallWithCallbackSelector, program, accounts, data)
}

func bridgeSVMData(sel []byte, program string, accounts []messages.SVMInstructionAccount, data []byte) ([]byte, error) {
	if !messages.IsCanonicalSVMProgram(program) {
		return nil, fmt.Errorf("%q is not the canonical base58 spelling of a 32-byte program address", program)
	}
	payload, err := messages.EncodeCrossVMSVMInstruction(accounts, data)
	if err != nil {
		return nil, err
	}
	return encodeBridgeCall(sel, BridgeTargetVMSVM, program, payload), nil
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

// BridgeSVMCallbackMsg is BridgeSVMCallMsg with the callback method
// (BridgeSVMCallbackData).
func BridgeSVMCallbackMsg(from, program string, accounts []messages.SVMInstructionAccount, data []byte) (CallMsg, error) {
	calldata, err := BridgeSVMCallbackData(program, accounts, data)
	if err != nil {
		return CallMsg{}, err
	}
	return CallMsg{From: from, To: normalizeHexAddr(CrossVMBridgeAddress), Data: calldata, Value: big.NewInt(0)}, nil
}

// DecodeBridgeAnswer decodes the answer of either bridge method (ABI bytes) to the callee's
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
