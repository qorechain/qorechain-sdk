---
id: authenticators
title: Authenticator lanes
sidebar_position: 13
---

# Authenticator lanes

**Authenticator lanes** (chain v3.1.85) let a linked external key - a Phantom
**ed25519** key, or a MetaMask / EVM **secp256k1** key - spend from the ONE
canonical **PQC-required** account under least-privilege, revocable terms,
**without the external key ever producing an ML-DSA co-signature**.

:::danger The module is switched off on mainnet

`abstractaccount` carries an `enabled` flag (`GET {lcd}/qorechain/abstractaccount/v1/config`).
It is **false on mainnet** and true on testnet today. From the v3.2.0 upgrade
that flag gates every path - creating an abstract account, linking a key, and
both execution lanes - so on mainnet **linking a key and spending through a
linked key are refused**, with `abstract account module is disabled` (code 9).

From chain v3.2.5 governance can switch it with `MsgUpdateConfig`
(`msg.abstractaccount.updateConfig` in the SDK, which checks the values first).
The message replaces the whole configuration, so a proposal copies the current
values from the config route and changes only `enabled`. Whether and when to
switch it on for mainnet is a governance decision; none is scheduled.

So treat everything below as the mechanism, not as something you can ship to
mainnet users today. Check the config flag before offering a linking flow.

:::

:::warning A limit applies only if you set one

A `SpendingRule` - allowed denominations, a per-transaction limit and a daily
limit - **is** enforced by the chain on both the `ExecuteCosmos` and
`ExecuteEVM` lanes, fail-closed: the spend is checked before it happens, and the
daily accumulator is credited only once the check passes.

But it applies only when a rule exists **and is `Enabled`**. The chain resolves,
in order:

1. the authenticator's own rule, if it is set **and** `Enabled`;
2. otherwise the first `Enabled` rule on the **account**;
3. otherwise **no rule - and no limit at all**.

`MsgRegisterAuthenticator` carries no rule field, so a key linked with that
message alone falls to step 2 or 3. Below v3.2.8, **if nobody set an
account-level rule, that key can move the whole balance.** From chain v3.2.8
the chain refuses to link a key with a value permission (`send`, `evm`,
`deploy`, `svm`, `all`) unless the account's first enabled rule bounds every
denom; see [Linking a key](#linking-a-key-chain-v328).

**A disabled rule is not a zero limit - it is no limit.** A rule stored with
`Enabled` false resolves to nothing, and the spend check returns immediately
without looking at it. The account still reports it in its rule count, because
that counts stored rules rather than active ones. If you show rules in a UI,
show the enabled state too: a user looking at "2 spending rules" on an account
whose rules are both disabled is looking at an unbounded key.

### What a rule does not cover

- **Its daily cap is scoped to where it is set.** An account-level rule counts
  account-wide; a per-authenticator rule counts against that key alone. Ten keys
  with their own enabled rules get ten independent daily allowances, by design.
  For a single budget across an account, set the rule on the account.
- **ERC-20 movement on the EVM lane is only partly covered.** The amount checked
  against the limits comes from `msg.Value` alone, because a token balance is not
  denominated in uqor and cannot be counted against a uqor cap without inventing
  a rate. What the rule does bound is *which* tokens a key may touch: list them
  as `erc20/<contract>` in the allowed denominations, and `transfer`,
  `transferFrom` and `approve` are guarded. **Other methods that move tokens are
  not guarded** - a known gap.
- **Dust below 1 uqor on the EVM lane records zero.** The outflow truncates
  down, so a transfer under one uqor adds nothing to the daily accumulator. It
  is economically self-defeating, since the fee exceeds the amount, but it is
  true. (The EVM authorisation window rounds *up* for exactly this reason; the
  two are being aligned.)

The SVM lane is checked by the same code, after execution, and a refusal reverts
the transaction.

A limit bounds the damage a linked key can do; it does not remove the need to
register only the permissions that key needs, and to revoke it when it is done.

:::

:::warning Never derive a spend key from a wallet signature

Do not seed an account from a wallet signature (the removed "Phantom P1a"
pattern). A wallet signature is a bearer secret that any page can request, so
anyone who obtains it controls the derived account. Link the external key as an
**authenticator** instead - that is what this guide describes.

:::

## Linking a key (chain v3.2.8)

From chain v3.2.8 linking a key needs two things.

**A possession proof.** `MsgRegisterAuthenticator.possessionProof` is a
signature BY THE KEY BEING LINKED over this exact UTF-8 text (lines joined with
`\n`, no trailing newline):

```
QoreChain authenticator link v1
chain: <chain id>
account: <bech32 account_address of the message>
scheme: <ed25519 | secp256k1>
key: <lowercase hex of the pubkey bytes>
```

`key` is the hex of exactly the bytes in `pubkey`: a 32-byte ed25519 key, a
33-byte compressed secp256k1 key, or the 20-byte Ethereum address of a
MetaMask-style link (65-byte uncompressed keys are refused). The chain checks
an ed25519 signature over the raw text (Phantom `signMessage(text)`), a 64-byte
low-S `r || s` over `sha256(text)` for a 33-byte key, and an EIP-191
`personal_sign` of the text (65 bytes, `v` = 27/28) for a 20-byte address.

`authenticatorLinkMessage(chainId, account, scheme, pubkey)` builds the text,
so a browser wallet can sign it itself. The SDK also signs it:
`signAuthenticatorLinkPhantom({ chainId, account, wallet })`,
`signAuthenticatorLinkMetaMask({ chainId, account, provider, address })`, and,
from a raw private key, `signAuthenticatorLinkEd25519`,
`signAuthenticatorLinkSecp256k1` and `signAuthenticatorLinkEip191`.
`verifyAuthenticatorLinkProof` checks a proof the way the chain does. Every
composer that builds `MsgRegisterAuthenticator` refuses an empty proof.

**A bounding spending rule** for a key with a value permission (`send`, `evm`,
`deploy`, `svm`, `all`). The rule lives on the ACCOUNT (the message has no
per-key rule) and the chain applies the account's first enabled rule, which
must bound every denom: `perTxLimit > 0` or `dailyLimit > 0`, or, when both are
0, an `allowedDenoms` list where every listed denom has a `denomLimits` entry
with an amount. `MsgUpdateSpendingRules` may be sent for an account that does
not exist yet when `account == owner` (it creates the account).

The recommended order is ONE transaction, signed by the owner, with both
messages at the top level (not through authz). `linkAuthenticatorMsgs` builds
it and refuses a value permission without a bounding rule:

```ts
import { linkAuthenticatorMsgs, signAuthenticatorLinkPhantom } from "@qorechain/sdk";

const proof = await signAuthenticatorLinkPhantom({ chainId, account: owner, wallet: window.solana });
const msgs = linkAuthenticatorMsgs({
  owner,
  chainId, // optional: checks the proof before anything is built
  ...proof, // scheme, pubkey, possessionProof
  permissions: ["send"],
  expiryUnix: Math.floor(Date.now() / 1000) + 30 * 24 * 3600,
  label: "phantom",
  spendingRule: { id: "phantom", enabled: true, perTxLimit: "1000000", dailyLimit: "5000000" },
});
// [MsgUpdateSpendingRules, MsgRegisterAuthenticator]
await tx.signAndBroadcast(msgs, "auto");
```

:::warning `MsgUpdateSpendingRules` replaces the account's rules

The message replaces every rule the account has. To keep existing rules, read
them with `fetchSpendingRules` and pass the full list as `spendingRules`.

:::

## Execution results (chain v3.2.8)

From v3.2.8 an execution that was authorised but then failed (a reverted call,
a spending limit, a call policy) does NOT fail the transaction: the tx has code
0, the response carries `success = false`, and the chain emits
`abstractaccount_execution_failed` with `account`, `lane`, `nonce` and `reason`.
**The nonce is consumed**, so the same signature cannot be relayed again; sign a
new request with the next nonce.

A relayer must read the result rather than the tx code:

```ts
import { assertAuthenticatorExecutionsSucceeded, decodeAuthenticatorExecutions } from "@qorechain/sdk";

const res = await relayerTx.signAndBroadcast([msg], "auto");
// Per message: { index, lane, success, ret, gasUsed, vmError, reason }.
const results = decodeAuthenticatorExecutions(res, [msg]);
// Or throw an AuthenticatorExecutionError when any execution failed:
assertAuthenticatorExecutionsSucceeded(res, [msg]);
```

`MsgExecuteEVM` also refuses a `gasLimit` above the chain's EVM cap (30,000,000
on v3.2.8; read it with `fetchEvmLimits`) before anything is signed.

## The relayer model

A **relayer** submits the transaction and pays the fees. The relayer's own
hybrid (classical + ML-DSA-87) signature satisfies the ante handler on the
envelope, so the canonical account's PQC signature is **not** needed on-chain.
The authorization is instead the linked key's signature over a
domain-separated, replay-bound **sign-bytes** digest.

```
 Phantom / MetaMask key            Relayer (pays fees)             Chain
 ─────────────────────            ───────────────────            ─────
 sign(authSignBytes)  ──────────▶ wrap in Msg, sign envelope ──▶ verify authenticator sig
                                                                  check permission + rule
                                                                  spend FROM canonical account
```

The relayer is a **different** account than the owner. The nonce the
authenticator signs is the linked key's own sequence, kept by the chain (see
[Nonces](#nonces)), not the account's EVM nonce.

## The three lanes

| Lane | Message | Sign-bytes | Spends |
| --- | --- | --- | --- |
| EVM | `MsgExecuteEVM` | `evmAuthSignBytes` | native QOR / EVM call from the account's `0x` address |
| Native | `MsgExecuteCosmos` | `cosmosAuthSignBytes` | native QOR via `x/bank` from the account |
| Key rotation | `MsgRotatePQCKey` | `rotationSignBytes` | (rotates the account's PQC key) |

## Sign-bytes (byte-exact)

Two byte helpers: `BE64(n)` is an 8-byte big-endian integer; `LP(bytes)` is
`BE64(len) ‖ bytes` (length-prefixed).

**EVM lane** - `evmAuthSignBytes({ chainId, account, pubkey, to, value, data, nonce })`
returns a 32-byte digest:

```
sha256( "qorechain-evm-auth-v1"
        ‖ LP(chainId) ‖ LP(account) ‖ LP(pubkey)
        ‖ LP(to) ‖ LP(value) ‖ LP(data) ‖ BE64(nonce) )
```

`to` is the `0x`-hex recipient, `value` the decimal wei string, `data` the raw
calldata.

**Native lane** - `cosmosAuthSignBytes({ chainId, account, pubkey, to, amount, nonce })`
returns a 32-byte digest:

```
sha256( "qorechain-cosmos-auth-v1"
        ‖ LP(chainId) ‖ LP(account) ‖ LP(pubkey)
        ‖ LP(to) ‖ LP(amount) ‖ BE64(nonce) )
```

`amount` is the canonical single-coin string (e.g. `100uqor`).

**Rotation** - `rotationSignBytes(chainId, algorithmId, account, oldPub, newPub)`
returns the string both keys sign (`utf8` of it):

```
qorechain-pqc-rotate-v1|<chainId>|<algorithmId>|<account>|<oldHex>|<newHex>
```

## Building a spend

```ts
import { buildPhantomExecuteCosmos } from "@qorechain/sdk";

// window.solana is a Phantom-style wallet: { publicKey, signMessage }.
const msg = await buildPhantomExecuteCosmos({
  wallet: window.solana,
  relayer: relayerAddress,
  chainId: "qorechain-diana",
  account: canonicalAccount, // the PQC-required owner
  to: recipient,
  amount: "100uqor",
  nonce, // the per-authenticator sequence for (account, pubkey)
  rest: "https://api-testnet.qore.host", // ask the network what the key must sign
});
// hand `msg` to the relayer to sign the envelope + broadcast
```

MetaMask works the same way via `buildMetaMaskExecuteEvm` /
`buildMetaMaskExecuteCosmos`, which link the key by its 20-byte ETH address
(scheme `secp256k1`) and produce a 65-byte `personal_sign` (EIP-191) signature.
The MetaMask builders need `rest` or an explicit `authorizationForm`.
There are matching low-level composers (`executeEvmMsg`, `executeCosmosMsg`,
`registerAuthenticatorMsg`, `registerEthAuthenticatorMsg`,
`revokeAuthenticatorMsg`, `rotatePqcKeyMsg`); the register composers take the
`possessionProof` described above.

## What the linked key signs

Networks differ in what a linked key signs. Where the switch for its kind of key is
enabled, the key signs a text the user can read in the wallet, and the bare digest is
refused. Elsewhere it signs the 32-byte digest.

| Linked key | Switch | Testnet today |
| --- | --- | --- |
| 20-byte address (MetaMask) | `aa-eth-sign-typed` | enabled |
| ed25519 (Phantom) | `aa-ed25519-sign-readable` | off |
| 33-byte secp256k1 key | none, always the digest | |

```
QoreChain authorization v1
action: send
chain: qorechain-diana
account: qor1...
to: qor1...
amount: 100uqor
nonce: 0
digest: 0x...
```

With `rest`, the builders ask the network, sign the form it verifies and, on the EVM
lane, pick the digest version when you do not set `digestVersion`. To decide
yourself, pass `authorizationForm: "readable"` or `"digest"`
(`resolveAuthorizationForm` returns the network's answer).

The other SDKs give the text and the network's answer; sign the text with
`personal_sign` and put the signature in the message:

| | Send | EVM | Ask the network |
| --- | --- | --- | --- |
| Go | `authenticator.CosmosAuthorizationText` | `authenticator.EVMAuthorizationText` | `authenticator.AuthorizationIsReadable` |
| Python | `cosmos_authorization_text` | `evm_authorization_text` | `authorization_is_readable` |
| Java | `Authorization.cosmosText` | `Authorization.evmText` | `Authorization.isReadable` |
| Rust | `cosmos_authorization_text` | `evm_authorization_text` | `authorization_is_readable` |

## Nonces

Both lanes use the **per-authenticator sequence** for `(account, pubkey)`: a
counter the chain keeps for each linked key, starting at 0 and incremented by
each successful execution.

- `MsgExecuteEVM.nonce` is this counter, **not** the account's EVM nonce
  (`eth_getTransactionCount`). The chain has checked the per-key counter since
  v3.2.0.
- `MsgExecuteCosmos.nonce` is the same kind of counter.

Read it from the chain with `fetchAuthNonce` (from v3.2.4) instead of tracking
it by hand.

## Reading back linked keys and rules (chain v3.2.5)

- `fetchAuthenticators({ rest, address })` lists the keys linked to an
  account, revoked ones included, with their permissions, expiry and whether
  each carries its own spending rule.
- `fetchSpendingRules({ rest, address })` returns the rules
  `MsgUpdateSpendingRules` stored: the account-wide rules and each linked key's
  own rule.

From v3.2.5 the chain also checks a rule when it is saved and refuses it with
`invalid spending rule` (code 8): an enabled rule that bounds nothing, a denom
limit with no amount, or an `erc20/`, `erc721/` or `erc1155/` denom whose
contract address does not parse. `msg.abstractaccount.updateSpendingRules`
runs the same checks before anything is signed (`validateSpendingRules`,
`validateEvmDenom`).

Getting the nonce wrong is a replay rejection (see error codes below).

## The permission schema

The chain publishes the canonical authenticator permission taxonomy so clients
validate scopes without hardcoding strings and detect drift via
`schema_version`:

```ts
// REST (LCD):
const schema = await rest.getPermissionSchema();
// gRPC:
const schema = await clients.abstractaccount.permissionSchema();

schema.permissions;         // ["send", "evm", "svm", "all", ...]
schema.msg_permissions;     // { "/qorechain.abstractaccount.v1.MsgExecuteEVM": "evm", ... }
schema.key_management_msgs; // typeURLs NEVER delegable to a linked key
```

`GET /qorechain/abstractaccount/v1/permission_schema` is the REST route; the
module also exposes `/config`, `/accounts`, and `/account/{address}`.

## Error codes

Failures decode through `decodeTxError` with a friendly `kind`:

| Codespace | Code | Kind |
| --- | --- | --- |
| `abstractaccount` | 5 | `spending_limit_exceeded` |
| `abstractaccount` | 6 | `session_key_expired` |
| `abstractaccount` | 10 | `permission_denied` |
| `abstractaccount` | 11 | `authenticator_replay` |
| `pqc` | 21 | `hybrid_verify_failed` |

`hybrid_verify_failed` means the ML-DSA-87 signature did not verify: it was
made with the wrong key, over the wrong sign-bytes form for the network, or the
body / authInfo changed after signing. Hedged and deterministic signatures are
both accepted.

## Key rotation

Rotate an account's ML-DSA-87 key to a new key of the **same** algorithm - for
example migrating a legacy chain-bridge-derived key (`shake256(mnemonic)`) to
the canonical address-bound key
(`shake256("qorechain:pqc:v1|addr|mnemonic")`):

```ts
import { rotatePqcKeyMsgFromMnemonic } from "@qorechain/sdk";

const { msg, oldKeypair, newKeypair } = rotatePqcKeyMsgFromMnemonic({
  account,
  mnemonic,
  chainId: "qorechain-diana",
  // oldDerivation: "bridge" (legacy), newDerivation: "adapter" (canonical) by default
});
// broadcast `msg` BY the account, cosigned (hybrid) with the OLD key -
// both keys dual-sign the rotation bytes (old proves ownership, new proves control).
```

See the runnable [`authenticator-spend`](https://github.com/qorechain/qorechain-sdk/tree/main/examples/authenticator-spend)
example.
