# qorechain-sdk

Official multi-language SDK and developer kit for building decentralized applications on the QoreChain network - a triple-VM Layer 1 with hybrid post-quantum (ML-DSA-87) signing.

QoreChain is a triple-VM Layer 1 with first-class support for CosmWasm,
EVM/Solidity, and SVM smart contracts, plus IBC interoperability. SDKs are
available for **TypeScript, Python, Go, Rust, and Java**: the npm packages are at
`0.11.0`, the Python, Rust, Go and Java packages at `0.10.0`.

## Packages

| Package | Language | Install | Import |
| --- | --- | --- | --- |
| `@qorechain/sdk` | TypeScript | `npm i @qorechain/sdk` | `@qorechain/sdk` |
| `@qorechain/evm` | TS - EVM adapter (viem peer) | `npm i @qorechain/evm viem` | `@qorechain/evm` |
| `@qorechain/svm` | TS - SVM adapter | `npm i @qorechain/svm @solana/web3.js` | `@qorechain/svm` |
| `@qorechain/react` | TS - React hooks + components (React peer) | `npm i @qorechain/react react react-dom` | `@qorechain/react` |
| `qorechain-sdk` | Python | `pip install qorechain-sdk` | `import qorsdk` |
| `qorechain-sdk` | Rust | `cargo add qorechain-sdk` | `use qorechain` |
| Go module | Go | `go get github.com/qorechain/qorechain-sdk/packages/go` | `.../packages/go` |
| `io.github.qorechain:qorechain-sdk` | Java | `implementation("io.github.qorechain:qorechain-sdk:0.10.0")` | `io.github.qorechain` |
| `create-qorechain-dapp` | CLI scaffolder | `npm create qorechain-dapp@latest` | - |

> **Import names:** the Python distribution `qorechain-sdk` imports as `qorsdk`;
> the Rust crate `qorechain-sdk` imports as `qorechain`.

Per-language guides: [TypeScript](./packages/ts/README.md) ·
[Python](./packages/py/README.md) · [Go](./packages/go/README.md) ·
[Rust](./packages/rust/README.md) · [Java](./packages/java/README.md). Full
documentation lives in [`docs/`](./docs).

## Quickstart (TypeScript)

### Connect

`createClient()` targets the public testnet by default. From 0.12.0 the
`mainnet` and `testnet` presets use the public endpoints, and `localnet` a node
on your machine.

```ts
import { createClient } from "@qorechain/sdk";

// Testnet (chain id "qorechain-diana"), public endpoints.
const client = createClient();

// Mainnet (chain id "qorechain-vladi"), public endpoints.
const main = createClient({ network: "mainnet" });

// Your own node: override any endpoint; the rest keep the preset's values.
const mine = createClient({
  network: "mainnet",
  endpoints: { rest: "https://lcd.my-node.example", rpc: "https://rpc.my-node.example" },
});

// A node on this machine (localhost ports).
const local = createClient({ network: "localnet" });
```

### Accounts

A single mnemonic derives native (`qor1…`), EVM (`0x…`), and SVM (base58)
accounts via independent derivation paths.

```ts
import {
  generateMnemonic,
  deriveNativeAccount,
  deriveEvmAccount,
  deriveSvmAccount,
} from "@qorechain/sdk";

const mnemonic = generateMnemonic(); // 12 words (pass 256 for 24 words)

const native = await deriveNativeAccount(mnemonic);
console.log(native.address); // "qor1..."  (Native secp256k1)

const evm = await deriveEvmAccount(mnemonic);
console.log(evm.address); // "0x..."   (EIP-55 checksummed)

const svm = await deriveSvmAccount(mnemonic);
console.log(svm.address); // base58 ed25519 public key
```

### Read on-chain state

```ts
// Native bank balances over REST.
const balances = await client.rest.getAllBalances(native.address);

// A typed qor_ JSON-RPC call.
const tokenomics = await client.qor.getTokenomicsOverview();
```

### Send a transfer

Derive a native account, adapt its private key into a signer, connect a
`TxClient`, and send tokens. Use `toBase("1.5")` to convert QOR to base `uqor`.

```ts
import {
  createClient,
  deriveNativeAccount,
  directSignerFromPrivateKey,
  toBase,
} from "@qorechain/sdk";

const client = createClient({
  endpoints: {
    rpc: "https://rpc-testnet.qore.host",
    rest: "https://api-testnet.qore.host",
  },
});

const account = await deriveNativeAccount(mnemonic);

// Adapt the raw secp256k1 key into an offline signer bound to the "qor" prefix.
const signer = await directSignerFromPrivateKey(account.privateKey, "qor");

// Connect a tx client at the consensus RPC endpoint.
const tx = await client.connectTx(signer);

// Estimate a fee, then send 1.5 QOR.
const fee = await client.fees.estimate(); // or "fast" | "normal" | "slow"
const result = await tx.bankSend(
  "qor1recipientaddress...",
  [{ denom: "uqor", amount: toBase("1.5") }],
  { fee },
);

console.log(result.transactionHash);
```

### Post-quantum hybrid signing

QoreChain supports post-quantum cryptography via ML-DSA-87 (Dilithium-5) and a
hybrid posture that carries both a classical and a post-quantum signature. The
PQC key generation, signing, and verification are available through
`generatePqcKeypair`, `pqcSign`, `pqcVerify`, and the pluggable
`PqcSigner` / `HybridSigner`. Hybrid transactions are supported end-to-end via
`buildHybridTx` / `signAndBroadcastHybrid` (the signer's PQC key must first be
registered on-chain with `MsgRegisterPQCKeyV2`). The post-quantum signature is
computed over the sign-bytes form the target network verifies - v2 on both
networks today, v1 below their sign-bytes upgrades - so pass the
network's REST endpoint (`rest`) and the SDK picks the form (see the
[TypeScript guide](./packages/ts/README.md)).

On the native (Cosmos SDK) lane the chain requires the hybrid secp256k1 +
ML-DSA-87 signature by default; the EVM lane admits transactions only inside a
bounded authorisation window opened from the native lane; the SVM lane is not
open yet.

```ts
import { generatePqcKeypair, pqcSign, pqcVerify } from "@qorechain/sdk";

const keypair = generatePqcKeypair();
const message = new TextEncoder().encode("hello");
const signature = pqcSign(keypair.secretKey, message);
const ok = pqcVerify(keypair.publicKey, message, signature);
```

## Other languages

The Python, Go, Rust, and Java SDKs mirror the TypeScript native-chain surface -
networks, accounts (native/EVM/SVM + PQC), typed messages for every module,
typed queries, the tx lifecycle (auto-gas, error decoding, tracking, search),
WebSocket subscriptions, plus AI pre-flight risk scoring, cross-VM call
builders, and the PQC key helpers. React hooks
and the viem / `@solana/web3.js` adapters are TypeScript-only.

- **Python** - `pip install qorechain-sdk`, then `import qorsdk`. See [packages/py](./packages/py/README.md).
- **Go** - `go get github.com/qorechain/qorechain-sdk/packages/go`. See [packages/go](./packages/go/README.md).
- **Rust** - `cargo add qorechain-sdk`, then `use qorechain;`. See [packages/rust](./packages/rust/README.md).
- **Java** - `io.github.qorechain:qorechain-sdk:0.10.0` (Maven Central), package `io.github.qorechain`. See [packages/java](./packages/java/README.md).

> Browser wallets and the viem / `@solana/web3.js` EVM/SVM adapters are
> TypeScript-only; in Python/Go/Rust use that ecosystem's standard libraries for
> EVM/SVM access.

## Features

The TypeScript SDK (`@qorechain/sdk` plus the `@qorechain/evm` and
`@qorechain/svm` adapters) has the full surface; Python/Go/Rust mirror the
native-chain parts. Highlights:

- **Full message coverage** - typed composers for every chain message (bank,
  staking, distribution, gov, authz, feegrant, IBC, and the QoreChain custom
  modules: AMM, bridge, RDK, multilayer, PQC, SVM, lightnode, license,
  abstract-account, cross-VM, RL consensus), resolved through a message registry.
- **Browser wallets** - Keplr/Leap (Native), MetaMask/EIP-1193 (EVM), and
  Phantom/Wallet-Standard (SVM).
- **Auto-gas** - simulation-based fee estimation, plus EVM EIP-1559 helpers and
  SVM compute-budget / priority-fee helpers.
- **Subscriptions** - new-block and tx event streams (Native), block/event/log
  watchers (EVM), and logs/account/slot subscriptions (SVM).
- **Error decoding** - structured, human-readable errors across all three VMs.
- **NFT helpers** - typed ERC-721 and ERC-1155 read/write wrappers.
- **CosmWasm lifecycle** - query, upload, instantiate/instantiate2, execute,
  migrate, and admin management.
- **PQC** - ML-DSA-87 (Dilithium-5) signing and hybrid-signature transactions,
  with the sign-bytes form (v1 / v2) chosen per network.
- **Sidechains, paychains & rollups** - high-level `multilayer` and rollup
  helpers to register a sidechain/paychain, anchor state, route transactions,
  and run a full rollup lifecycle (create → submit batch → execute withdrawal),
  with typed `multilayer` and `rdk` query clients.
- **AI pre-flight risk scoring** - `simulateWithRiskScore` runs the on-chain AI
  precompiles to return gas plus a risk/anomaly verdict before you broadcast.
- **Cross-VM calls** - build `MsgCrossVMCall` messages for QoreChain Native, EVM
  and SVM targets from one account. Which calls each network accepts is listed in
  [who can call what](https://docs.qorechain.io/developer-guide/cross-vm-interoperability#who-can-call-what):
  on mainnet no cross-VM call can be made; on the testnet a native account can
  reach all three VMs. For an SVM target the `data` you pass is sent as is, so
  pack the accounts and instruction data in the layout that page describes.
- **Hybrid post-quantum signing by default (native lane)** -
  `ensurePqcRegistered` / `migrateToHybrid` register the signer's ML-DSA-87 key
  and switch it to hybrid signing in one call.
- **React kit** (`@qorechain/react`) - `QoreChainProvider`, hooks
  (`useAccount`, `useBalance`, `useTx`, `useConnect`, `usePqcStatus`), and
  `ConnectButton` / `PqcStatusBadge` components.
- **Unified eth-native wallet** - `deriveUnifiedAccount` gives one key three
  addresses (`qor1…`/`0x…`/SVM) that share one balance and spend on every lane,
  and `signClassicalEth` / `signHybridEth` sign Native-lane txs with the same key.
  To let an *external* wallet (Phantom / MetaMask) spend from such an account, use
  the authenticator lanes below - never derive a spend key from a wallet signature.
- **Authenticator lanes** (module currently **disabled on mainnet** - see the
  Authenticators guide) - link an external key (Phantom / MetaMask) to a
  canonical PQC account and let it spend via a relayer under least-privilege,
  revocable terms. A `SpendingRule` - allowed denoms, per-transaction and daily
  limits - is enforced by the chain on both lanes, fail-closed, **when a rule is
  set and `Enabled`**; a key with no enabled rule is unbounded, and a disabled
  rule means no limit rather than a zero one, so set one deliberately (see the
  Authenticators guide for what a rule does and does not cover):
  `MsgExecuteEVM` /
  `MsgExecuteCosmos`, byte-exact
  `evmAuthSignBytes` / `cosmosAuthSignBytes`, `permissionSchema`, and
  same-algorithm PQC key rotation (`rotatePqcKeyMsgFromMnemonic`).

See the [docs](./docs) and [examples](./examples) for runnable usage.

## Network reference

- Mainnet chain id: `qorechain-vladi` (live).
- Testnet chain id: `qorechain-diana` (live).
- Presets: `mainnet` and `testnet` use the public endpoints (REST, consensus
  RPC, EVM JSON-RPC; an EVM WebSocket on testnet only); `localnet` uses the
  localhost ports (REST `1317`, gRPC `9090`, consensus RPC `26657`, EVM `8545`
  / WS `8546`, SVM `8899`). No preset sets gRPC or SVM on the public networks.
  The full table is in [Network & endpoints](./docs/docs/reference/network.md).
- The public testnet endpoints are rate limited per IP; production traffic
  should run or use its own node.
- Nodes do not report their binary version. Detect features by upgrade plan
  name (`isUpgradeApplied`), or read `.version` from
  `https://download.qore.host/<net>/latest.json`. Mainnet runs chain v3.2.5,
  testnet v3.2.6.
- Token: `QOR` (display) / `uqor` (base), with 10^6 base units per QOR.

## License

Apache-2.0. See [LICENSE](./LICENSE).
