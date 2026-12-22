# QoreChain Java SDK

Java SDK for QoreChain with full native-chain parity to the TypeScript, Python,
Go, and Rust SDKs:

- **networks** - `Networks.get("mainnet" | "testnet" | "localnet")` presets
  (`qorechain-vladi` / `qorechain-diana` / a local node), bech32 prefixes,
  `QOR`/`uqor` coin, and per-VM endpoints (public endpoints by default from 0.12.0).
- **denom / address** - exact `BigInteger` `toBase`/`fromBase`, bech32 ↔ hex,
  EIP-55 checksum, EVM/SVM address validators. Strict bech32 checks:
  `Address.validateAccountAddress` (`qor`, 20 or 32 bytes),
  `validateValidatorAddress` (`qorvaloper`, 20 bytes), `validateConsensusAddress`
  (`qorvalcons`, 20 bytes), the `isValid...Address` forms, and `qorToEvm` /
  `evmToQor` (exactly 20 bytes).
- **accounts** - HD derivation for native (secp256k1, `m/44'/118'/0'/0/i`), EVM
  (secp256k1, `m/44'/60'/0'/0/i`), and SVM (ed25519 SLIP-0010,
  `m/44'/501'/i'/0'`). BIP-39 mnemonic generation/validation/seed.
- **pqc** - ML-DSA-87 (FIPS-204) keygen / sign / verify via BouncyCastle, plus
  the hybrid-signature extension builder.
- **messages** - committed `protobuf-java` classes for all QoreChain modules, a
  `typeUrl → parser` registry covering all 75 custom `Msg` types, typed composers,
  and Native `Any` pack/unpack.
- **tx** - native `bankSend` builder, hybrid (classical + PQC) transaction
  signing with per-network sign-bytes v1/v2 (`SignBytes`, `SignBytesResolver`),
  gas/fee helpers, ABCI error decoding, broadcast, and `waitForTx`.
- **query** - `RestClient` (Native + 9 custom routes, incl. `evmWindow`), `JsonRpcClient`
  (EVM `eth_*`), `QorClient` (25 `qor_*` methods).
- **subscribe** - WebSocket `subscribeNewBlocks` / `subscribeTx`.
- **multilayer / rdk** - typed composers and `MultilayerQueryClient` /
  `RdkQueryClient` / `BridgeQueryClient` for sidechains, paychains, and rollups
  (v0.4.0). Chain v3.1.83 adds `AmmQueryClient` / `LicenseQueryClient` /
  `AbstractAccountQueryClient`, the `multilayer` `anchor` / `anchors` state-anchor
  queries, and abstractaccount `registerAuthenticator` / `revokeAuthenticator`
  composers.
- **crossvm** - `CrossVMClient`: unified cross-VM calls (single + atomic
  triple-VM) over `MsgCrossVMCall` (v0.5.0).
- **evm** - `EvmPrecompiles`: AI pre-flight risk/anomaly scoring (v0.5.0), and
  `EvmWindow` / `EvmWindowStatus` / `EvmWindowIssue`: the EVM authorisation
  window the chain requires from v3.2.0 (0.8.2).
- **pqc** - `PqcDx`: PQC key helpers (idempotent registration + classical→hybrid
  migration) (v0.5.0).

## Coordinates

```
io.github.qorechain:qorechain-sdk:0.17.1
```

Base Java package: `io.github.qorechain` (sub-packages `networks`, `accounts`,
`pqc`, `denom`, `address`, `tx`, `query`, `messages`, `subscribe`, `utils`).
Generated protobuf classes live under the `qorechain.*` / `cosmos.*` packages.

## Build & test

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || echo /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home)"
./gradlew build test            # compile + run the JUnit 5 suite
./gradlew publishToMavenLocal   # validate packaging (main + sources + javadoc jars)
```

## Chain v3.3.0

`ChainUpgrades.V3_3_0` is the plan name (`"v3.3.0"`).

### Cross-VM callback from the EVM

A contract that wants the chain to call it back uses its own method on
`0x0901`, `executeCrossVMCallWithCallback` (selector `0xe152b7a0`, targetVM 1
CosmWasm or 2 SVM). Setting bit `0x80` in targetVM (`0x81`, `0x82`) on
`executeCrossVMCall` is refused by the network, and `encodeCall` refuses it with
`EvmCrossVmBridge.CrossVmTargetVmException` (kind `crossvm_callback_bit`).
`0x0901` answers only once governance opens it; on mainnet it is closed at the
upgrade.

```java
byte[] call = EvmCrossVmBridge.encodeCallWithCallback(
    EvmCrossVmBridge.TARGET_VM_COSMWASM, "qor1contract...", payload);
EvmCrossVmBridge.CallRequest req =
    EvmCrossVmBridge.svmCallRequestWithCallback(program, accounts, data);
```

### One post-quantum signature per transaction

A transaction whose signers hold two different post-quantum keys cannot execute.
`MultiSignerHybridTx` refuses it before signing, and the network's refusal
decodes to the same kind:

```java
try {
    MultiSignerHybridTx.build(o);
} catch (MultiSignerHybridTx.PqcSingleHybridExtensionException e) {
    // e.kind == "pqc_single_hybrid_extension": one transaction per signer
}
TxError.decode(24, "pqc", rawLog, hash).kind; // "pqc_single_hybrid_extension"
```

### Searching with a height range

A node refuses a `tx_search` matching more than 100,000 transactions
(`RestClient.SearchTooManyMatchesException`, kind `search_too_many_matches`).
Search with a height range, or walk a long span in windows (a window the node
still refuses is halved):

```java
RestClient rest = new RestClient("https://api.qore.host");
JsonNode page = rest.searchTxsByHeightRange(
    "message.sender='qor1...'", 4_800_000, 4_801_000, 1, 100, "asc");
List<JsonNode> all = rest.searchTxsInHeightWindows(
    "message.sender='qor1...'", 4_000_000, 4_900_000);   // 10,000-block windows
```

### Riding through the upgrade pause

During the upgrade there is a short pause with no blocks. A transaction is
submitted once and then looked up by its hash (computed locally), never sent
again; connection errors, 5xx answers and timeouts while waiting keep the
wait going until the deadline, and "tx already in mempool" counts as accepted.

```java
Broadcaster bc = new Broadcaster(rpcUrl);
try {
    Broadcaster.Result r = bc.broadcastAndWait(txBytes, 120_000, 2_000);
} catch (TxInclusionTimeoutException e) {
    // e.kind == "tx_inclusion_timeout": look e.txHash up later, do not resend
}
```

`Broadcaster.submit` returns `unconfirmed = true` with the hash when the node
could not be reached; `TxTracker.waitForTx` (REST) rides through the same way.

### Linked keys: EIP-712 authorizations

A MetaMask-style linked key may sign the readable authorization as EIP-712
typed data instead of the text (the network accepts either):

```java
byte[] hash = Authorization.cosmosTypedDataHash(chainId, account, to, "1000uqor", nonce, digest);
String forWallet = Authorization.typedDataJson("send", chainId, account, details, digest); // eth_signTypedData_v4
byte[] sig = Authorization.signTypedDataHash(privateKey, hash);  // 65 bytes, v = 27/28
```

### Refusals

CheckTx refusals, simulation refusals and JSON-RPC broadcast errors are thrown
as `TxError.QoreTxException` with the codespace and code the text names
(`TxError.decodeText`). Proving a key that is already proven decodes to
`pqc_possession_already_proven`; `PqcDx.ensurePqcPossessionProven` treats it as
done.

### EVM gas cap

`eth_estimateGas` answering "gas required exceeds allowance" throws
`EvmGasCapExceededException` (kind `evm_gas_cap_exceeded`): the call needs more
than the 16,777,216 gas one EVM transaction may ask for, or more than the
sender's balance can pay for.

## Chain v3.2.8

### Linking a key: possession proof and spending rule

From v3.2.8 `MsgRegisterAuthenticator` needs `possession_proof`: a signature by
the key being linked over `Authenticator.authenticatorLinkMessage(chainId,
accountAddress, scheme, pubkey)` (five lines, `"\n"`-joined, no trailing newline;
`key` is the lowercase hex of exactly the `pubkey` bytes). The composer refuses an
empty proof and a 65-byte uncompressed secp256k1 key.

- `Authenticator.ed25519PossessionProof(seed32, chainId, account)`: ed25519 over
  the text (what Phantom `signMessage` produces).
- `Authenticator.secp256k1PossessionProof(privKey, ...)`: 33-byte compressed key,
  64-byte low-S `r || s` over `sha256(text)`.
- `Authenticator.eip191PossessionProof(privKey, ...)`: 20-byte Ethereum address as
  the key, EIP-191 `personal_sign`, 65 bytes with `v` = 27/28.
- A browser wallet signs `authenticatorLinkMessage(...)` itself.

A key with `send`, `evm`, `deploy`, `svm` or `all` needs an enabled spending rule on
the ACCOUNT, and the chain applies the account's first enabled rule: it must set
`per_tx_limit > 0` or `daily_limit > 0`, or (both 0) list `allowed_denoms` where
every denom has a `denom_limits` entry with an amount. Send both messages in ONE
transaction, signed by the owner as top-level messages:

```java
Authenticator.PossessionProof p = Authenticator.ed25519PossessionProof(seed, chainId, owner);
Authenticator.LinkOptions o = new Authenticator.LinkOptions();
o.owner = owner; o.scheme = p.scheme; o.pubkey = p.pubkey; o.possessionProof = p.proof;
o.permissions = List.of("send"); o.expiryUnix = expiry; o.label = "phantom";
o.spendingRules = List.of(SpendingRule.newBuilder().setId("main").setEnabled(true).setDailyLimit(5_000_000).build());
List<TypedMessage> msgs = Authenticator.linkAuthenticatorMsgs(o); // [MsgUpdateSpendingRules, MsgRegisterAuthenticator]
```

`MsgUpdateSpendingRules` replaces the account's rules wholesale: pass every rule
the account should keep. It may be sent for an account that does not exist yet
when `account_address == owner` (it creates the account).
`SpendingRules.requireValueBound(rules, permissions)` runs the same check alone.

### Execution results

A failed `MsgExecuteEVM` / `MsgExecuteCosmos` now lands in a code-0 transaction with
`success=false` and an `abstractaccount_execution_failed` event; the nonce is
consumed. With a `COMMIT` broadcast (`Broadcaster.Result.events` and `data` are
filled), `Authenticator.executionResults(result)` returns per execution
`{lane, success, ret, gasUsed, vmError, reason}` and
`Authenticator.requireExecutionsSucceeded(result)` throws `ExecutionFailedException`
when any execution failed.

### Governance params proposals

`crossvm.updateParams`, `svm.updateParams` and `rdk.updateParams` replace the
parameters wholesale, so every field must now be set: a field still at zero, empty
or `false` is refused as missing unless named in the `explicitZero` set of the
two-argument overload. Build a proposal from the values in force:

```java
TypedMessage m = QorechainMessages.crossvm.updateParamsFromCurrent(rest, govAuthority,
        Map.of("max_pending_per_sender", 50));
TypedMessage r = QorechainMessages.rdk.updateParamsFromCurrent(rest, govAuthority,
        Map.of("max_rollups", 200));
```

The crossvm query lists the values in force (defaults filled in), which is correct
to copy. svm refuses `enabled = true` with `max_custody_hard_uqor == 0`;
`svm.updateParamsFromCurrent` reads `/qorechain/svm/v1/params` (chain v3.2.8),
where `enabled` is reported as in force.

### Cross-VM

`CallOptions.asyncGasLimit` (0 = 500,000, else 250,000..10,000,000) and
`asyncMaxFactor` (millionths, 0 = four times the factor at submission) apply only to
async calls into CosmWasm. An async call holds an escrow (about `asyncGasLimit x
factor x gas price`, by default about 0.2 QOR) refunded when it finishes, pays a
queue-slot fee, and a sender may have at most 100 pending calls.
Both fields exist only from chain v3.2.8, and an older node refuses the whole
transaction. Before a non-zero value is signed, `buildCall` / `call` / `callAtomic`
read `Signer.restUrl` + `/qorechain/pqc/v1/protocol_features` and require
`crossvm-async-gas-priced` (for `asyncGasLimit`) and `crossvm-async-escrow` (for
`asyncMaxFactor`) to be enabled; otherwise they throw
`CrossVMClient.AsyncFieldsNotSupportedException` (leave the field 0 on that network).
With no `restUrl` they throw too, unless `Signer.skipAsyncFieldsCheck` is set. Both
fields 0 need no request.
`CrossVMClient.listPending(rest)` follows `pagination.next_key` (page cap 1000);
`payload_hex` in the list is cut to 1,024 bytes, so use
`CrossVMClient.getMessageRest(rest, id)` for the full payload.

### EVM window policy

`EvmWindow.openWithPolicy(..., validators, stakingValidators, ibcReceivers)` (or
`EvmWindow.scope()...validators(...).stakingValidators(...).ibcReceivers(...)`)
sets fields 7..9. Standard precompile methods are deny-by-default through a window:
staking delegate/redelegate need `stakingValidators` (`qorvaloper...`), ICS-20
needs `ibcReceivers` (`"channel-0/cosmos1..."`), and undelegate, votes and
withdraw-address changes are refused through the window (send a PQC-signed Cosmos
transaction). Rotating, migrating or re-registering the PQC key closes the window.

### Gas

- Cosmos transactions above 50,000,000 gas are refused before signing
  (`GasLimits.MAX_COSMOS_TX_GAS`).
- EVM: the chain refuses a transaction above its EVM gas cap (16,777,216 today;
  the SDK uses it when the network is not asked). `rest.evmLimits()` reads `/qorechain/pqc/v1/evm_limits`;
  `Authenticator.executeEvmMsg`, `evmAuthSignBytesV2` and
  `EvmPrecompiles.simulateWithRiskScore` refuse a larger gas limit.
- Use auto (simulation) or an explicit gas limit for wasm and cross-VM gas: the
  first call of a contract code in a block costs much more (a cw20 transfer about
  533k gas, repeats about 84k). Simulated wasm and cross-VM transactions get at
  least `ceil(simulated * 1.3)`. `CrossVMClient` with `Signer.fee == null`
  simulates against `Signer.restUrl` and refuses to send without either.

## Chain v3.2.5 (0.12.0)

Mainnet (`qorechain-vladi`) applied v3.2.5 at height 3,906,833; the testnet
(`qorechain-diana`) runs v3.2.6.

### Network presets

`Networks.get(name)` points at the public endpoints. The hostnames live in one
table in `Networks.java`; read them from the preset rather than copying them.

| Preset | Chain id | REST, RPC, EVM JSON-RPC | EVM WebSocket | gRPC | SVM |
|---|---|---|---|---|---|
| `mainnet` | `qorechain-vladi` (EVM 9801) | public | none | none | none |
| `testnet` | `qorechain-diana` (EVM 9800) | public | public | none | none |
| `localnet` | `qorechain-devnet` | `localhost` (1317, 26657, 8545) | `ws://localhost:8546` | `localhost:9090` | `localhost:8899` |

```java
import io.github.qorechain.networks.NetworkConfig;
import io.github.qorechain.networks.Networks;

NetworkConfig net = Networks.get("mainnet");
String rest = net.endpoints.rest;            // public REST
String ws = net.requireEndpoint("evmWs");    // throws: "evmWs is not configured for the mainnet preset; pass endpoints evmWs ..."

// Your own node: non-null fields replace the preset's.
NetworkConfig mine = Networks.get("mainnet",
        new NetworkConfig.NetworkEndpoints("https://my-node:1317", null, "https://my-node:26657", null, null, null));
```

- **Behaviour change:** before 0.12.0 `mainnet` and `testnet` pointed at
  `localhost`. Code that ran against a local node under those names should use
  `localnet` (same ports) or pass its endpoints.
- An endpoint a network does not offer is `null`; `requireEndpoint` /
  `NetworkEndpoints.require` fail with a clear message instead of falling back to
  a local node.
- Chain id check before signing: `net.checkChainId()` (or
  `ChainIds.check(restClient, "qorechain-vladi")`) reads the node's chain id
  (`RestClient.getChainId()`, from `node_info`) and throws
  `ChainIdMismatchException` (an `IllegalStateException`, with `expected()` and
  `reported()`) when it differs. When no chain id is configured, helpers that
  read it from the node accept any answer, except from the public `mainnet` and
  `testnet` REST endpoints, which must report their preset chain id.
- The public testnet endpoints have a per-IP rate limit at the edge. For
  production traffic run or use your own node.
- SVM transactions are not open on either network, so no SVM endpoint is preset.
- `https://download.qore.host/<net>/latest.json` is a manifest (version, peers,
  state sync), not an endpoint.

### Feature detection and the chain version

Nodes do not expose their binary version: `node_info` `application_version` is
empty on purpose, so a node cannot be fingerprinted by it. Detect a feature by
the upgrade plan that brought it, asking `applied_plan` for **every** relevant
plan name (a height above 0 means applied):

- mainnet applied `v3.2.5`; the testnet applied `v3.2.5` and `v3.2.6`;
- sign-bytes v2 came with `v3.2.0` on mainnet and `v3.1.98` on the testnet
  (`SignBytes.SIGN_BYTES_V2_UPGRADES` asks both).

```java
boolean v325 = ChainUpgrades.isApplied(rest, ChainUpgrades.V3_2_5, restUrl);
```

For a human-readable version read `https://download.qore.host/<net>/latest.json`
(`.version`), with `<net>` `mainnet` or `testnet`.

### Exact gas

`PqcDx.HybridSendPath.sendAuto(messages, gasPrice, multiplier)` simulates the
hybrid transaction as it will be sent, chooses the gas limit, prices it
(default `0.15uqor`) and broadcasts; `estimateGas` stops after the choice. The
rule lives in `AutoGas`:

- on a network that has applied `v3.2.5` (cached `applied_plan` lookup per REST
  endpoint), a hybrid native-lane transaction gets
  `ceil(simulated * 1.02) + 2000` (`AutoGas.exactHybridGas`). From v3.2.5 the
  simulation already includes the post-quantum verification, once per signer;
- an older network, a classical transaction or a failed plan lookup gets
  `ceil(simulated * 1.4)`;
- an explicit multiplier is applied as given.

Native-lane transactions pay gas limit x gas price, so the tighter limit is a
smaller fee. `Signer.restUrl` must be set.

The default gas price stays `GasPrice.DEFAULT_GAS_PRICE` (`0.15uqor`). The chain
may later move its minimum inside a governance band; to follow it, opt in to
`GasPrice.fetchMinGasPriceUqor(rest)` (reads `params.min_gas_price` from
`/cosmos/evm/feemarket/v1/params`, divides by 10^12 exactly, never below 0.1) or
`GasPrice.recommendedGasPriceUqor(rest)` (`max(0.15, minimum x 1.5)`, margin
configurable). Both return a `BigDecimal` of uqor per gas; nothing calls them by
default.

### KEM key registry

An account can publish one ML-KEM-1024 (FIPS 203) encapsulation key so that
anyone can encrypt to it. It is not a signing key.

```java
import io.github.qorechain.pqc.KemRegistry;

path.sendAuto(List.of(KemRegistry.registerKemKey(address, kemPublicKey)), null, null); // 1568 bytes
KemRegistry.KemKeyResult r = KemRegistry.fetchKemKey(restUrl, address); // bech32 or 0x
path.sendAuto(List.of(KemRegistry.removeKemKey(address)), null, null);
```

- Algorithm id 2 (`ALGORITHM_ML_KEM_1024`), key exactly 1568 bytes. The
  composer runs the chain's checks first: size, the FIPS 203 modulus check (every
  coefficient below 3329) and a non-zero key.
- Both messages always need the hybrid signature, and the account needs a
  registered post-quantum signature key. There is no proof of possession; the
  hybrid signature authenticates the registration.
- One key per account: registering again replaces it. Errors `pqc` 250 to 254
  are named (`kem_registry_not_enabled`, `kem_key_invalid`, `kem_key_not_found`,
  `kem_key_unchanged`, `kem_needs_signature_key`).
- The SDK carries the chain messages and the query only; encryption is up to
  the application.

### Spending rules, config and governance messages

- `updateSpendingRules` also refuses an `erc20/`, `erc721/` or `erc1155/` denom
  (in `denom_limits` or `allowed_denoms`) whose contract address is not `0x` + 40
  hex digits, and an `erc20/` denom with anything after the address. The chain
  refuses these when saving from v3.2.5 (`abstractaccount` 8,
  `invalid_spending_rule`).
- Reads: `AbstractAccountQueryClient.spendingRules` / `authenticators` (and
  `RestClient.getSpendingRules` / `getAuthenticators` over REST).
- Governance composers: `abstractaccount.updateConfig`, `crossvm.updateParams`
  (with the EVM bridge target allowlist, each `<vm>:<contract>`) and
  `rdk.updateParams` (burn rate a decimal in [0, 1)). From v3.2.8 every field is
  required; see "Governance params proposals" above.

## Sidechains, paychains & rollups (v0.4.0)

The multilayer (sidechains/paychains) and `rdk` (rollup) modules are covered by
the typed composers under `QorechainMessages.multilayer` / `QorechainMessages.rdk`
and the typed query clients. Build the proto `Msg`, wrap it with the composer into
a `TypedMessage`, sign/broadcast it like any other message, and read layer/rollup
state through the query clients.

```java
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.query.MultilayerQueryClient;
import io.github.qorechain.query.RdkQueryClient;
import io.github.qorechain.query.BridgeQueryClient;

// Compose a rollup-creation message.
TypedMessage create = QorechainMessages.rdk.createRollup(
        qorechain.rdk.v1.Tx.MsgCreateRollup.newBuilder()
                .setCreator(account.address()).setRollupId("r1")
                .setProfile("default").setVmType("evm").setStakeAmount(1)
                .build());

// Compose a sidechain registration.
TypedMessage register = QorechainMessages.multilayer.registerSidechain(
        qorechain.multilayer.v1.Tx.MsgRegisterSidechain.newBuilder()
                .setCreator(account.address()).setLayerId("game-l2")
                .setDescription("game sidechain").build());

// Read layer / rollup / bridge state (over the ABCI query transport).
var ml = new MultilayerQueryClient("http://localhost:26657");
var layer = ml.layer("game-l2");
var layers = ml.layers();
var stats = ml.routingStats();

var rdk = new RdkQueryClient("http://localhost:26657");
var rollup = rdk.rollup("r1");
var batch = rdk.latestBatch("r1");

var bridge = new BridgeQueryClient("http://localhost:26657");
var chains = bridge.chainConfigs();
```

See the [multilayer](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/multilayer.md) and
[rollups](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/rollups.md) guides.

## AI pre-flight risk scoring (v0.5.0)

`EvmPrecompiles` exposes QoreChain's on-chain AI risk/anomaly model over two EVM
precompiles, so you get an advisory verdict on a transaction before broadcasting
it. `simulateWithRiskScore` bundles a gas estimate, the `aiRiskScore` precompile
(`AI_RISK_SCORE_ADDRESS`, `0x…0B01`), and the `aiAnomalyCheck` precompile
(`AI_ANOMALY_CHECK_ADDRESS`, `0x…0B02`) into one `Preflight`.

```java
import io.github.qorechain.evm.EvmPrecompiles;
import io.github.qorechain.query.JsonRpcClient;

JsonRpcClient rpc = new JsonRpcClient("https://evm.example");

EvmPrecompiles.PreflightTx tx = new EvmPrecompiles.PreflightTx();
tx.from = "0xSender";
tx.to = "0xContract";
tx.data = "0x...";
EvmPrecompiles.Preflight verdict = EvmPrecompiles.simulateWithRiskScore(rpc, tx);
if (!verdict.safe) { /* AI pre-flight flagged the transaction */ }

// Or call the precompiles individually.
EvmPrecompiles.RiskScore risk = EvmPrecompiles.aiRiskScore(rpc, new byte[]{(byte) 0xde});
EvmPrecompiles.Anomaly anomaly =
        EvmPrecompiles.aiAnomalyCheck(rpc, "0xSender", java.math.BigInteger.valueOf(1_000_000));
```

See the [AI pre-flight](https://docs.qorechain.io/sdk/guides/ai-preflight) guide.

## Unified cross-VM calls (v0.5.0)

`CrossVMClient` wraps `MsgCrossVMCall` so you can route a single call - or several
atomically in **one** transaction (`callAtomic`) - across the EVM, CosmWasm, and
SVM VMs (`CrossVMClient.VMType.EVM` / `.COSMWASM` / `.SVM`). The payload is raw
bytes (`payload`) or a JSON-serializable CosmWasm object (`cosmwasm`, which is
serialized to UTF-8 JSON via Jackson).

```java
import io.github.qorechain.crossvm.CrossVMClient;
import java.util.List;
import java.util.Map;

CrossVMClient xvm = new CrossVMClient(signer, broadcaster, qor);

// Single call into a CosmWasm contract (cosmwasm is JSON-encoded).
CrossVMClient.CallOptions cw = new CrossVMClient.CallOptions();
cw.targetVm = CrossVMClient.VMType.COSMWASM;
cw.targetContract = "qor1contract…";
cw.cosmwasm = Map.of("increment", Map.of());
var res = xvm.call(cw);

// Atomic triple-VM batch in ONE tx.
CrossVMClient.CallOptions evm = new CrossVMClient.CallOptions();
evm.targetVm = CrossVMClient.VMType.EVM;
evm.targetContract = "0xC…";
evm.payload = abiCalldata;
var atomic = xvm.callAtomic(List.of(evm, cw));

var msg = xvm.buildCall(evm);     // build-only TypedMessage
var status = xvm.getMessage("42"); // read a routed message's status
```

**Sync by default, async on request (chain v3.1.97).** A call executes inside the
transaction and returns the callee's answer. Set `opts.async = true` to queue it for
a later `ProcessQueue` dispatch instead - nothing has run yet then, and only the
message id is meaningful. The decoded `MsgCrossVMCallResponse` carries `executed`,
`data` (the callee's return value) and `gasUsed` alongside `messageId`:

```java
// Per-message responses only come back from a COMMIT broadcast - a sync broadcast
// returns before the messages have run.
signer.broadcastMode = Broadcaster.Mode.COMMIT;
var result = xvm.call(cw);
for (CrossVMClient.CallResponse r : CrossVMClient.decodeCallResponses(result)) {
    r.messageId; r.executed; r.data; r.gasUsed;
}
```

The chain does not route or charge by `sourceVm` (the origin lane comes from the
execution context), but it refuses a call whose `sourceVm` equals its `targetVm`.
Left unset, `sourceVm` is `evm`, or `cosmwasm` when the target is `evm`; a `sourceVm`
set equal to the target is refused locally before signing.

See the [cross-VM](https://docs.qorechain.io/sdk/guides/cross-vm) guide.

## PQC key helpers (v0.5.0)

`PqcDx` registers the signer's PQC key in one idempotent call: check whether the
signer's Dilithium key is registered, register it if not, then sign hybrid
(ML-DSA-87 + secp256k1).

```java
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.query.QorClient;

QorClient qor = new QorClient("https://evm.example");

// Read-only status (qor_getPQCKeyStatus). Takes a qor1 address or a 0x EVM
// address (converted to the matching qor1 address). The node answers
// {"found": true, "account": {"public_key": "<base64>", ...}} for a registered
// key and {} for an address without one; status.pubkey holds the decoded key.
// An answer that cannot be read (not an object, found: true without a key)
// throws IllegalStateException instead of reading as "not registered".
boolean registered = PqcDx.isPqcRegistered(qor, account.address());
PqcDx.PqcStatus status = PqcDx.getPqcStatus(qor, account.address());

// Idempotent: registers the signer's Dilithium key only if it isn't already.
// The check reads REST from signer.restUrl (PqcDx.fetchPqcStatus) and never
// registers blind - a second registration is refused after the fee is charged.
signer.restUrl = "https://api.qore.host";
PqcDx.EnsureResult ensure =
        PqcDx.ensurePqcRegistered(signer, broadcaster, qor, new PqcDx.EnsureOptions());

// Migrate a classical account to hybrid signing, then sign hybrid.
PqcDx.HybridSendPath path =
        PqcDx.migrateToHybrid(signer, broadcaster, qor, new PqcDx.EnsureOptions());
// The registered key is known to be the signer's only when keyVerified is TRUE
// (FALSE: it could not be checked; null: this call sent the registration).
Boolean keyVerified = path.keyVerified;

// Rotate an account's on-chain PQC key (MsgMigratePQCKey).
PqcDx.migratePqcKey(signer, broadcaster, new PqcDx.MigrateOptions());
```

See the [post-quantum hybrid signing](https://docs.qorechain.io/sdk/guides/quantum-safe) guide.

### Proving a key registered without a proof

A key registered before proofs were required reads `possession_proven: false`
on `GET /qorechain/pqc/v1/account/{address}`. A network may later allow such a
key only to prove, rotate or migrate itself. `MsgProvePQCKeyPossession` proves
it without registering it again: the registered key signs the same
proof-of-possession bytes as a registration, and the transaction is an ordinary
hybrid one signed by that account.

```java
// Idempotent: nothing is sent when the key is already proven. Refuses (nothing
// sent) when the account has no key (use ensurePqcRegistered), when the
// registered key is not signer.pqcKeypair (PqcKeyMismatchException), or when
// the network does not have the "pqc-possession-proof" switch on.
signer.restUrl = "https://api-testnet.qore.host";
PqcDx.ProveResult proved = PqcDx.ensurePqcPossessionProven(signer, broadcaster, null);
boolean wasProven = proved.alreadyProven; // false: proved.txHash is the proof

// Or build the message yourself and send it hybrid-signed.
TypedMessage prove =
        PqcDx.buildProvePqcKeyPossessionMsg(account.address(), signer.pqcKeypair, "qorechain-diana");
```

## Hybrid sign-bytes v1 / v2 (v0.8.1 / chain v3.2.0, testnet v3.1.98)

The ML-DSA-87 half of a hybrid transaction signs a byte string built from `B0`
(the tx body WITHOUT the PQC extension) and `A` (the auth-info bytes). There are
two forms, and **each network verifies exactly one at any height** (no overlap):

| Form | Bytes | Verified by |
|---|---|---|
| v1 | `BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A` | a network that has applied neither `v3.2.0` nor `v3.1.98` (mainnet `qorechain-vladi` below height 2,981,742) |
| v2 | `"qorechain-pqc-hybrid-v2" ‖ BE64(len chainId) ‖ chainId ‖ BE32(len B0) ‖ B0 ‖ BE32(len A) ‖ A` | testnet `qorechain-diana` (which applied `v3.1.98` at height 5,746,000) and every network born on that release or later |

v2 adds a domain tag (so a signature made in another context can never pass as a
transaction signature) and binds the chain id (so the post-quantum signature
itself refuses to verify on another network). Mainnet switched to v2 at its own
governance upgrade, plan `v3.2.0` (height 2,981,742); the same code signs v1
below that height and v2 above it automatically.

**The switch has TWO plan names.** The chain registers one handler under both
(`x/pqc/types.SignBytesV2Upgrades`) and each network keeps the record of the
name it actually took: diana answers under `v3.1.98` forever, mainnet answers
under `v3.2.0`. `SignBytes.SIGN_BYTES_V2_UPGRADES` is that list (primary name
first) and `SignBytes.SIGN_BYTES_V2_UPGRADE` is the primary name `"v3.2.0"`
alone. A client that asks for one name only resolves v1 on the other network,
and every hybrid transaction there is refused with `pqc` code 21 - which is what
published clients up to 0.8.0 do.

**The auto rule** (`SignBytes.Mode.AUTO`, the default in `PqcDx`):

1. chain id not `qorechain-vladi` / `qorechain-diana` → v2, no network call;
2. otherwise `GET {restUrl}/qorechain/pqc/v1/protocol_features` (chain v3.2.4
   and later): v2 when the listed feature `pqc-sign-bytes-v2`
   (`SignBytesResolver.PQC_SIGN_BYTES_V2_FEATURE`) is enabled, v1 when the node
   lists its features and that one is disabled or absent. This also covers a
   fresh network that reuses one of those chain ids: it enables every feature at
   genesis and never applies an upgrade plan;
3. only when that query cannot answer (an older node, a transport error, an
   unexpected or empty payload): `GET {restUrl}/cosmos/upgrade/v1beta1/applied_plan/{name}` for
   **every** name in `SignBytes.SIGN_BYTES_V2_UPGRADES` (`v3.2.0`, then
   `v3.1.98`), stopping at the first whose **numeric** `height` is `> 0` → v2;
   `"0"`, `{}` or no height counts as 0, and v1 only when every name answers 0;
4. no `restUrl`, or an applied-plan query fails after the features could not
   answer → `SignBytesResolutionException` (it never guesses; pass a `restUrl`
   or an explicit version).

One answer per resolve (not per name) is cached per `(restUrl, chainId)` for 60 s (`new SignBytesResolver(ttlMs)`
to change; `resolve(..., true)` forces a refresh; `clearCache()` empties it).

**Override:** `SignBytes.Mode.V1` / `V2` (or `HybridTx.Options.signBytesVersion` /
`SignEth.Options.signBytesVersion`) forces a form with no network call.

The pure builders `HybridTx.buildHybridTx` and `SignEth.signHybridEth` never touch
the network: set `signBytesVersion` explicitly. If it is left `null` on a legacy
chain id they throw `IllegalStateException` instead of silently signing v1; on any
other chain id they use v2. The form used is reported on `Built.signBytesVersion`.

`PqcDx.HybridSendPath.send` resolves the version per `Signer.signBytesMode` /
`Signer.restUrl`. In AUTO mode, if the network refuses the tx with `pqc` code 21
(`hybrid PQC signature verification failed` - e.g. the network upgraded while the
answer was cached), it force-refreshes the version, re-signs **once** and
re-broadcasts **once**, then surfaces any error. An explicit V1/V2 never retries.

```java
import io.github.qorechain.tx.HybridTx;
import io.github.qorechain.tx.SignBytes;
import io.github.qorechain.tx.SignBytesResolver;

// Low level: resolve, then build.
HybridTx.Options opts = /* messages, keys, fee, chainId, accountNumber, sequence */;
opts.signBytesVersion = SignBytesResolver.shared()
        .resolve(SignBytes.Mode.AUTO, opts.chainId, "https://api-testnet.qore.host");
HybridTx.Built built = HybridTx.buildHybridTx(opts);
built.signBytesVersion; // V2 on both public networks today

// High level: PqcDx resolves (and retries once on pqc code 21) for you.
signer.signBytesMode = SignBytes.Mode.AUTO;           // default
signer.restUrl = "https://api.qore.host";             // needed for vladi / diana
PqcDx.migrateToHybrid(signer, broadcaster, qor, null).send(messages);
```

The same per-network rule applies to the other two post-quantum payloads, which
`SignBytes` also builds: key migration (`SignBytes.migration`, v1 ASCII
`qorechain-key-migration:chain=…:from=…:to=…:account=…:height=…` / v2
`"qorechain-key-migration-v2"` binding both public keys) and bridge attestations
(`SignBytes.bridge`, v1 `chain|eventType|operationId|txHash|amount|asset` / v2
`"qorechain-bridge-attestation-v2"` with BE64-length-prefixed fields led by the
chain id). `SignBytes.versionFor(chainId, appliedHeight)` is the pure decision
function; `SignBytes.isHybridVerifyRejection` detects the refusal.

`HybridTx.frame(b0, auth)` (which always built v1) is removed in v0.8.0; use
`HybridTx.frame(version, chainId, b0, auth)`.

## Several signers with different post-quantum keys

**From chain v3.3.0 a transaction carries at most one post-quantum signature.**
`MultiSignerHybridTx` refuses signers holding two or more different keys with
`MultiSignerHybridTx.PqcSingleHybridExtensionException` (kind
`pqc_single_hybrid_extension`); send one transaction per post-quantum signer, or
use a post-quantum multisig account. Signers that share one key still build as
below. The rest of this section describes the multi-key form accepted below v3.3.0.

A transaction whose signers hold different registered post-quantum keys
carries one hybrid signature per distinct key, in the order each key first
appears among the signers. Every key signs the same hybrid sign-bytes, no
extension carries a public key, and each signer still adds its own classical
signature. The network must have the multi-signer support switched on
(protocol feature `pqc-hybrid-multi-signer`); with a single distinct key the
result is exactly the transaction `HybridTx.buildHybridTx` builds. A signer
without a post-quantum key is refused unless `allowKeylessSigners` is set for
a network in the optional hybrid mode.

```java
MultiSignerHybridTx.Options o = new MultiSignerHybridTx.Options();
// In the transaction's signer order.
o.signers = List.of(
    new MultiSignerHybridTx.Signer(alice.privateKey, alice.publicKey, 12, 4, alicePqc),
    new MultiSignerHybridTx.Signer(bob.privateKey, bob.publicKey, 31, 0, bobPqc));
o.messages = List.of(msgFromAlice, msgFromBob);
o.fee = StdFee.of("uqor", "60000", "400000");
o.chainId = "qorechain-vladi";
o.signBytesVersion = SignBytes.Version.V2;
byte[] txBytes = MultiSignerHybridTx.build(o).txRawBytes;
```

For distributed signing: `MultiSignerHybridTx.authInfo`, then
`MultiSignerHybridTx.signBytes` (the bytes every key signs and the ordered
distinct keys), each key holder signs with `Pqc.pqcSign`,
`MultiSignerHybridTx.attachSignatures` (checks count, order and that each
signature verifies) returns the final body, and each signer signs it with
`MultiSignerHybridTx.signDirect`.

With `o.restUrl` set (and each `Signer.address`), `MultiSignerHybridTx.build`
first checks that every signer's key is the one the network has registered for
its address and refuses otherwise, naming the signer (`o.checkRegisteredKeys =
false` skips it); the distributed flow runs the same check with
`MultiSignerHybridTx.checkRegisteredKeys`.

## EVM authorisation window (0.8.2 / chain v3.2.0)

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

A window is opened by an ordinary Cosmos-lane message travelling the normal
hybrid signing path, so the classical key alone can never open one. That is the
point of the design: an EVM wallet keeps working unmodified *inside* a window.

```java
import io.github.qorechain.evm.EvmWindow;
import io.github.qorechain.evm.EvmWindowIssue;
import io.github.qorechain.evm.EvmWindowStatus;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.query.RestClient;

// 1. Authorise: 300 blocks, at most 5 transactions, at most 2,000,000 uqor,
//    plain QOR transfers only.
TypedMessage open = EvmWindow.open(sender, 300, 5, "2000000", EvmWindow.scope().nativeOnly());
// … hybrid-sign and broadcast `open` like any other message …

// 2. Read the status (200 with found:false when there is none, so polling is safe).
RestClient rest = new RestClient("https://api-testnet.qore.host");
EvmWindowStatus status = rest.evmWindow(sender);
System.out.println(status.found + " " + status.live + " " + status.remainingValue);

// 3. Revoke early (takes effect in the same block).
TypedMessage close = EvmWindow.close(sender);
```

`EvmWindow.open` / `close` check the chain's `ValidateBasic` bounds locally and
throw `IllegalArgumentException` naming the bound, so a wrong value costs
nothing: `blocks` in 1..`EvmWindow.MAX_BLOCKS` (17280), `maxTxs` in
1..`EvmWindow.MAX_TXS` (1000), `maxValue` a positive integer amount of uqor.
**Every field is required** - the chain refuses a missing one rather than
defaulting it.

**A window must carry a scope.** `EvmWindow.scope().nativeOnly()` admits plain
QOR transfers only; `EvmWindow.scope().allowedTargets(list)` (up to
`EvmWindow.MAX_TARGETS` `0x` addresses, no duplicates) admits only those
recipients and no contract creation. A window with neither lets the classical
key call any contract with any calldata, and deploy contracts, until it runs
out, so `EvmWindow.open` (and `openMessage`, `openScoped`, `openWithPolicy`)
build one only from `EvmWindow.scope().unscoped()` (not sent), and refuse
`unscoped()` together with a scope. `EvmWindow.requireScope` checks the rule on
its own.

`QorechainMessages.pqc.openEvmWindow` / `closeEvmWindow` are the plain
composers for a message you built yourself (no checks: an open message without
`native_only` or `allowed_targets` is an unscoped window), and both type URLs
are in the registry like every other pqc message.

`EvmWindowStatus` keeps every number exact: counters are `long`, and
`maxValue` / `usedValue` / `remainingValue` are `BigInteger` (`cosmos.Int`) -
never `double`, which truncates above 2^53. `EvmWindowStatus.parse(json)` decodes
a body you fetched yourself, and `EvmWindowStatus.of(QueryEVMWindowResponse)`
adapts the protobuf answer.

Refusals are classified by `EvmWindowIssue.classify(throwable)` (or
`classify(code, codespace, text)`), which returns `NO_WINDOW` (`pqc` 26),
`EXHAUSTED` (27), `INVALID` (28) or `NO_PQC_KEY` - the *other* state code 28
carries, kept separate because the remedy differs: register a key first, rather
than open a window. Over the EVM JSON-RPC the refusal arrives as a broadcast
error carrying the chain's text and no codespace, so the classifier matches on
the text too. `issue.remedy()` is the line a wallet can show.

**There is deliberately no automatic opening.** Nothing in the SDK silently
opens a window before a send: a window is an explicit authorisation the user
makes.

### Three traps

1. **Ordering.** QoreChain unifies the identity, so the Cosmos sequence **is**
   the EVM nonce - and opening a window advances it (measured: nonce 2 before,
   3 after). The order is: **open the window, then read the nonce, then sign the
   EVM transaction.** Signing first gives `nonce too low`.
2. **`maxValue` bounds value *plus* fees.** It counts the transferred value AND
   the maximum fee each admitted transaction could pay (gas limit × gas fee
   cap), because the holder of the classical key sets the gas price and a
   value-only bound would leave the account drainable through fees. Measured on
   the testnet: a 1,000 uqor transfer with a 21,000 gas limit at 112.5 gwei
   consumed **3,363 uqor** of the window. wei→uqor rounds **up**, so a series of
   sub-uqor transfers cannot drain a window that never appears to move.
3. **Never print "about 24 hours" for 17280 blocks.** The chain constant says so
   at 5s blocks, but no QoreChain network runs at 5s: the testnet is at ~1.03 s
   (≈ 5 hours) and mainnet at ~3.1 s (≈ 15 hours). Say "up to 17280 blocks", or
   compute the duration from the chain's recent block time.

### Two other v3.2.0 rules worth knowing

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

## Staking tiers (v0.10.0, chain v3.2.4)

Lock part of an existing delegation for 3, 6 or 12 months for a bonus on top
of the staking reward. Running a light node or a validator adds to it, up to a
total cap; leaving early burns a penalty and forfeits the bonus. The terms are
governance parameters: read them rather than hard-coding them.

A lock needs an existing delegation to the validator. The Java SDK does not
ship the standard staking messages (`MsgDelegate`, `MsgUndelegate`): build
them with the Cosmos SDK protobuf classes of your choice and send them
through the same hybrid path as any other message.

```java
import io.github.qorechain.messages.QorechainMessages;
import io.github.qorechain.messages.TypedMessage;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.stakingtier.StakingTier;

RestClient rest = new RestClient("https://api.qore.host");
StakingTier.Params params = StakingTier.fetchParams(rest);
// params.lockTiers: months 3 at bonusBps 150, months 6 at bonusBps 300, …

// Throws IllegalArgumentException, before signing, for a term other than 3/6/12
// or an amount that is not a positive integer in base units.
TypedMessage lock = QorechainMessages.stakingtier.lockDelegation(
        qorechain.stakingtier.v1.Tx.MsgLockDelegation.newBuilder()
                .setDelegator(delegator).setValidator(validator)
                .setAmount("10000000").setMonths(3)
                .build());
// …sign and broadcast it like any other message.

StakingTier.Locks locks = StakingTier.fetchLocks(rest, delegator); // locks.locks, locks.claimable
TypedMessage claim = QorechainMessages.stakingtier.claimBonus(
        qorechain.stakingtier.v1.Tx.MsgClaimBonus.newBuilder().setHolder(delegator).build());
TypedMessage unlock = QorechainMessages.stakingtier.unlockEarly(
        qorechain.stakingtier.v1.Tx.MsgUnlockEarly.newBuilder()
                .setDelegator(delegator).setLockId(locks.locks.get(0).id).build());
```

`QorechainMessages.stakingtier.lockDelegation` runs
`StakingTier.validateLockDelegation`, which refuses a term other than 3, 6 or 12
(`StakingTier.STAKING_LOCK_MONTHS`) and an amount that is not a positive integer
in base units. A locked delegation cannot be undelegated or redelegated until
the lock ends (`stakingtier` code 13, kind `stakingtier_stake_locked`).
`StakingTier.fetchPool(rest)` reads the bonus pool.

A refusal that arrives as text only, with no code (a failed simulation reports
the module's message alone), decodes with `TxError.decode(0, null, text, null)`:
it is named from the chain's registered error descriptions, so "...: no bonus
to claim" is codespace `stakingtier`, code 12, kind `stakingtier_nothing_to_claim`.

## Network reads added in chain v3.2.4

```java
import io.github.qorechain.networks.Networks;
import io.github.qorechain.pqc.PqcDx;
import io.github.qorechain.query.ProtocolFeatures;
import io.github.qorechain.query.RestClient;
import io.github.qorechain.tx.Authenticator;

RestClient rest = new RestClient(Networks.get("mainnet").endpoints.rest);

// The nonce a linked authenticator key must sign next (MsgExecuteEVM / MsgExecuteCosmos).
Authenticator.AuthNonce n = Authenticator.fetchAuthNonce(rest, address, pubkey); // n.nonce, n.linked

// Which consensus rules the network enforces today, by name.
boolean on = ProtocolFeatures.isEnabled(rest, "pqc-sign-bytes-v2");
ProtocolFeatures features = ProtocolFeatures.fetch(rest); // features.features, features.height

// Whether the account's PQC key was proven by a proof of possession (null when not reported).
Boolean proven = PqcDx.fetchPqcStatus(Networks.get("mainnet").endpoints.rest, address).possessionProven;
```

## Unified eth-native wallet (v0.6.0)

One `eth_secp256k1` key = ONE 20-byte identity rendered three ways - `qor1…`
(bech32), `0x…` (EIP-55), and SVM base58 (the 20 bytes right-padded with 12 zero
bytes to 32). A deposit to any of the three lands in the **same** balance, and the
key spends on **all** lanes. `UnifiedAccounts.deriveUnifiedAccount` uses the
Ethereum HD path (`m/44'/60'/0'/0/{index}`); `UnifiedAccounts.unifiedAccountFromSeed`
builds one directly from a 32-byte secret (see "Seed-derived accounts and PQC
recovery codes" below). `UnifiedAccounts.addressesFrom20` /
`UnifiedAccounts.qoreAddresses` convert between the three encodings. The legacy
coin-type-118 `Accounts.deriveNativeAccount` still works (additive).

Native-lane signing over the eth key: `SignEth.signClassicalEth` is a classical
secp256k1 signature over `keccak256(SignDoc)` with pubkey type
`/cosmos.evm.crypto.v1.ethsecp256k1.PubKey`; `SignEth.signHybridEth` adds the
ML-DSA-87 post-quantum signature. Account parsing accepts eth_secp256k1 public keys.

```java
import io.github.qorechain.accounts.UnifiedAccounts;
import io.github.qorechain.accounts.UnifiedAccounts.UnifiedAccount;
import io.github.qorechain.tx.SignBytes;
import io.github.qorechain.tx.SignBytesResolver;
import io.github.qorechain.tx.SignEth;

UnifiedAccount account = UnifiedAccounts.deriveUnifiedAccount(mnemonic, 0);
account.cosmos; // "qor1…" - QoreChain Native lane
account.evm;    // "0x…" - EIP-55 checksummed
account.svm;    // "<base58>" - 20 bytes + 12 zero pad

// Sign a QoreChain Native tx from the unified eth key (hybrid PQC path).
SignEth.Options opts = new SignEth.Options();
opts.messages = messages;
opts.secp256k1PrivateKey = account.privateKey;
opts.secp256k1PublicKey = account.publicKey;
opts.pqcKeypair = account.pqc;
opts.chainId = "qorechain-vladi";
opts.accountNumber = accountNumber;
opts.sequence = sequence;
opts.fee = fee;
// The form this network verifies (see "Hybrid sign-bytes v1 / v2" above).
opts.signBytesVersion =
        SignBytesResolver.shared().resolve(SignBytes.Mode.AUTO, opts.chainId, "https://api.qore.host");
SignEth.Built built = SignEth.signHybridEth(opts);
```

> **Removed in v0.8.0 - `unifiedAccountFromPhantomSignature` now throws.** It
> derived the account's spend key from a wallet signature. A wallet signature is a
> bearer secret - any page can ask the wallet for it - so whoever obtained it
> controlled the account. To let an external wallet key act for an account, use the
> **authenticator lanes** below: register the key with `MsgRegisterAuthenticator`
> and spend via `MsgExecuteCosmos` / `MsgExecuteEVM`. Any account previously
> derived this way must be treated as exposed - move its funds.
>
> The seed passed to `UnifiedAccounts.unifiedAccountFromSeed` **is** the private
> key: it must be real secret entropy, never a wallet signature or any value a
> third party can request.

### Seed-derived accounts and PQC recovery codes (v0.13.0)

Because the seed is the classical secp256k1 private key, the PQC key of a
seed-derived account now needs a second, independent secret.
`unifiedAccountFromSeed(seed32, opts)` takes a `SeedPqcOptions` that sets exactly
one of:

- `recoveryCode`: a `QRC1-...` recovery code (56 Crockford base32 characters in
  14 groups of 4, with a checksum that catches a mistyped character);
- `pqcSecret`: 32 raw bytes of independent secret entropy (gives the same key as
  the recovery code for those bytes);
- `legacySeedDerivation(true)`: the derivation used before 0.13.0. Use it only to
  recover the PQC key of an account created before 0.13.0, so you can rotate it
  (MsgRotatePQCKey) to a key from a recovery code; never for new accounts.

No option, or more than one, throws `IllegalArgumentException`, and so does a
PQC secret that is byte-identical to the seed. The one-argument
form is gone. The mnemonic path (`deriveUnifiedAccount`) is unchanged.

```java
import io.github.qorechain.accounts.PqcRecovery;
import io.github.qorechain.accounts.UnifiedAccounts;
import io.github.qorechain.accounts.UnifiedAccounts.SeedPqcOptions;

// New account: generate a recovery code once and have the user write it down.
// Never store it next to the seed.
String code = PqcRecovery.generatePqcRecoveryCode(); // "QRC1-XXXX-...-XXXX"
UnifiedAccount account =
        UnifiedAccounts.unifiedAccountFromSeed(seed32, SeedPqcOptions.withRecoveryCode(code));

// Helpers.
boolean ok = PqcRecovery.isValidRecoveryCode(typedByUser); // case, spaces, O/I/L tolerated
PqcKeypair pqc = PqcRecovery.pqcKeyFromRecoveryCode(code, account.cosmos);
String fromBytes = PqcRecovery.pqcRecoveryCodeFromSecret(secret32); // apps holding 32 bytes

// Account created before 0.13.0: recover the old PQC key to rotate it.
UnifiedAccount old = UnifiedAccounts.unifiedAccountFromSeed(seed32, SeedPqcOptions.legacy());
```

See the [unified-wallet](https://github.com/qorechain/qorechain-sdk/blob/main/docs/docs/guides/unified-wallet.md) guide.

## Authenticator lanes (v0.7.0 / chain v3.1.85)

A linked external key - a Phantom **ed25519** key, or a MetaMask **secp256k1**
key bound **by address** - spends from the ONE canonical PQC account through a
**relayer** that submits the tx and pays the fee (its own hybrid-PQC signature
satisfies the ante). The external key **never produces an ML-DSA co-signature**;
its signature over the domain-separated, replay-bound sign-bytes **is** the
authorization, under least-privilege, spending-limit and revocable terms
enforced on-chain.

Three messages carry the lanes:

- `MsgExecuteEVM` (`/qorechain.abstractaccount.v1.MsgExecuteEVM`) - built by
  `Authenticator.executeEvmMsg`
- `MsgExecuteCosmos` (`/qorechain.abstractaccount.v1.MsgExecuteCosmos`) - built
  by `Authenticator.executeCosmosMsg`
- `MsgRotatePQCKey` (`/qorechain.pqc.v1.MsgRotatePQCKey`) - composer
  `QorechainMessages.pqc.rotatePqcKey`

**Sign-bytes helpers** rebuild the exact digest the chain re-derives:
`Authenticator.evmAuthSignBytes` / `Authenticator.cosmosAuthSignBytes` (32-byte
SHA-256 digests) and `Authenticator.rotationSignBytes` (the domain-separated
string both keys sign).

A linked key signs either that digest or a readable text that ends with it; the
network decides and refuses the other form. `Authorization.isReadable` asks it for your
key; when true, sign `Authorization.cosmosText` or
`Authorization.evmText` (a MetaMask key with EIP-191 `personal_sign`). On
the testnet this applies to keys linked by a 20-byte Ethereum address.

**NONCE semantics:**

- `MsgExecuteEVM.nonce` = the linked key's **authenticator sequence**: a counter the
  chain keeps in its state for each `(account, linked key)`, starting at 0 and
  incremented by every successful execution. It is **not** the account's EVM
  nonce (`eth_getTransactionCount`). Read it with
  `Authenticator.fetchAuthNonce(rest, address, pubkey)` (chain v3.2.4, see
  "Network reads added in chain v3.2.4"): 0 for a newly linked key, +1 after
  each execution the chain accepts; abstractaccount code 11 means the value you
  sent is not the chain's.
- `MsgExecuteCosmos.nonce` = the **per-authenticator sequence** for
  `(account, pubkey)`: the same kind of counter, kept per linked key.

**Permission taxonomy & errors.** Query the on-chain permission schema with
`new AbstractAccountQueryClient(url).permissionSchema()` and compare an action to
it before submitting. `TxError.decode` surfaces the lane failures - codespace
`abstractaccount`: `5` SpendingLimitExceeded, `6` SessionKeyExpired, `10`
PermissionDenied, `11` AuthenticatorReplay; codespace `pqc`: `21`
HybridVerifyFailed.

**Key rotation.** `Authenticator.rotatePqcKeyMsgFromMnemonic` migrates a legacy
`shake256(mnemonic)` key to the canonical, address-bound key (dual-signs over
`rotationSignBytes`); `Authenticator.derivePqcLegacy` re-derives the old key for
the old-key half.

```java
import io.github.qorechain.tx.Authenticator;
import io.github.qorechain.messages.TypedMessage;

// Phantom ed25519 authenticator authorizes an EVM spend from the canonical
// account; the relayer broadcasts and pays. nonce = the account's CURRENT EVM
// nonce (relayer != owner -> no +1).
byte[] digest = Authenticator.evmAuthSignBytes(
        "qorechain-diana", "qor1canonical…", phantomPubkey, // 32-byte ed25519
        "0xRecipient…", "1000000000000000000",              // 1 QOR in aqor (wei)
        new byte[0], currentEvmNonce);
byte[] signature = phantomSign(digest); // your wallet signs the raw 32 bytes
TypedMessage execMsg = Authenticator.executeEvmMsg(
        "qor1relayer…", "qor1canonical…", "ed25519", phantomPubkey, signature,
        "0xRecipient…", "1000000000000000000", new byte[0], 100000L, currentEvmNonce);

// Migrate a legacy shake256(mnemonic) key to the address-bound key.
Authenticator.RotationResult rotation =
        Authenticator.rotatePqcKeyMsgFromMnemonic("qor1canonical…", mnemonic, "qorechain-diana");
TypedMessage rotateMsg = rotation.msg; // broadcast BY the account, hybrid-cosigned
```

### Account created from a phrase typed differently

The PQC key is derived from the canonical phrase (NFKD, lower case, single
spaces). Earlier releases hashed the phrase exactly as typed, so an account created
from a phrase with extra spaces, tabs or upper case may have a different PQC key
registered; `ensurePqcRegistered` then throws `PqcKeyMismatchException`. Ask
`Authenticator.detectPqcDerivation` which key the chain holds and, for
`RAW_SPELLING`, rotate with `Authenticator.rotatePqcKeyMsgFromRawSpelling` (it
refuses a phrase that is already canonical). The canonical PQC key does not depend
on a BIP-39 passphrase: the SDK takes none.

```java
byte[] registered = keyOnChain; // the account's PQC public key, read from the chain
Authenticator.PqcDerivation d =
        Authenticator.detectPqcDerivation(registered, "qor1…", phraseAsTyped);
if (d == Authenticator.PqcDerivation.RAW_SPELLING) {
    Authenticator.RotationResult r =
            Authenticator.rotatePqcKeyMsgFromRawSpelling("qor1…", phraseAsTyped, chainId);
    // broadcast r.msg BY the account, hybrid-cosigned with r.oldKeypair
}
```

### The two PQC derivation rules and the key resolver

An account's ML-DSA-87 key comes from its recovery phrase by one of two official
rules (`io.github.qorechain.tx.PqcRules`). In both, the address is the account's
lower-case `qor1` address (an upper-case or `0x` form is read as its `qor1` form),
the phrase is the canonical BIP-39 spelling and the generation `n` is written in
decimal.

- **Rule 1, the phrase rule** (`PqcRules.derivePqcPhraseRule(account, phrase, n)`):
  generation 0 is `SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)`, the
  same key as `Authenticator.derivePqcCanonical`; generations 1 to 32 are
  `SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)`.
- **Rule 2, the path rule** (`PqcRules.derivePqcPathRule(account, phrase, accountIndex, n)`):
  the BIP-32 secp256k1 node `m/44'/118'/0'/20561'/i'` (all hardened, empty BIP-39
  passphrase, `PqcRules.pqcPathRuleHdPath(i)`) gives a 32-byte private key `k`
  (`PqcRules.pqcPathRuleNodeKey`), and the seed is
  `SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || k, 32)`
  for generations 0 to 32. A wallet that holds only the node key uses
  `PqcRules.derivePqcPathRuleFromNodeKey(account, k, n)`.
- Rule 2 is defined only for the address of the classical key `m/44'/118'/0'/0/i`,
  in Cosmos form or eth-style form.
- Two older kinds of key are recognised but never created: the legacy key,
  `SHAKE-256(phrase as stored, 32)`, and the raw-spelling keys, rule 1 generations 0
  to 32 over the phrase exactly as stored (generation 0 is
  `Authenticator.derivePqcRawSpelling`). Both still need a phrase that is valid
  BIP-39 once put in canonical form.

`PqcRules.derivePqcKeyByRule(account, phrase, match, accountIndex)` derives the key
of one `PqcKeyRuleMatch(rule, generation)`. `PqcRules.pqcKeySearchOrder()` lists
the official order: phrase rule 0, phrase rule 1 to 32, path rule 0 to 32, legacy,
raw-spelling 0 to 32 (100 candidates). The resolver tries the path rule only when
the address is the `m/44'/118'/0'/0/i` address (Cosmos or eth-style form) at the
account index given, and the raw-spelling keys only when the phrase as given is not
already in canonical form.

Rotation continues within the rule of the current key:
`PqcRules.nextPqcKeyRotation(current)` moves phrase `n` to phrase `n + 1` and path
`n` to path `n + 1`, a legacy key to phrase rule generation 0, and a raw-spelling
key `n` to phrase rule generation `n`.
`PqcRules.derivePqcNextRotation(account, phrase, current, accountIndex)` returns the
next rule, generation and keypair. Generation 32 is the last one: past it both throw
`PqcGenerationExhaustedException` (kind `pqc_generation_exhausted`, with `rule` and
`generation`), and there is no wrap-around. Move the funds to a new account with a
new recovery phrase instead.

To sign for an account, find which candidate is the registered key.
`PqcRules.resolvePqcKey(rest, address, phrase)` reads
`GET {rest}/qorechain/pqc/v1/account/{address}`, tries the candidates in that order
and returns the `rule`, `generation` and `keypair` of the first match. It throws
`PqcKeyNotFoundException` (kind `pqc_key_not_found`) with reason `no-match` when no
candidate matches and `not-registered` when the account has no key; do not sign in
either case. An unreadable answer is retried once, then thrown as an
`IllegalStateException`, never read as "not registered". The message never contains
the phrase. `PqcRules.resolvePqcKeyOffline(address, phrase, registeredPublicKey)`
does the same search with a key you already hold.

**Account index.** `resolvePqcKey` and `resolvePqcKeyOffline` use the `accountIndex`
of `ResolveOptions` (default 0) and do not search other indexes: pass the index the
address was derived at. When nothing matches and the address is not derived from the
phrase at that index (neither the `m/44'/118'/0'/0/i` address in Cosmos or eth-style
form nor the eth-native `m/44'/60'/0'/0/i` address), they throw
`PqcAccountIndexMismatchException` (kind `pqc_account_index_mismatch`, with
`accountIndex`), a subclass of `PqcKeyNotFoundException`. A wallet that does not know
the index may try a range of indexes itself (for example 0 to 99); the SDK does not.

```java
import io.github.qorechain.pqc.PqcKeypair;
import io.github.qorechain.tx.PqcRules;
import java.util.concurrent.ConcurrentHashMap;

var cache = new ConcurrentHashMap<String, PqcRules.PqcKeyRuleMatch>();
PqcRules.ResolvedPqcKey key = PqcRules.resolvePqcKey(
        "https://api.qore.host", "qor1…", phrase,
        new PqcRules.ResolveOptions().accountIndex(0).cache(cache));
// key.rule() is PHRASE, PATH or LEGACY; key.generation() is 0..32
PqcKeypair signer = key.keypair();
```

The optional cache keeps only the matched rule and generation per `qor1` address,
never key material. A cached entry is tried first. When the key registered on chain
differs from the cached one (the key was rotated or replaced), or the entry is
malformed, the entry is removed before the full search, and the new match is stored.
The entry is also removed when nothing matches or the account has no key. A custom
`PqcKeyRuleCache` implements `get`, `set` and `remove`.

**Eth-native accounts are not the same everywhere.** The SDK and QoreX create an
eth-native account from the classical key at `m/44'/60'/0'/0/i`. A path-based signer,
such as a hardware wallet, that derives eth-native accounts at `m/44'/118'/0'/0/i`
with an eth-style address gives a different account for the same phrase, and neither
can be opened in the other wallet. Cosmos-kind accounts (`m/44'/118'/0'/0/i`, `qor1` address from
RIPEMD160(SHA256(pubkey))) are the same in all of them. The path rule's node
`m/44'/118'/0'/20561'/i'` does not depend on which kind the account is.

See the [authenticators](https://docs.qorechain.io/sdk/guides/authenticators) guide.

## Regenerating the protobuf classes

The generated protobuf-java classes are **committed**, so consumers need neither
`buf` nor `protoc`. To regenerate after the vendored protos change (requires
`buf` and network access to the public schema registry):

```bash
../../scripts/codegen-java.sh
```

## Publishing to Maven Central (controller only)

Publishing uses the
[`com.vanniktech.maven.publish`](https://github.com/vanniktech/gradle-maven-publish-plugin)
plugin targeting the **Central Portal**. Do **not** commit credentials. The
controller supplies them via `~/.gradle/gradle.properties` or environment, then
runs:

```bash
./gradlew publishAndReleaseToMavenCentral   # or: publishToMavenCentral (no auto-release)
```

Required properties (Gradle property names; the `ORG_GRADLE_PROJECT_<name>` env
form works too):

| Property | Purpose |
| --- | --- |
| `mavenCentralUsername` | Central Portal token username |
| `mavenCentralPassword` | Central Portal token password |
| `signingInMemoryKey` | ASCII-armored PGP private key (in-memory signing) |
| `signingInMemoryKeyPassword` | passphrase for the signing key |

Signing is enabled automatically when a signing key property is present;
`publishToMavenLocal` still succeeds without a key so packaging can be validated.
