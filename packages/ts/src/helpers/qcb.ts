/**
 * QCB bridge, user side (chain v3.2.9): start and cancel a withdrawal.
 *
 * Attestor, committee, relayer and governance messages are not offered here.
 * Every bridge message needs the signer's hybrid (post-quantum) signature and a
 * canonical (lower-case) bech32 address. On mainnet in v3.2.9 the outbound
 * path is closed (deposits only); read the route with `client.rest.getQcbRoutes()`
 * and its assets with `getQcbAssets(route)` before withdrawing.
 */

import type { EncodeObject } from "@cosmjs/proto-signing";

import { bridge } from "../messages/qorechain";
import { isValidBech32 } from "../utils/address";

/**
 * Normalise a 32-byte value to the form QoreChain messages carry: 64
 * lower-case hex characters, no `0x`. A 20-byte EVM address is left-padded with
 * 12 zero bytes (`bytes32(uint256(uint160(addr)))`).
 */
export function toQcbHex32(value: string | Uint8Array): string {
  let hex: string;
  if (typeof value === "string") {
    hex = value.trim().replace(/^0x/i, "").toLowerCase();
  } else {
    hex = Array.from(value, (b) => b.toString(16).padStart(2, "0")).join("");
  }
  if (!/^[0-9a-f]*$/.test(hex)) throw new Error(`not hex: ${String(value)}`);
  if (hex.length === 40) hex = hex.padStart(64, "0");
  if (hex.length !== 64) throw new Error(`expected 32 bytes (or a 20-byte EVM address), got ${hex.length / 2} bytes`);
  return hex;
}

function canonicalSender(addr: string, what: string): string {
  if (!addr || addr !== addr.toLowerCase() || !isValidBech32(addr)) {
    throw new Error(`${what} must be a canonical (lower-case) bech32 address`);
  }
  return addr;
}

/** `MsgQCBWithdraw` parameters. */
export interface QcbWithdrawParams {
  sender: string;
  /** The route name, e.g. `ethereum`, `base`, `bsc`, `solana`. */
  route: string;
  /** The asset's token id on the counterparty chain (hex32 or a 20-byte EVM address). */
  token: string | Uint8Array;
  /** The receiving account on the counterparty chain (hex32, a 20-byte EVM address, or 32 raw bytes for Solana). */
  recipient: string | Uint8Array;
  /** The released amount in the asset's base units, fee excluded. */
  amount: bigint | number | string;
}

/** Build `MsgQCBWithdraw`, checking the formats the chain enforces. */
export function qcbWithdrawMsg(p: QcbWithdrawParams): EncodeObject {
  const amount = BigInt(p.amount);
  if (amount <= 0n) throw new Error("amount must be positive");
  if (!p.route) throw new Error("route is required");
  return bridge.qcbWithdraw({
    sender: canonicalSender(p.sender, "sender"),
    route: p.route,
    token: toQcbHex32(p.token),
    recipient: toQcbHex32(p.recipient),
    amount: amount.toString(),
  });
}

/**
 * Build `MsgQCBCancelWithdrawal`. The withdrawal's sender may cancel only while
 * it is `pending`; the escrow is then refunded.
 */
export function qcbCancelWithdrawalMsg(signer: string, subject: string | Uint8Array): EncodeObject {
  return bridge.qcbCancelWithdrawal({ signer: canonicalSender(signer, "signer"), subject: toQcbHex32(subject) });
}
