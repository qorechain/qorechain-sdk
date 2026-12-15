package messages

import (
	"bytes"
	"strings"
	"testing"

	"github.com/cloudflare/circl/sign/mldsa/mldsa87"

	"github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"
	pqcv1 "github.com/qorechain/qorechain-sdk/packages/go/qorechain/proto/qorechain/pqc/v1"
)

const provePossessionTypeURL = "/qorechain.pqc.v1.MsgProvePQCKeyPossession"

func provePossessionKeypair(b byte) pqc.Keypair {
	var seed [mldsa87.SeedSize]byte
	for i := range seed {
		seed[i] = b
	}
	pub, priv := mldsa87.NewKeyFromSeed(&seed)
	pubBytes, _ := pub.MarshalBinary()
	privBytes, _ := priv.MarshalBinary()
	return pqc.Keypair{PublicKey: pubBytes, SecretKey: privBytes}
}

func TestProvePQCKeyPossessionGoldenBytes(t *testing.T) {
	m := Pqc.ProvePQCKeyPossession("qor1abc", []byte{0xde, 0xad, 0xbe})
	got, err := m.Marshal()
	if err != nil {
		t.Fatal(err)
	}
	want := []byte{0x0a, 0x07, 'q', 'o', 'r', '1', 'a', 'b', 'c', 0x12, 0x03, 0xde, 0xad, 0xbe}
	if !bytes.Equal(got, want) {
		t.Fatalf("bytes = %x, want %x", got, want)
	}
	var back pqcv1.MsgProvePQCKeyPossession
	if err := back.Unmarshal(got); err != nil {
		t.Fatal(err)
	}
	if back.Sender != "qor1abc" || !bytes.Equal(back.ProofOfPossession, []byte{0xde, 0xad, 0xbe}) {
		t.Fatalf("round trip: %+v", back)
	}
}

func TestProvePQCKeyPossessionAnyRoundTrip(t *testing.T) {
	m := Pqc.ProvePQCKeyPossession("qor1abc", []byte{0x01, 0x02})
	any, err := PackAny(m)
	if err != nil {
		t.Fatal(err)
	}
	if any.TypeUrl != provePossessionTypeURL {
		t.Fatalf("type url %q", any.TypeUrl)
	}
	back, err := UnpackAny(any)
	if err != nil {
		t.Fatal(err)
	}
	got, ok := back.(*pqcv1.MsgProvePQCKeyPossession)
	if !ok || got.Sender != "qor1abc" || !bytes.Equal(got.ProofOfPossession, []byte{0x01, 0x02}) {
		t.Fatalf("unpacked %#v", back)
	}
}

func TestBuildProvePQCKeyPossessionMsgProofVerifies(t *testing.T) {
	kp := provePossessionKeypair(7)
	const addr, chain = "qor1q9d5ygyqz6ywm5vtu3d9znmj5j6cdhpjlpgzu7", "qorechain-diana"
	m, err := BuildProvePQCKeyPossessionMsg(addr, kp, chain)
	if err != nil {
		t.Fatal(err)
	}
	if m.Sender != addr {
		t.Fatalf("sender %q", m.Sender)
	}
	if !VerifyProofOfPossession(chain, addr, kp.PublicKey, m.ProofOfPossession) {
		t.Fatal("the proof does not verify against the key")
	}
	// The proof is the same bytes MsgRegisterPQCKeyV2 carries.
	reg, err := SignProofOfPossession(chain, addr, kp)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(reg, m.ProofOfPossession) {
		t.Fatal("the proof differs from the registration proof")
	}
	if VerifyProofOfPossession("qorechain-vladi", addr, kp.PublicKey, m.ProofOfPossession) {
		t.Fatal("a proof for one chain must not verify for another")
	}
	if VerifyProofOfPossession(chain, addr, provePossessionKeypair(8).PublicKey, m.ProofOfPossession) {
		t.Fatal("a proof must not verify against another key")
	}
}

func TestBuildProvePQCKeyPossessionMsgRefusals(t *testing.T) {
	kp := provePossessionKeypair(7)
	degenerate := pqc.Keypair{PublicKey: make([]byte, MLDSA87PublicKeyLength), SecretKey: kp.SecretKey}
	for name, c := range map[string]struct {
		addr, chain string
		kp          pqc.Keypair
		want        string
	}{
		"no address":    {"", "qorechain-diana", kp, "address"},
		"no chain id":   {"qor1abc", "", kp, "chain id"},
		"no key":        {"qor1abc", "qorechain-diana", pqc.Keypair{}, "public key"},
		"no secret key": {"qor1abc", "qorechain-diana", pqc.Keypair{PublicKey: kp.PublicKey}, "secret key"},
		"degenerate":    {"qor1abc", "qorechain-diana", degenerate, "t1"},
	} {
		t.Run(name, func(t *testing.T) {
			_, err := BuildProvePQCKeyPossessionMsg(c.addr, c.kp, c.chain)
			if err == nil || !strings.Contains(err.Error(), c.want) {
				t.Fatalf("err = %v, want it to mention %q", err, c.want)
			}
		})
	}
}
