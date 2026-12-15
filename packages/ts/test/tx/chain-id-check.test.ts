import { describe, it, expect, vi } from "vitest";
import { SigningStargateClient } from "@cosmjs/stargate";

import { TxClient, type SigningClientLike } from "../../src/tx/builder";
import { directSignerFromPrivateKey } from "../../src/tx/signer-adapter";
import { generatePqcKeypair } from "../../src/accounts/pqc";
import { qorechainRegistry } from "../../src/messages/registry";
import { ChainIdMismatchError } from "../../src/errors";
import { createClient } from "../../src/client";
import * as sdk from "../../src/index";

const SEND = {
  typeUrl: "/cosmos.bank.v1beta1.MsgSend",
  value: { fromAddress: "", toAddress: "qor1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqcqddw5", amount: [{ denom: "uqor", amount: "1" }] },
};
const FEE = { amount: [{ denom: "uqor", amount: "30000" }], gas: "200000" };

async function fakeClient(reported: string) {
  const signer = await directSignerFromPrivateKey(new Uint8Array(32).fill(5), "qor");
  const [{ address }] = await signer.getAccounts();
  const client = {
    simulate: vi.fn(async () => 1),
    signAndBroadcast: vi.fn(async () => ({ code: 0, transactionHash: "CLASSICAL", height: 1, gasUsed: 1n, gasWanted: 1n })),
    signAndBroadcastSync: vi.fn(async () => "SYNC"),
    getChainId: vi.fn(async () => reported),
    getSequence: vi.fn(async () => ({ accountNumber: 7n, sequence: 3n })),
    broadcastTx: vi.fn(async () => ({ code: 0, transactionHash: "HYBRID", height: 9, gasUsed: 2n, gasWanted: 3n })),
    broadcastTxSync: vi.fn(async () => "HYBRIDSYNC"),
    disconnect: vi.fn(),
  };
  return { signer, address, client };
}

describe("ChainIdMismatchError", () => {
  it("is exported, typed and names both chain ids", () => {
    const e = new ChainIdMismatchError("qorechain-vladi", "qorechain-diana");
    expect(e).toBeInstanceOf(Error);
    expect(e).toBeInstanceOf(ChainIdMismatchError);
    expect(e.name).toBe("ChainIdMismatchError");
    expect(e.kind).toBe("chain_id_mismatch");
    expect(e.expected).toBe("qorechain-vladi");
    expect(e.reported).toBe("qorechain-diana");
    expect(e.message).toBe('RPC reports chain id "qorechain-diana", client configured for "qorechain-vladi"');
    expect(sdk.ChainIdMismatchError).toBe(ChainIdMismatchError);
  });
});

describe("TxClient expected chain id", () => {
  it("refuses a classical sign when the node reports another chain", async () => {
    const { address, client } = await fakeClient("qorechain-diana");
    const tx = new TxClient({
      signingClient: client as unknown as SigningClientLike,
      senderAddress: address,
      expectedChainId: "qorechain-vladi",
    });
    await expect(tx.signAndBroadcast([SEND], FEE)).rejects.toBeInstanceOf(ChainIdMismatchError);
    expect(client.signAndBroadcast).not.toHaveBeenCalled();
    await expect(tx.signAndBroadcast([SEND], FEE, "", { mode: "sync" })).rejects.toBeInstanceOf(ChainIdMismatchError);
    expect(client.signAndBroadcastSync).not.toHaveBeenCalled();
  });

  it("refuses a hybrid sign when the node reports another chain", async () => {
    const { signer, address, client } = await fakeClient("qorechain-diana");
    const tx = new TxClient({
      signingClient: client as unknown as SigningClientLike,
      senderAddress: address,
      expectedChainId: "qorechain-vladi",
      hybrid: {
        pqcKeypair: generatePqcKeypair(new Uint8Array(32).fill(1)),
        signer,
        registry: qorechainRegistry(),
        signBytesVersion: "v2",
      },
    });
    await expect(tx.signAndBroadcast([SEND], FEE)).rejects.toThrow(ChainIdMismatchError);
    expect(client.broadcastTx).not.toHaveBeenCalled();
  });

  it("signs when the chain ids match", async () => {
    const { address, client } = await fakeClient("qorechain-vladi");
    const tx = new TxClient({
      signingClient: client as unknown as SigningClientLike,
      senderAddress: address,
      expectedChainId: "qorechain-vladi",
    });
    expect(tx.expectedChainId).toBe("qorechain-vladi");
    await tx.assertChainId();
    const res = await tx.signAndBroadcast([SEND], FEE);
    expect(res.transactionHash).toBe("CLASSICAL");
  });

  it("keeps the old behaviour without an expected chain id", async () => {
    const { address, client } = await fakeClient("anything");
    const tx = new TxClient({ signingClient: client as unknown as SigningClientLike, senderAddress: address });
    expect(tx.expectedChainId).toBeUndefined();
    await expect(tx.signAndBroadcast([SEND], FEE)).resolves.toMatchObject({ transactionHash: "CLASSICAL" });
  });

  it("refuses when the signing client cannot report its chain id", async () => {
    const { address, client } = await fakeClient("x");
    const { getChainId: _drop, ...noChain } = client;
    void _drop;
    const tx = new TxClient({
      signingClient: noChain as unknown as SigningClientLike,
      senderAddress: address,
      expectedChainId: "qorechain-vladi",
    });
    await expect(tx.signAndBroadcast([SEND], FEE)).rejects.toThrow(/cannot report the chain id/);
  });

  it("connect checks the node right away and disconnects on a mismatch", async () => {
    const { signer, client } = await fakeClient("qorechain-diana");
    const spy = vi
      .spyOn(SigningStargateClient, "connectWithSigner")
      .mockResolvedValue(client as unknown as SigningStargateClient);
    await expect(
      TxClient.connect({ rpcEndpoint: "http://node:26657", signer, expectedChainId: "qorechain-vladi" }),
    ).rejects.toBeInstanceOf(ChainIdMismatchError);
    expect(client.disconnect).toHaveBeenCalled();
    spy.mockRestore();
  });

  it("connect passes when the node matches", async () => {
    const { signer, client } = await fakeClient("qorechain-vladi");
    const spy = vi
      .spyOn(SigningStargateClient, "connectWithSigner")
      .mockResolvedValue(client as unknown as SigningStargateClient);
    const tx = await TxClient.connect({ rpcEndpoint: "http://node:26657", signer, expectedChainId: "qorechain-vladi" });
    expect(tx.expectedChainId).toBe("qorechain-vladi");
    spy.mockRestore();
  });
});

describe("createClient().connectTx", () => {
  it("passes the network chain id as the expected chain id", async () => {
    const connectSpy = vi.spyOn(TxClient, "connect").mockResolvedValue({ senderAddress: "qor1abc" } as never);
    const signer = { getAccounts: async () => [] } as never;
    await createClient({ network: "mainnet" }).connectTx(signer);
    expect(connectSpy).toHaveBeenLastCalledWith(expect.objectContaining({ expectedChainId: "qorechain-vladi" }));
    await createClient({ network: "testnet" }).connectTx(signer);
    expect(connectSpy).toHaveBeenLastCalledWith(expect.objectContaining({ expectedChainId: "qorechain-diana" }));
    await createClient({ network: "localnet", chainId: "my-local" }).connectTx(signer);
    expect(connectSpy).toHaveBeenLastCalledWith(expect.objectContaining({ expectedChainId: "my-local" }));
    connectSpy.mockRestore();
  });

  it("lets the caller turn the check off", async () => {
    const connectSpy = vi.spyOn(TxClient, "connect").mockResolvedValue({ senderAddress: "qor1abc" } as never);
    const signer = { getAccounts: async () => [] } as never;
    await createClient({ network: "mainnet" }).connectTx(signer, { checkChainId: false });
    const arg = connectSpy.mock.calls.at(-1)![0];
    expect(arg.expectedChainId).toBeUndefined();
    connectSpy.mockRestore();
  });

  it("connecting with the mainnet config to a testnet node throws the mismatch error", async () => {
    const { signer, client } = await fakeClient("qorechain-diana");
    const spy = vi
      .spyOn(SigningStargateClient, "connectWithSigner")
      .mockResolvedValue(client as unknown as SigningStargateClient);
    const c = createClient({ network: "mainnet", endpoints: { rpc: "https://rpc-testnet.qore.host" } });
    await expect(c.connectTx(signer)).rejects.toBeInstanceOf(ChainIdMismatchError);
    spy.mockRestore();
  });
});
