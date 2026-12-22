# qorechain-sdk (Go)

Idiomatic Go SDK for QoreChain - network presets, denomination/address utilities,
HD account derivation (native / EVM / SVM), post-quantum (ML-DSA-87) signing, read
clients for the REST (LCD) and `qor_*` JSON-RPC surfaces, the full native-chain
message set (80 custom messages across 13 modules + the standard Native modules),
typed gRPC query clients, complete transaction lifecycle (auto-gas, error
decoding, tracking, search), utilities, and WebSocket subscriptions.

This is a self-contained Go module within the `qorechain-sdk` monorepo. It mirrors
the TypeScript and Python SDK surfaces for the native chain.

### Out of scope

Browser-wallet integrations and the EVM/SVM execution adapters are intentionally
not part of the Go SDK - Go services talk to the EVM and SVM layers with the
established libraries ([go-ethereum](https://github.com/ethereum/go-ethereum) and
[solana-go](https://github.com/gagliardetto/solana-go)). The Go SDK focuses on the
native chain surface, including hybrid post-quantum transactions.

## Install

```sh
go get github.com/qorechain/qorechain-sdk/packages/go@latest
```

Requires Go 1.23+.

## Packages

| Package | Purpose |
|---|---|
| `qorechain/networks` | Network presets (`mainnet` and `testnet` on the public endpoints, `localnet` on localhost), `GetNetwork`. |
| `qorechain/denom` | `ToBase` / `FromBase` exact big.Int money math. |
| `qorechain/address` | bech32 ⇄ hex conversion and validation. Strict checks: `ValidateAccountAddress` (`qor`, 20 or 32 bytes), `ValidateValidatorAddress` (`qorvaloper`, 20 bytes), `ValidateConsensusAddress` (`qorvalcons`, 20 bytes), the `IsValid...Address` forms, and `QorToEvm` / `EvmToQor` (20 bytes). |
| `qorechain/accounts` | BIP-39 mnemonics + HD derivation (native, EVM, SVM). |
| `qorechain/pqc` | ML-DSA-87 (FIPS 204) keygen / sign / verify + hybrid extension. |
| `qorechain/query` | REST client, JSON-RPC client, `qor_*` typed client, typed gRPC query clients. |
| `qorechain/client` | `CreateClient` factory composing the read clients + fees. |
| `qorechain/messages` | Interface registry/codec + typed composers for all 80 custom messages and the standard Native modules. |
| `qorechain/tx` | Build/sign/broadcast (classical + hybrid PQC), auto-gas, error decoding, tracking/retry, tx & block search. |
| `qorechain/proto` | Generated gogoproto Go types for every chain module (committed; regenerate with `scripts/codegen-go.sh`). |
| `qorechain/utils` | Hashing (sha256/keccak256/ripemd160), unit conversion, EVM/SVM address validation + EIP-55. |
| `qorechain/subscribe` | WebSocket client for the chain RPC `/websocket` (new blocks, transactions). |
| `qorechain/crossvm` | Unified cross-VM call helper over `MsgCrossVMCall` (single + atomic triple-VM). |
| `qorechain/evm` | AI pre-flight risk/anomaly scoring over the EVM precompiles (`eth_call`). |
| `qorechain/pqcdx` | PQC key helpers: idempotent PQC-key registration + classical→hybrid migration. |
| `qorechain/signbytes` | Hybrid / key-migration / bridge-attestation sign-bytes (v1 + v2), per-network version resolution. |

## Quickstart

### Create a client

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/client"

c, err := client.CreateClient(client.Options{}) // defaults to "testnet"
if err != nil {
    panic(err)
}
fmt.Println(c.Network.ChainID) // qorechain-diana

balances, err := c.REST.GetAllBalances("qor15yk64u7zc9g9k2yr2wmzeva5qgwxps6yjecvvu")
stats, err := c.Qor.GetAIStats()
fee, err := c.Fees.Estimate("fast") // static fee, no request; fixed 200000 gas: not for CosmWasm or cross-VM txs
fee, err = c.Fees.EstimateFor("fast", msgs) // refuses CosmWasm / cross-VM messages: simulate those

// Check that the node serves the chain the client is configured for before signing:
if err := c.CheckChainID(ctx); err != nil {
    var mm *query.ChainIDMismatchError // node reports chain id "X", client configured for "Y"
    if errors.As(err, &mm) { /* wrong node: do not sign */ }
}
```

`query.FetchChainID(ctx, httpClient, restURL)` reads the chain id a node reports
(`/cosmos/base/tendermint/v1beta1/node_info`) and `query.CheckChainID(ctx,
httpClient, restURL, expected)` compares it, returning a
`*query.ChainIDMismatchError` on a mismatch. `networks.PublicPresetForREST(url)`
tells whether a REST URL is the mainnet or testnet public endpoint.

### Network presets

`mainnet` and `testnet` point at the public endpoints; `localnet` points at a
node on this machine. The hostnames live in one table, `networks.Networks`.

| Preset | Chain id | EVM chain id | REST, RPC, EVM | EVM WebSocket | gRPC | SVM |
|---|---|---|---|---|---|---|
| `mainnet` | `qorechain-vladi` | 9801 | public | none | none | none |
| `testnet` | `qorechain-diana` | 9800 | public | public | none | none |
| `localnet` | `qorechain-devnet` | ask the node | localhost:1317, :26657, :8545 | localhost:8546 | localhost:9090 | localhost:8899 |

- An endpoint a preset leaves empty is not configured: `c.GRPCEndpoint()`,
  `c.EVMWSEndpoint()`, `c.SVMRPCEndpoint()` and `c.NewGRPCClient()` return a
  `*networks.EndpointNotConfiguredError` ("evm ws is not configured for the
  mainnet preset; set Endpoints.EVMWS (or use your own node)"). Nothing falls
  back to localhost.
- No SVM endpoint is preset: SVM transactions are not open on either network.
  Mainnet has no public EVM WebSocket; poll over the EVM JSON-RPC.
- The testnet endpoints have a per-IP rate limit at the edge. Production
  traffic should run or use its own node: pass it in `Endpoints`, which
  replaces the preset value exactly as before.
- `https://download.qore.host/<net>/latest.json` is the release manifest
  (version, peers, state sync), not an endpoint.

```go
c, err := client.CreateClient(client.Options{
    Network: "mainnet",
    Endpoints: client.EndpointOverrides{
        REST:   "https://rest.example", // your own node
        GRPC:   "https://grpc.example:443",
    },
})
// c.Network.ChainID == "qorechain-vladi"
g, err := c.NewGRPCClient() // uses the override
```

Before 0.12.0 the `mainnet` and `testnet` presets pointed at localhost. Code
that relied on that now selects `localnet` (or passes its endpoints).

### Chain version and feature detection

Nodes do not report their binary version (`node_info` leaves
`application_version` empty on purpose). To tell whether a network has a
feature, ask `applied_plan` for the plan that brought it, and ask EVERY plan
name that brought it, since the networks did not always take the same name:

- mainnet has applied `v3.2.5`; testnet has applied `v3.2.5` and `v3.2.6`;
- hybrid sign-bytes v2 came with `v3.2.0` on mainnet and `v3.1.98` on testnet
  (`signbytes.V2Upgrades` lists both).

```go
rest := query.NewRestClient(networks.Networks["mainnet"].Endpoints.REST, nil)
ok, err := rest.IsUpgradeApplied(query.ChainUpgradeV3_2_5) // cached per endpoint
```

For a version to show people, read `.version` from
`https://download.qore.host/<net>/latest.json` (`mainnet` or `testnet`).

### Derive accounts

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/accounts"

mnemonic, _ := accounts.GenerateMnemonic(128)

native, _ := accounts.DeriveNativeAccount(mnemonic, 0) // qor1...
evm, _    := accounts.DeriveEVMAccount(mnemonic, 0)    // 0x... (EIP-55)
svm, _    := accounts.DeriveSVMAccount(mnemonic, 0)    // base58 ed25519
```

Derivation paths: native `m/44'/118'/0'/0/{i}`, EVM `m/44'/60'/0'/0/{i}`,
SVM `m/44'/501'/{i}'/0'`. Invalid mnemonics (wrong checksum) return an error.

### Post-quantum signing

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqc"

kp, _ := pqc.GeneratePQCKeypair()                 // ML-DSA-87: 2592 / 4896
sig, _ := pqc.PQCSign(kp.SecretKey, []byte("..."))// 4627-byte signature
ok := pqc.PQCVerify(kp.PublicKey, []byte("..."), sig)

ext, _ := pqc.EncodeHybridSignatureExtension(pqc.AlgorithmDilithium5, sig, kp.PublicKey)
// ext is the PROTOBUF encoding of PQCHybridSignature (algorithm_id=1,
// pqc_signature=2, pqc_public_key=3), ready for Any.Value - it begins with 0x08.
// It is NOT JSON: a leading 0x7b ('{') is rejected by the tx decoder at CheckTx.
```

> **A random key cannot be derived again.** `pqc.GeneratePQCKeypair()`
> makes a new random key each time; nothing can rebuild it later. For an
> account's key use `authenticator.DerivePQCCanonical(address, mnemonic)` (the same key every
> time from the account's phrase) or a recovery code (`unified.UnifiedAccountFromSeed`
> with `RecoveryCode`). If you register a random key, back up its secret key, or
> the account can no longer sign.

### The two official ML-DSA-87 derivation rules

Every account's ML-DSA-87 key comes from its recovery phrase by one of two
official rules. `address` is the account's `qor1` address in lower case (a `0x`
or upper-case address is read as its `qor1` form), the phrase is put in its
canonical BIP-39 form, and `n` is the generation, 0 to 32.

- **Rule 1, the phrase rule**, for wallets that hold the phrase words.
  Generation 0 is `SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)`
  (the same key as `DerivePQCCanonical`); generation `n` (1 to 32) is
  `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`.
- **Rule 2, the path rule**, for wallets that get BIP-32 nodes but never the
  phrase. The node is `m/44'/118'/0'/20561'/i'` (all hardened, `i` = account
  index) from the BIP-39 seed (empty passphrase), and the seed is
  `SHAKE-256("qorechain:pqc:path:v1|" + address + "|" + n + "|" || nodePrivateKey, 32)`.

The 32-byte result seeds ML-DSA-87 key generation. Rule 2 is defined only for
the address of the classical key `m/44'/118'/0'/0/i`, in Cosmos form or
eth-style form. Two older kinds of key are recognised but never created: the
legacy key, `SHAKE-256(phrase as stored, 32)`, and the raw-spelling keys, rule 1
generations 0 to 32 over the phrase exactly as stored (before canonical form;
generation 0 is `DerivePQCRawSpelling`). Both still need a phrase that is valid
BIP-39 once put in canonical form.

Generation 32 is the last one of either rule. `NextPQCKeyRotation` gives the
next rule and generation (phrase `n` to phrase `n+1`, path `n` to path `n+1`, a
legacy key to phrase 0, a raw-spelling key `n` to phrase `n`) and
`DerivePQCNextRotation` derives its
keypair. Past generation 32 both return `*PQCGenerationExhaustedError`
(`errors.Is(err, authenticator.ErrPQCGenerationExhausted)`, kind
`pqc_generation_exhausted`): there is no wrap-around, so move the funds to a new
account with a new recovery phrase.

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/authenticator"

kp, _ := authenticator.DerivePQCPhraseRule(address, mnemonic, 1)        // rule 1, generation 1
kp, _ = authenticator.DerivePQCPathRule(address, mnemonic, 0, 0)        // rule 2, account index 0, generation 0
node, _ := authenticator.PQCPathRuleNodeKey(mnemonic, 0)                 // the node key m/44'/118'/0'/20561'/0'
kp, _ = authenticator.DerivePQCPathRuleFromNodeKey(address, node, 2)     // rule 2 from the node key alone
kp, _ = authenticator.DerivePQCKeyByRule(address, mnemonic,
    authenticator.PQCKeyRuleMatch{Rule: authenticator.PQCRulePath, Generation: 2}, 0)

// The next rotation of the current key, or *PQCGenerationExhaustedError after 32.
next, _ := authenticator.DerivePQCNextRotation(address, mnemonic,
    authenticator.PQCKeyRuleMatch{Rule: authenticator.PQCRulePhrase, Generation: 1}, 0)
// next.Rule == "phrase", next.Generation == 2, next.Keypair

// Which rule and generation is the key registered on chain?
got, err := authenticator.ResolvePQCKey(ctx, address, mnemonic, authenticator.ResolvePQCKeyOptions{
    REST:  "https://api.qore.host",
    Cache: authenticator.NewPQCKeyRuleMemoryCache(), // optional: remembers the rule and generation, never keys
})
var nf *authenticator.PQCKeyNotFoundError
if errors.As(err, &nf) {
    // nf.Reason is "no-match" or "not-registered": do not sign.
    // errors.Is(err, authenticator.ErrPQCAccountIndexMismatch): the address is not at AccountIndex.
}
// got.Rule, got.Generation, got.Keypair
```

`ResolvePQCKey` reads the key registered at `GET {REST}/qorechain/pqc/v1/account/{address}`
and tries, in order: the cached match (if a cache is given), the phrase rule
generations 0 to 32, the path rule generations 0 to 32, the legacy key, then the
raw-spelling keys generations 0 to 32 (`PQCKeySearchOrder`, 100 candidates). It
returns the first candidate whose public key equals the registered one. The path
rule is tried only when the address is the `m/44'/118'/0'/0/i` address (Cosmos
or eth-style form) at the account index given; the raw-spelling keys only when
the phrase as given is not already in canonical form. When the registered key differs from the cached one, the cache
entry is deleted before the full search and the new match is stored; it is also
deleted when nothing matches or the account has no key (a custom
`PQCKeyRuleCache` implements `Get`, `Set` and `Delete`). If none does, or the account has no key, it returns
`*PQCKeyNotFoundError` (`errors.Is(err, authenticator.ErrPQCKeyNotFound)`, kind
`pqc_key_not_found`); never sign with a key that is not the registered one. An
answer that cannot be read is retried once and then returned as an error, never
as "not registered". `ResolvePQCKeyOffline` does the same search against a public
key you already have.

**Account index.** `ResolvePQCKey` and `ResolvePQCKeyOffline` use the
`AccountIndex` you pass (default 0) and do not search other indexes: pass the
index the address was derived at. When nothing matches and the address is not
derived from the phrase at that index (neither the `m/44'/118'/0'/0/i` address in
Cosmos or eth-style form nor the eth-native `m/44'/60'/0'/0/i` address), they
return `*PQCAccountIndexMismatchError` (kind `pqc_account_index_mismatch`); it
also matches `ErrPQCKeyNotFound` with `errors.Is`, and `errors.As` with a
`*PQCKeyNotFoundError` target. A wallet that does not know the index may try a
range of indexes itself (for example 0 to 99); the SDK does not.

> **Eth-native accounts differ between wallets.** The SDK and QoreX derive an
> eth-native account's classical key at `m/44'/60'/0'/0/i`. A path-based signer,
> such as a hardware wallet, that derives eth-native accounts at
> `m/44'/118'/0'/0/i` with an eth-style address gives a different account for
> the same phrase, and that eth-native account cannot be carried to QoreX or the
> SDK, or the other way round.
> Cosmos-kind accounts (`m/44'/118'/0'/0/i`, `qor1` address from
> RIPEMD160(SHA256(public key))) are the same everywhere. The path rule's node
> (`m/44'/118'/0'/20561'/i'`) is not affected by this.


### Denomination math

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/denom"

base, _    := denom.ToBase("1.5", 6)      // "1500000"
display, _ := denom.FromBase("1500000", 6) // "1.5"
```

### Build, sign, and broadcast a transaction

```go
import (
    sdk "github.com/cosmos/cosmos-sdk/types"
    "cosmossdk.io/math"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/tx"
)

acc, _ := accounts.DeriveNativeAccount(mnemonic, 0)

// Compose any message (custom or standard Native) with the typed composers.
swap := messages.Amm.SwapExactIn(acc.Address, 1,
    sdk.NewCoin("uqor", math.NewInt(1_000_000)), "uusdc", math.NewInt(990_000))

// Auto-gas: simulate, then build/sign with the suggested fee.
built, _ := tx.SendMessages(tx.SendMessagesParams{
    Account:       acc,
    Messages:      []sdk.Msg{swap},
    Fee:           tx.Fee{Amount: []tx.Coin{{Denom: "uqor", Amount: "3500"}}, Gas: "140000"},
    ChainID:       "qorechain-diana",
    AccountNumber: accountNumber,
    Sequence:      sequence,
})
res, _ := tx.BroadcastAndWait(tx.BroadcastAndWaitParams{
    RestURL: "http://localhost:1317", TxBytes: built.TxRawBytes, Mode: tx.BroadcastSync,
})
fmt.Println(res.Height)
```

`tx.EstimateGas` / `tx.EstimateFee` simulate first. A simulation the chain
refuses with a registered error wraps a `*tx.QoreTxError` naming it
(`errors.As(err, &txErr)`: e.g. codespace `stakingtier`, code 12, "no bonus to
claim"), and `tx.DecodeRefusalText(text)` names any text-only refusal the
same way.

For a hybrid (classical + ML-DSA-87) transaction over the same messages, use
`tx.BuildHybridMessages` with an ML-DSA-87 keypair - it preserves the
exclude-extension hybrid contract the chain's ante handler verifies - or
`tx.BroadcastHybridAndWait`, which also picks the sign-bytes form for the
target network (next section).

### Hybrid sign-bytes v1 / v2 (v0.8.2 / chain v3.2.0, testnet v3.1.98)

The ML-DSA-87 half of a hybrid tx signs B0 (the TxBody **without** the PQC
extension) and A (the AuthInfo bytes). The chain release that ships as
**v3.2.0** on mainnet (and was taken by the testnet under the earlier name
**v3.1.98**) added a second form of those sign-bytes:

```text
v1: BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A
v2: "qorechain-pqc-hybrid-v2" ‖ BE64(len chainID) ‖ chainID ‖ BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A
```

v2 adds a domain tag and binds the chain id, so the post-quantum signature
itself refuses to verify in any other context or on any other network. **Each
network verifies exactly one form at a time - there is no overlap window**; the
wrong form is refused with codespace `pqc` code `21` (`hybrid PQC signature
verification failed`).

- **Testnet** (`qorechain-diana`) applied the upgrade under the plan name
  `v3.1.98` at height 5,746,000 and verifies **only v2**.
- **Mainnet** (`qorechain-vladi`) applied its upgrade under the plan name
  `v3.2.0` at height 2,981,742 and verifies **only v2** since; the SDK follows
  it automatically.
- Any other chain id starts on that release or later and verifies v2 from genesis.

**The switch has TWO plan names.** The chain registers one handler under both
(`x/pqc/types.SignBytesV2Upgrades`), and each network keeps the record of the
name it actually took: diana answers under `v3.1.98` forever, mainnet will
answer under `v3.2.0`. `signbytes.V2Upgrades` is that list, primary name first,
and `signbytes.V2Upgrade` is the primary name `"v3.2.0"` alone. A client that
asks for one name only resolves v1 on the other network, and every hybrid
transaction there is refused with `pqc` code 21 - which is exactly what
published clients up to v0.8.1 do.

**The auto rule** (`signbytes.Auto`, the default): an explicit `signbytes.V1` /
`signbytes.V2` is used as given; otherwise a non-legacy chain id is v2 with no
network call, and for `qorechain-vladi` / `qorechain-diana` the SDK first reads
`GET {rest}/qorechain/pqc/v1/protocol_features` (chain v3.2.4 and later): v2 when
the listed feature `pqc-sign-bytes-v2` (`signbytes.FeatureV2`) is enabled, v1 when
the node lists its features and that one is disabled or absent. This also covers
a fresh network that reuses one of those chain ids: it enables every feature at
genesis and never applies an upgrade plan. Only when that query cannot answer (an
older node, a transport error, an unexpected or empty payload) does it ask
`GET {rest}/cosmos/upgrade/v1beta1/applied_plan/{name}` **for every name in
`signbytes.V2Upgrades`** (`v3.2.0`, then `v3.1.98`), stopping at the first whose
**numeric** `height` is greater than 0 - that means v2. `"0"`, `{}` or a missing
height counts as 0, and v1 is answered only when every name answers 0. The answer (one
per resolve, not one per name) is cached per (REST URL, chain id) for 60 s
(`signbytes.ResolverOptions.TTL`; `Refresh` forces a new query,
`ClearCache` drops the cache). If a legacy chain has no REST URL, or the
applied-plan query fails after the features could not answer, resolution
returns an error wrapping `signbytes.ErrUnresolvedVersion` -
it never guesses.

- The pure builders (`tx.BuildHybridTx`, `tx.BuildHybridMessages`,
  `unified.SignHybridEth`) take a `SignBytesVersion` field. Left empty on a
  legacy chain they **fail** rather than silently signing v1: resolve first.
- `tx.BroadcastHybridAndWait` (and `pqcdx.Client.MigrateToHybrid`) accept
  `Auto` + the REST URL and resolve for you. If an auto-resolved tx is refused
  with `pqc` code 21, the resolver is force-refreshed and, when it names the
  other form, the tx is re-signed and broadcast **once** more. An explicit
  version is never retried, and code 21 from another codespace (e.g. `sdk`
  "tx too large") is not treated as this case.
- `BuiltTx.SignBytesVersion` records the form a built tx used.

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/signbytes"

// Resolve, then build (pure).
v, err := signbytes.Resolve(ctx, networks.Networks["mainnet"].Endpoints.REST, "qorechain-vladi", signbytes.Auto) // v2 since v3.2.0
// Note the order: restURL FIRST, then chainID. The other language bindings take
// (chainId, rest). Swapping them is refused with ErrUnresolvedVersion rather
// than silently answering v2 - the form mainnet refuses.
built, err := tx.BuildHybridMessages(tx.BuildHybridMessagesParams{
    /* account, keypair, messages, fee, chain id, account number, sequence */
    SignBytesVersion: v,
})

// Or resolve + sign + broadcast + one retry on a pqc 21 refusal.
out, err := tx.BroadcastHybridAndWait(tx.BroadcastHybridParams{
    Build:   tx.BuildHybridMessagesParams{ /* … SignBytesVersion left empty = auto */ },
    RestURL: networks.Networks["testnet"].Endpoints.REST, // testnet → v2
})
fmt.Println(out.Built.SignBytesVersion, out.Retried)

// Override: force a form (no network call, no retry).
_ = signbytes.V1
```

The same package builds the other two sign-bytes that changed in the same
release, with
v1/v2 builders and a version dispatcher each: `signbytes.Migration` (both keys
of a `MsgMigratePQCKey` sign it; v2 binds the chain id, account, algorithms,
execution height and **both public keys**) and `signbytes.Bridge` (bridge
validator attestations; v2 adds the chain id). `signbytes.VersionFor(chainID,
appliedHeight)` mirrors the chain's own switch (pass the greatest height any of
`signbytes.V2Upgrades` answered).

### Several signers in one transaction

From chain v3.3.0 a transaction carries at most one post-quantum hybrid
signature. Signers that each sign with their own post-quantum key therefore
cannot share a transaction: `tx.BuildMultiSignerHybridTx` and the distributed
steps refuse two or more distinct keys with a `*tx.PQCSingleHybridExtensionError`
(kind `pqc_single_hybrid_extension`) before anything is signed. Send one
transaction per post-quantum signer, or use a post-quantum multisig account for
joint control. The chain's own refusal decodes to the same reason
(`tx.IsPQCSingleHybridExtension(err)`).

Signers that share one key share one hybrid signature, which covers the hybrid
sign-bytes over the body without the hybrid signature and the full auth info.
With one key the result is the same transaction `BuildHybridTx` makes.

```go
built, err := tx.BuildMultiSignerHybridTx(tx.BuildMultiSignerHybridTxParams{
	Signers: []tx.MultiSigner{ // in the messages' signer order; the first pays the fee
		{Account: alice, AccountNumber: 12, Sequence: 3, PQCKeypair: &sharedKey},
		{Account: aliceVesting, AccountNumber: 40, Sequence: 0, PQCKeypair: &sharedKey},
	},
	Messages:         msgs,
	Fee:              fee,
	ChainID:          "qorechain-vladi",
	SignBytesVersion: signbytes.V2,
})
// built.TxRawBytes is ready to broadcast
```

A signer without a post-quantum key (`PQCKeypair: nil`) is refused, because a
network that requires hybrid signatures refuses the transaction; set
`AllowKeylessSigners` only for a network in optional mode.

When the keys are held by different parties, sign in two steps:
`tx.MultiSignerHybridSignBytesFor` returns `SignBytes` and the key in `Keys`;
the key holder returns `pqc.PQCSign(secretKey, SignBytes)`;
`tx.AttachMultiSignerHybridSignatures` checks the count, the order and every
signature and returns the final body bytes, which each signer then signs
classically (`SIGN_MODE_DIRECT`, its own account number).
`tx.MultiSignerAuthInfoBytes` builds the auth info for all the signers.

With `RestURL` set, `tx.BuildMultiSignerHybridTx` first checks that every
signer's key is the one the network has registered for its address and refuses
otherwise, naming the signer (`SkipRegisteredKeyCheck: true` skips it); the
distributed flow runs the same check with `tx.CheckMultiSignerRegisteredKeys`.

### EVM authorisation window (v0.8.2 / chain v3.2.0)

From chain **v3.2.0** the EVM lane is no longer open by default. An EVM
transaction is admitted only from an account that has **both** a registered
post-quantum key **and** an open, unexhausted authorisation window. The testnet
(`qorechain-diana`) applied v3.2.0 at height 5,920,000, so the requirement is
live there now; mainnet gets it at its own upgrade height. Without a window the
chain refuses the transaction with

```text
account qor1… has no open EVM authorisation window; open one with
MsgOpenEVMWindow, signed on the Cosmos lane with the account's post-quantum key
```

A window is opened by an ordinary Cosmos-lane message - it travels the normal
hybrid signing path, so the classical key alone can never open one. That is the
whole point of the design: MetaMask and every other EVM client keep working
unmodified *inside* a window.

```go
import (
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/tx"
)

// 1. Authorise: 300 blocks, at most 5 transactions, at most 2,000,000 uqor,
//    plain QOR transfers only.
open, err := messages.NewOpenEVMWindow(sender, 300, 5, "2000000",
    messages.EVMWindowScope{NativeOnly: true})
// … hybrid-sign and broadcast `open` like any other message …

// 2. Read the status (200 with found:false when there is none, so polling is safe).
rest := query.NewRestClient(networks.Networks["testnet"].Endpoints.REST, nil)
status, err := rest.GetEVMWindowStatus(sender)
fmt.Println(status.Found, status.Live, status.RemainingTxs, status.RemainingValue)

// 3. Revoke early (takes effect in the same block).
closeMsg, err := messages.NewCloseEVMWindow(sender)
```

`messages.NewOpenEVMWindow` / `NewCloseEVMWindow` check the chain's
`ValidateBasic` bounds locally, so a wrong value costs nothing:
`blocks` in 1..`messages.MaxEVMWindowBlocks` (17280), `max_txs` in
1..`messages.MaxEVMWindowTxs` (1000), `max_value` a positive integer amount of
uqor. **Every field is required** - the chain refuses a missing one rather than
defaulting it.

**A window must carry a scope.** `NewOpenEVMWindow` (and `NewOpenEVMWindowScoped`,
`NewOpenEVMWindowWithScope`) require `EVMWindowScope.NativeOnly` (plain QOR
transfers only) or a non-empty `AllowedTargets` (up to
`messages.MaxEVMWindowTargets` 0x addresses, no duplicates, no contract
creation). A window with neither lets the classical key call any contract with
any calldata, and deploy contracts, until it runs out, so it is built only with
`EVMWindowScope{Unscoped: true}` (not sent); `Unscoped` together with a scope is
refused. `messages.RequireEVMWindowScope` checks the rule on its own.

`messages.Pqc.OpenEVMWindow` / `Pqc.CloseEVMWindow` are the plain composers (no
validation, and no scope: the open message they return is an unscoped window)
for callers that have already checked their input, and both messages are
registered in the interface registry like every other pqc message.

`query.EVMWindowStatus` keeps every number exact: the counters are `uint64` and
`MaxValue` / `UsedValue` / `RemainingValue` are `math.Int` (cosmos.Int, arbitrary
precision) - never float64, which truncates above 2^53.
`query.ParseEVMWindowStatus` decodes a body you fetched yourself.

Refusals are classified by `tx.ClassifyEVMWindowError(err)` (or
`tx.ClassifyEVMWindowFailure(code, codespace, text)`), which returns
`tx.EVMWindowIssueNoWindow` (`pqc` 26), `…Exhausted` (27), `…Invalid` (28) or
`…NoPQCKey` - the *other* state code 28 carries, kept separate because the
remedy differs: register a key first, rather than open a window. Over the EVM
JSON-RPC the refusal arrives as a broadcast error carrying the chain's text and
no codespace, so the classifier matches on the text too. `Issue.Remedy()` is the
line a wallet can show.

**There is deliberately no automatic opening.** Nothing in the SDK silently
opens a window before a send: a window is an explicit authorisation the user
makes, and a wallet is expected to show it as such.

#### Three traps

1. **Ordering.** QoreChain unifies the identity, so the Cosmos sequence **is**
   the EVM nonce - and opening a window advances it (measured: nonce 2 before,
   3 after). The order is: **open the window, then read the nonce, then sign the
   EVM transaction.** Signing first gives `nonce too low`.
2. **`max_value` bounds value *plus* fees.** It counts the transferred value AND
   the maximum fee each admitted transaction could pay (gas limit × gas fee
   cap), because the holder of the classical key sets the gas price and a
   value-only bound would leave the account drainable through fees. Measured on
   the testnet: a 1,000 uqor transfer with a 21,000 gas limit at 112.5 gwei
   consumed **3,363 uqor** of the window. wei→uqor rounds **up**, so a series of
   sub-uqor transfers cannot drain a window that never appears to move.
3. **Never print "about 24 hours" for 17280 blocks.** The chain constant says so
   at 5s blocks, but no QoreChain network runs at 5s: the testnet is at ~1.03s
   (≈ 5 hours) and mainnet at ~3.1s (≈ 15 hours). Say "up to 17280 blocks", or
   compute the duration from the chain's recent block time.

#### Two other v3.2.0 rules worth knowing

- **`MsgSubmitBatch` settles only as the rollup's sequencer.** The sender must be
  `SequencerConfig.SequencerAddress`, falling back to the rollup's `Creator` when
  no sequencer is set; anyone else is refused with `ErrUnauthorized` ("%s may not
  settle batches for rollup %s"). Batches must extend the chain by index and
  cannot overwrite an existing one. `MsgPauseRollup`, `MsgResumeRollup` and
  `MsgStopRollup` now require the creator.
- **The x/ai per-sender rate limit is enforced.** It was declared but never
  applied before v3.2.0. Despite the field name `max_tx_per_minute`, the window
  is **30 blocks** (~31 s on the testnet, ~93 s on mainnet). A network born on
  this binary starts at the genesis default of 10; an upgraded one sits at 600,
  because the upgrade handler raises it so a relayer does not stall. Read the
  value from `qorechain.ai.v1.Query/Config` - never assume either number.

### Staking tiers (v0.10.0, chain v3.2.4)

Lock part of an existing delegation for 3, 6 or 12 months for a bonus on top
of the staking reward. Running a light node or a validator adds to it, up to a
total cap; leaving early burns a penalty and forfeits the bonus. The terms are
governance parameters: read them rather than hard-coding them.

```go
import (
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
)

rest := query.NewRestClient(networks.Networks["mainnet"].Endpoints.REST, nil)
params, _ := rest.GetStakingTierParams()
// params.LockTiers → [{Months: 3, BonusBps: 150}, {Months: 6, BonusBps: 300}, …]

lock, err := messages.NewLockDelegation(delegator, validator, "10000000", 3)
if err != nil {
    panic(err) // a term other than 3/6/12, or an amount that is not a positive integer
}
// …sign and broadcast it like any other message (tx.SendMessages / tx.BroadcastHybridAndWait).

locks, _ := rest.GetStakingLocks(delegator) // locks.Locks, locks.Claimable
claim := messages.StakingTier.ClaimBonus(delegator)
unlock := messages.StakingTier.UnlockEarly(delegator, locks.Locks[0].ID)
```

`messages.NewLockDelegation` refuses, before anything is signed, a term other
than 3, 6 or 12 (`messages.StakingLockMonths`) and an amount that is not a
positive integer in base units. A locked delegation cannot be undelegated or
redelegated until the lock ends (`stakingtier` code 13). `rest.GetStakingTierPool()`
reads the bonus pool.

### Network reads added in chain v3.2.4

```go
import (
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqcdx"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
)

rest := query.NewRestClient(networks.Networks["mainnet"].Endpoints.REST, nil)

// The nonce a linked authenticator key must sign next (MsgExecuteEVM / MsgExecuteCosmos).
n, _ := rest.GetAuthNonce(address, pubkey) // n.Nonce, n.Linked; GetAuthNonceHex takes hex

// Which consensus rules the network enforces today, by name.
on, _ := rest.IsProtocolFeatureEnabled("pqc-sign-bytes-v2")
features, _ := rest.GetProtocolFeatures() // features.Features, features.Height

// Whether the account's PQC key was proven by a proof of possession (nil when not reported).
status, _ := pqcdx.FetchPQCStatus(networks.Networks["mainnet"].Endpoints.REST, address)
proven := status.PossessionProven
```

### Chain v3.2.5 (v0.12.0)

**Exact gas for hybrid transactions.** From v3.2.5 a simulation already
charges the post-quantum verification (once per signer), so a hybrid
transaction's gas limit is set close to what it uses. On the native lane the
fee is the gas limit times the price, so a generous limit costs real fees.
Set `Fee.Gas` to `tx.GasAuto` and `tx.BroadcastHybridAndWait` simulates the
transaction as it will be sent and signs `tx.HybridGasWanted`:

- network has applied `v3.2.5` (looked up once per REST endpoint):
  `ceil(simulated * 1.02) + 2000` (`tx.ExactHybridGas`);
- older node, or the lookup failed: `simulated * 1.4`, as before;
- `GasMultiplier > 0`: `ceil(simulated * GasMultiplier)`, your choice.

```go
out, err := tx.BroadcastHybridAndWait(tx.BroadcastHybridParams{
    Build: tx.BuildHybridMessagesParams{
        Account: acc, PQCKeypair: kp, Messages: msgs,
        Fee:     tx.Fee{Gas: tx.GasAuto}, // priced at tx.DefaultGasPrice unless GasPrice is set
        ChainID: "qorechain-vladi", AccountNumber: num, Sequence: seq,
    },
    RestURL: networks.Networks["mainnet"].Endpoints.REST,
})
fmt.Println(out.Gas.Simulated, out.Gas.GasWanted, out.Gas.Exact, out.Result.GasUsed)
```

`tx.EstimateHybridFee` does the same for a tx you broadcast yourself. Classical
transactions keep `tx.EstimateFee`.

**Gas price.** `tx.DefaultGasPrice` (`0.15uqor`) prices every automatic fee
unless you pass a `GasPrice`. To follow the minimum the chain enforces (it may
move inside a governance band), opt in to a network read:
`tx.FetchMinGasPriceUqor(rest, nil)` returns `max(feemarket min_gas_price / 1e12, 0.1)`
uqor per gas from `GET /cosmos/evm/feemarket/v1/params`, and
`tx.RecommendedGasPriceUqor(rest, "", nil)` returns `max(0.15, minimum x 1.5)`
(the margin is the second argument). Both return a decimal string; append
`"uqor"` to use it as a `GasPrice`. No default path makes this call.

**KEM key registry.** An account can publish one ML-KEM-1024 (FIPS 203)
encapsulation key so that anyone can encrypt to it. It is not a signing key and
needs no proof of possession: the registration is authenticated by the
account's hybrid signature, so both messages must be sent hybrid-signed (the
account needs a registered ML-DSA-87 key). Sending a key again replaces it.
The SDK carries the chain messages and the read; encryption is up to the
application.

```go
msg, err := messages.NewRegisterKEMKey(acc.Address, kemPublicKey) // 1568 bytes, FIPS 203 checks
rm := messages.Pqc.RemoveKEMKey(acc.Address)
key, err := rest.GetKEMKey(acc.Address) // key.Found, key.Key.PublicKey, key.Key.RegisteredHeight
```

The registry's refusals are named: `pqc` 250 (registry not enabled), 251
(invalid KEM public key), 252 (no key to remove), 253 (the same key is already
published), 254 (the account has no usable post-quantum signature key).

**Spending rules.** The chain now checks a rule's bounds when it is saved and
refuses a failing rule with `abstractaccount` code 8 (invalid spending rule).
That includes EVM token denoms: an `erc20/`, `erc721/` or `erc1155/` denom must
name a `0x` 20-byte contract address, and an `erc20/` denom takes no `/token`
tail. `messages.NewUpdateSpendingRules` applies the same checks before signing
(`messages.ValidateEVMDenom`). New reads: `rest.GetSpendingRules(address)`
(the stored rules, account-wide and per linked key) and
`rest.GetAuthenticators(address)` (linked keys, revoked ones included).

**Governance messages.** `messages.NewUpdateConfig` (abstractaccount
configuration, wholesale), `messages.NewCrossVMUpdateParams` (crossvm
parameters, including the EVM bridge allowlist of `cosmwasm:<contract>`
targets) and `messages.NewRdkUpdateParams` (rdk parameters) build checked
proposal messages; the authority is the governance module account.
`rest.GetCrossVMParams()` reads the crossvm parameters. For chain v3.2.8
these take every parameter explicitly; see "Chain v3.2.8" below.

### Chain v3.2.8

**Linking a key needs a possession proof and a spending rule.** From v3.2.8
`MsgRegisterAuthenticator` carries `possession_proof`: a signature by the key
being linked over `messages.AuthenticatorLinkMessage(chainID, account, scheme, pubkey)`:

```text
QoreChain authenticator link v1
chain: <chain id>
account: <account address>
scheme: <ed25519 | secp256k1>
key: <lowercase hex of the pubkey bytes>
```

ed25519 keys sign the text (Phantom `signMessage`); a 33-byte secp256k1 key
signs `sha256(text)` (64-byte r||s, low-S); a 20-byte Ethereum address signs it
with EIP-191 `personal_sign` (65 bytes, v = 27/28). 65-byte uncompressed keys
are refused. `authenticator.SignLinkEd25519`, `SignLinkSecp256k1` and
`SignLinkEIP191` make the proof from a key you hold;
`authenticator.VerifyPossessionProof` checks one.
`messages.AbstractAccount.RegisterAuthenticator` now takes the proof and
refuses an empty one.

A key with a value permission (`send`, `evm`, `deploy`, `svm`, `all`) also
needs an enabled spending rule on the account whose first enabled rule bounds
every denom (`per_tx_limit` or `daily_limit` above 0, or an `allowed_denoms`
list where each denom has a `denom_limits` amount;
`messages.CheckSpendingRuleBoundsValueKeys`). Send both in one transaction,
signed by the owner as top-level messages:

```go
pub, proof, _ := authenticator.SignLinkEd25519(seed, "qorechain-diana", owner)
msgs, err := authenticator.LinkAuthenticatorMsgs(authenticator.LinkParams{
    Owner: owner, ChainID: "qorechain-diana", Scheme: "ed25519", Pubkey: pub,
    Permissions: []string{"send"}, PossessionProof: proof,
    SpendingRules: []abstractaccountv1.SpendingRule{{ID: "phantom", Enabled: true, PerTxLimit: 1_000_000}},
})
// msgs = [MsgUpdateSpendingRules, MsgRegisterAuthenticator]
```

`MsgUpdateSpendingRules` replaces the account's rules wholesale: pass every
rule to keep. With `account_address == owner` it also creates an account that
does not exist yet.

**A delivered execution can still have failed.** An authorised
`MsgExecuteEVM` / `MsgExecuteCosmos` that fails returns `success=false` in a
code-0 transaction and emits `abstractaccount_execution_failed`; the nonce is
consumed. Check it:

```go
results, err := authenticator.RequireExecutionsSucceeded(res) // *ExecutionFailedError on failure
// results[i].Success, .Ret, .GasUsed, .VMError, .Reason
```

**Parameter proposals carry every field.** crossvm, svm and rdk
`MsgUpdateParams` replace the parameters wholesale, so a missing field became
zero (crossvm pins wiped, svm custody ceilings removed). The composers now take
structs of pointers (`messages.CrossVMParams`, `messages.SvmParams`,
`messages.RdkParams`, filled with `messages.Ptr(v)`) and refuse any nil field,
naming it. svm also refuses `enabled = true` with `max_custody_hard_uqor == 0`.
Build a proposal from the values in force:

```go
rest := query.NewRestClient(restURL, nil)
msg, err := messages.CrossVMUpdateParamsFromCurrent(rest, govAuthority,
    messages.CrossVMParams{MaxPendingPerSender: messages.Ptr(uint32(50))})
// also messages.SvmUpdateParamsFromCurrent, messages.RdkUpdateParamsFromCurrent
```

**Cross-VM.** `CallOptions.AsyncGasLimit` (0 = 500,000; else 250,000 to
10,000,000) and `AsyncMaxFactor` (millionths, 0 = four times the factor at
submission) apply to async calls into CosmWasm only (also
`messages.CrossVM.CallAsync`). An async call holds an escrow of
async gas x factor x gas price (about 0.2 QOR by default), refunded when it
finishes, pays a queue-slot fee, and a sender may have at most 100 pending
calls. `rest.GetCrossVMPending(key, limit)` reads one page of the queue and
`rest.GetAllCrossVMPending(maxPages)` follows `next_key`; payloads in the list
are cut to 1,024 bytes, so use `rest.GetCrossVMMessage(id)` for the full one.

`AsyncGasLimit` (field 8) and `AsyncMaxFactor` (field 9) exist from chain
v3.2.8; a node below it refuses the whole transaction. Before signing, the
`crossvm` helper and `tx.BroadcastHybridAndWait` check the protocol feature
switches at the REST URL (`tx.RequireCrossVMAsyncSupport`):
`crossvm-async-gas-priced` for field 8 and `crossvm-async-escrow` for field 9
must be on, otherwise the call is refused with a clear error ("leave it 0 on
this network"). With no REST URL a non-zero field is refused too, unless you
set `SkipFeatureCheck`. Both fields 0 makes no request. Offline builders
(`tx.SendMessages`, `tx.BuildHybridMessages`) do not check: call
`tx.RequireCrossVMAsyncSupport` yourself there.

**EVM window scope.** `messages.EVMWindowScope` also carries
`Validators` (0x addresses), `StakingValidators` (`qorvaloper...`) and
`IBCReceivers` (`"channel-0/cosmos1..."`). Standard precompile methods are
deny-by-default through a window: staking delegate and redelegate need the
validator in `StakingValidators`, ICS-20 needs the receiver in `IBCReceivers`;
undelegate, votes and withdraw-address changes are refused through a window
(send a PQC-signed Cosmos tx). Rotating, migrating or re-registering the PQC
key closes the window.

**Gas.** EVM transactions above the chain's cap (16,777,216 unless `FetchEVMLimits` says otherwise) are refused:
`rest.GetEVMLimits()` reads it, `evm.CheckEVMGasLimit` checks a limit, and
`evm.Client.EthEstimateGas` returns an error for an estimate above
`Client.TxMaxGas`. Native-lane transactions above 50,000,000 gas are refused
before signing (`tx.MaxCosmosTxGas`). Use auto / simulation for wasm and
cross-VM gas: the first call of a contract code in a block costs much more (a
cw20 transfer about 533k gas, repeats about 84k). Transactions carrying a
CosmWasm execute / instantiate / migrate or a `MsgCrossVMCall` never get a
fixed fallback gas (`client.Fees.EstimateFor`, the `crossvm` helper with an
empty `Fee.Gas`) and their simulated gas is scaled by at least 1.3
(`tx.WasmGasMultiplier`). The `crossvm` helper accepts `Fee.Gas: tx.GasAuto`.

### Sidechains, paychains & rollups (v0.4.0)

The multilayer (sidechains/paychains) and `rdk` (rollup) modules are covered by
the typed composers in `qorechain/messages` and the typed gRPC query clients on
`query.GRPCClient`. Compose a write with `messages.Multilayer.*` /
`messages.Rdk.*`, broadcast it like any other message, and read layer/rollup
state through the query clients.

```go
import (
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/query"
)

// Multilayer: register a sidechain / paychain, anchor state, route a tx.
register := messages.Multilayer.RegisterSidechain(
    acc.Address, "game-l2", "game sidechain", 0, 0, 0, 0, nil, nil)
route := messages.Multilayer.RouteTransaction(acc.Address, payload, "game-l2", 0, "")

// Rollups (rdk): create a rollup, submit a batch, execute a withdrawal.
create := messages.Rdk.CreateRollup(acc.Address, "r1", "default", "evm", 1)
withdraw := messages.Rdk.ExecuteWithdrawal(
    acc.Address, "r1", 0, 0, "qor1rcpt", "uqor", 100, [][]byte{{0x01}})

// Sign + broadcast them with tx.SendMessages (see above), then read state:
g, _ := query.NewGRPCClient("grpc.example:443")
defer g.Close()
layer, _ := g.Multilayer().Layer(ctx, &multilayerv1.QueryLayerRequest{LayerId: "game-l2"})
rollup, _ := g.Rdk().Rollup(ctx, &rdkv1.QueryRollupRequest{RollupId: "r1"})
chains, _ := g.Bridge().ChainConfigs(ctx, &bridgev1.QueryChainConfigsRequest{})
```

Chain v3.1.83 adds `Amm()`, `License()`, and `AbstractAccount()` typed query
clients, the `multilayer` `Anchor` / `Anchors` state-anchor queries, and
abstractaccount `RegisterAuthenticator` / `RevokeAuthenticator` message composers.

See the [multilayer](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/multilayer.md) and
[rollups](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/rollups.md) guides.

### AI pre-flight risk scoring (v0.5.0)

The `qorechain/evm` package exposes QoreChain's on-chain AI risk/anomaly model
over two EVM precompiles, so you get an advisory verdict on a transaction before
broadcasting it. `Client.SimulateWithRiskScore` bundles a gas estimate, the
`aiRiskScore` precompile (`0x…0B01`), and the `aiAnomalyCheck` precompile
(`0x…0B02`) into one `SimulateResult`.

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/evm"

ec := evm.NewClient("https://evm.example", nil)

res, err := ec.SimulateWithRiskScore(evm.SimulateTx{
    From: "0xSender", To: "0xContract", Data: calldata, Value: nil,
})
if err == nil && !res.Safe {
    // AI pre-flight flagged the transaction
}

// Or call the precompiles individually.
score, level, _ := ec.AIRiskScore(calldata)
anomalyScore, flagged, _ := ec.AIAnomalyCheck("0xSender", big.NewInt(1_000_000))
```

See the [AI pre-flight](https://docs.qorechain.io/sdk/guides/ai-preflight) guide.

### Unified cross-VM calls (v0.5.0)

The `qorechain/crossvm` package wraps `MsgCrossVMCall` so you can route a single
call - or several atomically in **one** transaction (`CallAtomic`) - across the
EVM, CosmWasm, and SVM VMs (`VMTypeEVM` / `VMTypeCosmWasm` / `VMTypeSVM`). The
payload is raw bytes (`Payload`) or a JSON-serializable CosmWasm message
(`Cosmwasm`, which is `json.Marshal`'d to UTF-8).

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/crossvm"

xvm := crossvm.New(crossvm.Signer{
    Account: acc, ChainID: "qorechain-vladi", RestURL: "https://rest.example",
    AccountNumber: accountNumber, Sequence: sequence, Fee: fee,
}, crossvm.Options{Query: g.CrossVM()})

// Single call into a CosmWasm contract (Cosmwasm is JSON-encoded).
res, _ := xvm.Call(crossvm.CallOptions{
    TargetVM: crossvm.VMTypeCosmWasm, TargetContract: "qor1contract…",
    Cosmwasm: map[string]any{"increment": map[string]any{}},
})

// Atomic triple-VM batch in ONE tx.
atomic, _ := xvm.CallAtomic([]crossvm.CallOptions{
    {TargetVM: crossvm.VMTypeEVM, TargetContract: "0xC…", Payload: abiCalldata},
    {TargetVM: crossvm.VMTypeSVM, TargetContract: "Prog…", Payload: rawBytes},
    {TargetVM: crossvm.VMTypeCosmWasm, TargetContract: "qor1…", Cosmwasm: map[string]any{"stake": map[string]any{}}},
})

built, _ := xvm.BuildCall(crossvm.CallOptions{TargetVM: crossvm.VMTypeEVM, TargetContract: "0xC…", Payload: rawBytes})
status, _ := xvm.GetMessage("42") // read a routed message's status
_ = (res, atomic, built, status)
```

**The callee's answer (chain v3.1.97).** A call executes inside the transaction
by default and returns its result in the Msg response; decode it from the
confirmed tx:

```go
out, _ := crossvm.DecodeCallResult(res)
out.MessageID // the chain's id for the cross-VM message
out.Executed  // false for a queued (async) call - the result is not known yet
out.Data      // the callee's return value
out.GasUsed   // gas the callee's execution consumed

// N calls in one tx: results come back in message order.
all, _ := crossvm.DecodeCallResults(atomic)
```

**`Async`.** `CallOptions.Async` queues the call for a later `ProcessQueue`
dispatch instead of running it now. The default (`false`) executes it in this
transaction and returns the answer, which is what a caller that needs the result
wants; with `Async: true` the response carries only the message id (`Executed`
false, no `Data`) and the outcome is polled with `GetMessage`. It is per call, so
one `CallAtomic` batch may mix queued and inline calls.

**`SourceVM` is not used for routing, but it must differ from the target.**
The origin lane is derived from the execution context (a caller naming its own
lane is not evidence of what it is), so the field can never claim a lane the
caller is not on. The chain still refuses a call whose source and target VM are
the same. Left empty, it defaults to `evm`, or to `cosmwasm` when the target is
`evm` (`crossvm.SourceVMFor`); set equal to the target, the helper refuses the
call before signing.

See the [cross-VM](https://docs.qorechain.io/sdk/guides/cross-vm) guide.

### PQC key helpers (v0.5.0)

The `qorechain/pqcdx` package registers the signer's PQC key in one idempotent call:
check whether the signer's Dilithium key is registered, register it if not, then
sign hybrid (ML-DSA-87 + secp256k1).

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/pqcdx"

// Read-only status (over the qor_ namespace, qor_getPQCKeyStatus). Takes a qor1
// address or a 0x EVM address (sent as its qor1 form). status.Pubkey is the
// registered key, decoded from the node's base64; an account without a key
// reads as Registered == false, and an answer that cannot be read is an error.
registered, _ := pqcdx.IsPQCRegistered(c.Qor, acc.Address)
status, _ := pqcdx.GetPQCStatus(c.Qor, acc.Address)

// The recoverable PQC key: derived from the account's mnemonic, bound to its address.
pqcKey, _ := authenticator.DerivePQCCanonical(account.Address, mnemonic)
pdx := pqcdx.New(pqcdx.Signer{
	Account:       account,
	PQCKeypair:    pqcKey,
	ChainID:       "qorechain-vladi",
	RestURL:       networks.Networks["mainnet"].Endpoints.REST, // the status check reads REST from here
	AccountNumber: accountNumber,           // from /cosmos/auth/v1beta1/accounts/{address}
	Sequence:      sequence,
	// Registration carries a 2592-byte key and a 4627-byte proof of possession.
	Fee: tx.Fee{Amount: []tx.Coin{{Denom: "uqor", Amount: "60000"}}, Gas: "400000"},
}, pqcdx.Options{})
// Registers only if missing: the check reads REST from Signer.RestURL
// (pqcdx.FetchPQCStatus) and never registers blind - a second registration is
// refused after the fee is charged.
ensure, _ := pdx.EnsurePQCRegistered(pqcdx.RegisterOptions{})
hybrid, _ := pdx.MigrateToHybrid(messages, pqcdx.MigrateToHybridOptions{})
rotate, _ := pdx.MigratePQCKey(pqcdx.MigrateOptions{ /* new key */ })
_ = (registered, status, ensure, hybrid, rotate)
```

See the [post-quantum hybrid signing](https://docs.qorechain.io/sdk/guides/quantum-safe) guide.

### Prove possession of a registered key

Keys registered before proofs of possession were required read
`possession_proven: false` on `GET /qorechain/pqc/v1/account/{address}`. A later
governance cutoff may limit such keys to proving, rotating or migrating only.
`MsgProvePQCKeyPossession` proves the registered key without registering it again:
the key signs the same proof-of-possession bytes as a registration.

```go
// One call: reads the account over REST (Signer.RestURL), returns AlreadyProven when
// the key is proven, refuses a different key (*pqcdx.PQCKeyMismatchError) or an
// account with no key (use EnsurePQCRegistered), and otherwise sends the proof as a
// hybrid transaction from the account.
// With no chain id configured (ProveOptions.ChainID, Signer.ChainID) it uses the one
// the node reports; a public mainnet or testnet endpoint must report its preset's
// chain id, else *query.ChainIDMismatchError and nothing is sent.
proved, err := pdx.EnsurePQCPossessionProven(pqcdx.ProveOptions{})

// Or build the message yourself and send it hybrid-signed:
msg, err := messages.BuildProvePQCKeyPossessionMsg(account.Address, pqcKey, "qorechain-vladi")
// messages.Pqc.ProvePQCKeyPossession(sender, proofOfPossession) is the raw composer (no checks, no signing).
```

### Unified eth-native wallet (v0.6.0)

One `eth_secp256k1` key = ONE 20-byte identity rendered three ways - `qor1…`
(bech32), `0x…` (EIP-55), and SVM base58 (the 20 bytes right-padded with 12 zero
bytes to 32). A deposit to any of the three lands in the **same** balance, and the
key spends on **all** lanes. `unified.DeriveUnifiedAccount` uses the Ethereum HD
path (`m/44'/60'/0'/0/{index}`); `unified.UnifiedAccountFromSeed` builds one
directly from a 32-byte secret. `unified.AddressesFrom20` / `unified.QoreAddresses`
convert between the three encodings. The legacy coin-type-118
`accounts.DeriveNativeAccount` still works (additive).

Native-lane signing over the eth key: `unified.SignClassicalEth` is a classical
secp256k1 signature over `keccak256(SignDoc)` with pubkey type
`/cosmos.evm.crypto.v1.ethsecp256k1.PubKey`; `unified.SignHybridEth` adds the
ML-DSA-87 post-quantum signature. Account parsing accepts eth_secp256k1 public keys.

```go
import "github.com/qorechain/qorechain-sdk/packages/go/qorechain/unified"

account, _ := unified.DeriveUnifiedAccount(mnemonic, 0)
account.Cosmos // "qor1…" - QoreChain Native lane
account.Evm    // "0x…" - EIP-55 checksummed
account.Svm    // "<base58>" - 20 bytes + 12 zero pad

// Sign a QoreChain Native tx from the unified eth key (hybrid PQC path).
// The sign-bytes form is per network (see "Hybrid sign-bytes v1 / v2").
v, _ := signbytes.Resolve(ctx, networks.Networks["mainnet"].Endpoints.REST, "qorechain-vladi", signbytes.Auto)
txBytes, _ := unified.SignHybridEth(unified.EthSignParams{
    Account:          account,
    ChainID:          "qorechain-vladi",
    AccountNumber:    accountNumber,
    Sequence:         sequence,
    Messages:         messages,
    Fee:              fee,
    SignBytesVersion: v,
})
```

`UnifiedAccountFromSeed` takes the account's **private key**: pass real secret
entropy (32 CSPRNG bytes, or a secret only the owner holds). Never derive that
seed from a wallet signature or any other value a third party can request.

Since 0.13.0 the seed path's ML-DSA-87 key needs a **second secret** that the
private key says nothing about. Pass exactly one field of `unified.SeedPQCOptions`:

- `RecoveryCode`: a QRC1 recovery code (`QRC1-XXXX-…`, 14 groups of 4) that the
  user writes down. Generate one with `unified.GeneratePQCRecoveryCode()`, or
  encode 32 bytes you already hold with `unified.PQCRecoveryCodeFromSecret`.
- `PQCSecret`: 32 raw bytes of independent secret entropy (gives the same key as
  a recovery code holding those bytes).
- `LegacySeedDerivation: true`: the derivation used before 0.13.0, only to
  recover the PQC key of an account created before 0.13.0, so you can rotate it
  (`MsgRotatePQCKey`) to a key from a recovery code; never for new accounts.

With no option, or more than one, the call returns an error. The mnemonic path
(`DeriveUnifiedAccount`) is unchanged.

```go
code, _ := unified.GeneratePQCRecoveryCode() // show it to the user once
account, _ := unified.UnifiedAccountFromSeed(seed32, unified.SeedPQCOptions{RecoveryCode: code})

unified.IsValidRecoveryCode(code)                            // checksum check for a UI
pqcKey, _ := unified.PQCKeyFromRecoveryCode(code, account.Cosmos) // same key as account.Pqc
```

Recovery codes are case-insensitive, ignore spaces and separators, and read
O as 0 and I or L as 1; a mistyped character fails the checksum instead of
deriving a different key. Store the code apart from the account's private key.

> **Removed in v0.8.0 - `unified.UnifiedAccountFromPhantomSignature`.** It now
> returns an error and derives no account. Turning a browser-wallet signature
> into a spend key is unsafe: the signature is a bearer secret any page can ask
> the wallet for, so whoever obtains it controls the account. To spend with an
> external wallet key, keep the key external and use the **authenticator lanes**
> below - register it with `MsgRegisterAuthenticator`, then spend via
> `MsgExecuteCosmos` / `MsgExecuteEVM`. Any account previously derived this way
> must be treated as exposed: move its funds.

See the [unified-wallet](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/unified-wallet.md) guide.

## Authenticator lanes (v0.7.0 / chain v3.1.85)

A linked external key - a Phantom **ed25519** key, or a MetaMask **secp256k1**
key bound **by address** - spends from the ONE canonical PQC account through a
**relayer** that submits the tx and pays the fee (its own hybrid-PQC signature
satisfies the ante). The external key **never produces an ML-DSA co-signature**;
its signature over the domain-separated, replay-bound sign-bytes **is** the
authorization, under least-privilege, spending-limit and revocable terms
enforced on-chain.

Three messages carry the lanes, each with a composer in the `messages` package:

- `MsgExecuteEVM` (`/qorechain.abstractaccount.v1.MsgExecuteEVM`) -
  `messages.AbstractAccount.ExecuteEVM`
- `MsgExecuteCosmos` (`/qorechain.abstractaccount.v1.MsgExecuteCosmos`) -
  `messages.AbstractAccount.ExecuteCosmos`
- `MsgRotatePQCKey` (`/qorechain.pqc.v1.MsgRotatePQCKey`) -
  `messages.Pqc.RotatePQCKey`

**Sign-bytes helpers** (`authenticator` package) rebuild the exact digest the
chain re-derives: `authenticator.EVMAuthSignBytes` / `CosmosAuthSignBytes`
(32-byte SHA-256 digests) and `RotationSignBytes` (the domain-separated string
both keys sign).

A linked key signs either that digest or a readable text that ends with it; the
network decides and refuses the other form. `authenticator.AuthorizationIsReadable` asks it for your
key; when true, sign `authenticator.CosmosAuthorizationText` or
`authenticator.EVMAuthorizationText` (a MetaMask key with EIP-191 `personal_sign`). On
the testnet this applies to keys linked by a 20-byte Ethereum address.

From chain v3.3.0 such a key may instead sign the same fields as EIP-712 typed
data (`eth_signTypedData_v4`, domain `QoreChain` version `1`, primary type
`QoreChainAuthorization`):

```go
td := authenticator.CosmosAuthorizationTypedData(chainID, account, to, "1000uqor", nonce, digest)
payload, _ := td.JSON()        // hand to the wallet's eth_signTypedData_v4
h := td.Hash()                 // the hash the wallet signs and the chain recomputes
_, sig, _ := authenticator.SignAuthorizationTypedData(privKey, td) // local key: 65-byte r||s||v
```

`authenticator.EVMAuthorizationTypedData` is the MsgExecuteEVM form.

**NONCE semantics:**

- `MsgExecuteEVM.Nonce` = the linked key's **authenticator sequence**: a counter the
  chain keeps in its state for each `(account, linked key)`, starting at 0 and
  incremented by every successful execution. It is **not** the account's EVM
  nonce (`eth_getTransactionCount`). Read it with
  `RestClient.GetAuthNonce(address, pubkey)` (chain v3.2.4, see "Network reads
  added in chain v3.2.4"): 0 for a newly linked key, +1 after each execution the
  chain accepts; abstractaccount code 11 means the value you sent is not the
  chain's.
- `MsgExecuteCosmos.Nonce` = the **per-authenticator sequence** for
  `(account, pubkey)`: the same kind of counter, kept per linked key.

**Permission taxonomy & errors.** Query the on-chain permission schema via
`client.AbstractAccount().PermissionSchema(ctx, &QueryPermissionSchemaRequest{})`
and compare an action to it before submitting. `tx.DecodeTxError` surfaces the
lane failures - codespace `abstractaccount`: `5` SpendingLimitExceeded, `6`
SessionKeyExpired, `10` PermissionDenied, `11` AuthenticatorReplay; codespace
`pqc`: `21` HybridVerifyFailed.

**Key rotation.** `authenticator.RotatePQCKeyMsgFromMnemonic` migrates a legacy
`shake256(mnemonic)` key to the canonical, address-bound key (dual-signs over
`RotationSignBytes`); `authenticator.DerivePQCLegacy` re-derives the old key for
the old-key half.

```go
import (
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/authenticator"
    "github.com/qorechain/qorechain-sdk/packages/go/qorechain/messages"
)

// Phantom ed25519 authenticator authorizes an EVM spend from the canonical
// account; the relayer broadcasts and pays. nonce = the account's CURRENT EVM
// nonce (relayer != owner -> no +1).
digest := authenticator.EVMAuthSignBytes(
    "qorechain-diana", "qor1canonical…", phantomPubkey, // 32-byte ed25519
    "0xRecipient…", "1000000000000000000",              // 1 QOR in aqor (wei)
    nil, currentEVMNonce,
)
signature := phantomSign(digest[:]) // your wallet signs the raw 32 bytes
execMsg := messages.AbstractAccount.ExecuteEVM(
    "qor1relayer…", "qor1canonical…", "ed25519", phantomPubkey, signature,
    "0xRecipient…", "1000000000000000000", nil, 100000, currentEVMNonce,
)

// Migrate a legacy shake256(mnemonic) key to the address-bound key.
res, _ := authenticator.RotatePQCKeyMsgFromMnemonic(
    "qor1canonical…", mnemonic, "qorechain-diana", 1,
    authenticator.DerivationLegacy, authenticator.DerivationCanonical,
)
_ = res.Msg // *pqcv1.MsgRotatePQCKey, broadcast BY the account, hybrid-cosigned
```

See the [authenticators](https://docs.qorechain.io/sdk/guides/authenticators) guide.

### Account created from a phrase typed differently

Older SDK releases hashed the phrase exactly as typed when deriving the PQC key, so an account
created from a phrase with extra spaces, tabs, upper case or full-width characters may have a
registered PQC key that the current SDK no longer derives (the address is the same). When
`pqcdx.EnsurePQCRegistered` reports a key mismatch, read the registered key and call
`authenticator.DetectPQCDerivation`; if it answers `raw-spelling`, build the rotation to the
canonical key with `authenticator.RotateRawSpellingToCanonical` and broadcast it from the
account, cosigned with the old key (`authenticator.DerivePQCRawSpelling` gives that key).

```go
kind, err := authenticator.DetectPQCDerivation(registeredPubKey, address, phraseAsTyped)
if err == nil && kind == authenticator.DetectedRawSpelling {
    res, _ := authenticator.RotateRawSpellingToCanonical(address, phraseAsTyped, chainID, 1)
    _ = res.Msg // *pqcv1.MsgRotatePQCKey, hybrid-cosigned with res.OldKeypair
}
```

The canonical PQC key does not depend on a BIP-39 passphrase: the SDK takes none.

## Chain v3.3.0

`query.ChainUpgradeV3_3_0` (`"v3.3.0"`) is the plan name; check it with
`IsUpgradeApplied`.

**Cross-VM callback from the EVM.** The bridge precompile `0x0901` has a second
method, `executeCrossVMCallWithCallback` (selector `0xe152b7a0`), for a contract
that asks to be called back by the CosmWasm contract or SVM program below its
call. Setting bit `0x80` in `targetVM` on `executeCrossVMCall` is refused by the
network, and by the encoder:

```go
data, err := evm.EncodeCrossVMCallWithCallback(evm.BridgeTargetVMCosmWasm, "qor1...", []byte(`{"swap":{}}`))
_, err = evm.EncodeCrossVMCall(0x81, "qor1...", payload) // *evm.CrossVMTargetVMError, kind crossvm_callback_bit
svm, err := evm.BridgeSVMCallbackData(program, accounts, ixData) // SVM target with callback
```

The precompile answers only once governance opens it; it is closed on mainnet
at the v3.3.0 upgrade.

**EVM gas cap.** `evm.Client.EthEstimateGas` turns the node's "gas required
exceeds allowance" into `*evm.EVMGasCapExceededError` (kind
`evm_gas_cap_exceeded`): the call needs more than the 16,777,216 gas cap, or
more than the sender's balance can pay for.

**Search by height range.** A node refuses a `tx_search` or `block_search`
matching more than 100,000 results (`*tx.SearchTooManyMatchesError`, kind
`search_too_many_matches`). Query with a height range, or walk a long history in
windows (halved automatically when a window still matches too many):

```go
page, err := tx.SearchTxsByHeightRange(rest, []string{"message.sender=qor1..."}, 4_000_000, 4_010_000, 1, 100, nil)
err = tx.SearchTxsInHeightWindows(rest, []string{"message.sender=qor1..."}, 1, latest, nil,
	func(r *tx.TxResult) error { fmt.Println(r.Height, r.TxHash); return nil })
```

**Riding through a network pause.** `tx.BroadcastAndWait` (and everything built
on it) broadcasts once, computes the hash locally (`tx.TxHashHex`) and from then
on only looks the transaction up by hash: connection errors, timeouts and 5xx
answers while waiting are retried until the deadline, and "already in the
mempool" is polled. The deadline is a `*tx.TxInclusionTimeoutError` (kind
`tx_inclusion_timeout`) carrying `TxHash`: look it up later and do not send it
again.

```go
res, err := tx.BroadcastAndWait(tx.BroadcastAndWaitParams{RestURL: rest, TxBytes: built.TxRawBytes, Mode: tx.BroadcastSync})
var te *tx.TxInclusionTimeoutError
if errors.As(err, &te) {
	// unknown outcome: later, tx.WaitForTx(rest, te.TxHash, tx.WaitOptions{}, nil)
}
```

## Development

```sh
cd packages/go
go build ./...
go test ./...
go vet ./...
gofmt -l .
```
