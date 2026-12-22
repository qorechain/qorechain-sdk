# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.17.1] - unreleased

Fixes to the ML-DSA-87 derivation rules and the key resolver, so that they follow the derivation spec exactly in all five SDKs.

### Behaviour changes

Read this before upgrading from 0.17.0.

- **New error kind `pqc_account_index_mismatch`.** When no candidate matches and the address is not derived from the phrase at the account index given (neither the `m/44'/118'/0'/0/i` address in Cosmos or eth-style form nor the eth-native `m/44'/60'/0'/0/i` address), the resolver now reports this kind instead of `pqc_key_not_found`. It is a not-found error with reason `no-match`, so code that catches the not-found error still catches it: TypeScript `PqcAccountIndexMismatchError` and Python `PqcAccountIndexMismatchError` extend `PqcKeyNotFoundError`, Java `PqcAccountIndexMismatchException` extends `PqcKeyNotFoundException`, Go `*PQCAccountIndexMismatchError` matches `ErrPQCKeyNotFound` with `errors.Is` and a `*PQCKeyNotFoundError` target with `errors.As`, and Rust `PqcKeyNotFoundError::from_error` reads it as a no-match. Code that compares the kind string with `pqc_key_not_found` (for example Rust `e.kind() == Some(KIND_PQC_KEY_NOT_FOUND)`) must also accept `pqc_account_index_mismatch`. The address is the one you pass, so this check needs no network call; it does not search other indexes.
- **The path rule is tried only for the `m/44'/118'/0'/0/i` address.** The spec defines rule 2 only for the address of that classical key, in Cosmos form or eth-style form. The resolver no longer tries it for any other address, such as the eth-native `m/44'/60'/0'/0/i` address. `derivePqcPathRule` and its equivalents still derive the key for any address you give them.
- **The search order has 100 entries** (`pqcKeySearchOrder` and its equivalents): phrase rule 0, phrase rule 1..32, path rule 0..32, legacy, raw-spelling 0..32. It had 68.
- **A raw-spelling key at generation `n` rotates to phrase rule generation `n`**, the canonical rule 1 key of the same generation. A legacy key still rotates to phrase rule generation 0.

### Fixed

- **The resolver finds raw-spelling keys at generations 1..32**, in all five SDKs, online and offline. Generation `n` is `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)` over the phrase exactly as stored, before canonical form; generation 0 is unchanged. They are recognised, never created, and only tried when the phrase as given is not already in canonical form. It tried generation 0 only. `derivePqcKeyByRule` and its equivalents now derive raw-spelling generations 0..32.
- **Shared vectors: the path rule keys of case `sdk-12-word` were on the wrong address.** They were derived over the eth-native `m/44'/60'/0'/0/0` address, for which rule 2 is not defined. They move to two new cases on the phrase's `m/44'/118'/0'/0/0` address: `sdk-12-word-cosmos` (`qor19rl4cm2hmr8afy4kldpxz3fka4jguq0agt672h`) and `sdk-12-word-eth-style` (`qor10sds9dt423w57fpy8s3fhjd9autynv6x7atfa5`), each with path rule generations 0, 1 and 32. Every case now names its `addressKind`, case `raw-spelling-24-word` adds raw-spelling generations 1, 2 and 32, and every key of every case is checked through the resolver in all five SDKs. The rule definitions and every other value are unchanged.
- **READMEs say how the account index is used.** The resolver uses the account index you pass (default 0) and does not search other indexes: pass the index the address was derived at. A wallet that does not know it may try a range of indexes itself (for example 0..99).

### Changed

- **Version 0.17.1** in every package manifest, the CLI and the app templates.

## [0.17.0] - 2026-12-23

The two official ways to derive an account's ML-DSA-87 key, a resolver that finds which one an account uses, and a fix to the standalone key structure probe.

### Behaviour changes

Read this before upgrading from 0.16.2.

- **TypeScript `structureProbeVerifiesMlDsa87` answers `true` for the all-zero key again.** It now verifies with `@noble/post-quantum` directly (a new dependency of `@qorechain/sdk`) instead of `@qorechain/pqc`. From `@qorechain/pqc` 0.2.6 the latter refuses keys whose public vector is all zero before it verifies, so with that version installed the function answered `false` for them, unlike the chain and the other four SDKs. `hasWeakKeyStructureV2` and every registration, rotation and verification check are unchanged: they refused those keys before and still do. Go, Python, Rust and Java already used a plain verifier and do not change.

### Added

- **The two official ML-DSA-87 derivation rules, in all five SDKs.** Rule 1, the phrase rule: generation 0 is the existing canonical key (`SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)`), generations 1..32 are `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`. Rule 2, the path rule, for wallets that get BIP-32 nodes but never the phrase: node `m/44'/118'/0'/20561'/i'`, seed `SHAKE-256("qorechain:pqc:path:v1|" + address + "|" + n + "|" || nodePrivateKey, 32)`, generations 0..32. TypeScript `derivePqcPhraseRule`, `derivePqcPathRule`, `derivePqcPathRuleFromNodeKey`, `pqcPathRuleNodeKey`, `derivePqcKeyByRule`; Go `authenticator.DerivePQCPhraseRule`, `DerivePQCPathRule`, `DerivePQCPathRuleFromNodeKey`, `PQCPathRuleNodeKey`, `DerivePQCKeyByRule`; Python and Rust `derive_pqc_phrase_rule`, `derive_pqc_path_rule`, `derive_pqc_path_rule_from_node_key`, `pqc_path_rule_node_key`, `derive_pqc_key_by_rule`; Java `PqcRules.derivePqcPhraseRule` and the same names.
- **Key resolver.** `resolvePqcKey(address, phrase, { accountIndex, rest })` (Go `ResolvePQCKey`, Python `resolve_pqc_key` / `resolve_pqc_key_async`, Rust `resolve_pqc_key`, Java `PqcRules.resolvePqcKey`) reads the registered key from `GET /qorechain/pqc/v1/account/{address}` and tries, in order, rule 1 generation 0, rule 1 generations 1..32, rule 2 generations 0..32, the legacy key `SHAKE-256(phrase as stored, 32)` and the raw-spelling key (rule 1 generation 0 over the phrase exactly as typed); the last two are recognised, never created, and need a valid BIP-39 phrase. It returns the rule, the generation and the keypair, and throws a typed error with kind `pqc_key_not_found` (reason `no-match` or `not-registered`) when nothing matches: do not sign then. An optional cache remembers the matched rule and generation per address (never key material); `resolvePqcKeyOffline` and its equivalents take the registered public key directly.
- **The cache follows the key on chain.** When the key registered for an address is not the key of the cached rule and generation (it was rotated or replaced), the resolver removes the entry before the full search and stores the new match. It also removes the entry when nothing matches or the account no longer has a registered key, so a stale entry never outlives a change on chain. A custom cache implements get, set and remove (TypeScript `delete`, a `Map` fits; Go `Delete`, `PQCKeyRuleMemoryCache` has it; Python any mutable mapping; Rust `remove`, `HashMap` has it; Java `remove`, `PqcKeyRuleCache.of(map)` has it).
- **Next rotation.** `nextPqcKeyRotation` and `derivePqcNextRotation` (and their equivalents) give the next rule and generation, within the rule of the current key (a legacy or raw-spelling key moves to rule 1 generation 0). Generation 32 is the last one: past it they throw a typed error with kind `pqc_generation_exhausted`. There is no wrap-around; move the funds to a new account.
- **Eth-native accounts can differ between wallets.** The SDK and QoreX derive the eth-native classical key at `m/44'/60'/0'/0/i`. A path-based signer, such as a hardware wallet, that derives eth-native accounts at `m/44'/118'/0'/0/i` with an eth-style address gives a different account for the same phrase. Cosmos-kind accounts are the same everywhere. Documented in every README.
- **Shared known-answer vectors** in `test-vectors/pqc-derivation-rules.json`, read by the test suites of all five SDKs, including the published rule 2 vectors.
- **Second names for the key structure probe**, matching `qoresign` and the `pqc` bindings, so code moves between the packages without renaming. They are aliases: the same functions, the same results. TypeScript and Java `keyStructureProbeSignature`, `keyStructureProbeVerifies`, `keyStructureProbeMlDsa87`, `keyStructureProbeVerifiesMlDsa87`; Go `pqc.KeyStructureProbeSignature`, `KeyStructureProbeVerifies`, `KeyStructureProbeMLDSA87`, `KeyStructureProbeVerifiesMLDSA87`; Python and Rust `key_structure_probe_signature`, `key_structure_probe_verifies`, `key_structure_probe_mldsa87`, `key_structure_probe_verifies_mldsa87`. The `structureProbe...` names stay the main ones.

### Fixed

- **The standalone structure probe matches the shared vectors in every SDK**, for all 31 vectors, with any version of `@qorechain/pqc` installed (see Behaviour changes). Each SDK now has a test that runs the standalone function, and its aliases, on all 31.

### Changed

- **Version 0.17.0** in every package manifest, the CLI and the app templates.

## [0.16.2] - 2026-12-22

Client support for chain v3.3.0 (mainnet plan "v3.3.0", already on the testnet).

### Behaviour changes

Read this before upgrading from 0.16.1.

- **One post-quantum signature per transaction.** From chain v3.3.0 a transaction carries at most one post-quantum hybrid signature extension. The multi-signer hybrid builders of all five SDKs (TypeScript `buildMultiSignerHybridTx`, `multiSignerHybridSignBytes`, `attachMultiSignerHybridSignatures` and their Go, Python, Rust and Java counterparts) now refuse signers that carry two or more different post-quantum keys, with kind `pqc_single_hybrid_extension`, before anything is signed. Signers that share one key still sign together. Send one transaction per post-quantum signer, or use a post-quantum multisig account.
- **Broadcast once, then wait by hash.** The broadcast-and-wait paths compute the transaction hash locally, send the transaction once and never again, and keep looking it up through connection errors, timeouts, HTTP 5xx, 408 and 429 until the deadline (as during the short pause of a network upgrade). "Already in the mempool" (sdk 19) counts as sent. The deadline now raises a typed timeout (kind `tx_inclusion_timeout`) that carries the hash: look the transaction up later and do not send it again. TypeScript: `waitForTx` and `broadcastAndWait` no longer fail on the first 5xx; `TxClient` in `commit` mode with a cosmjs client (and `signAndBroadcastHybrid`, the eth-native signer) uses `sign` + `broadcastTxSync` + `getTx` instead of cosmjs's own polling. Java: the broadcast request is no longer retried by the HTTP layer.
- **Refusals before a block are typed.** A refused simulation (the automatic fee path) now raises the decoded transaction error (`QoreTxError` and its equivalents) with kind, codespace and code in every SDK, including the "Query failed with (6): ..." text. A CheckTx refusal does the same in TypeScript (`TxClient`, `signAndBroadcastHybrid`, the eth-native signer; cosmjs `BroadcastTxError` is no longer passed through), Go, Java, the Python `CrossVmClient` and the Rust cross-VM client. The low-level Python `broadcast()` / `hybrid_sign_and_broadcast()` and Rust `broadcast` still return a CheckTx refusal as an answer: pass `raise_on_refusal=True` (Python) or call `check_broadcast_response` / `broadcast_checked` (Rust). Code that matched on cosmjs's error class or on "Query failed with" text should match on the kind.
- **Tx search refuses a query matching too many results.** `searchTxs` and its equivalents raise a typed error (kind `search_too_many_matches`) when a node refuses a query matching more than 100,000 transactions; pass a height range.
- **Cross-VM targetVM bit 0x80 refused.** The `executeCrossVMCall` encoders refuse a targetVM with bit 0x80 set (0x81, 0x82), which the network refuses from v3.3.0; use `executeCrossVMCallWithCallback`. targetVM 1 and 2 encode as before.
- **"Already proven" has its own kind.** A proof of possession for a key already proven decodes to `pqc_possession_already_proven` (nothing to send) instead of the generic pqc 231 hint; the ensure helpers treat it as done.
- **Proof of possession needs the chain id.** Building a registration with a proof of possession but no chain id now throws (TypeScript `buildRegisterPqcKeyMsg`, Python `build_register_pqc_key`, Java and Rust `PqcDx`; Go already refused it). TypeScript `buildRegisterPqcKeyMsg` given `chainId` alone signs the proof itself.
- **TypeScript `directSignerFromPrivateKey`** defaults to the `qor` prefix (it was cosmjs's `cosmos` when the prefix was left out).
- **Rust:** `Error` has a new variant, `Error::Kind`, carrying the stable kinds above; an exhaustive `match` on `Error` needs a new arm.
- **Public keys with an invalid structure are refused.** All five SDKs now apply the chain's key structure rule (versions 1 and 2) to ML-DSA-87, ML-DSA-65 and ML-KEM-1024 public keys before they register, rotate to, embed, verify against or encapsulate to a key, so the refusal comes before any transaction is sent. Such a key fails with the chain's message ("the key's public vector is not the shape an honest key generation produces ..."), and verification against it returns false. Keys made by a normal key generation always pass; nothing changes for them.

### Added

- **Plan constant** for chain v3.3.0 in all five SDKs (TypeScript `CHAIN_UPGRADE_V3_3_0`, Go `ChainUpgradeV3_3_0`, Python and Rust `CHAIN_UPGRADE_V3_3_0`, Java `ChainUpgrades.V3_3_0`).
- **Cross-VM callback method** `executeCrossVMCallWithCallback(uint8 targetVM, string targetContract, bytes payload)` (selector `0xe152b7a0`, targetVM 1 CosmWasm or 2 SVM) next to `executeCrossVMCall` in the EVM helpers of every SDK, with checked encoders for both methods and a callback option on the SVM bridge helpers. The bridge precompile 0x0901 answers only once governance opens it; on mainnet it is closed at the upgrade.
- **Height-range tx search** and a window walker that halves a window the node refuses (TypeScript `searchTxsByHeightRange`, `heightRangeQuery`, `iterateTxsByHeightWindows`, `SearchTooManyMatchesError`; equivalents in Go, Python, Rust and Java).
- **Upgrade pause helpers:** `txHashOf`, `broadcastTxBytesAndWait`, `commitTxBytes`, `TxInclusionTimeoutError`, `isTransientNetworkError` (TypeScript) and equivalents in the other SDKs.
- **EVM gas cap error:** an `eth_estimateGas` answer of "gas required exceeds allowance" becomes a typed error (kind `evm_gas_cap_exceeded`) naming the 16,777,216 gas cap. TypeScript: `estimateEvmGas`, `EvmGasCapExceededError`; `@qorechain/evm`: `decodeEvmError` kind `gas_cap_exceeded`, `EvmGasCapExceededError` from `simulateWithRiskScore`.
- **EIP-712 linked-key authorizations:** the readable authorization as `eth_signTypedData_v4` typed data and its hash, checked against the chain's vectors (TypeScript `authorizationTypedData`, `authorizationTypedDataHash`, MetaMask builders with `typedData: true`; Go, Python, Rust and Java helpers).
- **Decoded refusals:** pqc 24 with "a transaction carries at most one" (kind `pqc_single_hybrid_extension`), pqc 3 "invalid PQC key length" (kind `pqc_key_invalid_length`), and TypeScript `toQoreTxError` to convert a thrown refusal yourself.
- **Key structure check helpers:** TypeScript `hasWeakKeyStructure`, `hasWeakKeyStructureV2`, `structureProbeSignatureMlDsa87`, `structureProbeVerifiesMlDsa87`, `KEY_STRUCTURE_PROBE_MESSAGE`, `WEAK_KEY_STRUCTURE_MESSAGE`, with the same helpers in Go (`pqc` package), Python, Rust and Java (`KeyStructure`), tested against the chain's shared vectors.
- **pqc code 417 decoded in all five SDKs** (kind `pqc_key_in_use`): the chain refuses to bind a post-quantum public key that another account already holds (registration, rotation and migration; refused before the fee). The hint reads "this post-quantum key is already used by another account; generate a new key" and names the per-account canonical derivation; a refusal that arrives as text only ("post-quantum public key already registered for another account") is recognised too. An account registering its own key again still gets code 7. Tests confirm that the canonical derivation gives every account its own key.

### Changed

- READMEs of every SDK describe the chain v3.3.0 items.

## [0.16.1] - 2026-12-17

### Behaviour changes

Read this before upgrading from 0.16.0.

- **A wrong chain now throws.** TypeScript `connectTx` and `TxClient` (and the React Keplr/Leap path) compare the node's chain id with the configured one before signing and throw `ChainIdMismatchError` on a mismatch. On a local network whose chain id is not the preset's, pass `chainId` or `checkChainId: false`. Go, Python, Rust and Java add opt-in chain id checks; their prove-possession fallback refuses a node reporting another chain.
- **EVM wallets must be on the network's EVM chain.** `getEvmWalletClient()` and `useConnect({ kind: "evm" })` ask the wallet to switch to 9801 (mainnet) or 9800 (testnet) and throw `EvmChainMismatchError` if it stays elsewhere. `allowAnyChain: true` restores the old behaviour.
- **Strict address helpers.** `qorToEvm` / `evmToQor` (TypeScript, Java) and `toEvmAddress` (`@qorechain/evm`) take exactly 20 bytes and the `qor` prefix. Builders in Go, Python and Rust refuse invalid senders, validator addresses and bridge targets they used to pass through. Mixed-case bech32 is refused everywhere.
- **Rust:** `Error` has new variants, `ChainIdMismatch` and `ProofOfPossessionMismatch`; an exhaustive `match` on `Error` needs new arms.
- **Go and Rust fee estimates** accept only a positive integer amount up to `ceil(gas * 1.5)` uqor.

### Added

- **All five SDKs: prove possession of a key registered earlier.**
  `MsgProvePQCKeyPossession` (`/qorechain.pqc.v1.MsgProvePQCKeyPossession`) marks an
  account's registered post-quantum key `possession_proven` without registering it
  again; the key signs the same proof-of-possession bytes as `MsgRegisterPQCKeyV2`,
  sent as a hybrid transaction from the account. Composer, a builder that signs the
  proof, and an idempotent helper that does nothing for a proven key, refuses a
  different key or an account with no key, and checks the `pqc-possession-proof`
  switch first. TypeScript: `msg.pqc.provePqcKeyPossession`,
  `buildProvePqcKeyPossessionMsg`, `ensurePqcPossessionProven`. Go:
  `messages.Pqc.ProvePQCKeyPossession`, `messages.BuildProvePQCKeyPossessionMsg`,
  `pqcdx.Client.EnsurePQCPossessionProven`. Python: `msg.pqc.prove_pqc_key_possession`,
  `build_prove_pqc_key_possession_msg`, `ensure_pqc_possession_proven`. Rust:
  `msg::pqc::prove_pqc_key_possession`, `build_prove_pqc_key_possession_msg`,
  `PqcDx::ensure_pqc_possession_proven`. Java: `QorechainMessages.pqc.provePqcKeyPossession`,
  `PqcDx.buildProvePqcKeyPossessionMsg`, `PqcDx.ensurePqcPossessionProven`.

### Changed

- The hint for pqc code 231 names the new helper.
- **All five SDKs: the chain id is checked before signing.** TypeScript:
  `client.connectTx` passes the network's `chainId` to `TxClient.connect` as the
  new `expectedChainId`; the client asks the node right after connecting and
  before every signature (classical and hybrid) and throws the new
  `ChainIdMismatchError` (`expected`, `reported`) when the node reports another
  chain. `ConnectTxOptions.expectedChainId` overrides the expected id and
  `checkChainId: false` turns the check off; `TxClient.assertChainId()` runs it
  on demand. `ensurePqcRegistered` and `ensurePqcPossessionProven` name the
  expected chain in the possession proof instead of asking the node. Go:
  `query.FetchChainID`, `query.CheckChainID`, `query.ChainIDMismatchError`,
  `client.Client.CheckChainID`, `networks.PublicPresetForREST`. Python:
  `fetch_chain_id`, `check_chain_id` (and async forms), `ChainIdMismatchError`,
  `QoreChainClient.check_chain_id()`. Rust: `chain_id::fetch_chain_id`,
  `chain_id::check_chain_id`, `Error::ChainIdMismatch`, `Client::check_chain_id`.
  Java: `ChainIds`, `ChainIdMismatchException`, `RestClient.getChainId()`,
  `NetworkConfig.checkChainId()`. In every language, proving possession without
  a configured chain id refuses a public endpoint whose node reports another
  chain than its preset.
- **`@qorechain/evm` and `@qorechain/react`: the wallet must be on the expected
  EVM chain.** `getEvmWalletClient` takes `network` and defaults the expected EVM
  chain id to `network.evmChainId` (9801 mainnet, 9800 testnet); a wallet on
  another chain is asked to switch (`wallet_switchEthereumChain`), the chain is
  added when the wallet does not know it (`wallet_addEthereumChain`), and
  `EvmChainMismatchError` is thrown when the wallet stays elsewhere. New
  `ensureEvmChain` and `QORECHAIN_EVM_CHAIN_IDS`. With neither `network` nor
  `chainId`, only the QoreChain EVM chains are accepted unless
  `allowAnyChain: true`; `switchChain: false` checks without asking the wallet.
  `useConnect({ kind: "evm" })` does the same with the client network's
  `evmChainId` (or `evmChainId` in the options), through the new
  `ensureWalletEvmChain`. The wallets guide now switches for real.
- **Go and Rust: `FeeFromEstimate` / `fee_from_estimate` check the estimate.**
  `suggested_fee_uqor` must be a positive decimal integer (no sign, leading
  zero, hex, decimals or other characters) and at most `ceil(gas * 1.5)` uqor,
  ten times the static 0.15uqor gas price (`tx.FeeEstimateMaxGasPrice`,
  `tx::FEE_ESTIMATE_MAX_GAS_PRICE`); `gas` must be a positive integer up to the
  50,000,000 Native-lane limit. Anything else is an error, as an empty or zero
  estimate already was. Nothing in the SDK calls these helpers by default; the
  TypeScript and Python fee paths use the static fee and Java has no such helper.
- **All five SDKs: strict address helpers.** New validators that check the
  bech32 checksum, refuse mixed case, and require the prefix and the length:
  account addresses `qor` with 20 bytes or 32 bytes (contracts and other
  module-derived accounts), validator operators `qorvaloper` and consensus
  addresses `qorvalcons` with 20 bytes, each with a throwing form that returns
  the payload and a boolean form that never throws. TypeScript:
  `validateAccountAddress`, `validateValidatorAddress`,
  `validateConsensusAddress`, `isValidAccountAddress`, `isValidValidatorAddress`,
  `isValidConsensusAddress`, `ACCOUNT_PREFIX`, `VALIDATOR_PREFIX`,
  `CONSENSUS_PREFIX`. Go (`address`): `ValidateAccountAddress`,
  `ValidateValidatorAddress`, `ValidateConsensusAddress`, the `IsValid...` forms,
  `QorToEvm`, `EvmToQor`. Python and Rust: `validate_*_address`,
  `is_valid_*_address`, `qor_to_evm`, `evm_to_qor`. Java (`Address`):
  `validate*Address`, `isValid*Address`. The generic `bech32ToHex` /
  `hexToBech32` / `isValidBech32` primitives still take any prefix and length.
- **`qorToEvm` / `evmToQor` (TypeScript, Java) and `toEvmAddress`
  (`@qorechain/evm`) are strict.** `qorToEvm` and `toEvmAddress` take only a
  20-byte address with the `qor` prefix (`toEvmAddress` takes another prefix as
  a second argument) in one case; `evmToQor` takes exactly 20 bytes of hex. The
  EVM window validator scope, the cross-VM bridge contract target and the
  classical key check use the strict validators, and Python's PQC status
  lookup takes only a 20-byte `0x` address.
- **All five SDKs: the EVM window and delegation consent builders lower-case
  the sender.** The chain compares the sender of `MsgOpenEVMWindow`,
  `MsgCloseEVMWindow`, `MsgAuthorizeEVMDelegation` and `MsgClearEVMDelegation`
  exactly, so a valid all-upper-case `qor` address is now lower-cased before
  the message is built and signed (the same bytes as the lower-case address);
  a mixed-case sender is refused, as bech32 does not allow it, and the sender
  must be a `qor` account address. TypeScript: `openEvmWindowMsg`,
  `closeEvmWindowMsg`, `authorizeEvmDelegationMsg`, `clearEvmDelegationMsg` and
  `@qorechain/evm` `openEvmWindowMessage` / `checkOpenEvmWindowParams` (new
  `normalizeEvmSender`); the plain `msg.pqc` composers lower-case an
  all-upper-case sender and pass anything else on. Go: the `New*` builders
  check, the plain `Pqc` composers lower-case. Python: the `msg.pqc` composers
  check. Rust: the open and consent builders check; `close_evm_window` and
  `clear_evm_delegation` (and `_any`) keep their signatures and lower-case, and
  the new `try_close_evm_window` / `try_clear_evm_delegation` (and `_any`)
  check. Java: the `EvmWindow` and `EvmDelegation` builders check.
- **Rust: ML-DSA now uses `fips204` 0.5.1** (was 0.4.6). No API change; keys
  and signatures are byte-identical, checked against the shared deterministic
  vectors.

### Fixed

- **Python, Java and Rust: the key registration and possession helpers wait
  for the block.** A registration or proof that CheckTx accepted but the block
  refused used to come back as a success with a hash. `ensure_pqc_registered`
  / `ensurePqcRegistered` and `ensure_pqc_possession_proven` /
  `ensurePqcPossessionProven` (and `migrate_to_hybrid` / `migrateToHybrid`,
  which register first) now read the transaction back by hash until it is in
  a block (60 s, every 2 s, as in TypeScript and Go) and raise the decoded
  chain error when its code is not 0. "Already registered" in the block still
  counts as registered. Python: `wait_timeout` / `wait_poll_interval`. Java:
  `Signer.waitTimeoutMs` / `waitPollIntervalMs`, and `Broadcaster.waitForTx`
  for a signer without a REST URL. Rust: `ensure_pqc_registered_with_wait` /
  `ensure_pqc_possession_proven_with_wait`.
- **All five SDKs: pqc code 7 has its own decoding.** "PQC account already
  registered" now decodes as `pqc_key_already_registered` with the hint "this
  account already has a post-quantum key registered; use rotation to change
  it", instead of a generic `pqc_7` (TypeScript, Python, Java) or "unknown pqc
  error" (Go, Rust). Go: `tx.PQCKeyAlreadyRegisteredReason`,
  `tx.KindPQCKeyAlreadyRegistered`. Rust: `PQC_KEY_ALREADY_REGISTERED_REASON`,
  `PQC_KEY_ALREADY_REGISTERED_KIND`. The ensure helpers still count it as
  "already registered".
- **Go, Rust and Java: the multi-signer builders pick the sign-bytes form
  themselves.** As in TypeScript, an unset version with a REST URL is asked of
  the network (Go `tx.BuildMultiSignerHybridTx` with `RestURL`, new
  `Resolver` field; Rust `build_multi_signer_hybrid_tx_checked`; Java
  `MultiSignerHybridTx.build` with `restUrl`). Without a REST URL on mainnet
  or testnet the builders return an error (Java: `MultiSignerHybridException`
  from `build` and `signBytes`, which threw `IllegalStateException`).
- **Go: the key registration and possession helpers take the automatic fee.**
  `pqcdx.Signer.Fee.Gas = tx.GasAuto` now simulates over `RestURL` and prices
  the gas at the new `Signer.GasPrice` (`Signer.GasMultiplier` optional), as
  the other Go builders do; it used to be refused as an invalid gas value.
- **All five SDKs: proofs of possession are verified locally before a
  registration or possession proof is sent.** The proof must verify under the
  key being registered, over the proof-of-possession bytes for this chain and
  the message's sender; a proof made for another account or key, over other
  bytes, or damaged is refused with nothing sent. This covers a proof the
  helper signs and one the caller passes. TypeScript:
  `assertProofOfPossession`, `ProofOfPossessionMismatchError`. Python:
  `assert_proof_of_possession`, `ProofOfPossessionMismatchError`
  (`build_register_pqc_key` takes an optional `chain_id` to check). Go:
  `messages.AssertProofOfPossession`, `messages.ErrProofOfPossessionMismatch`.
  Rust: `key_integrity::assert_proof_of_possession`,
  `Error::ProofOfPossessionMismatch`. Java:
  `KeyIntegrity.assertProofOfPossession`,
  `KeyIntegrity.ProofOfPossessionMismatchException`. Kind:
  `pqc_proof_of_possession_mismatch`.

## [0.16.0] - 2026-12-15

All five SDKs (TypeScript with `@qorechain/evm`, `@qorechain/svm`, `@qorechain/react`
and the CLI, Go, Python, Rust, Java).

### Several post-quantum signers in one transaction

#### Added

- **All five SDKs: several hybrid signers with different post-quantum keys in
  one transaction** (needs a network with the multi-signer support switched on,
  protocol feature `pqc-hybrid-multi-signer`). The transaction carries one hybrid
  signature per distinct key, in the order each key first appears among the
  signers; every key signs the same hybrid sign-bytes; no extension carries a
  public key; every signer adds its own classical signature. With one distinct
  key the result is the single-signer hybrid transaction, byte for byte. A
  signer without a post-quantum key is refused unless the caller opts in for a
  network in the optional hybrid mode. One-shot builder for local keys and the
  two steps for distributed signing (compute the sign-bytes and the ordered
  keys; attach the checked signatures). TypeScript: `buildMultiSignerHybridTx`,
  `multiSignerHybridSignBytes`, `attachMultiSignerHybridSignatures`. Go:
  `tx.BuildMultiSignerHybridTx`, `tx.MultiSignerHybridSignBytesFor`,
  `tx.AttachMultiSignerHybridSignatures`, `tx.MultiSignerAuthInfoBytes`. Python
  (`qorsdk.multi_signer`): `build_multi_signer_hybrid_tx`,
  `multi_signer_hybrid_sign_bytes`, `attach_multi_signer_hybrid_signatures`.
  Rust: `tx::build_multi_signer_hybrid_tx`, `tx::multi_signer_hybrid_sign_bytes`,
  `tx::attach_multi_signer_hybrid_signatures`. Java: `MultiSignerHybridTx`.
- **Multi-signer builders check the registered keys before signing.** With a REST
  URL (on by default, with an opt-out), every signer's post-quantum key must be
  the key the network has registered for its address; a mismatch, a key the
  network does not hold, or a missing key for a registered signer is refused
  with the signer's address. Standalone check for distributed signing: TS
  `checkMultiSignerRegisteredKeys`, Go `tx.CheckMultiSignerRegisteredKeys`,
  Python `check_multi_signer_registered_keys`, Rust
  `check_multi_signer_registered_keys` / `build_multi_signer_hybrid_tx_checked`,
  Java `MultiSignerHybridTx.checkRegisteredKeys`.

#### Changed

- **PQC key status (all five SDKs and the React `usePqcStatus` hook):** reads of
  `qor_getPQCKeyStatus` understand the node's answer, `{ "found": true, "account":
  { "public_key": "<base64>", ... } }` for a registered key and `{}` or `found: false`
  for none, filling in the key, algorithm id and possession flag. A `0x` address is
  accepted and sent as its `qor1` form. Any other answer is still an error, never
  "not registered", and the older `registered` field is still read.
- **Error hints.** The refusal of an account with no post-quantum key now names
  the registration helper of each SDK. Go: `pqcdx.EnsurePQCRegistered` refuses
  before signing when `Signer.RestURL` is empty (the client broadcasts over REST).

### EVM to SVM calls through the bridge precompile

Draft. All five SDKs (TypeScript with `@qorechain/evm`, Go, Python, Rust,
Java). From chain v3.2.10 the EVM bridge precompile `0x0901` reaches SVM
programs that governance has put on the crossvm allowlist. Nothing here works
on a network below v3.2.10. The Go, Python, Rust and Java names follow each
language's conventions (for example `EncodeCrossVMSVMInstruction`,
`encode_crossvm_svm_instruction`, `CrossVmSvm.encodeInstruction`); the EVM
calldata builders live in each SDK's EVM layer, and all five produce the same
bytes for the same input.

#### Added

- `encodeCrossVmSvmInstruction` / `decodeCrossVmSvmInstruction` (TypeScript)
  and `encodeSvmInstruction` (`@qorechain/evm`): the payload of a cross-VM call
  into an SVM program, the instruction with its accounts and their signer and
  writable flags. The same payload serves `{ svm: { data } }` in a native
  `MsgCrossVMCall`.
- `@qorechain/evm`: `IQORE_CROSSVM_ABI`, `bridgeSvmCallData` /
  `bridgeSvmCallRequest` for `executeCrossVMCall(2, program, payload)` (no
  value), and `decodeBridgeAnswer` for the ABI `bytes` answer.
- `fetchBridgeSvmProgram` (`/qorechain/crossvm/v1/bridge_svm_program/{program}`)
  and `bridgeSvmAllowlistEntry`, which turns its answer into the
  `svm:<program>` allowlist entry and its pin (code hash and last deploy
  slot). Built-in programs are listed unpinned; legacy-ABI programs are refused.
- `openSvmWindowMsg` takes `bridgeMaxTxs` / `bridgeMaxValue`, the window's
  budget for bridge calls (checked against the SVM flat fee when
  `svmFlatFee` is given); `fetchSvmWindow` reports the bridge budget and what
  is left of it.
- Governance: `validateCrossVmUpdateParams(value, { svmBridge, currentStrictCpi })`
  admits `svm:` entries, their pins and `bridgeSvmStrictCpi` on a v3.2.10
  network and refuses an update that takes a listed entry out of strict CPI
  mode without `clearBridgeSvmStrictCpi`. `crossvmUpdateParamsFromCurrent`
  copies SVM pins and strict entries from the params in force and asks the
  network whether `svm:` entries are open (`isCrossVmBridgeSvmEnabled`: the
  `crossvm-bridge-svm` protocol switch, or the exact `v3.2.10` plan when the
  node does not list the switch; it never guesses when the network cannot be
  asked). `CHAIN_UPGRADE_V3_2_10`, `CROSSVM_BRIDGE_SVM_FEATURE`.
- Governance: an update that lists again an entry taken off the allowlist
  while in strict CPI mode, without strict mode, is refused unless
  `clearBridgeSvmStrictCpi` is set (`bridge_svm_strict_delisted` is read from
  the params query); strict mode is refused for built-in programs
  (`SVM_BRIDGE_BUILTIN_PROGRAMS`).
- Protos and generated code for the v3.2.10 crossvm and pqc fields, all five
  languages.

#### Changed (breaking)

- Rust: `CrossvmParamsUpdate`, `OpenSvmWindowParams` and `SvmWindowStatus` have
  new public fields; a struct literal without `..Default::default()` no longer
  compiles.
- Python: `crossvm_update_params_from_current` asks the network whether `svm:`
  entries are open unless `svm_bridge` is passed (a node that cannot be asked
  raises).

#### Fixed

- Java: `Base58` decoded a string of only `1` characters one byte too long (the
  System program `111...1` came out as 33 bytes).

### Chain v3.2.9 support

Support for chain v3.2.9. The new messages are refused by a network until it
applies v3.2.9; mainnet keeps the SVM lane off.

#### Added

- **The same v3.2.9 support in Go, Python, Java and Rust**: SVM window
  builders and key proof (same chain vectors), `MsgSolanaTransaction`, QCB
  withdraw and cancel, the new REST reads, the EVM window scope lists, and
  the local refusal of SVM writes on mainnet in every signing path. (The
  gateway fee quote helpers are in `@qorechain/svm` only: the other SDKs have
  no SVM JSON-RPC client.)
- **Protobuf bindings for chain v3.2.9** in all five SDKs (bridge with QCB,
  pqc, qca, rdk, svm).
- **SVM authorisation window** (TypeScript: `openSvmWindowMsg`,
  `closeSvmWindowMsg`, `fetchSvmWindow`, `fetchSvmFlatFee`): checks the bounds,
  the key proof and the on-behalf budget (`onBehalfMaxValue` at least
  `onBehalfMaxTxs` x the SVM flat fee) before signing.
  `svmWindowLimitsNotice` gives the text to show when opening a window: token
  amounts are not counted in `maxValue`. `classifySvmWindowRefusal` maps a
  refused lasting token grant to user text.
- **SVM window key proof**: `svmWindowKeyProofSignBytes`,
  `signSvmWindowKeyProof`, `verifySvmWindowKeyProof`,
  `fetchSvmWindowKeyProof` and `prepareSvmWindowKeyProof`, which reads the
  key's nonce, builds the bytes locally and refuses when the node's copy
  differs. Checked against the chain's vectors for nonces 0, 1 and
  18446744073709551615.
- **`MsgSolanaTransaction`** composer (`msg.svm.solanaTransaction`).
- **QCB bridge, user side**: `qcbWithdrawMsg`, `qcbCancelWithdrawalMsg`,
  `toQcbHex32`, and REST reads for QCB params, routes, assets, deposits and
  withdrawals.
- **EVM window scope lists** in the window status: `validators`,
  `stakingValidators`, `ibcReceivers`.
- **REST reads** for xQORE totals and params, the QCA pool of a validator, the
  suggested rollup profile, Babylon positions (paginated) and the fair-ordering
  config.
- **`@qorechain/svm`**: `readSvmFeeQuote` reads the gateway's least priority
  price from a refused send (`data.computeUnitPrice`, `computeUnitLimit`);
  `computeBudgetFromQuote` sets both the unit limit and the price from it;
  `isRetryableSvmError` (-32020 node starting, -32005 busy or over quota);
  `sendSvmTransactionRaw` keeps the gateway's error code and data.

#### Changed

- `signAndBroadcast` refuses SVM writes (Solana transactions, SVM windows,
  program calls) on mainnet before signing: the SVM lane is not open there.

### Readable authorizations, accounts and registration

#### Added

- **Readable authorizations for linked keys, in all five SDKs.** A network can ask
  a linked wallet key to sign a text that names the action, the account, the
  recipient and the amount instead of a bare digest; the testnet does so for
  MetaMask keys. New: the text builders and the query for what the network asks
  (TypeScript `authorizationText` / `resolveAuthorizationForm`, Go
  `authenticator.CosmosAuthorizationText` / `EVMAuthorizationText` /
  `AuthorizationIsReadable`, Python and Rust `cosmos_authorization_text` /
  `evm_authorization_text` / `authorization_is_readable`, Java `Authorization`).
- TypeScript: the Phantom and MetaMask execute builders take `rest` (ask the
  network, also for an unset `digestVersion`) or `authorizationForm`.

#### Changed

- **All five SDKs and `@qorechain/evm`: opening an EVM window needs a scope
  (breaking for callers that opened windows without one).** The composers that
  build `MsgOpenEVMWindow` now require `nativeOnly` (plain QOR transfers only)
  or a non-empty `allowedTargets` (0x 20-byte addresses, at most 16, no
  duplicates), like the chain CLI and `@qorechain/wallet-adapter`. A window
  with neither lets the account's classical key call any contract with any
  calldata, and deploy contracts, until it runs out, so it is built only when
  asked for by name, and asking for it together with a scope is refused. The
  option is not sent to the chain. TypeScript: `unscoped: true` on
  `openEvmWindowMsg`, `msg.pqc.openEvmWindow` and `openEvmWindowMessage` /
  `checkOpenEvmWindowParams` (`@qorechain/evm`), plus
  `requireEvmWindowScope`. Go: `EVMWindowScope.Unscoped`;
  `messages.NewOpenEVMWindow` now takes an `EVMWindowScope` as its last
  argument, `NewOpenEVMWindowScoped` and `NewOpenEVMWindowWithScope` apply the
  same rule, and `messages.RequireEVMWindowScope` checks it. Python:
  `unscoped=True` on `msg.pqc.open_evm_window`, plus
  `require_evm_window_scope`. Rust: `EvmWindowScope::native_only()`,
  `EvmWindowScope::allowed_targets(...)`, `EvmWindowScope::unscoped()` (new
  `unscoped` field); `msg::pqc::open_evm_window` and `open_evm_window_any` now
  take a `&EvmWindowScope`, and `evm_window::require_evm_window_scope` checks
  the rule. Java: `EvmWindow.scope().nativeOnly()`, `.allowedTargets(...)`,
  `.unscoped()`; `EvmWindow.open` and `openMessage` now take a `Scope`,
  `openScoped` and `openWithPolicy` apply the same rule, and
  `EvmWindow.requireScope` checks it. The plain Go `Pqc.OpenEVMWindow` and Java
  `QorechainMessages.pqc.openEvmWindow` wrappers check nothing, as before. The
  `foundry` and `hardhat` templates open a window for `QORE_WINDOW_TARGETS`
  when it is set, and a window without a scope (which deploying needs)
  otherwise.
- TypeScript: `buildMetaMaskExecuteEvm` and `buildMetaMaskExecuteCosmos` need
  `rest` or `authorizationForm` and throw without them.
- TypeScript: `buildPhantomExecuteCosmos` and `buildMetaMaskExecuteCosmos` drop
  leading zeros from `amount`, as the chain does.
- **TypeScript, Go and Java: registering a PQC key without a REST URL now
  attaches the proof of possession.** `ensurePqcRegistered` (Go
  `Client.EnsurePQCRegistered`, Java `PqcDx.ensurePqcRegistered`) attaches the
  proof whenever it cannot ask the network, since every live network reads it
  and a registration without it is refused (pqc code 231). TypeScript takes the
  chain id from `chainId`, `rest` or the connected client (new
  `TxClient.getChainId`) and throws when none of them names it.
- **All five SDKs: the EVM gas cap used when the network is not asked is
  16,777,216 (2^24)**, down from 30,000,000. The live value from
  `fetchEvmLimits` (and its equivalents) still wins.
- **Error hints.** pqc code 231 now says the proof may be missing (an SDK
  version that sends none must be upgraded); abstractaccount code 11 also names
  a bare digest sent where the network asks for the readable authorization.
- TypeScript: `msg.pqc.registerPqcKey` (the original registration message,
  refused by current networks) is marked deprecated; the messages guide shows
  `registerPqcKeyV2`.

- **All five SDKs: accounts created from a phrase typed with other case,
  spacing or full-width characters can move to the canonical key.** Earlier
  releases derived the PQC key of `deriveUnifiedAccount` (and its equivalents)
  from the phrase exactly as typed; this release derives it from the canonical
  form. New: the raw-spelling derivation (`derivePqcRawSpelling`, Go
  `DerivePQCRawSpelling`, Python and Rust `derive_pqc_raw_spelling`, Java
  `Authenticator.derivePqcRawSpelling`), a detector that says which derivation
  produced the registered key (`detectPqcDerivation` and equivalents:
  canonical, raw-spelling, legacy or unknown), and a builder for the
  `MsgRotatePQCKey` from the raw-spelling key to the canonical key
  (`rotatePqcKeyMsgFromRawSpelling` and equivalents). The key-mismatch error of
  the ensure-registered helpers points to them.
- **All five SDKs: an address index of 2^31 or more is refused** by the native,
  EVM, SVM and unified derivations. Java's path parser also refuses a path
  index of 2^31 or more instead of reading it as hardened.
- **All five SDKs: validator reputation and the fee estimate read the routes the
  networks serve** (`/qorechain/reputation/v1/validator/{address}`,
  `/qorechain/ai/v1/node/fee_estimate`; the estimate is node-local advice). The
  fee helpers (`estimateFee`, `client.fees.estimate` and equivalents) no longer
  ask for an estimate and return the static fee directly, which is what they
  returned before.
- The canonical PQC key does not depend on a BIP-39 passphrase (the SDKs take
  none); the READMEs say so.

#### Documentation

- The chain never registers a key from a transaction's hybrid extension. The
  docs, the `pqc-hybrid-sign` example and the doc comments in all five SDKs no
  longer say so; `includePqcPublicKey` only copies the key into the extension.
- The `cross-vm-call` example's dry run builds its message offline and no
  longer needs a node.

### Hardening

#### Fixed

- **TypeScript: `waitForTx` no longer reads an empty or foreign answer as an
  inclusion.** An answer whose `tx_response` is not an object, has no `txhash`,
  or names another transaction now counts as still pending, as in the Python
  SDK. A result `code` that is not a non-negative safe integer (a boolean, a
  fraction, a negative number, other text) throws a `QoreTxError` with code
  `-1` and kind `unreadable_code` instead of reading as success; an absent
  code is `0` and a string of digits is that number. New: `parseTxCode`.
- **All five SDKs: verification refuses a degenerate ML-DSA-87 key.**
  `pqcVerify` (`PQCVerify`, `pqc_verify`) and `verifyProofOfPossession` return
  `false` for a public key whose `t1` part is all zero, after the exact
  2592-byte length check: anyone can make signatures for such a key without a
  secret, and the chain refuses it. The predicate lives in one function per
  SDK (`isDegeneratePqcPublicKey`, Go `pqc.IsDegeneratePQCPublicKey`, Python
  and Rust `is_degenerate_pqc_public_key`, Java
  `KeyIntegrity.isDegeneratePublicKey`).
- **Rotation and migration builders check the new key.** TypeScript
  `rotatePqcKeyMsg`, `migratePqcKey`, `migratePqcKeyHybrid`; Python
  `rotate_pqc_key_msg`, `build_migrate_pqc_key` (and `migrate_pqc_key`); Go
  `pqcdx` migration; Rust `PqcDx::build_migrate_pqc_key`; Java
  `PqcDx.buildMigratePqcKeyMsg` now refuse an empty or degenerate new key, as
  registration already did, instead of building a message the chain refuses
  after the fee is charged.
- **All five SDKs: `deriveUnifiedAccount` uses the canonical form of the
  phrase.** The phrase is normalised (Unicode NFKD, lower case, single spaces,
  no surrounding whitespace) before the BIP-39 seed and the PQC seed are
  computed, so a phrase typed with other case or spacing gives the same
  account and the same ML-DSA-87 key as `derivePqcCanonical`. Before, Python,
  TypeScript, Java and Rust could accept such a phrase and give the same
  address with a different PQC key, and Go refused it. An account whose PQC
  key was registered from a non-canonical spelling with an earlier release
  keeps that key on chain: rotate it with that release before upgrading.
  Rust `canonical_mnemonic` now applies NFKD too.

#### Documentation

- **Rust: `EvmWindowScope.validators`** is described as the contracts granted
  validation trust for the account's own actions, not a list of contracts the
  window may call.

## [0.15.1] - 2026-11-24

Patch release for the Go and Java SDKs only. The other packages stay at 0.15.0.

### Fixed

- **Go: `authenticator.DerivePQCCanonical` reads the phrase in one form, like
  the other four SDKs.** It now normalises the mnemonic first (Unicode NFKD,
  lower case, single spaces, no surrounding whitespace) and checks it against
  the English wordlist, so a phrase typed with other case or spacing gives the
  account's key and a mistyped one is refused instead of giving another key.
  New: `authenticator.CanonicalMnemonic`.
- **Java: `Base58.decode` of an all-`1` string.** It returned one byte too many,
  so the System program `11111111111111111111111111111111` decoded to 33 bytes
  instead of 32 zero bytes. It now gives exactly one zero byte per leading `1`.

## [0.15.0] - 2026-11-19

Fixes and hardening for the five SDKs, `@qorechain/evm`, `@qorechain/svm`,
`@qorechain/react` and `create-qorechain-dapp`. Breaking in Rust:
`fetch_version_from_protocol_features` returns `Result<Option<_>>`, and
`derive_pqc_canonical` returns `Result`.

### Changed

- **Protocol feature switches first, in all five SDKs.** The automatic choice of
  the hybrid sign-bytes form and of whether a PQC key registration carries a
  proof of possession now read `/qorechain/pqc/v1/protocol_features` first
  (`pqc-sign-bytes-v2`, `pqc-possession-flag`). The upgrade plans are asked
  only when the node has no answer for the switch (HTTP 404 or 501, an empty
  list, the switch not listed). A network error or another HTTP error is now
  an error instead of a fallback: forks, fresh devnets and event chains report
  the upgrade plans at height 0 while they run the new rules, so the fallback
  chose the old form and the chain refused the transaction. An explicit
  version, proof or skip still makes no request. New helpers: TypeScript
  `lookupProtocolFeature`, `isProofOfPossessionExpected`; Python
  `lookup_protocol_feature`, `ProofOfPossessionResolver`,
  `ensure_pqc_registered(attach_proof_of_possession=...)`; Go
  `ProofOfPossessionWanted`, `RegisterOptions.SkipProofOfPossession`; Rust
  `ProofOfPossessionMode`, `ensure_pqc_registered_with`; Java
  `PqcDx.proofOfPossessionAccepted`, `EnsureOptions.attachProofOfPossession`.
  Rust `SignBytesResolver::fetch_version_from_protocol_features` now returns
  `Result<Option<_>>`.
- **`MsgExecuteEVM` digest from its switch.** The v1/v2 authenticator digest
  choice reads `abstractaccount-hardening` first (on: v2), with the same
  fallback and error rules, in all five SDKs.
- **Cross-VM async fields checked before signing.** A `MsgCrossVMCall` that
  sets `async_gas_limit` (field 8) or `async_max_factor` (field 9) needs chain
  v3.2.8; the SDK reads `crossvm-async-gas-priced` / `crossvm-async-escrow`
  first and stops with a clear "requires chain v3.2.8" error instead of the
  node's decoding error. TypeScript: `assertCrossVmAsyncFieldsSupported`,
  `skipFeatureCheck`; Go: `tx.RequireCrossVMAsyncSupport`, `SkipFeatureCheck`;
  Python: `skip_feature_check`; Java: `Signer.skipAsyncFieldsCheck`; Rust:
  `require_async_gas_supported`, and the offline `build_call` / `build_atomic`
  refuse these fields (use `call()` or the `_unchecked` variants).

### Fixed

- **Subscriptions release their connection on close in every SDK.** Rust:
  `SubscribeClient::close()` is new, and dropping the client also closes the
  socket (before, the connection stayed open until the node closed it). Java:
  `close()` aborts the socket when the node does not answer the close frame,
  and each subscription now receives only its own events (a second
  subscription's events went to the first one's handler). Go and Python already
  closed cleanly.

- **The canonical PQC key derivation now reads the phrase in one form.**
  `derivePqcCanonical` (`derive_pqc_canonical`, `Authenticator.derivePqcCanonical`)
  normalises the mnemonic first (Unicode NFKD, lower case, single spaces, no
  surrounding whitespace) and checks it against the English wordlist, so a
  phrase typed with other case or spacing gives the account's key and a
  mistyped one is refused (`invalid mnemonic`) instead of giving another key.
  New: `canonicalMnemonic`. The account is still resolved to its lower-case
  `qor1` form. Rust: `derive_pqc_canonical` now returns `Result` and refuses an
  address it cannot resolve instead of hashing it as given (breaking).
- **`unifiedAccountFromSeed` refuses a recovery code that encodes the seed
  itself** in Go and Python too (TypeScript, Java and Rust already did): the
  PQC key would otherwise follow from the classical key.
- **`@qorechain/evm`**: `pqcKeyStatus` decodes the fourth output,
  `possessionProven`. `addQoreChainNetwork` takes the chain id from
  configuration (`opts.chainId`, then `network.evmChainId`, then the network's
  own EVM RPC), never from the wallet, so a wallet on another chain cannot have
  that chain registered under QoreChain's name.
- Docs: a random `generatePqcKeypair()` key cannot be derived again; derive an
  account's key from its phrase or a recovery code, or back the key up.

- **Cross-VM source and target VM.** The chain refuses a `MsgCrossVMCall`
  whose source VM equals its target VM, but the helpers defaulted the source
  to `evm`, so an EVM-target call that left it unset was refused. The default
  is now `evm`, or `cosmwasm` for an EVM target, and an explicit equal pair is
  refused before signing. The `cross-vm-call` example's atomic batch sets it.
- **TypeScript subscriptions close for good.** `createSubscriptionClient` opened
  one websocket to read the node's consensus version and a second for the
  subscriptions, and after `disconnect()` both reconnected on their own: a Node
  script never exited and a long-lived app collected open sockets. It now uses
  one websocket, `disconnect()` closes it without reconnecting, and an
  `http://` or `https://` URL is switched to `ws://` or `wss://` (new
  `toWebsocketUrl`).
- **Examples.** `send-qor` and `cross-vm-call` register the account's ML-DSA-87
  key once (`ensurePqcRegistered`) and sign hybrid, as the chain requires (they
  signed classically and were refused). `subscribe-blocks` defaults to `ws://`.

## [0.14.0] - 2026-11-12

Support for chain v3.2.8 (the testnet `qorechain-diana` runs it from 12 November
2026) in all five SDKs, with `@qorechain/react`, `@qorechain/evm`,
`@qorechain/svm` and `create-qorechain-dapp`. The new rules below apply on a
network once it runs v3.2.8; on earlier networks the new fields stay optional.
`create-qorechain-dapp` also carries the 0.13.1 template fixes.

### Changed (breaking)

- **Linking a key needs a possession proof.** `MsgRegisterAuthenticator` field 8
  `possession_proof` is required from chain v3.2.8: the key being linked signs a
  plain-text link message naming the chain, the account, the scheme and the key.
  Each SDK adds the message builder and signers for ed25519, secp256k1 and
  EIP-191 (`personal_sign`), and the register composers refuse an empty proof.
- **Keys that move value need a spending rule.** A key with `send`, `evm`,
  `deploy`, `svm` or `all` needs the account's first enabled spending rule to
  bound every denom. A new helper builds `[MsgUpdateSpendingRules,
  MsgRegisterAuthenticator]` for one owner-signed transaction and checks the rule.
- **Governance parameter composers need every field.** The crossvm, svm and rdk
  `MsgUpdateParams` composers refuse a missing field, since the chain replaces
  parameters wholesale (a missing field would reset it, for example the crossvm
  bridge code pins). New helpers build the update from the current parameters
  read from the network. The svm composer refuses `enabled` while the hard
  custody ceiling is 0.
- The paged cross-VM pending query now returns every page.

### Added

- Execution results for `MsgExecuteEVM` / `MsgExecuteCosmos`: from chain v3.2.8
  an authorised execution that fails returns `success=false` inside a successful
  transaction and consumes the nonce. New helpers decode the responses and the
  `abstractaccount_execution_failed` reason, and raise on a failed execution.
- Cross-VM async calls take `async_gas_limit` and `async_max_factor`.
- EVM window scope: `validators`, `staking_validators`, `ibc_receivers`.
- Gas: EVM transactions above the chain's EVM gas cap (30,000,000, read from
  `/qorechain/pqc/v1/evm_limits`) and Cosmos transactions above 50,000,000 are
  refused before signing. CosmWasm and cross-VM transactions get at least 1.3x
  the simulated gas and never fall back to a fixed gas limit.
- Opt-in helpers that read the network's minimum gas price
  (`/cosmos/evm/feemarket/v1/params`); the default gas price is unchanged.
- Protos and generated code for all five languages follow chain v3.2.8.

## [0.13.0] - 2026-11-10

All five SDKs (TypeScript, Python, Go, Rust, Java) move to 0.13.0, with
`@qorechain/react`, `@qorechain/evm`, `@qorechain/svm` and
`create-qorechain-dapp`. This release contains one breaking change, to the
seed-path account helper. Accounts derived from a mnemonic are unchanged.

### Changed (breaking)

- **Seed-path accounts take a second secret for the PQC key.**
  `unifiedAccountFromSeed` (TypeScript), `unified_account_from_seed` (Python,
  Rust), `unified.UnifiedAccountFromSeed` (Go) and
  `UnifiedAccounts.unifiedAccountFromSeed` (Java) now need exactly one of:
  a `QRC1` recovery code, or an independent 32-byte PQC secret. The ML-DSA-87
  key is derived from that second secret. The option `legacySeedDerivation`
  (Python `legacy_seed_derivation=True`, Go `LegacySeedDerivation`, Rust
  `SeedPqcOptions::legacy_seed_derivation()`, Java `SeedPqcOptions.legacy()`)
  keeps the previous derivation only to recover the
  PQC key of an account created before 0.13.0 and rotate it with
  `MsgRotatePQCKey`; do not use it for new accounts. Calling the helper with
  no option, or with more than one, raises an error. Security details will be
  published separately.

### Added

- **PQC recovery codes (`QRC1`)** in every language: generate one
  (`generatePqcRecoveryCode`), check and normalise one (`isValidRecoveryCode`,
  `normalizeRecoveryCode`), derive the account's ML-DSA-87 key from one
  (`pqcKeyFromRecoveryCode`), and turn a 32-byte secret into its code
  (`pqcRecoveryCodeFromSecret`). TypeScript and Java names are shown; Python
  and Rust use the snake_case forms, Go has `GeneratePQCRecoveryCode`,
  `IsValidRecoveryCode`, `PQCKeyFromRecoveryCode` and
  `PQCRecoveryCodeFromSecret`. The format matches the wallet-adapter.
- `migrateToHybrid` reports `keyVerified` (TypeScript, Go, Java; Rust
  `key_verified`): whether the key already registered on chain was confirmed
  to be the signer's.
- **Templates:** `pnpm window recovery-code` in the Foundry and Hardhat
  templates prints a new recovery code. With `PRIVATE_KEY`, `pnpm window` now
  reads the code from `QORE_PQC_RECOVERY_CODE` and stops with a message when it
  is missing; with `QORE_MNEMONIC` nothing changes.

### Changed

- **Sign-bytes version** on `qorechain-vladi` and `qorechain-diana` (all five
  languages): `"auto"` first reads the `pqc-sign-bytes-v2` protocol feature from
  `/qorechain/pqc/v1/protocol_features` and falls back to the applied upgrade
  plans only when that read fails. A network started from genesis under one of
  those chain ids, with every feature on and no upgrade plan applied, now
  resolves to v2.
- `getPqcStatus` (TypeScript, Java) and `get_pqc_status` (Python) raise an
  error when the node's answer carries no registration flag, instead of
  reporting "not registered".
  Security details will be published separately.
- **Python:** stricter parsing of transaction result codes (a code that is not
  an integer raises `QoreTxError` with kind `unreadable_code`) and of the EVM
  window fields `found` and `live` (must be JSON booleans); `wait_for_tx`
  treats an answer without `tx_response` or `txhash` as still pending. Security
  details will be published separately.
- Templates depend on `^0.13.0`.

### Migrating from 0.12

Only code that builds an account from a raw 32-byte seed needs a change. In
TypeScript:

```ts
import { generatePqcRecoveryCode, unifiedAccountFromSeed } from "@qorechain/sdk";

// 0.12: unifiedAccountFromSeed(seed32)
const recoveryCode = generatePqcRecoveryCode(); // once; store it apart from the seed
const account = unifiedAccountFromSeed(seed32, { recoveryCode });
```

An account that registered its PQC key with 0.12 or earlier loads the old key
with `unifiedAccountFromSeed(seed32, { legacySeedDerivation: true })` and
rotates it to the recovery-code key with `rotatePqcKeyMsg`
(`MsgRotatePQCKey`). Keep the recovery code: a different code gives a
different ML-DSA-87 key.

## [0.12.0] - 2026-10-30

Client support for chain v3.2.5, applied on mainnet at height 3,906,833 on
29 October 2026 (testnet runs v3.2.6). All five SDKs (TypeScript, Python, Go,
Rust, Java) move to 0.12.0, with `@qorechain/react`, `@qorechain/evm`,
`@qorechain/svm` and `create-qorechain-dapp`. Every language was checked with
real transactions on the testnet (a hybrid bank send with the new gas rule,
and a KEM key registered, read back and removed) and with reads on mainnet.

### Added

- **KEM key registry** (`x/pqc`): an account publishes one ML-KEM-1024
  encapsulation key (algorithm 2, 1568 bytes) so anyone can encrypt to it.
  Composers for `MsgRegisterKEMKey` and `MsgRemoveKEMKey`, which check the key
  first (size, every coefficient below 3329, not all zero), and a read of
  `/qorechain/pqc/v1/kem/{address}` (bech32 or `0x`). Refusals `pqc` 250 to
  254 are named, by code and from text. Both messages need the hybrid
  signature. The SDK does not encrypt.
- **Abstract accounts**: reads of an account's stored spending rules and of its
  linked keys (revoked ones included); `MsgUpdateConfig`, the governance
  message that switches the module, with its checks; `authenticators_count` on
  the account view.
- **Governance parameters**: crossvm `MsgUpdateParams` (including the CosmWasm
  contracts the EVM bridge precompile may call) and rdk `MsgUpdateParams`, each
  checked against the chain's bounds before signing. The crossvm params read
  carries `bridge_allowed_targets`.
- **Exact gas helpers**: `exactHybridGas` (and the equivalents in every
  language) and, in TypeScript, `estimateGasDetails`, which reports the
  simulation, the gas limit and which rule set it.
- `CHAIN_UPGRADE_V3_2_5`; protos synced with chain v3.2.5.
- **`localnet` preset** with the localhost ports every preset used before, and
  the EVM chain id on the presets (9801 mainnet, 9800 testnet).

### Changed

- **Behaviour change: the `mainnet` and `testnet` presets now default to the
  public endpoints** instead of localhost: REST, consensus RPC and EVM JSON-RPC
  on both, plus the EVM WebSocket on testnet. No preset sets a gRPC or an SVM
  endpoint on the public networks (SVM transactions are not open), and mainnet
  has no public EVM WebSocket; code that needs one of those now fails with an
  error naming the endpoint to pass, instead of falling back to localhost.
  Explicit `endpoints` overrides work as before. To keep the old behaviour,
  select `localnet`. The public testnet endpoints are rate limited per IP;
  production traffic should run or use its own node. In Rust the optional
  endpoints are now `Option<String>`; in Python, Go and Java an unset endpoint
  is `None`, an empty string and `null`.
- **Gas for hybrid transactions on v3.2.5 networks**: the `"auto"` fee of a
  hybrid-signed native-lane transaction is `ceil(simulated × 1.02) + 2000`,
  since the simulation now charges the post-quantum verification itself. A
  hybrid bank send asks for about 171,600 gas instead of about 289,000, and the
  fee falls with it. Networks below v3.2.5, classical transactions and a failed
  plan lookup keep the earlier rule; a multiplier passed by the caller replaces
  either one. Java gained the auto-gas path (`AutoGas`, `HybridSendPath.sendAuto`).
- **Spending rules** are checked as the chain checks them when saved from
  v3.2.5: an `erc20/`, `erc721/` or `erc1155/` denom must name a `0x` contract
  address (an `erc20/` denom the address alone). `abstractaccount` code 8
  (invalid spending rule) and 9 (module disabled) are named.
- Templates read the public endpoints from the SDK presets and accept
  `QORE_REST_URL` / `QORE_RPC_URL` for your own node.
- Docs: nodes do not report their binary version; detect features by upgrade
  plan name, asking every name that brings the feature, or read `.version`
  from `https://download.qore.host/<net>/latest.json`.

### Fixed

- `@qorechain/svm` given a network's endpoints without `svmRpc` used localhost;
  it now says the endpoint is not configured.
- Python code generation now points imports between QoreChain protos into the
  package (v3.2.5 adds the first one).
- The authenticators guide said there is no nonce query and no way to switch
  the module; it now points at `fetchAuthNonce` and `MsgUpdateConfig`.

## [0.11.0] - 2026-10-27

npm packages only (`@qorechain/sdk`, `@qorechain/react`, `@qorechain/evm`, `@qorechain/svm`, `create-qorechain-dapp`); the Python, Rust, Go and Java packages stay at 0.10.0.

### Added

- **Chain developer kit.** `@qorechain/evm` exports the viem chains `qorechain` (9801) and `qorechainTestnet` (9800) and the EVM authorization window helpers (`evmWindowStatus`, `openEvmWindowMessage`, also as `@qorechain/evm/window` without viem). `create-qorechain-dapp` adds the `foundry`, `hardhat`, `viem-wagmi` and `cosmwasm` templates; Foundry and Hardhat include `pnpm window status|register|open`. New guides: EVM quickstarts in TypeScript, Python, Go, Rust and Java, and "QoreChain EVM compared with Ethereum".
- **`PqcStatusBadge`** (`@qorechain/react`): the badge that shows whether an
  address has a registered ML-DSA-87 key, with `PqcStatusBadgeProps` and
  `PqcStatusRenderState`. The root element carries `data-pqc-status` next to the
  existing `data-quantum-safe` attribute, with the same values.

### Changed

- The badge's default labels are now "PQC key registered" and "No PQC key".
  `safeLabel` / `unsafeLabel` still override them.
- Docs, READMEs, comments and messages in every language describe post-quantum
  signing precisely: on the native lane the chain requires the hybrid
  secp256k1 + ML-DSA-87 signature by default, the EVM lane uses a bounded
  authorisation window opened from the native lane, and the SVM lane is not
  open yet. Plain hyphens replace long dashes. The guide keeps its address
  (`/sdk/guides/quantum-safe`) under the title "Post-quantum hybrid signing".

### Deprecated

- `QuantumSafeBadge`, `QuantumSafeBadgeProps` and `QuantumSafeRenderState`:
  aliases of the `PqcStatusBadge` names, kept so existing code keeps working.

## [0.10.0] - 2026-10-25

Client support for chain v3.2.4, applied on mainnet at height 3,742,566. Every
language was checked with real transactions on the testnet (register a key with
its proof of possession, delegate, lock, read, refused undelegate and claim,
early unlock).

### Added

- **Staking tiers** (`x/stakingtier`): lock part of a delegation for 3, 6 or
  12 months for a bonus. Composers `lockDelegation` (with the chain's checks:
  term 3, 6 or 12, positive integer amount), `unlockEarly`, `claimBonus`,
  `updateParams`; reads for the parameters, a holder's locks and the bonus
  pool; the module's error codes.
- **Authenticator nonce** (`fetchAuthNonce`): the sequence a linked key must
  sign next for `MsgExecuteEVM` / `MsgExecuteCosmos`, from the chain instead of
  tracked by hand.
- **Protocol feature switches** (`fetchProtocolFeatures`,
  `isProtocolFeatureEnabled`): which consensus rules a network enforces, by
  name.
- **`possessionProven`** on the PQC status: whether the account's key was
  proven by a proof of possession.
- **`ibcTimeoutTimestamp(seconds)`**: an absolute IBC timeout in the unit
  `MsgTransfer` takes (Unix nanoseconds). IBC timeouts are absolute times; IBC
  v2 packets take absolute Unix seconds, and a relative value there is refused
  after the fee is charged.
- `CHAIN_UPGRADE_V3_2_4`; protos synced with chain v3.2.4 (new fields on the
  bridge validator registration, light node and rollup queries).

### Fixed

- **`ensurePqcRegistered` counted a status without a public key as a match.**
  It now reads the key over `rest` and compares it; with nothing to read it
  from, the result reports `keyVerified: false` instead of claiming the key is
  the caller's.
- **Refusals from a failed fee simulation were not named.** The fee-estimation
  path reports a chain refusal as text only (for example "no bonus to claim"),
  so it decoded as an unknown error. Every SDK now names it from the chain's
  registered error descriptions: TS `decodeTxError`, Python
  `SimulationRefusedError` (also an `httpx.HTTPStatusError`), Go
  `tx.DecodeRefusalText` (and `EstimateFee` wraps a `*QoreTxError`), Rust
  `tx::decode_refusal_text` (and `estimate_gas` returns `Error::Tx`), Java
  `TxError.decode` on text-only input. A delivered result with code 0 still
  decodes as success.

## [0.9.1] - 2026-10-21 (Java only)

### Security

- **Java: Bouncy Castle 1.80 → 1.85.** Versions before 1.85 carry published
  advisories (critical and high), none in the ML-DSA, secp256k1 or hashing code
  the SDK calls, but dependency scanners flag them in every project that pulls
  the SDK in. No API change; the other languages stay at 0.9.0.

## [0.9.0] - 2026-10-20

Client support for chain v3.2.2 and v3.2.3 in all five SDKs. Mainnet applied
v3.2.2 at height 3,556,788 and v3.2.3 at height 3,662,051.

### Added

- **TS `TxClient` signs hybrid.** QoreChain requires a hybrid (classical +
  ML-DSA-87) signature, and `TxClient` signed classically only, so
  `bankSend`, the rollup / multilayer / cross-VM clients and every composer
  sent through it were refused on the public networks (`pqc` 20). Pass the
  account's keypair - `TxClient.connect({ …, pqcKeypair, rest })` or
  `client.connectTx(signer, { pqcKeypair })` - and every transaction is signed
  hybrid; a bare key registration stays classical (the chain's bootstrap
  path). `fee: "auto"` simulates the hybrid transaction itself and adds
  `HYBRID_VERIFY_GAS` for the post-quantum verification, which simulation
  does not charge. `signAndBroadcastHybrid` now also returns `events` and
  `msgResponses` on commit. Without a keypair nothing changes.
- **`@qorechain/react` depends on `@qorechain/sdk ^0.9.0`** instead of the exact
  version, so an SDK patch does not install a second copy.

### Added (chain v3.2.3)

- **PQC registration integrity.** The registration builders refuse
  `key_type: "classical_only"`, an empty key and a degenerate ML-DSA-87 key
  (all-zero `t1`), which the chain refuses from v3.2.3.
- **Registration sends the proof of possession by itself** once the network has
  applied v3.2.3: `ensurePqcRegistered` (TS, given `rest`; the chain id comes
  from `chainId` or the node), `ensure_pqc_registered` (Python),
  `EnsurePQCRegistered` (Go, `Signer.RestURL`), `ensure_pqc_registered` (Rust)
  and `ensurePqcRegistered` (Java, `signer.restUrl`). Before v3.2.3 it is left
  off, since an older node refuses the field.
- **Proof of possession** (`MsgRegisterPQCKeyV2.proof_of_possession`): sign-bytes
  `qorechain-pqc-pop-v1|<chain>|<algorithm>|<account>|<hex(public key)>`, plus a
  signer and a verifier. The registration builders carry it when given. It is
  optional on the chain today and due to become mandatory; set it only once the
  network has applied v3.2.3. The same vector holds in all five SDKs.
- **Hybrid key migration** (`migratePqcKeyHybrid` and equivalents). From v3.2.3
  an account that has a PQC key must send `MsgMigratePQCKey` with the hybrid
  signature. The classical helpers are deprecated.
- **EVM window scope:** `native_only` and `allowed_targets` (at most 16, no
  duplicates) when opening a window, and both read back from the window query.
- **Abstract-account v2 digest** (`evmAuthSignBytesV2`), which binds the call's
  gas limit, and a resolver that picks v1 or v2 per network. The vectors were
  computed with the chain's own functions.
- `MsgUpdateAuthority` (license) and decoding of `pqc` codes 230-234.

### Deprecated (chain v3.2.3)

- **The legacy PQC derivation for new keys** (`derivePqcLegacy` /
  `derive_pqc_legacy` / `DerivePQCLegacy`, `"bridge"`). It is not bound to the
  account, so one mnemonic yields one key for every account. The rotation
  helpers now refuse it as the new key, as the chain CLI does. Recovering or
  rotating away from an existing legacy key still works.

### Added (chain v3.2.2)

- **EIP-7702 delegation consent** (`MsgAuthorizeEVMDelegation`,
  `MsgClearEVMDelegation`). From v3.2.2 a type-4 transaction is admitted only
  when every account whose authorization takes effect has consented, with its
  post-quantum key, to exactly that delegate. Builders check the bounds
  (`blocks` 1-17,280, a 0x 20-byte delegate). The consent query is
  `evm_delegation_consent`. A helper gives the nonce the tuple must carry:
  the account's nonce for a sponsored transaction, nonce + 1 for its own. A
  classifier covers `pqc` 60/61.
- **Upgrade detection** (`isUpgradeApplied` / `requireUpgradeApplied` and their
  equivalents). A node that has not applied a release refuses the whole
  transaction when one of that release's new optional fields is set, so those
  fields are set only after `applied_plan` reports the release.
- **`ecdsa_pubkey` check on PQC registration.** The registration builders
  refuse a classical key that is not empty and does not belong to the sender
  (by either address derivation), the rule the chain enforces from v3.2.2.
- Builders for `MsgUpdateCircuitBreakerLimits` (bridge) and `MsgUpdateParams`
  (multilayer); types regenerated for v3.2.2.
- Error decoding: `rate_limited` for the per-sender transaction rate limit
  (codespace `ai`, code 3, recognised by its text because code 3 also carries
  other rejections) and the delegation codes.

### Fixed

- **`ensurePqcRegistered` could register an existing key again, and the chain
  charges the fee before refusing it.** Without a status source the helper
  registered unconditionally. Its status reads used the `qor_*` JSON-RPC
  namespace, which public endpoints do not serve, and an empty answer was read
  as "not registered". All five SDKs now:
  - read the status over REST (`/qorechain/pqc/v1/account/{address}`, served by
    every public endpoint) from the URL the helper already has: `rest` (TS),
    `rest_url` (Python), `Signer.RestURL` (Go), `rest_url` (Rust),
    `signer.restUrl` (Java);
  - treat an unreadable status as unknown: retry once, then raise. It is never
    read as "not registered", so a key is never registered blind;
  - cache a positive answer per (endpoint, address);
  - treat the chain's "already registered" refusal (`pqc` 7) as success.
  New helpers: `fetchPqcStatus` / `fetch_pqc_status` / `FetchPQCStatus` and a
  cache reset. The TS `ensurePqcRegistered` now refuses to run without `rest`,
  `statusSource` or `status`; pass `force: true` to register without a check
  (Java: `EnsureOptions.force`).
- **`ensurePqcRegistered` reported success when a different key was
  registered.** It skipped the registration whenever the account had any key,
  so a client holding another keypair (a second device, a fresh
  `generatePqcKeypair()`, an unfinished rotation) was told it was registered,
  and every hybrid transaction it then signed was refused. All five SDKs now
  compare the registered key with the caller's and raise a key-mismatch error
  (TS `PqcKeyMismatchError`, kind `pqc_key_mismatch`) without sending
  anything; a cached answer is re-read once before raising, so a key rotated a
  moment ago is not a false alarm. The same check runs after the chain's
  "already registered" refusal, and `migrateToHybrid` inherits it. The cached
  status now keeps the public key. New helpers: `pqcStatusPublicKey` and
  `isRegisteredPqcKey` (and their equivalents).
- **TS: failures inside a block lost their module.** cosmjs's
  `DeliverTxResponse` carries no codespace, so an error raised during block
  execution was decoded under `sdk` (for example `pqc` 231 came back as
  `sdk_231`), and every `pqc` / `ai` classification missed on the commit path.
  `TxClient.signAndBroadcast`, `signAndBroadcastHybrid` and `EthNativeSigner`
  now read the codespace back from the indexed transaction (over `rest` when
  given, otherwise the client's own connection). The hybrid and eth-native
  paths now throw `QoreTxError` like `TxClient` (still carrying
  `transactionHash`).
- **Spending rules that limit nothing are refused before signing.** An
  enabled rule that bounds nothing, and a `denom_limits` entry with neither a
  per-tx nor a daily amount, were accepted and stored as limits. When a denom
  has an entry the chain applies only that entry, so an empty one removes
  every limit on the denom while the rule still reads as limited. The
  `MsgUpdateSpendingRules` builders now run `validateSpendingRules` (with the
  chain's other checks: non-negative limits, at most 64 denom limits and 64
  allowed calls, one limit per denom, decimal amounts). TS
  `abstractaccount.updateSpendingRules`, Python `update_spending_rules` and
  Java `updateSpendingRules` check in place; Go adds
  `NewUpdateSpendingRules` and Rust `update_spending_rules_checked` (the
  existing unchecked builders are unchanged).
- **Dependency ranges that froze fixes out.** `@qorechain/sdk` declared
  `@qorechain/evm ^0.5.1` (installed 0.5.x, never 0.8) and
  `@qorechain/pqc ^0.1.1` (never 0.2.x). It now declares `@qorechain/pqc ^0.2.1`,
  and `@qorechain/evm` follows the workspace version when published.
- **The PQC account route was wrong** in every SDK: `/qorechain/pqc/v1/accounts/`
  (plural, answered 501). It is `/qorechain/pqc/v1/account/` (singular).
- **TS `getPqcStatus` / `isPqcRegistered` now read over REST when the source has
  `.rest`** (the composed client does), as the documentation describes. An
  unclear answer throws instead of reporting "not registered".
- **The TS `VERSION` constant said 0.8.0 in 0.8.3.** It now matches the
  package, and a test keeps the two in sync.
- **Package READMEs:** the AI pre-flight precompiles are marked as not available
  on the public networks today (the chain lists no active static precompiles).
  The links to the guides were relative paths that do not ship in the packages;
  they now point to the documentation site or GitHub.

- **Documentation of `MsgExecuteEVM.nonce`.** It is the linked key's
  authenticator sequence (a per-key counter), not the account's EVM nonce. The
  chain has checked the per-key counter since v3.2.0. Corrected in the code
  docs, the guide and every package README (the README example used
  `getTransactionCount`).
- **Documentation said the chain rejects hedged ML-DSA signatures.** It does
  not: the chain verifies any valid FIPS-204 ML-DSA-87 signature, hedged or
  deterministic. Deterministic signing stays the default (reproducible against
  the test vectors); the docs and comments in every SDK no longer call it a
  consensus rule.
- **Docs said mainnet verifies only the v1 hybrid sign-bytes.** Mainnet
  switched to v2 at its `v3.2.0` upgrade (height 2,981,742); the SDKs already
  followed it automatically. The guides and READMEs now say so.
- **`create-qorechain-dapp` scaffolded projects on `@qorechain/sdk ^0.3.0`.**
  On 0.x a caret range pins the minor version, so every new project installed
  SDK 0.3.x. The templates now depend on the release they ship with, and the
  CLI build rewrites their `@qorechain/*` ranges to the current workspace
  versions so they cannot fall behind again.
- **TS `decodeTxError` on a thrown error.** A CheckTx refusal reaches callers
  as cosmjs's `BroadcastTxError`, whose log is in `log`, and a failed fee
  simulation carries only a message; both decoded as "(no log provided)", so
  text-based classifications (rate limit, missing PQC key) missed them. Both
  are read now.
- **Python `fetch_pqc_status` never reported `algorithm_id`** for keys the SDK
  registers (key type `hybrid`); it now reads the account's `algorithm_id`.
- **Go: `authenticator.DerivePQCCanonical`** is exported, the address-bound
  key derivation the other SDKs already exposed. The Python and Go README
  examples for registration are now complete (account number, sequence, a fee
  that covers the key and the proof of possession).

## [0.8.3]

### Fixed

- **transaction search sent a parameter the node no longer
  reads.** `searchTxs` (TS), `search_txs` (Python) and `RestClient.searchTxs`
  (Java) sent the filter as `events=` with the predicates joined by `&`. Cosmos
  SDK v0.53 reads only `query=`, with predicates joined by ` AND `, so the search
  was refused or ignored the filter. All three now send `query` and join with
  ` AND ` (`buildEventsQuery` / `build_events_query` changed accordingly). The
  page size is sent as `limit`, the field the endpoint reads; it ignores
  `pagination.*`. Java adds `RestClient.buildEventQuery(List)` and a
  `searchTxs` overload taking a page. Go and Rust were already correct and are
  unchanged.
- **React: a late response for an old address could overwrite
  the new one.** `useBalance` invalidated requests only on unmount, `refetch`
  never invalidated older requests, and the old address's data stayed on screen
  after the address changed. `usePqcStatus` had the same flaw, so a registered
  old address could briefly mark a new one as registered. Both hooks now keep a
  request generation in a ref, bumped on every change of client, address, denom
  (for `useBalance`) or `enabled` and on unmount; a request commits state only
  if its generation is still current, a newer request for the same key always
  wins over an older one, and a `refetch` kept from an earlier render does
  nothing. Data and error are cleared as soon as the key changes.
  `@qorechain/react` moves from 0.8.0 to 0.8.3 with the rest of the SDK.
- **Python: `migrate_to_hybrid` sent both transactions at the
  same sequence.** It discarded the result of `ensure_pqc_registered`, so with
  `register_sequence=None` the registration and the hybrid transaction were both
  signed at `sequence` and the second was refused. When a registration is
  broadcast and `register_sequence` is `None`, the hybrid transaction now goes
  out at `sequence + 1`, as Go's `MigrateToHybrid` does. An explicit
  `register_sequence` is unchanged: the caller owns both nonces. The docstring
  now states the sequencing.
- **the canonical PQC derivation depended on how the account was
  written.** It hashed the account string as given, so an upper-case bech32
  address or the `0x` form of the same account derived a different ML-DSA-87
  key. Only Go resolved the account first. TS, Python, Rust and Java now resolve
  it to the lower-case `qor1…` bech32 form (accepting `0x`/`0X` and re-encoding
  it) inside the canonical derivation, and the mnemonic rotation builder uses
  that canonical form for the message `sender` and the rotation sign-bytes. Go's
  rotation builder now does the same for the sender and sign-bytes, so a `0x`
  input no longer produces a `0x` sender. All five SDKs pin the same vector
  (Go's output) for five encodings of one account. New public helpers:
  `canonicalAccount` / `derivePqcCanonical` (TS), `canonical_account` /
  `derive_pqc_canonical` (Python), `canonical_account` /
  `try_derive_pqc_canonical` (Rust), `Authenticator.canonicalAccount` /
  `Authenticator.derivePqcCanonical` (Java, now public). An account that is not a
  valid address is refused, as in Go; Rust's existing infallible
  `derive_pqc_canonical` keeps its signature and hashes such input as given -
  use `try_derive_pqc_canonical` to get the error.

### Changed

- **TS signing takes one snapshot of what it signs.**
  `buildHybridTx` encodes the messages, memo and timeout height into the body
  and copies the fee synchronously, before its first `await`; mutating them
  after the call has started no longer changes what is signed.
  `signAndBroadcastHybrid` takes that snapshot once and its single sign-bytes
  retry re-signs it instead of rebuilding from the options. `TxClient.signAndBroadcast`
  copies the message list (and an explicit fee) once and uses that copy for
  both the `"auto"` simulation and the signing.
- **TS: `attachHybridExtension` defaults to the critical extension slot.** The
  chain reads the hybrid signature only from `extension_options`; the previous
  default, `non_critical_extension_options`, produced a transaction the chain
  refuses. `placement: "non_critical_extension_options"` is still accepted.
  `buildHybridTx` always used the critical slot and is unaffected.

### Fixed - documentation, and it was wrong in the dangerous direction

- **A `SpendingRule` on a linked authenticator IS enforced by the chain - when
  one exists.** The
  0.8.0 release notes, the root README and the Authenticators guide all said it
  was "not currently enforced" on the `ExecuteCosmos` / `ExecuteEVM` lanes and
  told readers to assume a linked key could spend the account's full balance.
  That was wrong. Allowed denominations, the per-transaction limit and the daily
  limit are all checked before the spend, fail-closed, on both lanes, and the
  daily accumulator is credited only once the check passes.

  How the error happened, because it is worth knowing if you audit this yourself:
  the claim was written from a security report and never re-checked after the fix
  landed one day later. It survived because `x/abstractaccount` in the public
  `qorechain-core` repository ships as `keeper_stub.go` / `module_stub.go`, with
  the spend-accumulator store key defined, documented - and read by nothing. The
  enforcement lives in the private tree behind `//go:build full`. Absence of the
  logic in the public repository is how the split is designed, not evidence that
  a rule goes unenforced.

  The condition matters as much as the correction. The chain resolves the rule in
  order: the authenticator's own rule if set and `Enabled`; otherwise the first
  `Enabled` rule on the account; otherwise **none, and then there is no limit**.
  A rule stored with `Enabled` false is **no limit, not a zero limit** - it
  resolves to nothing and the check returns immediately, while the account still
  reports it in its rule count, which counts stored rules rather than active
  ones. Anything that displays rules should display the enabled state.
  `MsgRegisterAuthenticator` has no rule field, so a key linked with that message
  alone is bounded only by an account-level rule, and is unbounded if nobody set
  one. Set a rule deliberately with `MsgUpdateSpendingRules`.

  Three limits stay in the guide because they are real: the daily cap is scoped
  to where the rule is set (an account rule counts account-wide, a per-key rule
  counts per key, so N keys with their own rules get N allowances by design);
  ERC-20 movement on the EVM lane is bounded only by which tokens are listed as
  `erc20/<contract>`, guarding `transfer`, `transferFrom` and `approve` but not
  other methods that move tokens; and an EVM outflow below 1 uqor truncates down,
  adding nothing to the daily accumulator. A rule that is `Enabled` must also
  constrain something - the chain refuses one with no per-transaction limit, no
  daily limit and no denomination list.

  A limit bounds the damage a linked key can do; it does not remove the need to
  register only the permissions that key needs and to revoke it when it is done.

- **The `abstractaccount` module is disabled on both networks, and from the
  v3.2.0 upgrade that flag is enforced on every path** - account creation, key
  linking, and both execution lanes - so on mainnet a linked key cannot be
  registered or spend, refused with `abstract account module is disabled`
  (code 9). No message can switch it on: there is no `MsgUpdateConfig`, and
  `SetConfig` is reachable only from genesis and upgrade handlers. Check
  `GET {lcd}/qorechain/abstractaccount/v1/config` before offering a linking flow.

  The enforcement behaviour above is proven on a chain with the module on:
  a 60,000,000 uqor spend against an enabled 5,000,000 per-transaction rule is
  refused with `per-tx limit 5000000uqor exceeded (attempted 60000000)`
  (codespace `abstractaccount`), 1,000,000 passes, and the same 60,000,000 spend
  passes when the rule is **disabled** - with the account reporting
  `spending_rules_count: 1` either way.

This is a documentation correction only: no code changed, and the published
packages are unaffected, so there is no new release. The text lived in the root
README, the Authenticators guide and these notes.

## [0.8.2]

### Added - required by chain v3.2.0: the EVM authorisation window

From v3.2.0 an EVM transaction is admitted only from an account that holds a
registered PQC key **and** has an open, unexhausted authorisation window, opened
by a Cosmos-lane message. The window is what keeps the classical secp256k1 key
from moving value on its own. The testnet enforces this from its v3.2.0 upgrade
(height 5,920,000); mainnet from its own. Until this release the SDK had no way
to open one, so every EVM transaction it sent was refused.

- `openEvmWindowMsg` / `closeEvmWindowMsg` compose `MsgOpenEVMWindow` /
  `MsgCloseEVMWindow`, checking the chain's bounds client-side first: `blocks`
  1…17280, `maxTxs` 1…1000, `maxValue` above 0. Every field is required - the
  chain refuses a missing one rather than defaulting it - and opening replaces
  any existing window.
- `fetchEvmWindow` reads `/qorechain/pqc/v1/evm_window/{address}`, which answers
  `found: false` instead of failing when there is none, so it is safe to poll.
  Every number is a `bigint`: the values are `cosmos.Int` and do not fit a float.
- `classifyEvmWindowRejection` / `isEvmWindowRejection` name the refusal:
  `no-window`, `exhausted`, `invalid`, or `no-pqc-key`. They read the chain's
  codespace and code (`pqc` 26/27/28) when those survive the transport, and the
  chain's message text otherwise, which is what arrives over EVM JSON-RPC. A
  missing PQC key is reported separately from a missing window because the
  remedy differs: register a key first. The chain raises both under code 26, so
  the text is matched first and the code is only a fallback.
- The message composers and the registry gained both messages, so any signing
  path already in the SDK can carry them.
- The same surface lands in all five languages (TypeScript, Python, Rust, Go and
  Java) and in `@qorechain/wallet-adapter` 0.2.2, which the wallets build on.
  Neither the Go nor the Java SDK has a high-level EVM send path, so there the
  classifier and its remedy text are the surface.
- The chain raises "no registered post-quantum key" under **code 26** on the EVM
  lane and **code 28** on the Cosmos lane, with different wording on each, so a
  client cannot tell the two states apart by code. Every binding matches the
  chain's text first and falls back to the code; both lanes' exact texts are
  pinned in tests.

**Three things worth knowing before you build a wallet flow on this:**

- **Opening a window advances the EVM nonce.** The identity is unified, so the
  account's Cosmos sequence *is* its EVM nonce. Sign the EVM transaction after
  opening, or it is refused with "nonce too low". Order: open, read the nonce,
  sign.
- **`maxValue` bounds value plus the maximum fee** (gas limit × gas fee cap),
  because the holder of the classical key sets the gas price. A 1,000 uqor
  transfer with 21,000 gas at 112.5 gwei consumes 3,363 uqor of the window.
  Wei-to-uqor rounds up.
- **`blocks` is a block count, not a duration.** The chain's constant is
  commented "about 24 hours at 5s blocks", but no QoreChain network runs at 5s:
  17,280 blocks is roughly 5 hours on the testnet and 15 on mainnet. Say "up to
  17,280 blocks", or compute from the chain's recent block time.

There is deliberately no helper that opens a window automatically before a send.
The window exists so spending is authorised deliberately; opening one on every
send turns that into a click nobody reads. Surface the refusal, then let the
user authorise.

### Changed

- The vendored protos are re-synced from chain tag `v3.2.0` (`pqc` and
  `lightnode` gained RPCs) and the generated code regenerated in all five
  languages.

### Notes on two chain changes that need no SDK code

- `MsgSubmitBatch` is now accepted only from the rollup's configured sequencer,
  falling back to the creator when none is set; anyone else is refused with
  `ErrUnauthorized`. Batches must extend the chain by index and cannot overwrite
  an existing one, and `MsgPauseRollup` / `MsgResumeRollup` / `MsgStopRollup` now
  require the creator. A caller that worked before can start failing.
- `x/ai`'s per-sender rate limit was declared but never enforced; it is enforced
  from v3.2.0. Its window is 30 **blocks** despite the field being named
  `max_tx_per_minute`. A network born on this release starts at 10, while one
  that upgraded sits at 600, so read the value from `qorechain.ai.v1.Query/Config`
  rather than assuming either.

## [0.8.1]

### Fixed - required before the mainnet upgrade

- **The sign-bytes resolver now asks for every v2 upgrade plan name.** 0.8.0 asked
  only `applied_plan/v3.1.98`. The chain recognises two names: the testnet took
  the switch under `v3.1.98` and keeps that record, while **mainnet applies
  `v3.2.0`**. So 0.8.0 is correct on the testnet today and would have answered v1
  on mainnet after its upgrade - and the chain refuses a v1 hybrid signature with
  `pqc` code 21. `"auto"` now queries `SIGN_BYTES_V2_UPGRADES` (`"v3.2.0"`, then
  `"v3.1.98"`) in order and uses v2 if any applied height is above 0, stopping at
  the first. `SIGN_BYTES_V2_UPGRADE` is now the current name, `"v3.2.0"`, and the
  new `SIGN_BYTES_V2_UPGRADES` lists both; `fetchSignBytesV2AppliedHeight` takes
  an optional plan name and `fetchSignBytesV2AppliedHeightAny` returns the first
  positive height across the list.
- **Go only (`packages/go/v0.8.1`):** `signbytes.Resolve` takes
  `(ctx, restURL, chainID, version)` - the URL first, the opposite of the other
  bindings. A swapped pair put a URL in `chainID`, which is not a legacy network,
  so the resolver answered v2 with no request and no error - the form mainnet
  refuses. A swapped pair, an empty `chainID`, and a `restURL` that is not a URL
  are now refused with `ErrUnresolvedVersion`.

## [0.8.0]

### Breaking - hybrid sign-bytes follow the network (chain v3.1.98)

- **The post-quantum half of a hybrid transaction is now signed in the form the
  target network verifies.** Chain v3.1.98 introduced a v2 sign-bytes form that
  binds a domain tag and the chain id:

      v1: BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A
      v2: "qorechain-pqc-hybrid-v2" ‖ BE64(len chainId) ‖ chainId ‖ BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A

  A network verifies exactly one form at any height, with no overlap. The testnet
  (`qorechain-diana`) switched to v2 at its v3.1.98 upgrade (height 5,746,000);
  mainnet (`qorechain-vladi`) stays on v1 until its own upgrade. **Every earlier
  SDK release signs v1 and is refused on the testnet with `pqc` code 21.**
- New `signBytesVersion` option (`"auto"` | `"v1"` | `"v2"`, default `"auto"`) on
  every hybrid path in all five languages. `"auto"` asks the network
  (`GET {rest}/cosmos/upgrade/v1beta1/applied_plan/v3.1.98`: v2 when the applied
  height is above 0), caches the answer for about a minute, and never guesses: on
  `qorechain-vladi` / `qorechain-diana` it needs the REST endpoint, and it raises
  if the node cannot be asked. Chains born on v3.1.98 or later are v2 without a
  lookup.
- **Low-level builders no longer have an implicit form.** `buildHybridTx` /
  `signHybridEth` (and their Python, Go, Rust and Java counterparts) raise on
  `qorechain-vladi` / `qorechain-diana` unless given a version or, where the
  builder is asynchronous, a REST endpoint to resolve one. Pass `rest` (or an
  explicit version) when you upgrade. The built result reports the form used.
- The high-level sign-and-broadcast paths re-resolve and retry **once** when a
  broadcast is refused with `pqc` code 21, so a wallet left open across a network
  upgrade recovers on its own. Callers that broadcast separately can detect the
  refusal with `isHybridSignBytesRejection` and rebuild with a forced refresh.
- Builders for the other two payloads that gained a v2 form in the same release,
  with the same per-network rule: the PQC key-migration message
  (`"qorechain-key-migration-v2"`, replacing the ASCII
  `qorechain-key-migration:chain=…` form) and the bridge attestation
  (`"qorechain-bridge-attestation-v2"`, replacing the pipe-joined form; bridge
  validator signers only).
- All three v2 layouts are checked against known-answer vectors generated from the
  chain's own implementation, byte for byte, in every language.
- **Upgrade checklist.** `rest` is optional in the TypeScript types, so a caller that forgets it compiles cleanly and only fails at runtime on `qorechain-vladi` / `qorechain-diana`. Cover your wiring with a runtime test, not just a type check. In unit tests, pass `signBytesVersion: "v1"` or `"v2"` explicitly (or inject `fetch`): `"auto"` asks the network, so a test that omits it silently depends on a live node.

### Removed - security

- **Wallet-signature account derivation is gone.** The Phantom "P1a" helpers -
  `unifiedAccountFromPhantomSignature` (all languages) and `connectPhantomUnified`
  (TypeScript) - derived an account's **spend key** from a wallet signature over a
  fixed, public message. That is unsafe by construction: a wallet signature is a
  bearer secret, wallets return it to whatever page requests it, and the signature
  over a fixed message is reproducible - so whoever obtains it controls the
  account. No in-message binding (origin, nonce) can fix this, because the page
  supplies the bytes the wallet signs and the derivation has to stay reproducible.

  The functions now raise an error pointing at the supported design. **Use the
  authenticator lanes instead** (shipped in 0.7.0, chain v3.1.85): register the
  external key with `MsgRegisterAuthenticator` and spend via `MsgExecuteCosmos` /
  `MsgExecuteEVM`. There the external key only ever *authorises* a spend under a
  permission scope, and can be revoked - it never becomes the spend key.

  > **CORRECTED - the paragraph this note replaces was wrong.** It said
  > a `SpendingRule` was not enforced on the `ExecuteCosmos` / `ExecuteEVM` lanes
  > and that a linked key should be assumed able to spend the full balance. It
  > **is** enforced, fail-closed, on both lanes. Scope a linked key deliberately
  > anyway: a key linked with no rule is unconstrained, and a limit bounds the
  > damage rather than preventing it.

  > **If you created an account with these helpers, treat it as exposed and move
  > its funds.** Its private key is recoverable by anyone who ever obtained that
  > wallet signature. See the Authenticators guide for the supported flow.

- `unifiedAccountFromSeed` now documents that the seed must be real secret entropy
  and must never be derived from a wallet signature or any value a third party can
  request.

### Added

- **Cross-VM calls carry the callee's answer** (chain v3.1.98). `MsgCrossVMCall`
  gained `async` and `MsgCrossVMCallResponse` gained `executed`, `data` and
  `gas_used`. From v3.1.98 the call executes within the transaction and returns
  its answer; the async option queues it for later dispatch instead. The helpers
  surface the callee's return value, execution flag and gas used.
  **Requires a network on v3.1.98.** Before its upgrade a network queues every
  call, does not know the `async` field (a transaction that sets it is rejected),
  and returns none of the new response fields - mainnet is in that state until
  its v3.1.98 upgrade.
- `MsgUpdateParams` composer for the `svm` module (`/qorechain.svm.v1.MsgUpdateParams`),
  the governance message that replaces the SVM runtime parameters. Also chain
  v3.1.98; not recognised by a network before its upgrade.

### Changed

- `sourceVm` on a cross-VM call is **ignored by the chain**, which derives the
  origin lane from the execution context. The field is still accepted for wire
  compatibility and is now documented as advisory only.
- **Strict ML-DSA-87 sizes in every binding.** The bindings disagreed on what
  counts as a valid signature: a Go binding (CIRCL v1.6.1) accepted a 4628-byte
  signature - the FIPS 204 size 4627 plus one trailing byte - as VALID, while
  Rust `fips204` rejected it. A signature one binding accepts and another refuses
  is a consensus hazard and a malleability surface, so the SDKs now check the
  exact sizes themselves before calling the library underneath: signature 4627,
  public key 2592, secret key 4896. Verification returns false for a wrong-sized
  signature or public key; signing raises on a wrong-sized secret key.

## [0.7.0]

### Added

- **Authenticator lanes (chain v3.1.85)** - a linked external key (Phantom
  ed25519, or a MetaMask/secp256k1 key by its 20-byte address) can spend from the
  one canonical PQC-required account through a **relayer**, under least-privilege,
  revocable terms - without the external key ever producing an ML-DSA
  co-signature. (A `SpendingRule` on a linked key **is** enforced by the chain on
  both lanes when one is set - see the correction at the top of this file; the
  caveat printed here and in 0.8.0
  was wrong.)
  Added across all five languages:
  - New messages + composers: `MsgExecuteEVM`, `MsgExecuteCosmos`
    (`/qorechain.abstractaccount.v1.*`), and `MsgRotatePQCKey`
    (`/qorechain.pqc.v1.*`).
  - Byte-exact sign-bytes helpers - `evmAuthSignBytes`
    (`sha256("qorechain-evm-auth-v1" ‖ …)`), `cosmosAuthSignBytes`
    (`"qorechain-cosmos-auth-v1"`), and `rotationSignBytes`
    (`qorechain-pqc-rotate-v1|…`) - the digest an authenticator signs.
  - `permissionSchema` query (the on-chain permission taxonomy) and new decoded
    error codes: abstractaccount `5` SpendingLimitExceeded, `6` SessionKeyExpired,
    `10` PermissionDenied, `11` AuthenticatorReplay; pqc `21` HybridVerifyFailed.
  - Same-algorithm PQC key rotation - `rotatePqcKeyMsgFromMnemonic` +
    `derivePqcLegacy` migrate a legacy `shake256(mnemonic)` key to the canonical
    address-bound key (dual-signed with both keys).
  - TypeScript wallet builders: `buildPhantomExecuteEvm` / `buildPhantomExecuteCosmos`
    (ed25519), `buildMetaMaskExecuteEvm` / `buildMetaMaskExecuteCosmos` (EIP-191
    `personal_sign`), and `registerEthAuthenticatorMsg`; plus an
    `authenticator-spend` example and an Authenticators docs guide.

  Note on nonces: `MsgExecuteEVM.nonce` is the account's current EVM nonce (the
  relayer is a different account, so it does not bump the account's nonce);
  `MsgExecuteCosmos.nonce` is the per-authenticator sequence.

## [0.6.1]

### Fixed

- **Hybrid-signature tx extension encoding (consensus-critical)** - the
  `/qorechain.pqc.v1.PQCHybridSignature` tx-body extension was serialized as
  Go-JSON into `Any.value`, which the chain's tx decoder rejected at CheckTx (the
  leading `0x7b` `{` was misread as protobuf field 15 `start_group`, giving a tx
  parse error). It is now protobuf-encoded via the generated `PQCHybridSignature`
  codec (`algorithm_id` = 1, `pqc_signature` = 2, `pqc_public_key` = 3; the value
  begins with `0x08`) in **all five languages**, so every hybrid (PQC + classical,
  including the eth-native lane) transaction is accepted. Fixed in TypeScript,
  Python, Go, Rust, and Java; verified live on testnet. Regression tests assert the
  extension value begins with `0x08` and never `0x7b`, and round-trips through the
  generated codec.

## [0.6.0]

### Added

- **Unified eth-native wallet** - `deriveUnifiedAccount` / `unifiedAccountFromSeed`
  (plus `addressesFrom20` / `qoreAddresses`) across all five languages: one
  `eth_secp256k1` key is one 20-byte identity rendered three ways - `qor1…`
  (bech32), `0x…` (EIP-55), and SVM base58 (the 20 bytes right-padded with 12 zero
  bytes to 32). A deposit to any of the three lands in one balance, and the key
  spends on every lane. The legacy coin-type-118 `deriveNativeAccount` remains
  supported (additive).
- **eth_secp256k1 Native-lane signing** - `signClassicalEth` / `signHybridEth`:
  the classical signature is secp256k1 over `keccak256(SignDoc)` and the signer
  public key is `/cosmos.evm.crypto.v1.ethsecp256k1.PubKey`; the hybrid path adds
  the ML-DSA-87 post-quantum signature. Account parsing accepts eth_secp256k1
  public keys. (Chain v3.1.83.)
- **Phantom P1a** - `unifiedAccountFromPhantomSignature` / `connectPhantomUnified`
  (TypeScript): derive a canonical, non-custodial unified account from a
  deterministic Phantom signature (`shake256(signature, 32)`), so a Phantom user
  gets all three QoreChain addresses and can spend on every lane.
  > **Removed in 0.8.0 - do not use.** Deriving a spend key from a wallet
  > signature is unsafe; see the 0.8.0 entry. Accounts created this way must be
  > treated as exposed.
- **New chain surface (v3.1.83)** - abstractaccount `MsgRegisterAuthenticator` /
  `MsgRevokeAuthenticator` composers; typed query clients for `amm`, `license`,
  and `abstractaccount`; and the `multilayer` `Anchor` / `Anchors` state-anchor
  queries.

### Changed

- **Documentation terminology** - the native lane (formerly described as the
  "Cosmos-SDK" lane) is now referred to as **QoreChain Native** (or "Native")
  throughout the docs, guides, and package manuals. Dependency names, on-chain
  type URLs, and the CosmWasm VM name are unchanged.

## 0.5.2 - 2026-07-02

### Fixed
- `@qorechain/sdk` no longer crashes on bare import: `@qorechain/evm` (statically
  re-exported for the AI pre-flight helpers) moved from optional peer to a regular
  dependency - it imports cleanly without viem. `viem` stays an optional peer.

## [0.5.1]

### Fixed

- **Deterministic ML-DSA-87 signing (consensus-critical)** - the chain's PQC
  verifier accepts ONLY deterministic (FIPS-204 §3.4, `rnd` = 32 zero bytes)
  ML-DSA-87 signatures; hedged/randomized signing is rejected with codespace
  `pqc`. All language bindings now sign deterministically by default
  (TypeScript via `@qorechain/pqc`; Python via `dilithium-py`
  `deterministic=True`; Rust via `fips204` `try_sign_with_seed`; Java via
  BouncyCastle's deterministic path; Go already used circl's deterministic
  mode), with explicit hedged opt-ins for off-chain use, and regression tests
  pinned to the shared `qorechain-pqc` deterministic signature vectors.
- **PQC key registration** - the PQC key helpers now broadcast
  `/qorechain.pqc.v1.MsgRegisterPQCKeyV2` (explicit `algorithm_id`; the chain's
  classical-exempt bootstrap path) instead of the legacy `MsgRegisterPQCKey`,
  with `key_type` defaulting to `"hybrid"` in every language.

### Changed

- **Fee-floor defaults** - default/fallback gas prices raised from `0.025uqor`
  to `0.15uqor` per unit of gas, above the genesis min-gas-price (BaseFee) of
  `0.1uqor`/gas enforced on both networks. User-supplied gas prices are
  untouched.
- **Docs & examples** - READMEs, guides, and example configs now show the live
  public endpoints (`rpc`/`api`/`evm`/`svm.qore.host`,
  `*-testnet.qore.host`, `wss://rpc.qore.host/websocket`) and the public
  explorer at `explore.qore.network`.

## [0.5.0]

### Added

- **AI pre-flight risk scoring** - `simulateWithRiskScore`, `aiRiskScore`, and
  `aiAnomalyCheck` call the on-chain AI EVM precompiles (`aiRiskScore(bytes)` at
  `0x…0B01`, `aiAnomalyCheck(address,uint256)` at `0x…0B02`) via `eth_call` to
  return gas plus a risk score/level and an anomaly score/flag, with an advisory
  `safe` verdict. Available across TypeScript, Python, Go, Rust, and Java.
- **Unified cross-VM calls + atomic triple-VM transactions** - a high-level
  cross-VM client (`call` / `buildCall` / `callAtomic` / `getMessage`) over
  `MsgCrossVMCall`, targeting any VM (`evm` | `cosmwasm` | `svm`) from one account
  and one signature; `callAtomic` packs multiple cross-VM calls into a single
  transaction. TypeScript encodes payloads per VM (EVM ABI, CosmWasm JSON, raw);
  the other languages accept raw payloads and CosmWasm JSON.
- **PQC key helpers** - `isPqcRegistered` / `getPqcStatus` /
  `ensurePqcRegistered` (idempotent, via `qor_getPQCKeyStatus` +
  `MsgRegisterPQCKey`) and `migrateToHybrid` (+ `MsgMigratePQCKey`), across all
  five languages.
- **`@qorechain/react`** (new package) - `QoreChainProvider`, hooks
  (`useQoreClient`, `useAccount`, `useBalance`, `useConnect`/`useWallet`,
  `useTx`, `usePqcStatus`), and `ConnectButton` / `QuantumSafeBadge` components.
- Docs guides for AI pre-flight, cross-VM, post-quantum hybrid signing, and React; runnable
  `ai-preflight`, `cross-vm-call`, and `react-dapp` examples.

## [0.4.0]

### Added

- Rollup withdrawals - `MsgExecuteWithdrawal` (the L2→L1 rollup exit path) is now
  exposed across all five SDKs, with the rollup batch `withdrawals_root` field.
- Typed query clients for the `multilayer`, `rdk`, and `bridge` modules.
- Bridge admin messages - `MsgUpdateEthLightClient`, `MsgUpdateChainConfig`,
  `MsgSetVerifierBootstrap`.
- High-level sidechain/paychain (`multilayer`) and rollup (`rdk`) helpers, with
  `register-sidechain` and `rollup-lifecycle` examples, a `rollup-app` CLI
  template, and docs guides for multilayer and rollups.

### Fixed

- Re-synced the vendored protobuf definitions for the `rdk`, `multilayer`, and
  `bridge` modules with the chain (the rollup withdrawal message and the module
  query services were previously missing from codegen).

## [0.3.0]

### Changed

- Unified release version aligned across all SDKs and the npm distribution.
- Internal maintainer tooling removed from the public repository.

## [0.1.0]

### Added

- Full transaction-message coverage (TypeScript): `qorechainRegistry` plus typed
  message composers for every custom module (amm, bridge, rdk, multilayer, pqc,
  svm, lightnode, license, abstractaccount, crossvm, rlconsensus) and standard
  Native modules (bank, staking, distribution, gov, ibc, authz, feegrant),
  generated from protobuf via a reproducible `pnpm codegen` pipeline; typed query
  clients for all query modules.
- Browser wallet integration: Keplr/Leap (`@qorechain/sdk`), MetaMask/EIP-1193 +
  EIP-6963 discovery (`@qorechain/evm`), and Phantom/Wallet-Standard
  (`@qorechain/svm`); Amino signing for standard messages.
- Transaction lifecycle: auto-gas via simulation, structured error decoding
  (Native ABCI / EVM reverts / SVM program errors), tx tracking with
  confirmation polling and retry, and block/tx search.
- Event subscriptions over websockets: new blocks and tx events (Native),
  `watchEvent`/`watchBlocks` (EVM), `onLogs`/`onAccountChange` (SVM).
- EVM ERC-721 / ERC-1155 helpers and EIP-1559 fee estimation; SVM
  compute-budget / priority-fee helpers; full CosmWasm lifecycle (`instantiate2`,
  `migrate`, `updateAdmin`, `clearAdmin`, code reads); address/hash/unit
  utilities; config-driven explorer and faucet helpers.
- Full native-chain parity across the Python, Go, and Rust SDKs: protobuf codegen
  for all custom modules, typed message composers + standard Native builders,
  typed query clients, generic message broadcast + hybrid PQC transactions,
  auto-gas, error decoding, tx tracking, block/tx search, utilities, and
  websocket subscriptions - matching the TypeScript native-chain surface.

- Initial public repository scaffolding for the QoreChain SDK monorepo.
- `@qorechain/sdk` TypeScript core:
  - Network presets (`NETWORKS`, `getNetwork`, `listNetworks`): live testnet
    (`qorechain-diana`) and live mainnet (`qorechain-vladi`), both with localhost
    defaults.
  - Account derivation from a single mnemonic - native (`qor1…` secp256k1), EVM
    (`0x…` EIP-55), and SVM (base58 ed25519) - plus `generateMnemonic` /
    `validateMnemonic`.
  - Post-quantum cryptography: ML-DSA-87 (Dilithium-5) key generation, signing,
    and verification, with a pluggable `PqcSigner` / `HybridSigner` and a
    hybrid-signature extension builder.
  - Read clients: Native + QoreChain `RestClient`, EVM `JsonRpcClient`, and the
    typed `qor_` namespace `QorClient`.
  - Native transactions: `TxClient` builder/broadcaster with a `bankSend`
    convenience, fee estimation (`estimateFee`), and a `directSignerFromPrivateKey`
    signer adapter.
  - `createClient` factory composing the resolved network, read clients, fee
    helper, and a lazy signing entrypoint.
  - Denomination (`toBase` / `fromBase`) and bech32/hex address utilities.
