# pqc-hybrid-sign

Post-quantum signing on QoreChain with ML-DSA-87 (Dilithium-5, NIST FIPS 204).

**This example runs fully offline - no node required.**

- **Part 1** generates a PQC keypair and signs/verifies a message with
  `pqcSign` / `pqcVerify`, including a tamper check.
- **Part 2** builds a *hybrid* transaction with `buildHybridTx`: it carries the
  usual classical secp256k1 signature **plus** an ML-DSA-87 signature attached
  as a `PQCHybridSignature` extension, then verifies the PQC half locally.

## On-chain prerequisite (for actually broadcasting hybrid txs)

The signer's PQC public key must be registered on-chain first, with the chain's
`MsgRegisterPQCKeyV2` and the proof that the account holds the key.
`ensurePqcRegistered(classicalTx, { pqcKeypair, rest })` sends that registration
once and does nothing when the key is already registered; the chain never
registers a key from a transaction's extension. Broadcasting also requires a
reachable node and a funded, sequence-correct account. This example
only builds and locally verifies the bytes.

## Run

```bash
pnpm install
pnpm start
```

Expected tail of the output:

```
SUCCESS: all PQC checks passed.
```
