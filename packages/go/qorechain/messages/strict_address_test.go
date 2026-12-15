package messages

import (
	"bytes"
	"testing"

	"github.com/cosmos/cosmos-sdk/types/bech32"
	crossvmv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/crossvm/v1"
	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/utils"
)

func TestEVMWindowStrictAddresses(t *testing.T) {
	sender, _ := bech32.ConvertAndEncode("qor", make([]byte, 20))
	val32, _ := bech32.ConvertAndEncode("qorvaloper", bytes.Repeat([]byte{1}, 32))
	if _, err := NewOpenEVMWindowWithScope(sender, 100, 5, "1000",
		EVMWindowScope{NativeOnly: true, StakingValidators: []string{val32}}); err == nil {
		t.Error("32-byte qorvaloper staking validator accepted")
	}
	sender21, _ := bech32.ConvertAndEncode("qor", make([]byte, 21))
	if _, err := NewOpenEVMWindowWithScope(sender21, 100, 5, "1000", EVMWindowScope{NativeOnly: true}); err == nil {
		t.Error("21-byte sender accepted")
	}
}

func TestCrossVMBridgeTargetStrictContract(t *testing.T) {
	c21, _ := bech32.ConvertAndEncode("qor", make([]byte, 21))
	p := fullCrossVMParams(t)
	p.BridgeAllowedTargets = &[]string{"cosmwasm:" + c21}
	p.BridgeTargetPins = &[]crossvmv1.BridgeTargetPin{}
	if _, err := NewCrossVMUpdateParams("qor1gov", p); err == nil {
		t.Error("21-byte contract accepted as a bridge target")
	} else {
		t.Log(err)
	}
	// The 32-byte contract of fullCrossVMParams stays accepted.
	if _, err := NewCrossVMUpdateParams("qor1gov", fullCrossVMParams(t)); err != nil {
		t.Errorf("32-byte contract refused: %v", err)
	}
}

func TestClassicalKeySenderMustBeAccount(t *testing.T) {
	// A valid compressed key is needed to reach the sender check.
	pub := []byte{0x02, 0x79, 0xbe, 0x66, 0x7e, 0xf9, 0xdc, 0xbb, 0xac, 0x55, 0xa0, 0x62, 0x95, 0xce, 0x87, 0x0b, 0x07,
		0x02, 0x9b, 0xfc, 0xdb, 0x2d, 0xce, 0x28, 0xd9, 0x59, 0xf2, 0x81, 0x5b, 0x16, 0xf8, 0x17, 0x98}
	// Same 20-byte hash as the key's cosmos account, but a validator prefix.
	val, _ := bech32.ConvertAndEncode("qorvaloper", utils.Hash160(pub))
	acc, _ := bech32.ConvertAndEncode("qor", utils.Hash160(pub))
	if m, err := ValidateClassicalKeyForSender(acc, pub); err != nil || m != ClassicalKeyCosmos {
		t.Fatalf("account sender: %v %v", m, err)
	}
	if _, err := ValidateClassicalKeyForSender(val, pub); err == nil {
		t.Error("qorvaloper sender accepted")
	}
}
