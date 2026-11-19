package messages

import (
	"encoding/hex"
	"fmt"
	"regexp"
	"strings"

	"cosmossdk.io/math"

	bridgev1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/bridge/v1"
)

// QCB bridge, user side (chain v3.2.9): start and cancel a withdrawal.
//
// Attestor, committee, relayer and governance messages are not offered here.
// Every bridge message needs the signer's hybrid (post-quantum) signature and a
// canonical (lower-case) bech32 address. On mainnet in v3.2.9 the outbound path
// is closed (deposits only); read the route with
// query.RestClient.GetQCBRoutes and its assets with GetQCBAssets(route) before
// withdrawing.

var lowerHex = regexp.MustCompile(`^[0-9a-f]*$`)

// ToQCBHex32 normalises a 32-byte value to the form QoreChain messages carry:
// 64 lower-case hex characters, no "0x". A 20-byte EVM address is left-padded
// with 12 zero bytes (bytes32(uint256(uint160(addr)))).
func ToQCBHex32(value string) (string, error) {
	h := strings.TrimSpace(value)
	if len(h) >= 2 && (h[:2] == "0x" || h[:2] == "0X") {
		h = h[2:]
	}
	h = strings.ToLower(h)
	if !lowerHex.MatchString(h) {
		return "", fmt.Errorf("not hex: %s", value)
	}
	if len(h) == 40 {
		h = strings.Repeat("0", 24) + h
	}
	if len(h) != 64 {
		return "", fmt.Errorf("expected 32 bytes (or a 20-byte EVM address), got %v bytes", float64(len(h))/2)
	}
	return h, nil
}

// QCBHex32FromBytes is ToQCBHex32 for raw bytes: 32 bytes (a Solana account,
// for instance) or a 20-byte EVM address.
func QCBHex32FromBytes(b []byte) (string, error) {
	return ToQCBHex32(hex.EncodeToString(b))
}

// QCBWithdrawParams are the inputs to NewQCBWithdraw.
type QCBWithdrawParams struct {
	// Sender is the account (canonical lower-case bech32).
	Sender string
	// Route is the route name, e.g. "ethereum", "base", "bsc", "solana".
	Route string
	// Token is the asset's token id on the counterparty chain (hex32 or a
	// 20-byte EVM address).
	Token string
	// Recipient is the receiving account on the counterparty chain (hex32 or a
	// 20-byte EVM address; for Solana pass QCBHex32FromBytes of the 32 raw
	// bytes).
	Recipient string
	// Amount is the released amount in the asset's base units, fee excluded,
	// as a decimal integer string.
	Amount string
}

// NewQCBWithdraw builds MsgQCBWithdraw, checking the formats the chain
// enforces.
func NewQCBWithdraw(p QCBWithdrawParams) (*bridgev1.MsgQCBWithdraw, error) {
	amount, ok := math.NewIntFromString(strings.TrimSpace(p.Amount))
	if !ok {
		return nil, fmt.Errorf("amount %q is not an integer", p.Amount)
	}
	if !amount.IsPositive() {
		return nil, fmt.Errorf("amount must be positive")
	}
	if p.Route == "" {
		return nil, fmt.Errorf("route is required")
	}
	if err := requireCanonicalSender(p.Sender, "sender"); err != nil {
		return nil, err
	}
	token, err := ToQCBHex32(p.Token)
	if err != nil {
		return nil, err
	}
	recipient, err := ToQCBHex32(p.Recipient)
	if err != nil {
		return nil, err
	}
	return Bridge.QCBWithdraw(p.Sender, p.Route, token, recipient, amount.String()), nil
}

// NewQCBCancelWithdrawal builds MsgQCBCancelWithdrawal. The withdrawal's sender
// may cancel only while it is pending; the escrow is then refunded. subject is
// the withdrawal's hex32 digest.
func NewQCBCancelWithdrawal(signer, subject string) (*bridgev1.MsgQCBCancelWithdrawal, error) {
	if err := requireCanonicalSender(signer, "signer"); err != nil {
		return nil, err
	}
	s, err := ToQCBHex32(subject)
	if err != nil {
		return nil, err
	}
	return Bridge.QCBCancelWithdrawal(signer, s), nil
}
