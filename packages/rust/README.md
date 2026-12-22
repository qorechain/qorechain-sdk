# qorechain (Rust)

Rust SDK for QoreChain - network presets, denomination/address utilities, HD
account derivation (native / EVM / SVM), post-quantum (ML-DSA-87) signing, typed
messages for every custom chain module, the full transaction lifecycle (auto-gas,
error decoding, tracking, search), typed queries, WebSocket subscriptions, and
async read clients for the REST (LCD) and `qor_*` JSON-RPC surfaces.

This crate lives in the `qorechain-sdk` monorepo and mirrors the TypeScript,
Python, and Go SDK surfaces for the native chain.

## Install

```toml
[dependencies]
qorechain-sdk = "0.13" # imported as `qorechain`
tokio = { version = "1", features = ["macros", "rt-multi-thread"] }
```

Requires Rust 1.74+.

## Modules

| Module | Purpose |
|---|---|
| `networks` | Network presets (`mainnet` and `testnet` on the public endpoints, `localnet` on localhost), `get_network`, `NetworkConfig::endpoint`. |
| `denom` | `to_base` / `from_base` exact integer money math (no floats). |
| `address` | bech32 ⇄ hex conversion and validation. Strict checks: `validate_account_address` (`qor`, 20 or 32 bytes), `validate_validator_address` (`qorvaloper`, 20 bytes), `validate_consensus_address` (`qorvalcons`, 20 bytes), the `is_valid_*_address` forms, and `qor_to_evm` / `evm_to_qor` (20 bytes). |
| `accounts` | BIP-39 mnemonics + HD derivation (native, EVM, SVM). |
| `pqc` | ML-DSA-87 (FIPS 204) keygen / sign / verify + hybrid extension. |
| `proto` | Generated prost types for every QoreChain custom module. |
| `msg` | Typed message composers (59 custom + standard Native) and `to_any`. |
| `query` | `RestClient`, `JsonRpcClient`, typed `qor_*` `QorClient`, and `TypedQueryClient`. |
| `client` | `create_client` / `ClientBuilder` composing the read clients + fees. |
| `chain_id` | `fetch_chain_id` / `check_chain_id`: compare the node's chain id with the expected one. |
| `tx` | `bank_send`, `send_messages`, `build_hybrid_tx`, `broadcast`, auto-gas, error decoding, tracking, and search. |
| `subscribe` | WebSocket new-block / tx subscriptions over the chain RPC `/websocket`. |
| `utils` | Hashing (sha256/keccak256/ripemd160), exact unit math, EVM/SVM address validators. |
| `ai` | AI pre-flight risk/anomaly scoring over the EVM precompiles (`simulate_with_risk_score`). |
| `cross_vm` | Unified cross-VM call helper over `MsgCrossVMCall` (single + atomic triple-VM). |
| `pqc_dx` | PQC key helpers: idempotent PQC-key registration + classical→hybrid migration. |
| `evm_window` | The v3.2.0 EVM authorisation window: local bounds, `evm_window` status query, refusal classifier. |
| `kem` | The v3.2.5 KEM key registry: key check and the `/qorechain/pqc/v1/kem/{address}` read. |
| `abstractaccount` | The v3.2.5 abstract-account reads: stored spending rules and linked keys. |
| `upgrades` | Which chain releases a network has applied (`applied_plan`, cached). |

### Typed messages and composers

Every QoreChain custom-module message (59 across amm, bridge, rdk, multilayer,
pqc, svm, lightnode, license, abstractaccount, crossvm, rlconsensus) plus the
common standard Native messages have typed composers under `msg`. Each returns a
prost message; the `*_any` variants pack it into a `cosmrs::Any` with the correct
type URL, ready for `tx::send_messages` or `tx::build_hybrid_tx`.

New in chain v3.1.97: `msg::svm::update_params` builds
`/qorechain.svm.v1.MsgUpdateParams`, the governance message that replaces the SVM
module's runtime `SVMParams` wholesale (so `enabled` - and therefore closing the
SVM lane - is an ordinary proposal rather than a binary release). The replacement
is wholesale, so every field must be given: from chain v3.2.8 the composer takes a
`msg::svm::SvmParamsUpdate` and refuses a field left out (see "Chain v3.2.8").

```rust
use qorechain::msg;
use cosmrs::proto::cosmos::base::v1beta1::Coin;

let any = msg::amm::swap_exact_in_any(
    "qor1sender",
    1,                                  // pool id
    Coin { denom: "uqor".into(), amount: "1000".into() },
    "uatom",
    "990",
);
assert_eq!(any.type_url, "/qorechain.amm.v1.MsgSwapExactIn");
```

The prost types are generated offline by `scripts/codegen-rust.sh` (buf +
`protoc-gen-prost`) and committed under `src/proto`, so `cargo build` needs no
protoc. Type URLs use the exact on-chain message names (e.g.
`MsgRegisterPQCKey`), which is what the chain's interface registry resolves.

### Out of scope

Browser wallet adapters and EVM/SVM transaction adapters are intentionally not
bundled - Rust dApps use `ethers-rs`/`alloy` (EVM) and the Solana SDK (SVM)
directly. The ICS-20 IBC `MsgTransfer` is not bundled either (the underlying
proto crate omits IBC types); build it with `ibc-proto` and pack it via
`msg::to_any` using `msg::cosmos::MSG_TRANSFER`.

## Quickstart

### Create a client

```rust,no_run
use qorechain::ClientBuilder;

#[tokio::main]
async fn main() -> qorechain::Result<()> {
    let client = ClientBuilder::new().build()?; // defaults to "testnet"
    println!("{:?}", client.network.chain_id); // Some("qorechain-diana")

    let balances = client
        .rest
        .get_all_balances("qor15yk64u7zc9g9k2yr2wmzeva5qgwxps6yjecvvu")
        .await?;
    let stats = client.qor.get_ai_stats().await?;
    let fee = client.fees.estimate("fast").await?; // static fee, no request
    let _ = (balances, stats, fee);
    Ok(())
}
```

### Network presets

From 0.12.0 the `mainnet` and `testnet` presets use the public endpoints;
before, both pointed at localhost. All built-in hostnames live in one table in
`src/networks.rs`.

| Preset | Chain id | EVM chain id | REST, RPC, EVM JSON-RPC | EVM WebSocket | gRPC | SVM |
|---|---|---|---|---|---|---|
| `mainnet` | `qorechain-vladi` | 9801 | public | none | none | none |
| `testnet` | `qorechain-diana` | 9800 | public | public | none | none |
| `localnet` | `qorechain-devnet` | 9800 | `localhost` (`:1317`, `:26657`, `:8545`) | `ws://localhost:8546` | `localhost:9090` | `localhost:8899` |

- The public testnet endpoints have a per-IP rate limit at the edge. For
  production, run your own node (or use a provider) and pass its URLs.
- Neither public network serves gRPC, mainnet has no public EVM WebSocket (poll
  instead), and no SVM endpoint is preset because SVM transactions are not open
  on either network. Those fields are `None`, and
  `NetworkConfig::endpoint("evm_ws")` (or `"grpc"`, `"svm_rpc"`) returns
  `Error::EndpointNotConfigured` ("evm_ws is not configured for the mainnet
  preset; set endpoints.evm_ws (or use your own node)") instead of falling back
  to localhost.
- `Endpoints::grpc`, `evm_ws` and `svm_rpc` are `Option<String>` from 0.12.0.
- `https://download.qore.host/<net>/latest.json` is a release manifest
  (version, peers, state sync), not an endpoint.

Any endpoint can be overridden; an override replaces the preset value:

```rust,no_run
use qorechain::ClientBuilder;

let client = ClientBuilder::new()
    .network("mainnet")
    .rest("https://rest.example")
    .evm_rpc("https://evm.example")
    .evm_ws("wss://ws.example")
    .build()
    .unwrap();
// client.network.chain_id == Some("qorechain-vladi".into())

// The pre-0.12 localhost defaults:
let local = ClientBuilder::new().network("localnet").build().unwrap();
```

Before signing, `client.check_chain_id().await?` asks the node at the resolved
REST endpoint for its chain id and returns `Error::ChainIdMismatch { expected,
reported }` when it is not the resolved one (the preset's, or the `.chain_id(...)`
override). The free functions `chain_id::fetch_chain_id(&rest)` and
`chain_id::check_chain_id(&rest, expected)` do the same for any `RestClient`.

### Derive accounts

```rust
use qorechain::accounts::{
    derive_evm_account, derive_native_account, derive_svm_account, generate_mnemonic,
};

let mnemonic = generate_mnemonic(128).unwrap();

let native = derive_native_account(&mnemonic, 0).unwrap(); // qor1...
let evm = derive_evm_account(&mnemonic, 0).unwrap();       // 0x... (EIP-55)
let svm = derive_svm_account(&mnemonic, 0).unwrap();       // base58 ed25519
```

Derivation paths: native `m/44'/118'/0'/0/{i}`, EVM `m/44'/60'/0'/0/{i}`,
SVM `m/44'/501'/{i}'/0'`. Invalid mnemonics (wrong checksum) return an error,
and so does an index of 2^31 (2147483648) or more; the largest index is
2147483647.

### Post-quantum signing

```rust
use qorechain::pqc::{
    build_hybrid_signature_extension, generate_pqc_keypair, pqc_sign, pqc_verify,
    ALGORITHM_DILITHIUM5,
};

let kp = generate_pqc_keypair().unwrap();             // ML-DSA-87: 2592 / 4896
let sig = pqc_sign(&kp.secret_key, b"...").unwrap();  // 4627-byte signature
assert!(pqc_verify(&kp.public_key, b"...", &sig));

let ext =
    build_hybrid_signature_extension(ALGORITHM_DILITHIUM5, &sig, Some(&kp.public_key)).unwrap();
// serializes to {"algorithm_id":1,"pqc_signature":"<base64>","pqc_public_key":"<base64>"}
let _ = ext;
```

> **A random key cannot be derived again.** `generate_pqc_keypair()`
> makes a new random key each time; nothing can rebuild it later. For an
> account's key use `derive_pqc_canonical(address, mnemonic)` (the same key every
> time from the account's phrase) or a recovery code (`unified_account_from_seed`
> with `SeedPqcOptions::recovery_code`). If you register a random key, back up its secret key, or
> the account can no longer sign.

#### The two official PQC key rules

An account's ML-DSA-87 key comes from its recovery phrase by one of two
official rules (module `pqc_rules`). `address` is the lower-case `qor1` address
(a `0x` or upper-case address is read as that form), the phrase is the canonical
BIP-39 spelling and `n` is the generation, written in decimal.

- **Rule 1, the phrase rule**, for wallets that hold the phrase words.
  Generation 0 is `derive_pqc_canonical`; generation `n` (1..32) is
  `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`.
  Use `derive_pqc_phrase_rule(address, phrase, n)`.
- **Rule 2, the path rule**, for wallets that get BIP-32 nodes but never the
  phrase. The node is `m/44'/118'/0'/20561'/i'` (`pqc_path_rule_hd_path(i)`,
  all hardened) and the seed is
  `SHAKE-256("qorechain:pqc:path:v1|" + address + "|" + n + "|" || node_private_key, 32)`,
  generation 0..32. Use `derive_pqc_path_rule(address, phrase, i, n)`, or
  `pqc_path_rule_node_key(phrase, i)` plus
  `derive_pqc_path_rule_from_node_key(address, &node_key, n)` when the node key
  comes from elsewhere.

`derive_pqc_key_by_rule(address, phrase, PqcKeyRuleMatch::new(rule, n), i)`
derives any one of them, including two older kinds of key that are recognised
but never created: the legacy key (`SHAKE-256(phrase as stored)`) and the
raw-spelling keys (rule 1 generations 0..32 over the phrase exactly as stored,
before canonical form). Both still need a phrase that is valid BIP-39 once put in
canonical form. Rule 2 is defined only for the address of the classical key
`m/44'/118'/0'/0/i`, in Cosmos form or eth-style form.

Generation 32 is the last one of either rule. `next_pqc_key_rotation(current)`
gives the next rule and generation (phrase `n` to phrase `n + 1`, path `n` to
path `n + 1`, a legacy key to phrase 0, a raw-spelling key `n` to phrase `n`), and
`derive_pqc_next_rotation(address, phrase, current, i)` derives that key. Past
generation 32 both return an error of kind `pqc_generation_exhausted`
(`PqcGenerationExhaustedError::from_error` gives the rule and generation): there
is no wrap-around, so move the funds to a new account with a new recovery phrase.

To sign, use the key that is registered on chain. `resolve_pqc_key` reads it
(`GET /qorechain/pqc/v1/account/{address}`) and tries the candidates in the
official order (`pqc_key_search_order()`: phrase 0, phrase 1..32, path 0..32,
legacy, raw-spelling 0..32, 100 candidates at most), returning the rule, generation
and keypair of the first match. Rule 2 is tried only when the address is the
`m/44'/118'/0'/0/i` address (Cosmos or eth-style form) at the account index given;
the raw-spelling keys only when the phrase as given is not already in canonical form:

```rust,ignore
use qorechain::pqc_rules::{resolve_pqc_key, PqcKeyNotFoundError, ResolvePqcKeyOptions};
use qorechain::{RestClient, KIND_PQC_KEY_NOT_FOUND};

let rest = RestClient::new("https://api.qore.host");
match resolve_pqc_key(&rest, address, phrase, ResolvePqcKeyOptions::default()).await {
    Ok(found) => println!("{} generation {}", found.rule, found.generation),
    Err(e) if e.kind() == Some(KIND_PQC_KEY_NOT_FOUND) => {
        // reason: NoMatch (a key is registered, none of ours) or NotRegistered.
        let detail = PqcKeyNotFoundError::from_error(&e).unwrap();
        println!("do not sign: {:?}", detail.reason);
    }
    Err(e) => return Err(e), // network trouble: never read as "not registered"
}
```

`ResolvePqcKeyOptions` takes the path rule's account index and an optional cache
of the matched rule and generation per address (a
`HashMap<String, PqcKeyRuleMatch>` works). When the registered key differs from
the cached one, the entry is removed before the full search and the new match is
stored; it is also removed when nothing matches or the account has no key. A
custom `PqcKeyRuleCache` implements `get`, `set` and `remove`. `resolve_pqc_key_offline` does the same with a public key
you already have, and `fetch_registered_pqc_public_key` only reads it. An
unreadable answer is retried once and then returned as an error. Error messages
never contain the phrase.

**Account index.** `resolve_pqc_key` and `resolve_pqc_key_offline` use the
`account_index` you pass (default 0) and do not search other indexes: pass the
index the address was derived at. When nothing matches and the address is not
derived from the phrase at that index (neither the `m/44'/118'/0'/0/i` address in
Cosmos or eth-style form nor the eth-native `m/44'/60'/0'/0/i` address), they
return an error of kind `pqc_account_index_mismatch`
(`PqcAccountIndexMismatchError::from_error` gives the address and index;
`PqcKeyNotFoundError::from_error` reads it as a no-match). A wallet that does not
know the index may try a range of indexes itself (for example 0..99); the SDK
does not.

A note on eth-native accounts and portability: this SDK and QoreX derive the
classical key of an eth-native account at `m/44'/60'/0'/0/i`. A path-based
signer, such as a hardware wallet, that derives eth-native accounts at
`m/44'/118'/0'/0/i` and shows an eth-style address gives a different eth-native
account for the same phrase, and the two cannot be moved from one wallet to the
other. Cosmos-kind accounts (`m/44'/118'/0'/0/i`, `qor1` address from
RIPEMD160(SHA256(pubkey))) are the same everywhere. The path rule's node
(`m/44'/118'/0'/20561'/i'`) does not depend on any of this.


**Lengths are exact.** Every entry point validates its inputs against the FIPS
204 sizes - signature 4627, public key 2592, secret key 4896 - before touching
the underlying library, and rejects anything else (`pqc_verify` returns `false`,
the signing paths return `Err`). A signature carrying even one extra trailing
byte is not valid. This is the SDK's own guarantee rather than an inherited one:
ML-DSA implementations disagree about trailing bytes (the Go binding over CIRCL
v1.6.1 accepts a 4628-byte signature; `fips204` does not), so the strict rule is
stated and tested here to keep every language binding on the same side.
`is_valid_pqc_signature_len` / `is_valid_pqc_public_key_len` /
`is_valid_pqc_secret_key_len` expose the check.

### Denomination math

```rust
use qorechain::{from_base, to_base};

assert_eq!(to_base("1.5", 6).unwrap(), "1500000");
assert_eq!(from_base("1500000", 6).unwrap(), "1.5");
```

All amount math is exact integer arithmetic on decimal strings - never floating
point - so conversions never drift for any magnitude.

## Transactions

The `tx` module builds, signs, and broadcasts native transactions, and provides
end-to-end hybrid (classical secp256k1 + post-quantum ML-DSA-87) signing:

- `bank_send` builds and signs a `cosmos.bank.v1beta1.MsgSend` into a
  broadcast-ready `TxRaw` (`SIGN_MODE_DIRECT`).
- `broadcast` POSTs signed bytes to the REST `/cosmos/tx/v1beta1/txs` endpoint
  (`sync` / `async` / `block`).
- `fee_from_estimate` turns a fee estimate body carrying `suggested_fee_uqor`
  into a `Fee`. The amount must be a positive integer and at most
  `ceil(gas * 1.5)` uqor (`FEE_ESTIMATE_MAX_GAS_PRICE`), and `gas` a positive
  integer up to `MAX_COSMOS_TX_GAS`; anything else is an error. `RestClient::get_fee_estimate` reads the node fee advice route
  (`/qorechain/ai/v1/node/fee_estimate`), which is node-local advice; size real
  fees with `tx::estimate_fee` (simulation) or `client.fees.estimate` (the
  static fee, which sends no request).
- `build_hybrid_tx` produces a tx carrying the classical signature in
  `TxRaw.signatures` PLUS an ML-DSA-87 signature in the `TxBody`
  `PQCHybridSignature` extension. The PQC half signs the per-network hybrid
  sign-bytes of `B0` (the body without the extension) and `A` (authInfo) - see
  below; the classical half signs the final body. The signer's PQC key must
  be registered on-chain first (`MsgRegisterPQCKeyV2` with its possession proof;
  `ensure_pqc_registered` does this once). `include_pqc_public_key` only copies
  the key into the extension; the chain does not register it from there.
- `broadcast_hybrid_tx` builds, signs and broadcasts a hybrid tx, choosing the
  sign-bytes version per network and retrying once on a version mismatch.

### Hybrid sign-bytes v1 / v2 (chain v3.2.0, testnet v3.1.98)

Chain release `v3.2.0` - which the testnet already took under the earlier name
`v3.1.98` - changed the bytes the ML-DSA-87 key signs. Each network verifies
exactly **one** form:

| form | bytes |
|---|---|
| v1 (legacy) | `BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A` |
| v2 | `"qorechain-pqc-hybrid-v2" ‖ BE64(len chainId) ‖ chainId ‖ BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A` |

v2 adds a domain tag and binds the chain id, so a PQC signature made for one
network never verifies on another. The key-migration (`MsgMigratePQCKey`) and
bridge-attestation payloads changed in the same release; the `signbytes` module
has v1/v2 builders and a version-dispatching builder for all three
(`hybrid_sign_bytes`, `migration_sign_bytes`, `bridge_attestation_sign_bytes`).

**Which form (the `auto` rule).** `qorechain-vladi` (mainnet) and
`qorechain-diana` (testnet) existed before v2: they verify v1 until the v2
upgrade plan is applied on them, and v2 after. Any other chain verifies v2 from
its first block.

**The switch has two plan names, so ask for both.** `SIGN_BYTES_V2_UPGRADES ==
["v3.2.0", "v3.1.98"]` (`SIGN_BYTES_V2_UPGRADE` is the primary, `"v3.2.0"`):
mainnet applies `v3.2.0`, the testnet already applied `v3.1.98` and keeps that
record forever. A client that asks one name only reads height 0 on the other
network, signs v1, and has every hybrid transaction there refused with `pqc`
code 21.

With `SignBytesMode::Auto` (the default on the async paths) the SDK first reads
the node's protocol feature switches (chain v3.2.4 and later),

    GET {rest}/qorechain/pqc/v1/protocol_features

and signs v2 when the listed feature `pqc-sign-bytes-v2`
(`PQC_SIGN_BYTES_V2_FEATURE`) is enabled, v1 when the node lists its features and
that one is disabled or absent. This also covers a fresh network that reuses one
of the legacy chain ids: it enables every feature at genesis and never applies
an upgrade plan. Only when that query cannot answer (an older node, a transport
error, an unexpected or empty payload) does it ask, for each name in order,

    GET {rest}/cosmos/upgrade/v1beta1/applied_plan/{name}  ->  {"height":"<n>"}

and sign v2 when **any** `n > 0` (compared numerically - the height is a
string, and a missing one counts as 0). The lookup stops at the first positive
height. The answer is cached per `(rest URL, chain id)` for about a minute
(`SignBytesResolver::with_ttl`, `force_refresh`, `clear_cache`). If the chain
still refuses the tx with `pqc` code 21 ("hybrid PQC signature verification
failed"), the SDK re-asks the node, re-signs and broadcasts **once** more. A
legacy chain with no REST URL, or a failed plan query after the features could
not answer, is an error - the SDK never guesses.

**Today:** both networks verify **v2 only**: the testnet applied `v3.1.98`,
mainnet applied `v3.2.0`.

**Override.** Pass an explicit version to pin the form with no network call:
`SignBytesMode::V1` / `V2` on the async paths (never retried), or
`sign_bytes_version: Some(SignBytesVersion::V1 | V2)` on the pure builders.
`build_hybrid_tx` and `sign_eth::sign_hybrid_eth` are synchronous and
network-free: with `sign_bytes_version: None` they sign v2 on a chain born with
v2 and **fail** on `qorechain-vladi` / `qorechain-diana` rather than silently
picking v1. The version used is reported on `BuiltTx::sign_bytes_version` /
`EthBuiltTx::sign_bytes_version`.

```rust,no_run
use qorechain::signbytes::{SignBytesMode, SignBytesResolver, SignBytesVersion};
use qorechain::tx::{broadcast_hybrid_tx, build_hybrid_tx, BroadcastMode, BuildHybridTxParams};

# async fn run(mut params: BuildHybridTxParams) -> qorechain::Result<()> {
let rest = &qorechain::get_network("testnet")?.endpoint("rest")?;

// Resolve once, then build offline.
let version = SignBytesResolver::new()
    .resolve(SignBytesMode::Auto, &params.chain_id, Some(rest))
    .await?;
params.sign_bytes_version = Some(version);
let built = build_hybrid_tx(params.clone())?;
assert_eq!(built.sign_bytes_version, Some(version));

// Or let the SDK resolve, sign, broadcast and retry once on a pqc/21 refusal.
let sent = broadcast_hybrid_tx(params, SignBytesMode::Auto, rest, BroadcastMode::Sync).await?;
println!("{} (retried: {})", sent.sign_bytes_version, sent.retried);

// Pin the form explicitly (no network call, no retry).
let _ = SignBytesVersion::V1;
# Ok(())
# }
```

Transaction proto encoding/signing is delegated to the `cosmrs` crate; no
proto/crypto primitives are reimplemented here.

### One post-quantum signature per transaction (chain v3.3.0)

From chain v3.3.0 a transaction carries at most one post-quantum hybrid
signature. A transaction whose signers include two different accounts that each
sign with their own post-quantum key cannot execute, so the multi-signer
builders refuse it before signing with `Error::Kind` of kind
`pqc_single_hybrid_extension` ("a transaction carries at most one post-quantum
signature; send one transaction per post-quantum signer or use a post-quantum
multisig account"). The chain's own refusal decodes to the same kind
(`err.kind()`). Signers that share one post-quantum key still sign together
with one extension; with a single key the result is exactly the transaction
`build_hybrid_tx` builds. A signer without a post-quantum key is refused unless
`allow_keyless_signers` is set for a network in the optional hybrid mode.

```rust,ignore
use qorechain::KIND_PQC_SINGLE_HYBRID_EXTENSION;

match build_multi_signer_hybrid_tx(params) {
    Err(e) if e.kind() == Some(KIND_PQC_SINGLE_HYBRID_EXTENSION) => {
        // Send one transaction per post-quantum signer instead.
    }
    other => { let _built = other?; }
}
```

```rust
use qorechain::tx::{
    build_multi_signer_hybrid_tx, BuildMultiSignerHybridTxParams, HybridSigner,
};
use qorechain::signbytes::SignBytesVersion;

let built = build_multi_signer_hybrid_tx(BuildMultiSignerHybridTxParams {
    // In the transaction's signer order.
    signers: vec![
        HybridSigner { private_key: alice.private_key.clone(), public_key: alice.public_key.clone(),
                       account_number: 12, sequence: 4, pqc_keypair: Some(shared_pqc.clone()) },
        // A second signer may join only with the SAME post-quantum key.
        HybridSigner { private_key: bob.private_key.clone(), public_key: bob.public_key.clone(),
                       account_number: 31, sequence: 0, pqc_keypair: Some(shared_pqc) },
    ],
    messages: vec![msg_from_alice, msg_from_bob],
    fee,
    chain_id: "qorechain-vladi".into(),
    memo: String::new(),
    timeout_height: 0,
    sign_bytes_version: Some(SignBytesVersion::V2),
    allow_keyless_signers: false,
})?;
```

For distributed signing: `build_multi_signer_auth_info`, then
`multi_signer_hybrid_sign_bytes` (the bytes every key signs and the ordered
distinct keys), each key holder signs with `pqc_sign`,
`attach_multi_signer_hybrid_signatures` (checks count, order and that each
signature verifies) returns the final body, and each signer signs it with
`sign_direct_signature`.

`build_multi_signer_hybrid_tx_checked(params, rest_url, &addresses)` first
checks that every signer's key is the one the network has registered for its
address and refuses otherwise, naming the signer (the plain
`build_multi_signer_hybrid_tx` skips it); the distributed flow runs the same
check with `check_multi_signer_registered_keys`.

### Generic messages, auto-gas, tracking, and search

```rust,no_run
use qorechain::{msg, tx};
use cosmrs::proto::cosmos::base::v1beta1::Coin;

# async fn run(priv_key: Vec<u8>, pub_key: Vec<u8>) -> qorechain::Result<()> {
let rest = "http://localhost:1317";

// Build any messages and sign them with send_messages.
let messages = vec![msg::amm::swap_exact_in_any(
    "qor1sender",
    1,
    Coin { denom: "uqor".into(), amount: "1000".into() },
    "uatom",
    "990",
)];

let built = tx::send_messages(tx::SendMessagesParams {
    private_key: priv_key,
    public_key: pub_key,
    messages,
    chain_id: "qorechain-diana".into(),
    account_number: 1,
    sequence: 0,
    // Auto-gas via simulate. A simulation the chain refuses with a registered
    // error is `Error::Tx` naming it (e.g. stakingtier 12, "no bonus to claim");
    // `tx::decode_refusal_text(text)` names any text-only refusal the same way.
    // A multiplier <= 0 takes the default rule: exact gas for a hybrid tx on
    // chain v3.2.5 (see "Exact gas on chain v3.2.5"), else gas_used x 1.4.
    fee: tx::estimate_fee(rest, &[], 0.0, "0.15uqor").await?,
    memo: String::new(),
    timeout_height: 0,
})?;

// Broadcast and wait for inclusion; a failed code returns a typed QoreTxError.
let result = tx::broadcast_and_wait(rest, &built.tx_raw_bytes, tx::WaitOptions::default()).await?;
println!("included at height {}", result.height);

// Search by events.
let page = tx::search_txs(rest, &["message.sender=qor1sender"], 1, 50).await?;
let _ = page.total;
# Ok(())
# }
```

### Riding through a chain upgrade

During a chain upgrade the network pauses for a short while: no blocks, and
the REST, RPC and EVM endpoints stall or answer with errors. `broadcast_and_wait`
sends a transaction exactly once and then looks it up by its hash
(`tx_hash_of(&tx_bytes)`, the upper-case hex SHA-256 the node uses), so a lost
broadcast answer or "tx already in mempool" (code 19) is polled, never sent
again. While waiting, connection errors, timeouts and HTTP 408 / 429 / 5xx
answers count as "not known yet". A transaction not seen by the deadline is
`Error::Kind` of kind `tx_inclusion_timeout` carrying the hash
(`err.tx_hash()`): look it up later, do not resend. `PqcDx` registration and
proof helpers wait the same way.

```rust,ignore
match tx::broadcast_and_wait(rest, &tx_bytes, tx::WaitOptions::default()).await {
    Ok(r) => println!("included at {}", r.height),
    Err(e) if e.kind() == Some(qorechain::KIND_TX_INCLUSION_TIMEOUT) => {
        let hash = e.tx_hash().unwrap(); // check later with tx::get_tx(rest, hash)
    }
    Err(e) => return Err(e),
}
```

### Searching by height range (chain v3.3.0)

From chain v3.3.0 a node refuses a `tx_search` / `block_search` that matches
more than 100,000 transactions or blocks; the refusal is `Error::Kind` of kind
`search_too_many_matches`. Query with a height range, or let the SDK walk a
long span in windows (10,000 blocks by default, halved when a window is still
too broad):

```rust,ignore
let page = tx::search_txs_by_height_range(rest, &["message.sender=qor1..."], 4_000_000, 4_001_000, 1, 100).await?;
let all = tx::search_txs_in_height_windows(rest, &["message.sender=qor1..."], 4_000_000, 4_881_500, None).await?;
```

### EVM gas cap (chain v3.3.0)

An EVM transaction may carry at most 16,777,216 gas (`DEFAULT_EVM_TX_MAX_GAS`,
checked by `validate_evm_gas_limit`). When `eth_estimateGas` answers "gas
required exceeds allowance", `AiClient::simulate_with_risk_score` returns
`Error::Kind` of kind `evm_gas_cap_exceeded` naming the cap; map your own
`eth_estimateGas` errors with `classify_evm_estimate_error`.

### Chain v3.3.0 at a glance

```rust,ignore
use qorechain::{is_upgrade_applied, RestClient, CHAIN_UPGRADE_V3_3_0};

let rest = RestClient::new("https://api.qore.host");
if is_upgrade_applied(&rest, CHAIN_UPGRADE_V3_3_0, None).await? {
    // One post-quantum signature per transaction, 16,777,216 EVM gas cap,
    // height ranges for searches past 100,000 matches, cross-VM callback.
}
```

Refusals are typed. `tx::check_broadcast_response(&resp)` turns a sync
broadcast answer with a CheckTx code into `Error::Tx` (codespace, code, reason,
`kind()`); `tx::broadcast_checked` does both steps. A failed simulation
(`tx::estimate_gas`) reads the codespace and code from the node's text
("codespace: pqc code: 231", "Query failed with (6): ...") the same way. A
possession proof for a key that is already proven decodes to kind
`pqc_possession_already_proven` ("this key's possession is already proven;
nothing to send"), and `PqcDx::ensure_pqc_possession_proven` reports it as
already proven.

### Linked keys: EIP-712 authorization (chain v3.3.0)

A MetaMask-style linked key signs the readable "QoreChain authorization v1"
text with `personal_sign`, or the same fields as EIP-712 typed data with
`eth_signTypedData_v4` (domain `QoreChain` / `1`, primary type
`QoreChainAuthorization`), never a bare digest.

```rust,ignore
use qorechain::authorization::{
    cosmos_authorization_typed_data_hash, authorization_typed_data, authorization_details_text,
    sign_authorization_typed_data,
};

// For a browser wallet: the JSON to pass to eth_signTypedData_v4.
let details = authorization_details_text(&[("to", to.into()), ("amount", "1500000uqor".into()), ("nonce", nonce.to_string())]);
let typed = authorization_typed_data("send", chain_id, account, &details, &digest);
// Or sign locally with the linked secp256k1 key (65 bytes r || s || v).
let hash = cosmos_authorization_typed_data_hash(chain_id, account, to, "1500000uqor", nonce, &digest);
let signature = sign_authorization_typed_data(&private_key, &hash)?;
```

### Typed queries

`TypedQueryClient` runs the modules' gRPC `Query` services over the chain RPC
`abci_query` transport (no gRPC dependency) and returns the strongly typed prost
responses:

```rust,no_run
use qorechain::TypedQueryClient;

# async fn run() -> qorechain::Result<()> {
let q = TypedQueryClient::new("http://localhost:26657");
let acct = q.pqc_account("qor1...").await?;     // qorechain.pqc.v1.Query/Account
let slot = q.svm_slot().await?;                 // qorechain.svm.v1.Query/Slot
let _ = (acct.found, slot.slot);
# Ok(())
# }
```

Chain v3.1.83 adds `amm`, `license`, and `abstractaccount` typed query methods,
the `multilayer` `anchor` / `anchors` state-anchor queries, and abstractaccount
`register_authenticator_any` / `revoke_authenticator_any` message composers.

### Sidechains, paychains & rollups (v0.4.0)

The multilayer (sidechains/paychains) and `rdk` (rollup) modules have typed
composers under `msg` and typed reads on `TypedQueryClient`. Compose a write with
`msg::multilayer::*_any` / `msg::rdk::*_any` (the `_any` variants pack the message
into a `cosmrs::Any`) and sign it with `tx::send_messages`; read layer and rollup
state through the typed query client.

```rust,no_run
use qorechain::{msg, TypedQueryClient};

# async fn run() -> qorechain::Result<()> {
// Multilayer: register a sidechain / paychain, anchor state, route a tx.
let register = msg::multilayer::register_sidechain_any(
    "qor1creator", "game-l2", "game sidechain", 0, 0, 0, 0, vec![], vec![]);
let route = msg::multilayer::route_transaction_any(
    "qor1sender", b"...".to_vec(), "game-l2", 0, "");

// Rollups (rdk): create a rollup, submit a batch, execute a withdrawal.
let create = msg::rdk::create_rollup_any("qor1creator", "r1", "default", "evm", 1);
let withdraw = msg::rdk::execute_withdrawal_any(
    "qor1submitter", "r1", 0, 0, "qor1rcpt", "uqor", 100, vec![vec![0x01]]);

// Typed reads.
let q = TypedQueryClient::new("http://localhost:26657");
let layer = q.multilayer_layer("game-l2").await?;
let layers = q.multilayer_layers().await?;
let stats = q.multilayer_routing_stats().await?;
let rollup = q.rdk_rollup("r1").await?;
let _ = (register, route, create, withdraw, layer, layers, stats, rollup);
# Ok(())
# }
```

See the [multilayer](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/multilayer.md) and
[rollups](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/rollups.md) guides.

### AI pre-flight risk scoring (v0.5.0)

The `ai` module exposes QoreChain's on-chain AI risk/anomaly model over two EVM
precompiles, so you get an advisory verdict on a transaction before broadcasting
it. `AiClient::simulate_with_risk_score` bundles a gas estimate, the
`aiRiskScore` precompile (`AI_RISK_SCORE_PRECOMPILE`, `0x…0B01`), and the
`aiAnomalyCheck` precompile (`AI_ANOMALY_CHECK_PRECOMPILE`, `0x…0B02`) into one
`Preflight`.

```rust,no_run
use qorechain::{AiClient, PreflightTx};

# async fn run() -> qorechain::Result<()> {
let ai = AiClient::new("https://evm.example");

let verdict = ai.simulate_with_risk_score(PreflightTx {
    from: "0xSender".into(),
    to: "0xContract".into(),
    data: vec![0xde, 0xad, 0xbe, 0xef],
    value: "0".into(),
}).await?;
if !verdict.safe { /* AI pre-flight flagged the transaction */ }

// Or call the precompiles individually.
let risk = ai.ai_risk_score(b"\xde\xad\xbe\xef").await?;
let anomaly = ai.ai_anomaly_check("0xSender", 1_000_000).await?;
let _ = (risk, anomaly);
# Ok(())
# }
```

See the [AI pre-flight](https://docs.qorechain.io/sdk/guides/ai-preflight) guide.

### Unified cross-VM calls (v0.5.0)

The `cross_vm` module wraps `MsgCrossVMCall` so you can route a single call - or
several atomically in **one** transaction (`call_atomic`) - across the EVM,
CosmWasm, and SVM VMs (`VM_TYPES`). A `Payload::Raw(bytes)` is sent as-is (the
EVM form: ABI-encoded calldata); a `Payload::CosmWasm(json)` is serialized to
compact UTF-8 JSON.

```rust,no_run
use qorechain::{cross_vm::CrossVm, CallOptions, Payload, VM_TYPE_COSMWASM, VM_TYPE_EVM, VM_TYPE_SVM};
use serde_json::json;

# async fn run(xvm: CrossVm) -> qorechain::Result<()> {
// Single call into a CosmWasm contract (payload JSON-encoded).
let res = xvm.call(&CallOptions::new(
    VM_TYPE_COSMWASM, "qor1contract…", Payload::CosmWasm(json!({ "increment": {} })),
)).await?;

// Atomic triple-VM batch in ONE tx.
let atomic = xvm.call_atomic(&[
    CallOptions::new(VM_TYPE_EVM, "0xC…", Payload::Raw(abi_calldata)),
    CallOptions::new(VM_TYPE_SVM, "Prog…", Payload::Raw(raw_bytes)),
    CallOptions::new(VM_TYPE_COSMWASM, "qor1…", Payload::CosmWasm(json!({ "stake": {} }))),
]).await?;

let built = xvm.build_call(&CallOptions::new(VM_TYPE_EVM, "0xC…", Payload::Raw(raw_bytes)))?;
let status = xvm.get_message("42").await?; // read a routed message's status
let _ = (res, atomic, built, status);
# Ok(())
# }
```

A `CrossVm` is a struct literal carrying the signer's key material, chain id,
account number / sequence, fee, REST URL, and an optional `QorClient` for
`get_message`. See the [cross-VM](https://docs.qorechain.io/sdk/guides/cross-vm) guide.

**Immediate vs queued (chain v3.1.97).** A call now executes **inside the
transaction** by default and the chain returns the callee's answer.
`call_with_responses` / `call_atomic_with_responses` decode it into
`CrossVmCallResponse { message_id, executed, data, gas_used }`. Set
`CallOptions::queue(true)` (the proto's `async` field) to only enqueue the
message for a later `MsgProcessQueue` dispatch - the response then carries just
the id with `executed == false`, and the outcome is read afterwards with
`get_message`.

`CallOptions::source_vm` is **ignored by the chain** from v3.1.97: the origin
lane is derived from the execution context rather than from the caller's own
description of itself. The SDK still sends the field so older nodes keep
accepting the message.

### Cross-VM calls from the EVM with a callback (chain v3.3.0)

The bridge precompile `0x0901` takes `executeCrossVMCall(uint8,string,bytes)`
(`0x3c11078c`) and, from chain v3.3.0, `executeCrossVMCallWithCallback`
(`0xe152b7a0`, target VM 1 CosmWasm or 2 SVM) for a contract that asks to be
called back (written to be reentered). Older clients set bit 0x80 on the target
VM of the plain call; the network now refuses 0x81 / 0x82 and so does
`crossvm_call_data` (kind `crossvm_callback_bit`). The bridge answers only once
governance opens it; on mainnet it is closed at the upgrade and opens through
governance.

```rust,ignore
use qorechain::{crossvm_call_data, crossvm_call_with_callback_data, decode_bridge_answer};

let plain = crossvm_call_data(1, "qor1...contract", br#"{"ping":{}}"#)?;
let with_callback = crossvm_call_with_callback_data(1, "qor1...contract", br#"{"ping":{}}"#)?;
// SVM programs: bridge_svm_call_data / bridge_svm_call_with_callback_data.
let result = decode_bridge_answer(&return_data)?;
```

### PQC key helpers (v0.5.0)

The `pqc_dx` module registers the signer's PQC key in one idempotent call: check
whether the signer's Dilithium key is registered, register it if not, then sign
hybrid (ML-DSA-87 + secp256k1).

```rust,no_run
use qorechain::pqc_dx::PqcDx;
use qorechain::tx::Message;

# async fn run(pdx: PqcDx, messages: Vec<Message>) -> qorechain::Result<()> {
// Read-only status (over the qor_ namespace). The address may be qor1... or a
// 0x EVM address (converted to qor1 first). The node answers
// {"found":true,"account":{"public_key":"<base64>",..}} for a registered key
// and {} when there is none; status.pubkey holds the decoded key bytes.
let registered = pdx.is_pqc_registered(&pdx.sender).await?;
let status = pdx.get_pqc_status(&pdx.sender).await?;

// Idempotent: registers the signer's Dilithium key only if it isn't already.
// The check reads REST from `pdx.rest_url` (`fetch_pqc_status`) and never
// registers blind - a second registration is refused after the fee is charged.
let ensure = pdx.ensure_pqc_registered().await?;

// Migrate a classical account to hybrid signing, then sign hybrid. The
// sign-bytes form follows `pdx.sign_bytes` (default Auto: resolved from
// `pdx.rest_url`, one retry on a pqc/21 refusal).
let path = pdx.migrate_to_hybrid().await?;
let sent = path.send_hybrid_detailed(messages).await?;
println!("signed {}", sent.sign_bytes_version);
let _ = (registered, status, ensure);
# Ok(())
# }
```

`PqcDx::sign_bytes` (`SignBytesMode`, default `Auto`) selects the hybrid
sign-bytes form; the sync `build_hybrid` needs an explicit `V1`/`V2` on
`qorechain-vladi` / `qorechain-diana` (or use `resolve_sign_bytes_version` +
`build_hybrid_with_version`).

`migrate_pqc_key` rotates an account's on-chain PQC key (`MsgMigratePQCKey`);
both key signatures cover `signbytes::migration_sign_bytes` in the form the chain
verifies (v1 binds no public keys, v2 binds both). See
the [post-quantum hybrid signing](https://docs.qorechain.io/sdk/guides/quantum-safe) guide.

### Prove possession of a registered key

Keys registered before proofs of possession were required read
`possession_proven: false` on the account route
(`GET /qorechain/pqc/v1/account/{address}`). `MsgProvePQCKeyPossession` proves
the key without registering it again: the registered key signs the same
proof-of-possession bytes as `MsgRegisterPQCKeyV2`, and the transaction is an
ordinary hybrid one from that account.

```rust,no_run
use qorechain::pqc_dx::PqcDx;

# async fn run(pdx: PqcDx) -> qorechain::Result<()> {
// Proven already: nothing is sent. Not proven: checks that the registered key
// is pdx's key, that the network takes the message, then signs and sends it.
// No key at all: an error that points to ensure_pqc_registered.
let proved = pdx.ensure_pqc_possession_proven().await?;
println!("already proven: {}, tx: {:?}", proved.already_proven, proved.tx_hash);
# Ok(())
# }
```

When `pdx.chain_id` is empty the node's chain id is used, but a public preset REST
endpoint must report its preset's chain id (`qorechain-vladi` / `qorechain-diana`),
else `Error::ChainIdMismatch` and nothing is sent.

To build the message yourself, `key_integrity::build_prove_pqc_key_possession_msg(address, &keypair, chain_id)`
signs the proof and returns the `Any`; `msg::pqc::prove_pqc_key_possession(sender, proof)` takes a
proof you already have.

### Unified eth-native wallet (v0.6.0)

One `eth_secp256k1` key = ONE 20-byte identity rendered three ways - `qor1…`
(bech32), `0x…` (EIP-55), and SVM base58 (the 20 bytes right-padded with 12 zero
bytes to 32). A deposit to any of the three lands in the **same** balance, and the
key spends on **all** lanes. `unified::derive_unified_account` uses the Ethereum HD
path (`m/44'/60'/0'/0/{index}`); `unified::unified_account_from_seed` builds one
directly from a 32-byte secret. Since 0.13.0 the seed path needs a second,
independent secret for the account's ML-DSA-87 key (the seed is the classical
key, so it cannot be the only input): pass `SeedPqcOptions::recovery_code` (a
`QRC1-…` recovery code from `recovery::generate_pqc_recovery_code`) or
`SeedPqcOptions::pqc_secret` (32 bytes of independent secret entropy).
`SeedPqcOptions::legacy_seed_derivation` keeps the old derivation, only to
recover the PQC key of an account created before 0.13.0, so you can rotate it
(MsgRotatePQCKey) to a key from a recovery code; never for new accounts. `unified::addresses_from_20` /
`unified::qore_addresses` convert between the three encodings. The legacy
coin-type-118 `derive_native_account` still works (additive).

Native-lane signing over the eth key: `sign_eth::sign_classical_eth` is a
classical secp256k1 signature over `keccak256(SignDoc)` with pubkey type
`/cosmos.evm.crypto.v1.ethsecp256k1.PubKey`; `sign_eth::sign_hybrid_eth` adds the
ML-DSA-87 post-quantum signature over the hybrid sign-bytes in
`EthSignParams::sign_bytes_version` (v1 / v2, see above). Account parsing accepts eth_secp256k1 public keys.

```rust,no_run
use qorechain::recovery::generate_pqc_recovery_code;
use qorechain::unified::{derive_unified_account, unified_account_from_seed, SeedPqcOptions};
use qorechain::sign_eth::{sign_hybrid_eth, EthSignParams};

# fn run(mnemonic: &str, secret_entropy: [u8; 32]) -> qorechain::Result<()> {
let account = derive_unified_account(mnemonic, 0)?;
account.cosmos; // "qor1…" - QoreChain Native lane
account.evm;    // "0x…" - EIP-55 checksummed
account.svm;    // "<base58>" - 20 bytes + 12 zero pad

// Or build one directly from a 32-byte seed. The seed IS the spend key, so it
// must be real secret entropy (CSPRNG / HSM / a mnemonic), never a wallet
// signature or anything else a third party can ask a wallet to produce.
// The PQC key comes from a recovery code: show it to the user once and keep it
// apart from the seed.
let code = generate_pqc_recovery_code()?;
let from_seed = unified_account_from_seed(secret_entropy, SeedPqcOptions::recovery_code(&code))?;
let _ = (account, from_seed);
# Ok(())
# }
```

> **Removed in v0.8.0 (security).** `unified_account_from_phantom_signature`
> derived an account's spend key from an external wallet's signature over a fixed
> public message. That is unsafe: the signature is a bearer secret any page can
> request from the wallet, and it is deterministic, so whoever obtains it controls
> the account. The function now always returns an error. To let an external wallet
> key move funds, use the **authenticator lanes** below
> (`MsgRegisterAuthenticator` + `MsgExecuteCosmos` / `MsgExecuteEVM`), where the
> external signature authorizes a spend instead of becoming key material. Any
> account previously derived this way must be treated as exposed - move its funds.

See the [unified-wallet](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/unified-wallet.md) guide.

### WebSocket subscriptions

```rust,no_run
use qorechain::SubscribeClient;

# async fn run() -> qorechain::Result<()> {
let client = SubscribeClient::connect("http://localhost:26657").await?;
let mut sub = client.subscribe_new_blocks()?;
while let Some(event) = sub.events.recv().await {
    println!("new block: {}", event.data);
}
sub.unsubscribe()?;
# Ok(())
# }
```

## Authenticator lanes (v0.7.0 / chain v3.1.85)

A linked external key - a Phantom **ed25519** key, or a MetaMask **secp256k1**
key bound **by address** - spends from the ONE canonical PQC account through a
**relayer** that submits the tx and pays the fee (its own hybrid-PQC signature
satisfies the ante). The external key **never produces an ML-DSA co-signature**;
its signature over the domain-separated, replay-bound sign-bytes **is** the
authorization, under least-privilege, spending-limit and revocable terms
enforced on-chain.

Three messages carry the lanes, each with a composer:

- `MsgExecuteEVM` (`/qorechain.abstractaccount.v1.MsgExecuteEVM`) -
  `msg::abstractaccount::execute_evm`
- `MsgExecuteCosmos` (`/qorechain.abstractaccount.v1.MsgExecuteCosmos`) -
  `msg::abstractaccount::execute_cosmos`
- `MsgRotatePQCKey` (`/qorechain.pqc.v1.MsgRotatePQCKey`) -
  `msg::pqc::rotate_pqc_key`

**Sign-bytes helpers** (`authenticator` module) rebuild the exact digest the
chain re-derives: `authenticator::evm_auth_sign_bytes` / `cosmos_auth_sign_bytes`
(32-byte SHA-256 digests) and `rotation_sign_bytes` (the domain-separated string
both keys sign).

A linked key signs either that digest or a readable text that ends with it; the
network decides and refuses the other form. `authorization_is_readable` asks it for your
key; when true, sign `cosmos_authorization_text` or
`evm_authorization_text` (a MetaMask key with EIP-191 `personal_sign`). On
the testnet this applies to keys linked by a 20-byte Ethereum address.

**NONCE semantics:**

- `MsgExecuteEVM.nonce` = the linked key's **authenticator sequence**: a counter the
  chain keeps in its state for each `(account, linked key)`, starting at 0 and
  incremented by every successful execution. It is **not** the account's EVM
  nonce (`eth_getTransactionCount`). Read it with
  `authenticator::fetch_auth_nonce(&rest, address, pubkey)` (chain v3.2.4, see
  "Network reads added in chain v3.2.4"): 0 for a newly linked key, +1 after
  each execution the chain accepts; abstractaccount code 11 means the value you
  sent is not the chain's.
- `MsgExecuteCosmos.nonce` = the **per-authenticator sequence** for
  `(account, pubkey)`: the same kind of counter, kept per linked key.

**Permission taxonomy & errors.** Query the on-chain permission schema with the
typed query client's `abstractaccount_permission_schema()` and compare an action
to it before submitting. `tx::errors::decode_tx_error` surfaces the lane
failures - codespace `abstractaccount`: `5` SpendingLimitExceeded, `6`
SessionKeyExpired, `10` PermissionDenied, `11` AuthenticatorReplay; codespace
`pqc`: `21` HybridVerifyFailed.

**Key rotation.** `authenticator::rotate_pqc_key_msg_from_mnemonic` migrates a
legacy `shake256(mnemonic)` key to the canonical, address-bound key (dual-signs
over `rotation_sign_bytes`); `authenticator::derive_pqc_legacy` re-derives the
old key for the old-key half.

```rust,no_run
use qorechain::authenticator::{
    evm_auth_sign_bytes, rotate_pqc_key_msg_from_mnemonic, RotateFromMnemonicOptions,
};
use qorechain::msg::abstractaccount::execute_evm;

# fn run(phantom_pubkey: Vec<u8>, current_evm_nonce: u64, mnemonic: &str) -> qorechain::Result<()> {
// Phantom ed25519 authenticator authorizes an EVM spend from the canonical
// account; the relayer broadcasts and pays. nonce = the account's CURRENT EVM
// nonce (relayer != owner -> no +1).
let digest = evm_auth_sign_bytes(
    "qorechain-diana", "qor1canonical…", &phantom_pubkey,
    "0xRecipient…", "1000000000000000000", // 1 QOR in aqor (wei)
    &[], current_evm_nonce,
);
let signature = phantom_sign(&digest); // your wallet signs the raw 32 bytes
let _exec = execute_evm(
    "qor1relayer…", "qor1canonical…", "ed25519", phantom_pubkey, signature,
    "0xRecipient…", "1000000000000000000", vec![], 100_000, current_evm_nonce,
);

// Migrate a legacy shake256(mnemonic) key to the address-bound key.
let opts = RotateFromMnemonicOptions::new("qor1canonical…", mnemonic, "qorechain-diana");
let rotation = rotate_pqc_key_msg_from_mnemonic(&opts)?;
let _ = rotation.msg; // MsgRotatePQCKey, broadcast BY the account, hybrid-cosigned
# Ok(())
# }
# fn phantom_sign(_d: &[u8; 32]) -> Vec<u8> { vec![] }
```

### Account created from a phrase typed differently

Older SDK releases hashed the phrase exactly as typed when deriving the PQC key,
so an account created from a phrase with other case, extra spaces, tabs or
full-width characters registered a key the SDK no longer derives (the address is
the same). When `ensure_pqc_registered` reports a key mismatch, pass the
registered key and the phrase exactly as it was typed then to
`authenticator::detect_pqc_derivation`; if it answers `RawSpelling`,
`authenticator::rotate_pqc_key_from_raw_spelling` builds the `MsgRotatePQCKey`
to the canonical key. The canonical PQC key does not depend on a BIP-39
passphrase (the SDK takes none).

```rust,no_run
use qorechain::authenticator::{
    detect_pqc_derivation, rotate_pqc_key_from_raw_spelling, PqcDerivationKind,
};

# fn run(registered_key: &[u8], typed_phrase: &str) -> qorechain::Result<()> {
let account = "qor1canonical…";
if detect_pqc_derivation(registered_key, account, typed_phrase)? == PqcDerivationKind::RawSpelling {
    let rotation = rotate_pqc_key_from_raw_spelling(account, typed_phrase, "qorechain-diana")?;
    let _ = rotation.msg; // broadcast BY the account, hybrid-cosigned with rotation.old_keypair
}
# Ok(())
# }
```

See the [authenticators](https://docs.qorechain.io/sdk/guides/authenticators) guide.

## EVM authorisation window (v0.8.2 / chain v3.2.0)

From chain v3.2.0 an **EVM-lane transaction is admitted only** from an account
that (a) has a **registered post-quantum key** and (b) has an **open,
unexhausted authorisation window**. The testnet (`qorechain-diana`) enforces this
today; mainnet enforces it from its upgrade height. A plain transfer from an
account with no window is refused with:

```text
account qor1… has no open EVM authorisation window; open one with
MsgOpenEVMWindow, signed on the Cosmos lane with the account's post-quantum key
```

Opening a window is an ordinary **Cosmos-lane** message, so it carries the
account's hybrid (classical + ML-DSA-87) signature: the classical key alone can
never open a window. MetaMask and any other EVM client keep working unmodified
*inside* a window.

```rust,no_run
use qorechain::evm_window::{classify_evm_window_error, get_evm_window, EvmWindowScope};
use qorechain::msg;
use qorechain::query::RestClient;

# async fn run() -> qorechain::Result<()> {
// 1. Check what the account has. 200 with found:false when absent - safe to poll.
let rest = RestClient::new(qorechain::get_network("mainnet")?.endpoint("rest")?);
let status = get_evm_window(&rest, "qor1…").await?;
status.found;            // bool
status.live;             // bool - a stored window may be expired or exhausted
status.remaining_blocks; // u64
status.remaining_txs;    // u64
status.remaining_value;  // u128 (uqor, exact - never a float)

// 2. Open one. Every field is REQUIRED; the bounds mirror the chain's
//    ValidateBasic and are checked locally, so a bad call errors before it
//    costs a fee.
let open = msg::pqc::open_evm_window_any(
    "qor1…",
    300,          // blocks:    1..=17280 (MAX_EVM_WINDOW_BLOCKS)
    5,            // max_txs:   1..=1000  (MAX_EVM_WINDOW_TXS)
    "2000000",    // max_value: > 0, uqor, integer string (cosmos.Int)
    // Where its transactions may go: plain QOR transfers only. Or
    // EvmWindowScope::allowed_targets(["0x..."]), or EvmWindowScope::unscoped().
    &EvmWindowScope::native_only(),
)?;
// …broadcast it through the usual hybrid path (tx::build_hybrid_tx).

// 3. Done early? Closing takes effect in the same block. The try_ form also
//    refuses a sender that is not a qor account address.
let close = msg::pqc::try_close_evm_window_any("qor1…")?;

// 4. Decode a refusal into a state + remedy. Matches the `pqc` codes (26 no
//    window, 27 exhausted, 28 invalid / no PQC key) AND the chain's text, since
//    over EVM JSON-RPC the refusal arrives as a broadcast error with no codespace.
if let Some(refusal) = classify_evm_window_error(Some(26), "pqc", "…") {
    refusal.as_str();  // "no_window" | "window_exhausted" | "invalid_window" | "no_pqc_key"
    refusal.remedy();  // what the user must do
}
# let _ = (open, close); Ok(())
# }
```

**A window must carry a scope.** `EvmWindowScope::native_only()` admits plain
QOR transfers only; `EvmWindowScope::allowed_targets(...)` (up to 16 `0x`
addresses, no duplicates) admits only those recipients and no contract creation.
A window with neither lets the classical key call any contract with any
calldata, and deploy contracts, until it runs out, so `open_evm_window` (and
`_any`, `_scoped`, `_with_scope`) build one only from
`EvmWindowScope::unscoped()` (not sent), and refuse `unscoped` together with a
scope. `evm_window::require_evm_window_scope` checks the rule on its own.

`evm_window::classify_tx_error` does the same for a decoded `tx::QoreTxError`.
Opening replaces any existing window rather than adding to it.

**The SDK never opens a window for you.** There is no implicit "open before
send": a window authorises spending, so the step must be explicit and visible to
the user. The crate gives you the status query, the two composers, the local
bounds check, and the classifier - the wallet decides.

### Three traps

1. **Ordering - open, then read the nonce, then sign.** QoreChain unifies the
   identity, so the Cosmos sequence **is** the EVM nonce, and
   `MsgOpenEVMWindow` is a Cosmos transaction from the same account: opening a
   window **advances the nonce** (measured on the testnet: 2 before, 3 after). A
   wallet that prepares or signs the EVM transaction first gets `nonce too low`.

2. **`max_value` bounds value *plus* the maximum fee.** It counts the
   transferred value **and** the largest fee each admitted transaction could pay
   (gas limit × gas fee cap), because the holder of the classical key sets the
   gas price and a value-only bound would leave the account drainable through
   fees. Measured on the testnet: a **1,000 uqor** transfer with a 21,000 gas
   limit at 112.5 gwei consumed **3,363 uqor** of the window. Wei→uqor rounds
   **up**, so a series of sub-uqor transfers cannot drain a window that never
   appears to move.

3. **Do not print "about 24 hours" for 17280 blocks.** The chain constant says
   that at 5-second blocks, but **no QoreChain network runs at 5 s**: the testnet
   is at ~1.03 s (17280 blocks ≈ **5 hours**) and mainnet at ~3.1 s (≈ **15
   hours**). Show "up to 17280 blocks", or compute the duration from the chain's
   recent block time.

## Other v3.2.0 behaviour worth knowing

Nothing to call in the SDK, but these change when an existing call is refused:

- **`msg::rdk::submit_batch` - settle only as the rollup's sequencer.** From
  v3.2.0 `MsgSubmitBatch` is accepted **only** from the rollup's
  `SequencerConfig.SequencerAddress`, falling back to `Creator` when no sequencer
  is set; anyone else gets `ErrUnauthorized`
  (`"%s may not settle batches for rollup %s"`). Batches must also **extend the
  chain by index** and cannot overwrite an existing one. `msg::rdk::pause_rollup`,
  `msg::rdk::resume_rollup` and `msg::rdk::stop_rollup` now require the
  **creator**.

- **`x/ai` enforces its per-sender rate limit.** The limit was declared but never
  enforced; from v3.2.0 it is. The window is **30 BLOCKS**, not a minute, despite
  the field being named `max_tx_per_minute` (~31 s on the testnet, ~93 s on
  mainnet). A network born on this binary starts at the genesis default **10**;
  the upgrade handler raises an upgraded chain to **600**, and no message can
  change it on a running chain. **Read it** via `qorechain.ai.v1.Query/Config` -
  never assume either value. Batch senders (faucets, relayers, exchange hot
  wallets) that exceed it get `ai` `ErrTxRejected`.

## Staking tiers (v0.10.0, chain v3.2.4)

Lock part of an existing delegation for 3, 6 or 12 months for a bonus on top
of the staking reward. Running a light node or a validator adds to it, up to a
total cap; leaving early burns a penalty and forfeits the bonus. The terms are
governance parameters: read them rather than hard-coding them.

```rust,no_run
use qorechain::msg::stakingtier;
use qorechain::query::RestClient;
use qorechain::stakingtier::{fetch_staking_locks, fetch_staking_tier_params};

# async fn run(delegator: &str, validator: &str) -> qorechain::Result<()> {
let rest = RestClient::new(qorechain::get_network("mainnet")?.endpoint("rest")?);
let params = fetch_staking_tier_params(&rest).await?;
// params.lock_tiers → [StakingLockTier { months: 3, bonus_bps: 150 }, { months: 6, … }, …]

// Refused before signing (Error::StakingTier) for a term other than 3/6/12 or
// an amount that is not a positive integer in base units.
let lock = stakingtier::lock_delegation_any(delegator, validator, "10000000", 3)?;
// …put it in `messages` for tx::send_messages / broadcast_hybrid_tx like any other.

let locks = fetch_staking_locks(&rest, delegator).await?; // locks.locks, locks.claimable
let claim = stakingtier::claim_bonus_any(delegator);
let unlock = stakingtier::unlock_early_any(delegator, locks.locks[0].id);
# let _ = (params, lock, claim, unlock);
# Ok(())
# }
```

`msg::stakingtier::lock_delegation` (and `lock_delegation_any`) refuses, before
anything is signed, a term other than 3, 6 or 12
(`stakingtier::STAKING_LOCK_MONTHS`) and an amount that is not a positive
integer in base units. A locked delegation cannot be undelegated or redelegated
until the lock ends (`stakingtier` code 13; `stakingtier::stakingtier_error_kind`
gives `"stakingtier_stake_locked"`). `fetch_staking_tier_pool(&rest)` reads the
bonus pool.

## Network reads added in chain v3.2.4

```rust,no_run
use qorechain::authenticator::fetch_auth_nonce;
use qorechain::pqc_dx::fetch_pqc_status;
use qorechain::protocol_features::{fetch_protocol_features, is_protocol_feature_enabled};
use qorechain::query::RestClient;

# async fn run(address: &str, pubkey: &[u8]) -> qorechain::Result<()> {
let rest = RestClient::new(qorechain::get_network("mainnet")?.endpoint("rest")?);

// The nonce a linked authenticator key must sign next (MsgExecuteEVM / MsgExecuteCosmos).
let n = fetch_auth_nonce(&rest, address, pubkey).await?; // n.nonce, n.linked; hex &str works too

// Which consensus rules the network enforces today, by name.
let on = is_protocol_feature_enabled(&rest, "pqc-sign-bytes-v2").await?;
let features = fetch_protocol_features(&rest).await?; // features.features, features.height

// Whether the account's PQC key was proven by a proof of possession (None when not reported).
let rest_url = qorechain::get_network("mainnet")?.endpoint("rest")?;
let proven = fetch_pqc_status(&rest_url, address).await?.possession_proven;
# let _ = (n, on, features, proven);
# Ok(())
# }
```

## Chain v3.2.5 (0.12.0)

Mainnet applied `v3.2.5` at height 3,906,833; the testnet runs `v3.2.6`.

### Chain versions and feature detection

Nodes do not report their binary version: `node_info` leaves
`application_version` empty on purpose, against fingerprinting. To tell what a
network supports, ask `applied_plan` by plan name, and ask for EVERY plan name
that carries the feature, since a release can have different names per network:

    GET {rest}/cosmos/upgrade/v1beta1/applied_plan/{name}  ->  {"height":"<n>"}  (0 = not applied)

- mainnet has applied `v3.2.5`; the testnet has applied `v3.2.5` and `v3.2.6`;
- hybrid sign-bytes v2 is `v3.2.0` on mainnet and `v3.1.98` on the testnet
  (`SIGN_BYTES_V2_UPGRADES` holds both).

`upgrades::upgrade_applied_height` / `is_upgrade_applied` do this with a cache
(an applied plan for the life of the process, "not yet" for 60 s), and
`protocol_features` reads the individual switches by name. For a human-readable
version use the release manifest `https://download.qore.host/<net>/latest.json`
(`.version`, `mainnet` or `testnet`).

### Exact gas on chain v3.2.5

From `v3.2.5` a simulation already charges the post-quantum verification of a
hybrid transaction (2,000 gas per signer), so the simulated gas is what the
transaction spends. On a network that has applied `v3.2.5`, the default auto-gas
rule for a hybrid transaction is

    gas_wanted = ceil(simulated * 1.02) + 2000      (tx::exact_hybrid_gas)

once per transaction, not per signer. Native-lane fees are the full gas limit
times the gas price, so a tighter limit is a lower fee. `tx::estimate_fee` and
`tx::estimate_gas_wanted` apply it when the signed bytes carry the hybrid
extension (`tx::is_hybrid_tx`) and the multiplier is the default (`<= 0`); the
plan lookup is cached per REST endpoint. A network below `v3.2.5`, a failed
lookup, a classical transaction or an explicit multiplier keep
`ceil(simulated * multiplier)` (1.4 by default), as before.

```rust,no_run
# async fn run(rest: &str, signed_hybrid_tx: &[u8]) -> qorechain::Result<()> {
let est = qorechain::tx::estimate_gas_wanted(rest, signed_hybrid_tx, 0.0).await?;
// est.simulated, est.gas_wanted, est.exact
let fee = qorechain::tx::calculate_fee(est.gas_wanted, 1.0, &qorechain::GasPrice::parse("0.1uqor")?);
# let _ = fee;
# Ok(())
# }
```

Measured on the testnet with this rule: a hybrid bank send simulated at
166,292 gas, was given 171,618 and used 166,602.

### KEM key registry

An account can publish one ML-KEM-1024 (FIPS 203) encapsulation key so anyone
can encrypt to it. The chain stores and serves the raw key; it defines no
encryption context, and this crate does no encryption.

- `msg::pqc::register_kem_key(sender, public_key, 2)` /
  `register_kem_key_any`: algorithm id 2 (`kem::KEM_ALGORITHM_ML_KEM_1024`), a
  1,568-byte key. The composer runs the chain's checks first
  (`kem::validate_kem_public_key`: size, every coefficient below 3329, not all
  zero). Sending again replaces the key (the response says `replaced`).
- `msg::pqc::remove_kem_key(sender)` / `remove_kem_key_any`.
- `kem::fetch_kem_key(&rest, address)` (bech32 or `0x`) returns `found` and the
  key (`algorithm_id`, `algorithm_name`, `public_key`, `registered_height`);
  `TypedQueryClient::pqc_kem_key` is the same over ABCI.

Both messages always need the hybrid signature, so the sender needs a
registered ML-DSA-87 key; there is no proof of possession and both are refused
through authz. Refusals are `pqc` 250 to 254 (`kem::KEM_ERROR_CODES`):
`ErrKEMRegistryNotEnabled`, `ErrInvalidKEMKey`, `ErrKEMKeyNotFound`,
`ErrKEMKeyUnchanged`, `ErrKEMNeedsSignatureKey`, named by `tx::decode_tx_error`
and, for text-only refusals, `tx::decode_refusal_text`.

### Spending rules, configuration and parameters

- `msg::abstractaccount::validate_spending_rules` (run by
  `update_spending_rules_checked`) also checks EVM token denoms
  (`validate_evm_denom`): an `erc20/`, `erc721/` or `erc1155/` denom needs a
  `0x`-prefixed 20-byte contract address, and an `erc20/` denom is the address
  alone. Chain v3.2.5 refuses the same rules when they are saved
  (`abstractaccount` code 8, "invalid spending rule").
- `abstractaccount::fetch_spending_rules(&rest, address)` and
  `fetch_authenticators(&rest, address)` read what is stored (also over ABCI:
  `TypedQueryClient::abstractaccount_spending_rules` / `_authenticators`).
- Governance messages: `msg::abstractaccount::update_config` (the module's
  `enabled` switch and limits), `msg::crossvm::update_params` (including the
  EVM bridge precompile's `bridge_allowed_targets`, `"<vm>:<contract>"`), and
  `msg::rdk::update_params`. Each replaces the whole configuration: copy the
  current values and change only what you mean to (from chain v3.2.8 use the
  `update_params_from_current` helpers, see below).

## Chain v3.2.8

### Linking a key: possession proof and spending rule

From v3.2.8 `MsgRegisterAuthenticator` must carry `possession_proof`: a
signature by the key being linked over
`authenticator::authenticator_link_message(chain_id, account_address, scheme, pubkey)`:

```text
QoreChain authenticator link v1
chain: <chain-id>
account: <account_address>
scheme: <ed25519 | secp256k1>
key: <lowercase hex of pubkey>
```

A browser wallet signs this text itself (Phantom `signMessage`, MetaMask
`personal_sign`). From a local key, `authenticator_link_proof_ed25519` (32-byte
seed), `authenticator_link_proof_secp256k1` (33-byte key, `r || s` over
`sha256(text)`) and `authenticator_link_proof_eip191` (20-byte address, EIP-191,
`v` 27/28) return the `pubkey` and the proof; `verify_authenticator_link_proof`
checks one the way the chain does. `msg::abstractaccount::register_authenticator`
now takes the proof and refuses an empty one.

A key with `send`, `evm`, `deploy`, `svm` or `all` also needs an enabled spending
rule on the account that bounds every denom. The chain applies the FIRST enabled
rule. `msg::abstractaccount::link_authenticator_msgs` builds the recommended
transaction, `[MsgUpdateSpendingRules, MsgRegisterAuthenticator]` with
`owner == account_address`, sent as top-level messages signed by the owner. It
also checks the proof and the rule before you sign
(`check_value_permission_rules`). `MsgUpdateSpendingRules` replaces the
account's rules wholesale and, from v3.2.8, creates an account that does not
exist yet.

```rust,no_run
use qorechain::authenticator::authenticator_link_proof_ed25519;
use qorechain::msg::abstractaccount::{link_authenticator_msgs, LinkAuthenticatorParams, SpendingRule};

# fn run(seed: [u8; 32]) -> qorechain::Result<()> {
let owner = "qor1owner…";
let p = authenticator_link_proof_ed25519(&seed, "qorechain-diana", owner)?;
let msgs = link_authenticator_msgs(&LinkAuthenticatorParams {
    owner: owner.into(),
    chain_id: "qorechain-diana".into(),
    scheme: p.scheme,
    pubkey: p.pubkey,
    permissions: vec!["send".into()],
    expiry_unix: 1_900_000_000,
    label: "phantom".into(),
    possession_proof: p.possession_proof,
    spending_rules: vec![SpendingRule {
        id: "daily".into(),
        daily_limit: 5_000_000,
        enabled: true,
        ..Default::default()
    }],
})?;
let _ = msgs; // sign with tx::send_messages / tx::build_hybrid_tx as the owner
# Ok(())
# }
```

### Execute-lane results

A failed but authorised `MsgExecuteEVM` / `MsgExecuteCosmos` now returns
`success = false` in a transaction with code 0, emits
`abstractaccount_execution_failed` (`account`, `lane`, `nonce`, `reason`) and
consumes the nonce. `abstractaccount::execution_results(&tx_json)` returns
`{lane, success, ret, gas_used, vm_error, reason}` per execute message (from
`msg_responses` or `data`), and `require_executions_succeeded(&tx_json)` returns
`Error::ExecutionFailed` when any of them failed. Pass the confirmed tx JSON
(`TxResult::raw`).

### Governance params proposals

The crossvm (fields 7..18: code pins, queue and wasm budget limits), svm
(custody ceilings 10..12) and rdk (9..14) `MsgUpdateParams` replace the
parameters wholesale, so a field left out is set to zero. The composers take
`CrossvmParamsUpdate` / `SvmParamsUpdate` / `RdkParamsUpdate`, whose fields are
all `Option`, and refuse any `None`, naming it. Build a proposal from what is in
force:

```rust,no_run
use qorechain::msg::crossvm::{update_params_from_current, CrossvmParamsUpdate};

# async fn run(rest: qorechain::RestClient, gov: &str) -> qorechain::Result<()> {
let msg = update_params_from_current(&rest, gov, &CrossvmParamsUpdate {
    max_queue_size: Some(2_000),
    ..Default::default()
}).await?;
# let _ = msg; Ok(())
# }
```

`msg::svm::update_params` also refuses `enabled = true` with
`max_custody_hard_uqor == 0`: governance must set a hard custody ceiling before
opening the lane.

### Cross-VM

- Async calls into CosmWasm take `async_gas_limit` (0 = 500,000; set value
  250,000..10,000,000) and `async_max_factor` (millionths, 1,000,000 = 1x; 0 =
  four times the factor at submission): `CallOptions::async_gas(limit, factor)`
  or `msg::crossvm::cross_vm_call_async`. They are refused on synchronous calls
  and other VMs. The call holds an escrow (`async_gas_limit x factor x gas price`,
  about 0.2 QOR by default) refunded when it finishes, pays a queue-slot fee,
  and a sender may have at most 100 pending calls.
- `CrossVm.fee.gas` must be an explicit limit or `"auto"`: `call*` then
  simulates and takes at least 1.3x the simulated gas. An empty or zero gas is
  refused.
- `TypedQueryClient::crossvm_pending_messages` now follows `pagination.next_key`
  over every page (100 per page); `crossvm_pending_messages_page` reads one.
  `payload_hex` in the list is cut to 1,024 bytes; `crossvm_message(id)` has the
  full payload.

### EVM window grants

`msg::pqc::open_evm_window` takes an `EvmWindowScope` with the new
`validators` (0x contract addresses), `staking_validators` (`qorvaloper1...`) and
`ibc_receivers` (`"channel-0/cosmos1..."`). Standard precompile methods are
deny-by-default through a window: staking delegate / redelegate need
`staking_validators`, ICS-20 needs `ibc_receivers`, and undelegate, votes and
withdraw-address changes are refused through the window (use a PQC-signed Cosmos
transaction). Rotating, migrating or re-registering the PQC key closes the window.

### Gas

- Cosmos transactions above 50,000,000 gas (`tx::MAX_COSMOS_TX_GAS`) are refused
  before signing. EVM gas above the cap (`tx::DEFAULT_EVM_TX_MAX_GAS`,
  16,777,216, or `tx::fetch_evm_limits(&rest)`) is refused by
  `tx::validate_evm_gas_limit` and by `evm_auth_sign_bytes_v2`.
- Use auto / simulation for wasm and cross-VM gas: the first call of a contract
  code in a block costs much more than a repeat (a cw20 transfer about 533k gas,
  repeats about 84k). `tx::estimate_gas_wanted` puts at least 1.3x on a
  simulated tx that carries a CosmWasm execute / instantiate / migrate or a
  `MsgCrossVMCall`; `tx::refuse_fixed_gas_for` / `Fees::estimate_for` refuse the
  fixed 200,000 fallback for them.
- Gas price: the default stays `tx::DEFAULT_GAS_PRICE` (`0.15uqor`). To follow
  the chain's minimum instead (opt-in, one REST read of
  `/cosmos/evm/feemarket/v1/params`), use `tx::fetch_min_gas_price_uqor(&rest)`
  (`max(min_gas_price / 10^12, 0.1)`, exact) or
  `tx::recommended_gas_price_uqor(&rest, "1.5")` (`max(0.15, min x margin)`) and
  pass the `GasPrice` to `tx::calculate_fee`.

## Development

Regenerate the committed prost types (maintainer only; needs `buf` and
`protoc-gen-prost`):

```sh
bash scripts/codegen-rust.sh
```

```sh
cd packages/rust
cargo build
cargo test
cargo clippy --all-targets -- -D warnings
cargo fmt --check
```
