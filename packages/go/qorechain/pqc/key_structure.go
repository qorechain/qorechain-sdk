package pqc

import (
	"github.com/cloudflare/circl/sign/mldsa/mldsa87"
	"golang.org/x/crypto/sha3"
)

// The chain's key structure rule (versions 1 and 2), checked locally.
//
// An honest key generation gives a public vector whose coefficients are spread
// over their whole range. The chain refuses a public key whose vector does not
// look like that, wherever it takes a key in: registration, rotation,
// migration, a key embedded in a hybrid signature, multisig members and KEM
// keys. The SDK applies the same rule before it registers, rotates to, embeds,
// verifies against or encapsulates to a key, so a refusal comes before any
// transaction is sent.
//
// Version 1, per polynomial of the public vector:
//   - ML-DSA-87 / ML-DSA-65 (FIPS 204), pk = rho(32) || t1, t1 packed as 10-bit
//     little-endian coefficients, 4 per 5 bytes: at least 64 of the 256
//     coefficients lie in [64, 959];
//   - ML-KEM-1024 (FIPS 203), t_hat = the first 4 x 384 bytes, 12-bit
//     coefficients: at least 64 of the 256 lie in [208, 3120].
//
// Version 2 adds, per polynomial:
//   - ML-DSA: at least 64 of the 256 t1 coefficients lie in [64, 447] or
//     [576, 959];
//   - ML-DSA-87 only: the structure probe (StructureProbeSignatureMLDSA87 over
//     KeyStructureProbeMessage) must not verify;
//   - ML-KEM-1024: t = NTT^-1(t_hat) (FIPS 203 Algorithm 10) has at least 64
//     coefficients whose centred value (in (-q/2, q/2]) is above 208 in
//     absolute value.
//
// An honest key fails either version with probability below 1e-62: key
// generation never needs to retry.

// AlgorithmMLDSA65 is ML-DSA-65 (FIPS 204), used by the chain for
// post-quantum consensus keys; only the key structure rule judges it here.
const AlgorithmMLDSA65 = 3

// ErrWeakKeyStructureMsg is the refusal text of the rule, as the chain words it.
const ErrWeakKeyStructureMsg = "the key's public vector is not the shape an honest key generation produces " +
	"(a polynomial has fewer than 64 of 256 coefficients in the expected range, or the key accepts the structure probe signature)"

// KeyStructureProbeMessage is the fixed message the structure probe is
// tried on (pure ML-DSA, empty context).
var KeyStructureProbeMessage = []byte("qorechain pqc key structure probe v2")

const (
	ksMinCoeffs      = 64
	ksPolyCoeffs     = 256
	ksT1PolyBytes    = 320
	ksMLDSA65Public  = mldsa87RhoLength + 6*ksT1PolyBytes
	ksMLKEMQ         = 3329
	ksTHatPolyBytes  = 384
	ksMLKEM1024Polys = 4
	ksMLKEM1024Pub   = ksMLKEM1024Polys*ksTHatPolyBytes + 32
)

func unpackT1Poly(b []byte) [ksPolyCoeffs]uint16 {
	var c [ksPolyCoeffs]uint16
	for i, j := 0, 0; i < ksT1PolyBytes; i, j = i+5, j+4 {
		c[j] = uint16(b[i]) | uint16(b[i+1]&0x03)<<8
		c[j+1] = uint16(b[i+1]>>2) | uint16(b[i+2]&0x0f)<<6
		c[j+2] = uint16(b[i+2]>>4) | uint16(b[i+3]&0x3f)<<4
		c[j+3] = uint16(b[i+3]>>6) | uint16(b[i+4])<<2
	}
	return c
}

func unpackTHatPoly(b []byte) [ksPolyCoeffs]uint32 {
	var c [ksPolyCoeffs]uint32
	for i, j := 0, 0; i < ksTHatPolyBytes; i, j = i+3, j+2 {
		c[j] = uint32(b[i]) | uint32(b[i+1]&0x0f)<<8
		c[j+1] = uint32(b[i+1]>>4) | uint32(b[i+2])<<4
	}
	return c
}

// weakT1 reports whether some t1 polynomial has fewer than 64 coefficients
// for which in holds.
func weakT1(pub []byte, k int, in func(uint16) bool) bool {
	t1 := pub[mldsa87RhoLength:]
	for p := 0; p < k; p++ {
		c := unpackT1Poly(t1[p*ksT1PolyBytes : (p+1)*ksT1PolyBytes])
		n := 0
		for _, v := range c {
			if in(v) {
				n++
			}
		}
		if n < ksMinCoeffs {
			return true
		}
	}
	return false
}

func v1MLDSAMiddle(v uint16) bool { return v >= 64 && v <= 959 }
func v2MLDSABand(v uint16) bool   { return (v >= 64 && v <= 447) || (v >= 576 && v <= 959) }

func weakTHatV1(pub []byte) bool {
	for p := 0; p < ksMLKEM1024Polys; p++ {
		c := unpackTHatPoly(pub[p*ksTHatPolyBytes : (p+1)*ksTHatPolyBytes])
		n := 0
		for _, v := range c {
			if v >= 208 && v <= 3120 {
				n++
			}
		}
		if n < ksMinCoeffs {
			return true
		}
	}
	return false
}

// mlkemZetas[i] = 17^BitRev7(i) mod q (FIPS 203, Appendix A).
var mlkemZetas = func() [128]uint32 {
	var z [128]uint32
	for i := 0; i < 128; i++ {
		r := 0
		for b := 0; b < 7; b++ {
			if i&(1<<b) != 0 {
				r |= 1 << (6 - b)
			}
		}
		v := uint32(1)
		for e := 0; e < r; e++ {
			v = v * 17 % ksMLKEMQ
		}
		z[i] = v
	}
	return z
}()

// mlkemInvNTT is FIPS 203 Algorithm 10 (NTT^-1) on coefficients reduced mod
// q, ending with the factor 128^-1 = 3303 mod q.
func mlkemInvNTT(f *[ksPolyCoeffs]uint32) {
	i := 127
	for length := 2; length <= 128; length <<= 1 {
		for start := 0; start < ksPolyCoeffs; start += 2 * length {
			zeta := mlkemZetas[i]
			i--
			for j := start; j < start+length; j++ {
				t := f[j]
				f[j] = (t + f[j+length]) % ksMLKEMQ
				f[j+length] = zeta * ((f[j+length] + ksMLKEMQ - t) % ksMLKEMQ) % ksMLKEMQ
			}
		}
	}
	for j := range f {
		f[j] = f[j] * 3303 % ksMLKEMQ
	}
}

func weakSmallT(pub []byte) bool {
	for p := 0; p < ksMLKEM1024Polys; p++ {
		f := unpackTHatPoly(pub[p*ksTHatPolyBytes : (p+1)*ksTHatPolyBytes])
		// A coefficient not reduced mod q is refused by the KEM key check;
		// here it is reduced so the transform stays defined, as on the chain.
		for j := range f {
			f[j] %= ksMLKEMQ
		}
		mlkemInvNTT(&f)
		n := 0
		for _, v := range f {
			c := int32(v)
			if c > ksMLKEMQ/2 {
				c -= ksMLKEMQ
			}
			if c > 208 || c < -208 {
				n++
			}
		}
		if n < ksMinCoeffs {
			return true
		}
	}
	return false
}

func isMLDSA87Key(algorithmID int, pub []byte) bool {
	return (algorithmID == AlgorithmDilithium5 || algorithmID == AlgorithmUnspecified) && len(pub) == MLDSA87PublicKeyLength
}

// HasWeakKeyStructure reports whether publicKey fails version 1 of the rule:
// a polynomial of its public vector has fewer than 64 of its 256 coefficients
// in the middle of the range (an all-zero vector included). Only ML-DSA-87
// (algorithm 1, or 0), ML-DSA-65 (3) and ML-KEM-1024 (2) keys of the exact
// size are judged; anything else returns false (it is refused elsewhere).
func HasWeakKeyStructure(algorithmID int, publicKey []byte) bool {
	switch {
	case isMLDSA87Key(algorithmID, publicKey):
		return weakT1(publicKey, 8, v1MLDSAMiddle)
	case algorithmID == AlgorithmMLDSA65 && len(publicKey) == ksMLDSA65Public:
		return weakT1(publicKey, 6, v1MLDSAMiddle)
	case algorithmID == AlgorithmMLKEM1024 && len(publicKey) == ksMLKEM1024Pub:
		return weakTHatV1(publicKey)
	}
	return false
}

// HasWeakKeyStructureV2 reports whether publicKey fails version 2 of the rule
// (the one the SDK applies): version 1, the ML-DSA band, the ML-DSA-87
// structure probe and the ML-KEM inverse NTT rule. Same scope as
// HasWeakKeyStructure.
func HasWeakKeyStructureV2(algorithmID int, publicKey []byte) bool {
	if HasWeakKeyStructure(algorithmID, publicKey) {
		return true
	}
	switch {
	case isMLDSA87Key(algorithmID, publicKey):
		return weakT1(publicKey, 8, v2MLDSABand) || StructureProbeVerifiesMLDSA87(publicKey)
	case algorithmID == AlgorithmMLDSA65 && len(publicKey) == ksMLDSA65Public:
		return weakT1(publicKey, 6, v2MLDSABand)
	case algorithmID == AlgorithmMLKEM1024 && len(publicKey) == ksMLKEM1024Pub:
		return weakSmallT(publicKey)
	}
	return false
}

// ML-DSA-87 signature layout (FIPS 204).
const (
	ksCTilde     = 64
	ksZBytes     = 7 * 640
	ksW1ZeroSize = 8 * 128
)

func shake256(n int, parts ...[]byte) []byte {
	h := sha3.NewShake256()
	for _, p := range parts {
		_, _ = h.Write(p)
	}
	out := make([]byte, n)
	_, _ = h.Read(out)
	return out
}

// StructureProbeSignatureMLDSA87 builds the structure probe signature for an
// ML-DSA-87 public key over msg (pure ML-DSA, empty context):
// c~ = SHAKE256(mu || w1Encode(0)), z = 0, h = 0, 4627 bytes. It never
// verifies for an honestly generated key.
func StructureProbeSignatureMLDSA87(publicKey, msg []byte) []byte {
	tr := shake256(64, publicKey)
	mu := shake256(64, tr, []byte{0, 0}, msg)
	cTilde := shake256(ksCTilde, mu, make([]byte, ksW1ZeroSize))
	sig := make([]byte, MLDSA87SignatureLength)
	copy(sig, cTilde)
	// z = 0 packs as gamma1 = 2^19 in 20 bits: the group 00 00 08 00 80.
	z := sig[ksCTilde : ksCTilde+ksZBytes]
	for i := 0; i < len(z); i += 5 {
		z[i+2] = 0x08
		z[i+4] = 0x80
	}
	return sig
}

// StructureProbeVerifiesMLDSA87 reports whether the structure probe
// verifies against an ML-DSA-87 public key for KeyStructureProbeMessage, with
// a plain FIPS 204 verifier (circl, pure ML-DSA, empty context) that judges
// every key of the right size, the all-zero key included. It does not go
// through PQCVerify, which refuses such keys before verifying. False for a key
// of another size.
func StructureProbeVerifiesMLDSA87(publicKey []byte) bool {
	if len(publicKey) != MLDSA87PublicKeyLength {
		return false
	}
	var pk mldsa87.PublicKey
	if pk.UnmarshalBinary(publicKey) != nil {
		return false
	}
	return mldsa87.Verify(&pk, KeyStructureProbeMessage, nil, StructureProbeSignatureMLDSA87(publicKey, KeyStructureProbeMessage))
}

// KeyStructureProbeSignature is an alias of StructureProbeSignatureMLDSA87,
// under the name qoresign uses. Same function, same result.
func KeyStructureProbeSignature(publicKey, msg []byte) []byte {
	return StructureProbeSignatureMLDSA87(publicKey, msg)
}

// KeyStructureProbeVerifies is an alias of StructureProbeVerifiesMLDSA87,
// under the name qoresign uses. Same function, same result.
func KeyStructureProbeVerifies(publicKey []byte) bool {
	return StructureProbeVerifiesMLDSA87(publicKey)
}

// KeyStructureProbeMLDSA87 is an alias of StructureProbeSignatureMLDSA87,
// under the name the pqc bindings use. Same function, same result.
func KeyStructureProbeMLDSA87(publicKey, msg []byte) []byte {
	return StructureProbeSignatureMLDSA87(publicKey, msg)
}

// KeyStructureProbeVerifiesMLDSA87 is an alias of
// StructureProbeVerifiesMLDSA87, under the name the pqc bindings use. Same
// function, same result.
func KeyStructureProbeVerifiesMLDSA87(publicKey []byte) bool {
	return StructureProbeVerifiesMLDSA87(publicKey)
}
