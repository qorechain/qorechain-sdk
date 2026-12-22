package accounts

// HardenedOffset is added to a BIP-32 child index to mark a hardened
// derivation (0x80000000).
const HardenedOffset = hardenedOffset

// Secp256k1PrivateKeyAtPath returns the 32-byte private key of the BIP-32
// secp256k1 node at path, from the BIP-39 seed of mnemonic with an empty
// passphrase. Each path segment is a raw child index: add HardenedOffset for a
// hardened step. The mnemonic is checked against the English wordlist and
// checksum as given (put it in canonical form first if needed); it is never
// put in the error.
func Secp256k1PrivateKeyAtPath(mnemonic string, path []uint32) ([]byte, error) {
	seed, err := seedFromMnemonic(mnemonic)
	if err != nil {
		return nil, err
	}
	master, err := newSecp256k1Master(seed)
	if err != nil {
		return nil, err
	}
	node, err := master.derivePath(path)
	if err != nil {
		return nil, err
	}
	return append([]byte(nil), node.key...), nil
}

// Secp256k1PublicKeyAtPath returns the public key of the BIP-32 secp256k1 node
// at path, from the BIP-39 seed of mnemonic with an empty passphrase, in
// compressed (33-byte) and uncompressed (65-byte, 0x04 || X || Y) form. Path
// segments and mnemonic checks are as in Secp256k1PrivateKeyAtPath.
func Secp256k1PublicKeyAtPath(mnemonic string, path []uint32) (compressed, uncompressed []byte, err error) {
	seed, err := seedFromMnemonic(mnemonic)
	if err != nil {
		return nil, nil, err
	}
	master, err := newSecp256k1Master(seed)
	if err != nil {
		return nil, nil, err
	}
	node, err := master.derivePath(path)
	if err != nil {
		return nil, nil, err
	}
	return node.compressedPubKey(), node.uncompressedPubKey(), nil
}
