package pqcdx

import (
	"strings"
	"testing"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
)

func TestMigrateRefusesDegenerateNewKey(t *testing.T) {
	c := New(testSigner(t), Options{})
	degenerate := make([]byte, pqc.MLDSA87PublicKeyLength)
	for i := 0; i < 32; i++ {
		degenerate[i] = 7
	}
	_, err := c.BuildMigratePQCKey(MigrateOptions{
		NewPublicKey: degenerate,
		OldSignature: []byte{0xaa},
		NewSignature: []byte{0xbb},
	})
	if err == nil || !strings.Contains(err.Error(), "t1") {
		t.Fatalf("degenerate new key not refused: %v", err)
	}
}
