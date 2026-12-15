---
id: wallets
title: Wallets
sidebar_position: 5
---

# Wallets

The SDK connects to the major browser wallets across all three runtimes. Each
connector returns a signer that plugs directly into the relevant tx path.

## Native wallets (Keplr / Leap)

`getCosmosWallet` connects an injected Native wallet and returns an
`OfflineSigner` plus account info. The signer goes straight into
`TxClient.connect`.

```ts
import {
  getCosmosWallet,
  suggestChainInfo,
  getNetwork,
  TxClient,
} from "@qorechain/sdk";

const network = getNetwork("testnet");

// `suggestChainInfo(network)` builds the Keplr/Leap chain-info object you can
// pass to the wallet's own `experimentalSuggestChain` to register the chain.
const chainInfo = suggestChainInfo(network);

const { signer, accounts } = await getCosmosWallet({
  wallet: "keplr", // or "leap"; defaults to "keplr"
  network,
});

const tx = await TxClient.connect({
  rpcEndpoint: network.endpoints.rpc,
  signer,
  // Refuse to sign when the node reports another chain id.
  expectedChainId: network.chainId,
});
```

`client.connectTx(signer)` sets `expectedChainId` from the network config for
you; a node that reports another chain id makes it throw `ChainIdMismatchError`
before anything is signed.

DIRECT signing carries both standard and QoreChain custom messages, so the full
`msg` composer set works through the wallet.

## EVM wallets (MetaMask / EIP-1193)

`@qorechain/evm` discovers EIP-1193 / EIP-6963 providers and builds a viem wallet
client. It can also add the QoreChain network to the wallet and switch chains.

```ts
import { discoverEvmProviders, getEvmWalletClient, ensureEvmChain } from "@qorechain/evm";
import { getNetwork } from "@qorechain/sdk";

const networkInfo = getNetwork("mainnet"); // EVM chain id 9801 (testnet: 9800)

const providers = await discoverEvmProviders(); // EIP-6963 detail list

// Asks the wallet to switch to networkInfo.evmChainId, adds the chain when the
// wallet does not know it, and throws EvmChainMismatchError when the wallet
// stays on another chain.
const { walletClient, address, provider, chain } = await getEvmWalletClient({ network: networkInfo });

// Later, e.g. after the user changed networks in the wallet:
await ensureEvmChain(provider, networkInfo.evmChainId!, { network: networkInfo });
```

`switchChain(provider, id)` only sends `wallet_switchEthereumChain`; use
`ensureEvmChain` when the wallet must end up on the chain. Without `network` or
`chainId`, `getEvmWalletClient` accepts only the QoreChain EVM chains (9801 and
9800) unless `allowAnyChain: true` is set.

The returned `walletClient` is the write client used by the ERC-20/721/1155 and
contract helpers.

## SVM wallets (Phantom / Wallet-Standard)

`@qorechain/svm` connects a Wallet-Standard / Phantom provider and returns a
signer for transactions.

```ts
import { detectSvmProvider, getSvmWallet } from "@qorechain/svm";

const provider = detectSvmProvider();
const { publicKey, signTransaction, signAllTransactions } = await getSvmWallet();
```

Use the returned signer with the SOL transfer and program-invoke builders from
the [SVM guide](./svm).
