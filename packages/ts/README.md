# @qorechain/sdk

Official TypeScript SDK for building decentralized applications on the QoreChain
network - a triple-VM Layer 1 with native, EVM, and SVM accounts and hybrid
post-quantum (ML-DSA-87) signing on the native lane.

## Features

- **Full message coverage** - typed composers for every chain message (bank,
  staking, distribution, gov, authz, feegrant, IBC, and the QoreChain custom
  modules), resolved through a message registry.
- **Browser wallets** - Keplr/Leap (Native); MetaMask/EIP-1193 and
  Phantom/Wallet-Standard via the `@qorechain/evm` and `@qorechain/svm` adapters.
- **Auto-gas** - simulation-based fee estimation, with EVM EIP-1559 and SVM
  compute-budget helpers in the adapters.
- **Subscriptions** - new-block and tx event streams over the consensus RPC.
- **Error decoding** - structured, human-readable transaction errors.
- **NFT helpers** - ERC-721 / ERC-1155 wrappers in `@qorechain/evm`.
- **CosmWasm lifecycle** - query, upload, instantiate/instantiate2, execute,
  migrate, and admin management.
- **PQC** - ML-DSA-87 (Dilithium-5) signing and hybrid-signature transactions,
  plus PQC key helpers (`ensurePqcRegistered` / `migrateToHybrid`).
- **Sidechains, paychains & rollups** - high-level `createMultilayerClient` and
  `createRollupClient` helpers (v0.4.0).
- **Unified cross-VM calls** - `createCrossVMClient` with atomic triple-VM
  transactions over `MsgCrossVMCall` (v0.5.0).
- **AI pre-flight** - on-chain risk/anomaly scoring (`simulateWithRiskScore`)
  over the EVM precompiles before you sign (v0.5.0). Not available on the
  public networks today; see below.
- **React kit** - hooks + connect kit in
  [`@qorechain/react`](https://github.com/qorechain/qorechain-sdk/blob/main/packages/react/README.md).

## Install

```sh
npm install @qorechain/sdk
```

## Quickstart

### Connect

`createClient()` targets the public testnet (chain id `qorechain-diana`) by
default. From 0.12.0 the `mainnet` and `testnet` presets use the public
endpoints (`PUBLIC_ENDPOINTS`) and `localnet` a node on your machine
(`LOCALNET_ENDPOINTS`).

```ts
import { createClient } from "@qorechain/sdk";

const client = createClient();                         // testnet, public endpoints
const main = createClient({ network: "mainnet" });     // mainnet, public endpoints
const local = createClient({ network: "localnet" });   // localhost ports

// Your own node: override any endpoint; the rest keep the preset's values.
const mine = createClient({
  network: "mainnet",
  endpoints: { rest: "https://lcd.my-node.example", rpc: "https://rpc.my-node.example" },
});
```

The public presets set no gRPC and no SVM endpoint (SVM transactions are not
open), and mainnet no EVM WebSocket. Code that needs one throws an error that
names the endpoint to pass (`requireNetworkEndpoint`), instead of falling back
to localhost. The public testnet endpoints are rate limited per IP; production
traffic should run or use its own node.

### Accounts

One mnemonic derives native (`qor1…`), EVM (`0x…`), and SVM (base58) accounts.

```ts
import {
  generateMnemonic,
  deriveNativeAccount,
  deriveEvmAccount,
  deriveSvmAccount,
} from "@qorechain/sdk";

const mnemonic = generateMnemonic();
const native = await deriveNativeAccount(mnemonic); // native.address → "qor1..."
const evm = await deriveEvmAccount(mnemonic);        // evm.address → "0x..."
const svm = await deriveSvmAccount(mnemonic);        // svm.address → base58
```

### Read on-chain state

```ts
const balances = await client.rest.getAllBalances(native.address);
const tokenomics = await client.qor.getTokenomicsOverview();
```

### Send a transfer

QoreChain requires a hybrid (classical + post-quantum) signature from every
account, so give the transaction client the account's ML-DSA-87 keypair. The
first time, register the key; after that every transaction the client sends
(`bankSend`, the rollup / multilayer / cross-VM clients, any composer) is signed
hybrid.

```ts
import {
  directSignerFromPrivateKey,
  derivePqcCanonical,
  ensurePqcRegistered,
  toBase,
} from "@qorechain/sdk";

const account = await deriveNativeAccount(mnemonic);
// The recoverable PQC key: derived from the same mnemonic, bound to the address.
const pqcKeypair = derivePqcCanonical(account.address, mnemonic);
const signer = await directSignerFromPrivateKey(account.privateKey, "qor");
// connectTx checks that the node reports client.network.chainId, now and before
// every signature, and throws ChainIdMismatchError otherwise.
const tx = await client.connectTx(signer, { pqcKeypair });

// Once per account (idempotent; refuses if a different key is registered).
await ensurePqcRegistered(tx, { pqcKeypair, rest: client.network.endpoints.rest });

const result = await tx.bankSend(
  "qor1recipientaddress...",
  [{ denom: "uqor", amount: toBase("1.5") }],
); // fee "auto": simulates the hybrid transaction itself
console.log(result.transactionHash);
```

Without `pqcKeypair` the client signs classically, which the chain accepts only
for the key registration itself.

### Post-quantum hybrid signing

QoreChain supports post-quantum cryptography via ML-DSA-87 (Dilithium-5) and a
hybrid posture. The key/sign/verify primitives are available today through
`generatePqcKeypair`, `pqcSign`, `pqcVerify`, and the pluggable `PqcSigner` /
`HybridSigner`, and hybrid transactions end-to-end through `buildHybridTx` /
`signAndBroadcastHybrid`.

```ts
import { generatePqcKeypair, pqcSign, pqcVerify } from "@qorechain/sdk";

const keypair = generatePqcKeypair();
const message = new TextEncoder().encode("hello");
const signature = pqcSign(keypair.secretKey, message);
const ok = pqcVerify(keypair.publicKey, message, signature);
```

> **A random key cannot be derived again.** `generatePqcKeypair()` with no seed
> makes a new random key each time; nothing can rebuild it later. For an
> account's key use `derivePqcCanonical(address, mnemonic)` (the same key every
> time from the account's phrase) or a recovery code (`unifiedAccountFromSeed`
> with `recoveryCode`). If you register a random key, back up its secret key, or
> the account can no longer sign.

#### The two official ML-DSA-87 derivation rules

An account's ML-DSA-87 key comes from its recovery phrase by one of two rules.
`address` is the account's `qor1` address in lower case (a `0x` address is read
as its `qor1` form), `phrase` the canonical BIP-39 spelling, `n` the generation
in decimal.

- **Rule 1, phrase rule**, for wallets that hold the phrase words.
  Generation 0 is `SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)`
  (`derivePqcCanonical`); generation `n` = 1..32 is
  `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`.
- **Rule 2, path rule**, for wallets that get BIP-32 nodes but never the phrase.
  The node is `m/44'/118'/0'/20561'/i'` (all hardened, `i` = account index) and
  the seed is `SHAKE-256("qorechain:pqc:path:v1|" + address + "|" + n + "|" || nodePrivateKey, 32)`,
  generation `n` = 0..32.

Rule 2 is defined only for the address of the classical key `m/44'/118'/0'/0/i`,
in Cosmos form or eth-style form.

Two older kinds of key are still recognised, never created: the legacy key
`SHAKE-256(phrase as stored, 32)`, and the raw-spelling keys, rule 1 generations
0..32 over the phrase exactly as it was stored (before canonical form). Both need
a valid BIP-39 phrase.

Classical keys of eth-native accounts: the SDK and QoreX create them at
`m/44'/60'/0'/0/i`. A path-based signer, such as a hardware wallet, that derives
eth-native accounts at `m/44'/118'/0'/0/i` with an eth-style address gives a
different account for the same phrase, and that account is not portable to QoreX
or the SDK.
Cosmos-kind accounts (`m/44'/118'/0'/0/i`, `qor1` address from
RIPEMD160(SHA256(pubkey))) are the same everywhere. The path rule's node does not
depend on this.

```ts
import {
  derivePqcPhraseRule,
  derivePqcPathRule,
  derivePqcPathRuleFromNodeKey,
  resolvePqcKey,
  PqcKeyNotFoundError,
} from "@qorechain/sdk";

const r1 = derivePqcPhraseRule(address, mnemonic, 1); // rule 1, generation 1
const r2 = derivePqcPathRule(address, mnemonic, { accountIndex: 0, generation: 0 });
const fromNode = derivePqcPathRuleFromNodeKey(address, nodePrivateKey, 0); // node from the host wallet

// Before signing: find which rule and generation produced the registered key.
const cache = new Map(); // optional: remembers the matched rule and generation per address
try {
  const { rule, generation, keypair } = await resolvePqcKey(address, mnemonic, {
    rest: "https://api.qore.host",
    accountIndex: 0,
    cache,
  });
} catch (e) {
  if (e instanceof PqcKeyNotFoundError) {
    // e.reason: "no-match" (a key is registered, none of ours is it) or "not-registered"
    // e.kind: "pqc_key_not_found", or "pqc_account_index_mismatch" (PqcAccountIndexMismatchError)
  }
}
```

`resolvePqcKey` reads `GET /qorechain/pqc/v1/account/{address}` and tries, in
order, rule 1 generation 0, rule 1 generations 1..32, rule 2 generations 0..32,
then the legacy key and the raw-spelling keys, generations 0..32 (100 candidates
at most), and returns the first that equals the registered key. Rule 2 is tried
only when the address is the `m/44'/118'/0'/0/i` address (Cosmos or eth-style
form) at the account index given; the raw-spelling keys only when the phrase as
given is not already in canonical form. When none matches it throws
`PqcKeyNotFoundError`: do not sign.

**Account index.** `resolvePqcKey` and `resolvePqcKeyOffline` use the
`accountIndex` you pass (default 0) and do not search other indexes: pass the
index the address was derived at. When nothing matches and the address is not
derived from the phrase at that index (neither the `m/44'/118'/0'/0/i` address
in Cosmos or eth-style form nor the eth-native `m/44'/60'/0'/0/i` address), they
throw `PqcAccountIndexMismatchError` (kind `pqc_account_index_mismatch`, a
subclass of `PqcKeyNotFoundError`). A wallet that does not know the index may try
a range of indexes itself (for example 0..99); the SDK does not. A cached match is tried
first; when the registered key differs from the cached one, the cache entry is
deleted before the full search and the new match is stored. The entry is also
deleted when nothing matches or the account has no key (a custom cache needs
`get`, `set` and `delete`; a `Map` has them). `resolvePqcKeyOffline`
does the same with a registered public key you already have. The shared
known-answer vectors are in `test-vectors/pqc-derivation-rules.json` at the
repository root.

To rotate, `nextPqcKeyRotation({ rule, generation })` gives the next rule and
generation (rotation stays within the rule of the current key; a legacy key moves
to rule 1 generation 0, a raw-spelling key at generation `n` to rule 1 generation
`n`) and `derivePqcNextRotation`
derives its keypair. Generation 32 is the last one: past it both throw
`PqcGenerationExhaustedError` (kind `pqc_generation_exhausted`). There is no
wrap-around; move the funds to a new account with a new recovery phrase.


#### Hybrid sign-bytes: v1 / v2 per network (v0.8.0)

The ML-DSA-87 half of a hybrid transaction signs the body *without* the PQC
extension (`B0`) and the AuthInfo bytes (`A`), in one of two forms:

```
v1: BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A
v2: "qorechain-pqc-hybrid-v2" ‖ BE64(len chainId) ‖ chainId ‖ BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A
```

A network verifies exactly **one** form at any height. `qorechain-diana`
(testnet) switched to v2 at its `v3.1.98` upgrade; `qorechain-vladi` (mainnet)
at its own, named `v3.2.0` (height 2,981,742); chains born later are v2 from genesis. So pass
the network's REST endpoint and let the SDK ask (`signBytesVersion: "auto"`, the
default):

```ts
import { signAndBroadcastHybrid, isHybridSignBytesRejection } from "@qorechain/sdk";

const res = await signAndBroadcastHybrid({
  registry, signer, pqcKeypair, messages, fee,
  chainId: "qorechain-diana",
  rest: "https://api-testnet.qore.host", // picks v1 or v2 for this network
  accountNumber, sequence,
  transport, // e.g. a connected StargateClient
});
```

- `"auto"` first reads `GET {rest}/qorechain/pqc/v1/protocol_features` (chain
  v3.2.4 and later): v2 when the listed feature `pqc-sign-bytes-v2`
  (`PQC_SIGN_BYTES_V2_FEATURE`) is enabled, v1 when the node lists its features
  and that one is disabled or absent. This also covers a fresh network that
  reuses one of those chain ids: it enables every feature at genesis and never
  applies an upgrade plan.
- Only when that query cannot answer (an older node, a transport error, an
  unexpected or empty payload) does `"auto"` read
  `GET {rest}/cosmos/upgrade/v1beta1/applied_plan/<name>` for each
  name in `SIGN_BYTES_V2_UPGRADES` (`"v3.2.0"`, then `"v3.1.98"`), stopping at the
  first applied height above 0. Either answer is cached for about a minute. Both
  names matter: the testnet switched under `v3.1.98` and keeps that record,
  mainnet switches under `v3.2.0`. A client that asks for only one answers v1 on
  the other network, and the chain then refuses every hybrid tx with `pqc` code 21.
- On `qorechain-vladi` / `qorechain-diana`, `"auto"` without `rest` - or with a
  node that cannot be asked - **throws** rather than guess. Force a form with
  `signBytesVersion: "v1"` or `"v2"`.
- `signAndBroadcastHybrid` and `EthNativeSigner.signAndBroadcast` re-resolve and
  retry once on a `pqc` code 21 refusal. If you broadcast yourself, catch the
  refusal with `isHybridSignBytesRejection(err)` and rebuild with
  `buildHybridTx({ ..., forceRefreshSignBytesVersion: true })`.
- `built.signBytesVersion` reports the form a built transaction used.
- The same rule covers the PQC key-migration payload (`migrationSignBytes`) and
  the bridge attestation payload (`bridgeAttestationSignBytes`).
- `rest` is optional in the TypeScript types, so a caller that forgets it compiles cleanly and only fails at runtime on `qorechain-vladi` / `qorechain-diana`. Cover your wiring with a runtime test, not just a type check.
- In unit tests, pass `signBytesVersion: "v1"` or `"v2"` explicitly (or inject `fetch`): `"auto"` asks the network, so a test that omits it silently depends on a live node.

#### Several signers in one transaction

From chain v3.3.0 a transaction carries at most one post-quantum hybrid
signature. Signers that each sign with their own post-quantum key cannot share a
transaction: `buildMultiSignerHybridTx`, `multiSignerHybridSignBytes` and
`attachMultiSignerHybridSignatures` throw `PqcSingleHybridExtensionError`
(`kind: "pqc_single_hybrid_extension"`) before anything is signed. Send one
transaction per post-quantum signer, or use a post-quantum multisig account for
joint control. The chain's own refusal decodes to the same kind.

```ts
import { buildMultiSignerHybridTx, PqcSingleHybridExtensionError } from "@qorechain/sdk";

try {
  await buildMultiSignerHybridTx({ registry, messages, fee, chainId, rest, signers });
} catch (e) {
  if (e instanceof PqcSingleHybridExtensionError) {
    // e.distinctKeys > 1: split into one transaction per post-quantum signer
  }
}
```

Signers that share one key still sign together (one hybrid signature, over the
body without it and the full auth info). A signer without a post-quantum key is
refused unless `allowKeylessSigners: true` (only for a network in optional
mode). With `rest`, every signer's key is first compared with its registered key
(`checkRegisteredKeys: false` skips it; `checkMultiSignerRegisteredKeys` serves
the two-step flow).

### EVM authorisation window (v0.8.2, chain v3.2.0)

From chain v3.2.0 an EVM transaction is admitted only from an account that has a
registered PQC key **and** an open authorisation window. The window is opened by
a Cosmos-lane message, so the classical secp256k1 key can never authorise
spending on its own. The testnet enforces it since its v3.2.0 upgrade; mainnet
from its own.

```ts
import {
  openEvmWindowMsg,
  fetchEvmWindow,
  classifyEvmWindowRejection,
} from "@qorechain/sdk";

// 1. The refusal tells you which state you are in.
try {
  await walletClient.sendTransaction({ to, value });
} catch (err) {
  switch (classifyEvmWindowRejection(err)) {
    case "no-pqc-key": /* register a PQC key first */ break;
    case "no-window":  /* ask the user to authorise, below */ break;
    case "exhausted":  /* the window ran out - open a new one */ break;
    case "invalid":    /* the bounds were refused */ break;
    default: throw err; // not a window problem
  }
}

// 2. Open one on the Cosmos lane (hybrid-signed, like any other message).
await signer.signAndBroadcast(transport, {
  chainId, accountNumber, sequence, fee,
  messages: [openEvmWindowMsg({
    sender: account.cosmos,
    blocks: 300,         // 1…17280
    maxTxs: 5,           // 1…1000
    maxValue: "2000000", // uqor: value PLUS the maximum fee
    nativeOnly: true,    // or allowedTargets: ["0x..."], or unscoped: true
  })],
});

// 3. THEN read the nonce, because opening advanced it, and send.
const nonce = await publicClient.getTransactionCount({ address: account.evm });
await walletClient.sendTransaction({ to, value, nonce });

// Whatever remains of the window, at any time:
const w = await fetchEvmWindow({ rest, address: account.cosmos });
// w.live, w.remainingTxs, w.remainingValue, w.remainingBlocks - all bigint
```

- **Opening advances the EVM nonce.** The identity is unified, so the Cosmos
  sequence is the EVM nonce. Signing the EVM transaction first gives "nonce too
  low". Order: open, read the nonce, sign.
- **`maxValue` covers value plus the maximum fee** (gas limit × gas fee cap): a
  1,000 uqor transfer with 21,000 gas at 112.5 gwei consumes 3,363 uqor. Wei to
  uqor rounds up.
- **`blocks` is a block count.** 17,280 is roughly 5 hours on the testnet
  (~1.03 s blocks) and 15 on mainnet (~3.1 s) - not the "24 hours" the chain
  constant's comment suggests. Show blocks, or compute from recent block time.
- **A window must carry a scope.** `nativeOnly: true` admits plain QOR
  transfers only; `allowedTargets` (up to 16 `0x` addresses) admits only those
  recipients and no contract creation. A window with neither lets the classical
  key call any contract with any calldata, and deploy contracts, until it runs
  out, so `openEvmWindowMsg` and `msg.pqc.openEvmWindow` build one only with
  `unscoped: true` (not sent), and refuse `unscoped: true` together with a
  scope. `requireEvmWindowScope` checks the rule on its own.
- There is no "open automatically before sending" helper, on purpose: a window
  opened on every send is a click nobody reads. Show the limits and let the user
  authorise, then reuse the live window until it is exhausted.

### Staking tiers (v0.10.0, chain v3.2.4)

Lock part of an existing delegation for 3, 6 or 12 months for a bonus on top
of the staking reward. Running a light node or a validator adds to it, up to a
total cap; leaving early burns a penalty and forfeits the bonus. The terms are
governance parameters: read them rather than hard-coding them.

```ts
import { msg, fetchStakingTierParams, fetchStakingLocks, qorechainTypes } from "@qorechain/sdk";

const params = await fetchStakingTierParams({ rest });
// params.lockTiers → [{ months: 3, bonusBps: 150 }, { months: 6, bonusBps: 300 }, …]

const res = await tx.signAndBroadcast(
  [msg.stakingtier.lockDelegation({ delegator, validator, amount: "10000000", months: 3 })],
  "auto",
);
const { lockId, endTime } = qorechainTypes.stakingtier.MsgLockDelegationResponse.decode(res.msgResponses![0].value);

const { locks, claimable } = await fetchStakingLocks({ rest, holder: delegator });
await tx.signAndBroadcast([msg.stakingtier.claimBonus({ holder: delegator })], "auto");
await tx.signAndBroadcast([msg.stakingtier.unlockEarly({ delegator, lockId })], "auto");
```

`lockDelegation` refuses, before signing, a term other than 3, 6 or 12 and an
amount that is not a positive integer in base units. A locked delegation cannot
be undelegated or redelegated until the lock ends (`stakingtier` code 13).

### Network reads added in chain v3.2.4

```ts
import { fetchAuthNonce, fetchProtocolFeatures, isProtocolFeatureEnabled, fetchPqcStatus } from "@qorechain/sdk";

// The nonce a linked authenticator key must sign next (MsgExecuteEVM / MsgExecuteCosmos).
const { nonce, linked } = await fetchAuthNonce({ rest, address, pubkey });

// Which consensus rules the network enforces today, by name.
const on = await isProtocolFeatureEnabled({ rest, name: "pqc-sign-bytes-v2" });

// Whether the account's PQC key was proven by a proof of possession.
const { possessionProven } = await fetchPqcStatus({ rest, address });
```

### Chain v3.2.5 (0.12.0)

**Exact gas for hybrid transactions.** On a network that has applied `v3.2.5`
(mainnet and testnet today) the `"auto"` fee of a hybrid transaction is
`ceil(simulated × 1.02) + 2000` (`exactHybridGas`): the simulation already
charges the post-quantum verification. Below `v3.2.5` the older rule stays,
`(simulated + HYBRID_VERIFY_GAS) × DEFAULT_GAS_MULTIPLIER`. A `gasMultiplier`
you pass replaces either rule.

```ts
const { simulated, gasWanted, exact } = await tx.estimateGasDetails([message]);
```

**KEM key registry.** Publish, read and withdraw an account's ML-KEM-1024
encapsulation key (algorithm 2, 1568 bytes, one per account). Both messages
need the hybrid signature; the SDK does not encrypt.

```ts
import { msg, fetchKemKey } from "@qorechain/sdk";

await tx.signAndBroadcast([msg.pqc.registerKemKey({ sender: address, publicKey })], "auto");
const { found, key } = await fetchKemKey({ rest, address }); // bech32 or 0x
await tx.signAndBroadcast([msg.pqc.removeKemKey({ sender: address })], "auto");
```

**Abstract accounts.** `fetchSpendingRules` and `fetchAuthenticators` read back
what an account stored. Spending rules are checked when saved
(`abstractaccount` code 8): `validateEvmDenom` refuses an `erc20/`, `erc721/`
or `erc1155/` denom whose contract address does not parse.
`msg.abstractaccount.updateConfig` (governance) switches the module.

**Governance parameters.** `msg.crossvm.updateParams` (including the CosmWasm
contracts the EVM bridge precompile may call), `msg.rdk.updateParams` and
`msg.svm.updateParams`, each checked against the chain's bounds before signing.
Each replaces the parameters wholesale, so from chain v3.2.8 every field must
be given explicitly (the error names the missing ones). Build a proposal from
the current values: `crossvmUpdateParamsFromCurrent({ rest, authority, changes })`,
`rdkUpdateParamsFromCurrent(...)`, and `svmUpdateParamsFromCurrent({ rest,
authority, changes })` (reads `/qorechain/svm/v1/params` from chain v3.2.8, or
takes `current`; it refuses `enabled: true` without a `maxCustodyHardUqor`).

**Chain v3.2.8.**

- Linking a key: `MsgRegisterAuthenticator` needs a `possessionProof`, the
  linked key's signature over `authenticatorLinkMessage(chainId, account,
  scheme, pubkey)` (`signAuthenticatorLinkPhantom`, `signAuthenticatorLinkMetaMask`,
  `signAuthenticatorLinkEd25519`, `signAuthenticatorLinkSecp256k1`,
  `signAuthenticatorLinkEip191`, `verifyAuthenticatorLinkProof`). A key with a
  value permission needs a bounding spending rule on the account;
  `linkAuthenticatorMsgs` builds `[MsgUpdateSpendingRules,
  MsgRegisterAuthenticator]` for one owner-signed tx (the update replaces the
  account's rules wholesale).
- Execution results: a failed, authorised `MsgExecuteEVM` / `MsgExecuteCosmos`
  returns `success = false` in a code-0 tx and consumes the nonce.
  `decodeAuthenticatorExecutions(result)` / `assertAuthenticatorExecutionsSucceeded(result)`.
- Cross-VM: `asyncGasLimit` / `asyncMaxFactor` on async CosmWasm calls; the
  pending list is paginated (`getPendingCrossVmMessages` follows every page).
- EVM window: `openEvmWindowMsg` takes `validators`, `stakingValidators`,
  `ibcReceivers`.
- Gas: native txs capped at 50,000,000 gas, EVM at the chain cap
  (`fetchEvmLimits`, 16,777,216 when not asked); CosmWasm / cross-VM txs get at least 1.3x the
  simulation and never the fixed fallback gas. Opt-in
  `fetchMinGasPriceUqor` / `recommendedGasPriceUqor` follow the chain minimum
  gas price; the default `0.15uqor` does not change.

**Feature detection.** Nodes do not report their binary version
(`application_version` is empty on purpose). Ask by plan name, every name
that brings the feature: `isUpgradeApplied({ rest, upgrade: CHAIN_UPGRADE_V3_2_5 })`.
Mainnet has applied `v3.2.5`, testnet `v3.2.5` and `v3.2.6`; sign-bytes v2 is
`v3.2.0` on mainnet and `v3.1.98` on testnet. For a human-readable version,
read `.version` from `https://download.qore.host/<net>/latest.json`.

### Chain v3.3.0 (0.16.2)

Mainnet applies plan `CHAIN_UPGRADE_V3_3_0` ("v3.3.0"); check it with
`isUpgradeApplied({ rest, upgrade: CHAIN_UPGRADE_V3_3_0 })`.

**Riding through the upgrade pause.** While the network switches there are no
blocks for a short while and nodes answer with errors. `TxClient` in `commit`
mode (with a cosmjs client) sends a transaction once and then looks it up by its
hash; connection errors, timeouts and 5xx answers mean "unknown, keep looking"
until the deadline, which throws `TxInclusionTimeoutError` carrying `txHash`.
Look it up later; do not send it again.

```ts
import { broadcastTxBytesAndWait, TxInclusionTimeoutError, txHashOf } from "@qorechain/sdk";

try {
  const included = await broadcastTxBytesAndWait(rest, txRawBytes, { timeoutMs: 120_000 });
} catch (e) {
  if (e instanceof TxInclusionTimeoutError) console.log("look up later:", e.txHash);
}
// txHashOf(txRawBytes) is the hash before anything is sent.
```

`waitForTx` and `broadcastAndWait({ txHash })` follow the same rule.

**Refusals are typed.** A CheckTx refusal and a refused simulation now throw
`QoreTxError` with `kind`, `codespace` and `code` (`toQoreTxError(err)` converts
one yourself). A key whose possession is already proven decodes to
`pqc_possession_already_proven`: nothing to send.

**Search by height range.** Nodes refuse a `tx_search` matching more than
100,000 transactions (`SearchTooManyMatchesError`). Pass a range, or walk a long
history in windows:

```ts
import { searchTxsByHeightRange, iterateTxsByHeightWindows } from "@qorechain/sdk";

const page = await searchTxsByHeightRange(rest, { "message.sender": addr }, { fromHeight: 4_800_000, toHeight: 4_801_000 });
for await (const tx of iterateTxsByHeightWindows(rest, { "message.sender": addr }, { fromHeight: 1, toHeight: latest })) {
  console.log(tx.txhash, tx.height);
}
```

**EVM gas cap.** One EVM transaction may use at most 16,777,216 gas.
`estimateEvmGas(jsonRpc, tx)` throws `EvmGasCapExceededError`
(`kind: "evm_gas_cap_exceeded"`) when the node answers "gas required exceeds
allowance".

**Linked keys sign readable text or EIP-712.** `authorizationTypedData` gives the
`eth_signTypedData_v4` payload of the readable authorization and
`authorizationTypedDataHash` its hash; the MetaMask builders sign it with
`typedData: true`.

**Registration proof.** `buildRegisterPqcKeyMsg(sender, { pqcKeypair, chainId })`
signs the proof of possession itself; a proof passed without `chainId` throws.
`directSignerFromPrivateKey(key)` now defaults to the `qor` prefix.

Cross-VM calls from the EVM that need a callback use
`executeCrossVMCallWithCallback` (see `@qorechain/evm`).

### CosmWasm contracts

Interact with CosmWasm contracts via thin wrappers over
`@cosmjs/cosmwasm-stargate`. `client.cosmwasm()` opens a read-only client at the
`rpc` endpoint; for writes, connect a `SigningCosmWasmClient` with an offline
signer.

```ts
import {
  connectCosmWasmSigner,
  queryContractSmart,
  getContractInfo,
  instantiate,
  execute,
} from "@qorechain/sdk";

// Reads
const cw = await client.cosmwasm();
const info = await getContractInfo(cw, "qor1contract...");
const state = await queryContractSmart(cw, "qor1contract...", { get_count: {} });

// Writes
const signing = await connectCosmWasmSigner("https://rpc-testnet.qore.host", signer);
const inst = await instantiate(signing, sender, codeId, { count: 0 }, "my-contract", {
  fee: "auto",
});
await execute(signing, sender, inst.contractAddress, { increment: {} }, "auto");
```

### Sidechains, paychains & rollups (v0.4.0)

QoreChain's multilayer module lets a dApp register and operate its own
sidechains/paychains, and the rollup development kit (`rdk`) provides an
optimistic rollup lifecycle. Two high-level, strongly-typed helpers wrap the
typed message composers and query clients so you never hand-build protobuf `Any`
payloads. Both bind to a connected `TxClient`; pass a typed query client (from
`connectQueryClients`) for the reads.

```ts
import {
  createClient,
  createMultilayerClient,
  createRollupClient,
  connectQueryClients,
} from "@qorechain/sdk";

const client = createClient({ endpoints });
const tx = await client.connectTx(signer);
const query = await connectQueryClients("https://grpc.example");

// --- Multilayer: register → anchor → route ---
const ml = createMultilayerClient(tx, { query });
await ml.registerSidechain({ layerId: "game-l2", description: "game sidechain" });
await ml.registerPaychain({ layerId: "pay-l2", description: "payments paychain" });
await ml.anchorState({ layerId: "game-l2", layerHeight: 100n, stateRoot, validatorSetHash });
await ml.routeTransaction({ transactionPayload, preferredLayer: "game-l2" });
// Reads
const layer = await ml.getLayer("game-l2");
const layers = await ml.listLayers();
const stats = await ml.getRoutingStats();

// --- Rollups: create → submitBatch → executeWithdrawal ---
const rollup = createRollupClient(tx, { query, qor: client.qor });
await rollup.createRollup({ rollupId: "r1", profile: "default", vmType: "evm" });
await rollup.submitBatch({ rollupId: "r1", batchIndex: 0n, stateRoot, txCount: 12n });
await rollup.executeWithdrawal({ rollupId: "r1", batchIndex: 0n, withdrawalIndex: 0n, recipient, denom: "uqor", amount: 100n, proof });
// Reads (typed gRPC + qor_ conveniences)
const r = await rollup.getRollup("r1");
const batch = await rollup.getLatestBatch("r1");
const rollupStatus = await rollup.getRollupStatus("r1");
```

Every write also has a `*Msg(...)` variant (`registerSidechainMsg`,
`submitBatchMsg`, …) that returns an `EncodeObject` for batching with other
messages. The challenge game (`challengeBatch` / `resolveChallenge`) and lifecycle
controls are exposed on the rollup client too.

You can also reach the typed query clients directly - `connectQueryClients`
returns `multilayer`, `rdk`, `bridge`, and `crossvm` clients (among others):

```ts
const layers = await query.multilayer.layers({});
const rollups = await query.rdk.rollups({});
const bridgeChains = await query.bridge.chainConfigs({});
```

New in chain v3.1.83: `amm`, `license`, and `abstractaccount` typed query clients;
the `multilayer` `anchor` / `anchors` state-anchor queries; and abstractaccount
`registerAuthenticator` / `revokeAuthenticator` message composers.

See the [multilayer](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/multilayer.md) and
[rollups](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/rollups.md) guides.

### AI pre-flight risk scoring (v0.5.0)

> **Not available on the public networks today.** The AI precompiles are not
> active on `qorechain-vladi` or `qorechain-diana`: the chain's
> `/cosmos/evm/vm/v1/params` does not list `0x0B01` / `0x0B02` among the active
> static precompiles on either network, and a call to them returns empty data (the helpers then throw). Check that list before you
> rely on them.

QoreChain exposes an on-chain AI risk/anomaly model to any dApp through plain
`eth_call`s, so you can get an advisory verdict on a transaction **before** it is
signed or broadcast. The helpers live in `@qorechain/evm` (which owns viem) and
are re-exported from `@qorechain/sdk` for discovery - install `@qorechain/evm`
and `viem` (an optional peer) to use them.

`simulateWithRiskScore` bundles a gas estimate, a risk score from the
`aiRiskScore` precompile (`0x…0B01`), and an anomaly check from the
`aiAnomalyCheck` precompile (`0x…0B02`) into one `PreflightResult`:

```ts
import { simulateWithRiskScore, aiRiskScore, aiAnomalyCheck } from "@qorechain/sdk";
import { createPublicClient, http } from "viem";

const evm = createPublicClient({ transport: http("https://evm.example") });

const verdict = await simulateWithRiskScore(evm, {
  from: "0xSender",
  to: "0xContract",
  data: "0x…", // calldata
  value: 0n,
});
if (!verdict.safe) throw new Error("AI pre-flight flagged this transaction");

// Or call the precompiles individually:
const risk = await aiRiskScore(evm, "0xCalldata");      // { score, level }
const anomaly = await aiAnomalyCheck(evm, "0xSender", 1_000_000n); // { anomalyScore, flagged }
```

See the [AI pre-flight](https://docs.qorechain.io/sdk/guides/ai-preflight) guide.

### Unified cross-VM calls (v0.5.0)

QoreChain routes calls across its EVM, CosmWasm, and SVM execution environments
over a single `MsgCrossVMCall`. `createCrossVMClient` builds, signs, and
broadcasts these for you - including `callAtomic`, which packs several calls into
**one** transaction so a triple-VM workflow settles atomically.

This SDK encodes the payload per VM: an `{ evm: { abi, functionName, args } }`
payload is ABI-encoded with viem's `encodeFunctionData`, a `{ cosmwasm: {...} }`
payload is `JSON.stringify`'d to UTF-8, and a raw `{ payload }` is sent as-is.

```ts
import { createCrossVMClient, connectQueryClients } from "@qorechain/sdk";

const query = await connectQueryClients("https://grpc.example");
const xvm = createCrossVMClient(tx, { query });

// Single call into a CosmWasm contract (payload JSON-encoded).
const res = await xvm.call({
  targetVm: "cosmwasm",
  targetContract: "qor1contract…",
  payload: { cosmwasm: { increment: {} } },
});

// Atomic triple-VM batch in ONE tx.
const atomic = await xvm.callAtomic([
  { targetVm: "evm", targetContract: "0xC…", payload: { evm: { abi, functionName: "swap", args: [a, b] } } },
  { targetVm: "svm", targetContract: "Prog…", payload: { payload: rawBytes } },
  { targetVm: "cosmwasm", targetContract: "qor1…", payload: { cosmwasm: { stake: {} } } },
]);

// build-only (returns an EncodeObject) and read message status:
const msg = xvm.buildCall({ targetVm: "evm", targetContract: "0xC…", payload: { payload: rawBytes } });
const status = await xvm.getMessage("42");
```

`targetVm` is one of `"evm" | "cosmwasm" | "svm"` (see `VM_TYPES`). See the
[cross-VM](https://docs.qorechain.io/sdk/guides/cross-vm) guide.

### PQC key helpers (v0.5.0)

On the native lane QoreChain requires hybrid post-quantum signatures
(ML-DSA-87 + secp256k1) by default. These helpers register the signer's PQC key in one idempotent call: check
whether the signer's Dilithium key is registered, register it if not, and route
subsequent transactions through the hybrid signing path.

```ts
import {
  isPqcRegistered,
  getPqcStatus,
  ensurePqcRegistered,
  migrateToHybrid,
  migratePqcKey,
} from "@qorechain/sdk";

// Read-only status (over the qor_ namespace or the pqcKeyStatus precompile).
const registered = await isPqcRegistered(client.qor, native.address);
const status = await getPqcStatus(client.qor, native.address);

// Idempotent: registers the signer's PQC key only if it isn't already. It
// checks over REST first and never registers blind (a second registration is
// refused after the fee is charged).
await ensurePqcRegistered(tx, { pqcKeypair, rest: "https://api.qore.host" });

// Migrate an existing classical account to hybrid signing, then sign hybrid.
const path = await migrateToHybrid(tx, { pqcKeypair, rest: "https://api.qore.host" });

// Rotate an account's on-chain PQC key (MsgMigratePQCKey).
await migratePqcKey({ tx, /* new key material … */ });
```

See the [post-quantum hybrid signing](https://docs.qorechain.io/sdk/guides/quantum-safe) guide.

#### Prove possession of a key registered earlier

Keys registered before proofs of possession were required show
`possession_proven: false` on `GET /qorechain/pqc/v1/account/{address}`.
`ensurePqcPossessionProven` proves such a key without registering it again: it
reads the account, does nothing when the key is already proven, refuses when the
registered key is not your keypair (`PqcKeyMismatchError`) or when the account has
no key (use `ensurePqcRegistered`), and otherwise signs and sends
`MsgProvePQCKeyPossession` as a hybrid transaction from the account.

```ts
import { ensurePqcPossessionProven, buildProvePqcKeyPossessionMsg } from "@qorechain/sdk";

// tx: a TxClient connected with the registered pqcKeypair (hybrid signing).
const res = await ensurePqcPossessionProven(tx, { rest: "https://api.qore.host" });
res.alreadyProven; // true when nothing had to be sent

// Or build the message yourself (same proof bytes as MsgRegisterPQCKeyV2):
const m = buildProvePqcKeyPossessionMsg(address, { pqcKeypair, chainId: "qorechain-vladi" });
// msg.pqc.provePqcKeyPossession({ sender, proofOfPossession }) is the raw composer.
```

### Unified eth-native wallet (v0.6.0)

One `eth_secp256k1` key = ONE 20-byte identity rendered three ways - `qor1…`
(bech32), `0x…` (EIP-55), and SVM base58 (the 20 bytes right-padded with 12 zero
bytes to 32). A deposit to any of the three lands in the **same** balance, and the
key spends on **all** lanes. `deriveUnifiedAccount` uses the Ethereum HD path
(`m/44'/60'/0'/0/{index}`); `unifiedAccountFromSeed` builds one directly from a
32-byte secret. `addressesFrom20` / `qoreAddresses` convert between the three
encodings. The legacy coin-type-118 `deriveNativeAccount` still works (additive).

Native-lane signing over the eth key: `signClassicalEth` is a classical secp256k1
signature over `keccak256(SignDoc)` with pubkey type
`/cosmos.evm.crypto.v1.ethsecp256k1.PubKey`; `signHybridEth` adds the ML-DSA-87
post-quantum signature. The account parser (`parseEthPubkeyAny`) reads
account number / sequence from an eth_secp256k1 on-chain pubkey.

```ts
import { deriveUnifiedAccount, resolveSignBytesVersion, signHybridEth } from "@qorechain/sdk";

const account = await deriveUnifiedAccount(mnemonic);
account.cosmos; // "qor1…" - QoreChain Native lane
account.evm; //    "0x…" - EIP-55 checksummed
account.svm; //    "<base58>" - 20 bytes + 12 zero pad

// Sign a QoreChain Native tx from the unified eth key (hybrid PQC path).
// signHybridEth is synchronous: resolve the sign-bytes form for the network
// first (v1 on mainnet until its v3.1.98 upgrade, v2 after).
const signBytesVersion = await resolveSignBytesVersion({
  chainId: "qorechain-vladi",
  rest: "https://api.qore.host",
});
const signed = signHybridEth({
  account, // privateKey, publicKey and the pqc keypair
  messages: [msg.cosmos.send(/* … */)],
  chainId: "qorechain-vladi",
  accountNumber,
  sequence,
  fee,
  signBytesVersion,
  encodeMessage: (m) => registry.encodeAsAny(m),
});

// Or let EthNativeSigner resolve and retry for you:
// new EthNativeSigner(account, { rest: "https://api.qore.host" }).signAndBroadcast(transport, params)
```

`unifiedAccountFromSeed` uses the 32 bytes it is given **as** the spend key, so
pass real secret entropy - a CSPRNG seed or a mnemonic-derived key - never a
wallet signature or any other value a third party can request. (The signature-
derived helpers `unifiedAccountFromPhantomSignature` / `connectPhantomUnified`
were removed in v0.8.0 for exactly that reason and now throw.) To let an
external wallet key act for an account, use the authenticator lanes below.

#### PQC key of a seed-derived account (0.13.0)

The PQC key of a seed-derived account now needs a second secret that the
32-byte seed says nothing about, so holding the classical key alone is not
enough to produce the hybrid signature. Pass exactly one of:

- `recoveryCode`: a `QRC1-…` recovery code from `generatePqcRecoveryCode()`
  (Crockford base32 with a checksum, same format as the wallet-adapter), or
- `pqcSecret`: 32 bytes of independent secret entropy (the same key as the code
  `pqcRecoveryCodeFromSecret(pqcSecret)`), or
- `legacySeedDerivation: true`: only to recover the PQC key of an account created
  before 0.13.0, so you can rotate it (MsgRotatePQCKey) to a key from a recovery
  code; never for new accounts.

Calling it with no option, or with more than one, throws.

```ts
import {
  generatePqcRecoveryCode,
  isValidRecoveryCode,
  pqcKeyFromRecoveryCode,
  unifiedAccountFromSeed,
} from "@qorechain/sdk";

const recoveryCode = generatePqcRecoveryCode(); // show once, store apart from the seed
const account = unifiedAccountFromSeed(seed32, { recoveryCode });

isValidRecoveryCode(recoveryCode); // true (typing case, spaces, O/I/L are tolerated)
pqcKeyFromRecoveryCode(recoveryCode, account.cosmos); // the same ML-DSA-87 keypair
```

The mnemonic path (`deriveUnifiedAccount`) is unchanged.

#### Account created from a phrase typed differently

`deriveUnifiedAccount` hashes the canonical form of the phrase (lower case, single
spaces, NFKD). An account created by an older SDK from a phrase typed with extra
spaces, tabs or upper case has the same address but a PQC key made from the phrase
exactly as typed. If signing fails with `PqcKeyMismatchError`, pass the registered
key and the phrase as the user typed it to `detectPqcDerivation`; when it answers
`"raw-spelling"`, broadcast the message from `rotatePqcKeyMsgFromRawSpelling`
(cosigned with the old key, `derivePqcRawSpelling`) to move to the canonical key.

```ts
import { detectPqcDerivation, rotatePqcKeyMsgFromRawSpelling } from "@qorechain/sdk";

if (detectPqcDerivation(registeredPublicKey, account, typedPhrase) === "raw-spelling") {
  const { msg, oldKeypair } = rotatePqcKeyMsgFromRawSpelling({ account, mnemonic: typedPhrase, chainId });
  // sign and broadcast msg from `account`, hybrid with oldKeypair
}
```

The canonical PQC key does not depend on a BIP-39 passphrase: the SDK takes none.

See the [unified-wallet](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/unified-wallet.md) guide.

### Cross-VM message reads

You can also read cross-VM message state without the client above:

```ts
const pending = await client.crossvm.pending(); // every page; payload_hex cut to 1,024 bytes
const message = await client.crossvm.message("42");
const params = await client.crossvm.params();

// Or track a message by id over the EVM JSON-RPC namespace:
const status = await client.qor.getCrossVmMessage("42");
```

## Authenticator lanes (v0.7.0 / chain v3.1.85)

A linked external key - a Phantom **ed25519** key, or a MetaMask **secp256k1**
key bound **by address** - can spend from the ONE canonical PQC account through
a **relayer** that submits the tx and pays the fee (its own hybrid-PQC signature
satisfies the ante). The external key **never produces an ML-DSA co-signature**;
its signature over the domain-separated, replay-bound sign-bytes **is** the
authorization. Every lane runs under least-privilege, spending-limit and
revocable terms enforced on-chain.

Three messages carry the lanes:

| Message | Type URL | Composer |
|---|---|---|
| `MsgExecuteEVM` | `/qorechain.abstractaccount.v1.MsgExecuteEVM` | `msg.abstractaccount.executeEvm` |
| `MsgExecuteCosmos` | `/qorechain.abstractaccount.v1.MsgExecuteCosmos` | `msg.abstractaccount.executeCosmos` |
| `MsgRotatePQCKey` | `/qorechain.pqc.v1.MsgRotatePQCKey` | `msg.pqc.rotatePqcKey` |

**Sign-bytes helpers** rebuild the exact digest the chain re-derives, so you can
verify byte-for-byte before signing: `evmAuthSignBytes` / `cosmosAuthSignBytes`
(32-byte SHA-256 digests) and `rotationSignBytes` (the domain-separated string
both keys sign).

**NONCE semantics:**

- `MsgExecuteEVM.nonce` = the linked key's **authenticator sequence**: a counter the
  chain keeps in its state for each `(account, linked key)`, starting at 0 and
  incremented by every successful execution. It is **not** the account's EVM
  nonce (`eth_getTransactionCount`). The chain has no query for it yet (a
  read-only one is planned), so mirror the chain: 0 for a newly linked key, +1
  after each execution the chain accepts; abstractaccount code 11 means the
  value you sent is not the chain's.
- `MsgExecuteCosmos.nonce` = the **per-authenticator sequence** for
  `(account, pubkey)`: the same kind of counter, kept per linked key.

**What the linked key signs** depends on the network: the digest, or a readable text
that ends with it (on the testnet today, for MetaMask keys). Pass `rest` to the wallet
builders and they ask the network; the MetaMask ones need it, or an explicit
`authorizationForm: "readable" | "digest"`. `authorizationText` returns the text.

**Wallet builders** sign and return a ready-to-broadcast message:
`buildPhantomExecuteEvm` / `buildPhantomExecuteCosmos` (ed25519),
`buildMetaMaskExecuteEvm` / `buildMetaMaskExecuteCosmos` (secp256k1-by-address),
and `registerEthAuthenticatorMsg` / `linkAuthenticatorMsgs` to link a key
first (with its possession proof from chain v3.2.8).

**Permission taxonomy & errors.** Query the on-chain permission schema with
`client.query.getPermissionSchema()` (REST) / `client.grpc.permissionSchema()`
(gRPC) and compare a candidate action against it before submitting. Failed lanes
surface structured codes via `decodeTxError` - codespace `abstractaccount`: `5`
SpendingLimitExceeded, `6` SessionKeyExpired, `10` PermissionDenied, `11`
AuthenticatorReplay; codespace `pqc`: `21` HybridVerifyFailed.

**Key rotation.** Migrate a legacy `shake256(mnemonic)` key to the canonical,
address-bound key with `rotatePqcKeyMsgFromMnemonic` (dual-signs over
`rotationSignBytes`); `derivePqcLegacy` re-derives the old key for the old-key
half of the signature.

```ts
import {
  buildPhantomExecuteEvm,
  rotatePqcKeyMsgFromMnemonic,
} from "@qorechain/sdk";

// Phantom ed25519 authenticator spends from the canonical account; the relayer
// broadcasts and pays. `nonce` is the linked key's authenticator sequence
// (0 for a newly linked key, +1 after each accepted execution) - NOT the EVM nonce.
const execMsg = await buildPhantomExecuteEvm({
  wallet, // { publicKey, signMessage }
  relayer: "qor1relayer…",
  chainId: "qorechain-diana",
  account: "qor1canonical…",
  to: "0xRecipient…",
  value: "1000000000000000000", // 1 QOR in aqor (wei)
  nonce: authenticatorSequence, // tracked per linked key; see "NONCE semantics"
  rest: "https://api-testnet.qore.host", // ask the network what the key must sign
});

// One-shot: migrate a legacy shake256(mnemonic) key to the address-bound key.
const { msg: rotateMsg } = rotatePqcKeyMsgFromMnemonic({
  account: "qor1canonical…",
  mnemonic,
  chainId: "qorechain-diana",
});
```

See the [Authenticators guide](https://docs.qorechain.io/sdk/guides/authenticators) for the
full lifecycle (register → spend → rotate → revoke).

## Network reference

- Mainnet chain id: `qorechain-vladi` (live).
- Testnet chain id: `qorechain-diana` (live).
- Token: `QOR` / `uqor` (10^6 base units per QOR).
- `mainnet` and `testnet` use the public endpoints; `localnet` uses localhost.
  Override any endpoint with `endpoints`.
- Mainnet runs chain v3.2.5, testnet v3.2.6 (see feature detection above).

## License

Apache-2.0
