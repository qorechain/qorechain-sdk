/**
 * The readable authorization a linked browser-wallet key signs.
 *
 * Networks differ in what a linked key signs to authorise a `MsgExecuteCosmos`
 * or a `MsgExecuteEVM`: the 32-byte digest, or a text that names the action, the
 * chain, the account and the details and ends with that digest. Where the text
 * is required the bare digest is refused. A 33-byte secp256k1 key always signs
 * the digest.
 */

import { keccak_256 } from "@noble/hashes/sha3";

import { lookupProtocolFeature } from "../pqc/protocol-features";
import type { FetchLike } from "../query/http";

/** The first line of every readable authorization. */
export const AUTHORIZATION_TEXT_HEADER = "QoreChain authorization v1";
/** The switch under which a 20-byte address key (MetaMask) signs the text. */
export const AA_ETH_SIGN_READABLE_FEATURE = "aa-eth-sign-typed";
/** The switch under which an ed25519 key (Phantom) signs the text. */
export const AA_ED25519_SIGN_READABLE_FEATURE = "aa-ed25519-sign-readable";

/** What a linked key signs: the readable text, or the bare 32-byte digest. */
export type AuthorizationForm = "readable" | "digest";

/** The action and its detail lines, `[name, value]`, in order. */
export interface AuthorizationView {
  action: string;
  details: [string, string][];
}

function hex(b: Uint8Array): string {
  let s = "";
  for (const x of b) s += x.toString(16).padStart(2, "0");
  return s;
}

/** Wei as `<QOR> QOR (<wei> wei)`, e.g. `1.5 QOR (1500000000000000000 wei)`. */
export function formatWeiAsQor(value: string | number | bigint): string {
  const wei = BigInt(value === "" ? 0 : value);
  if (wei < 0n) throw new Error("value must not be negative");
  const one = 10n ** 18n;
  const frac = (wei % one).toString().padStart(18, "0").replace(/0+$/, "");
  return `${wei / one}${frac ? `.${frac}` : ""} QOR (${wei} wei)`;
}

/** What is shown for a `MsgExecuteCosmos`. `amount` is the canonical coins string. */
export function cosmosAuthorizationView(p: { to: string; amount: string; nonce: number | bigint }): AuthorizationView {
  return { action: "send", details: [["to", p.to], ["amount", p.amount], ["nonce", BigInt(p.nonce).toString()]] };
}

/** What is shown for a `MsgExecuteEVM`. `to` is the message's string, empty for a deploy. */
export function evmAuthorizationView(p: {
  to?: string;
  value?: string;
  data?: Uint8Array;
  gasLimit: number | bigint;
  nonce: number | bigint;
}): AuthorizationView {
  const { to = "", value = "0", data = new Uint8Array(0) } = p;
  return {
    action: to === "" ? "evm deploy" : "evm call",
    details: [
      ["to", to === "" ? "none (contract creation)" : to],
      ["value", formatWeiAsQor(value)],
      ["data", data.length === 0 ? "none" : `${data.length} bytes, starts 0x${hex(data.slice(0, 4))}`],
      ["gas limit", BigInt(p.gasLimit).toString()],
      ["nonce", BigInt(p.nonce).toString()],
    ],
  };
}

/**
 * The readable authorization, byte for byte as the chain rebuilds it: lines
 * joined by one newline, none at the end, the digest last. `account` is the
 * account the key is linked to.
 */
export function authorizationText(p: {
  view: AuthorizationView;
  chainId: string;
  account: string;
  digest: Uint8Array;
}): string {
  if (p.digest.length !== 32) throw new Error(`digest must be 32 bytes, got ${p.digest.length}`);
  return [
    AUTHORIZATION_TEXT_HEADER,
    `action: ${p.view.action}`,
    `chain: ${p.chainId}`,
    `account: ${p.account}`,
    ...p.view.details.map(([name, value]) => `${name}: ${value}`),
    `digest: 0x${hex(p.digest)}`,
  ].join("\n");
}

/**
 * The EIP-712 domain of the readable authorization: no `chainId`, since the
 * chain id is a field of the message (a wallet signs it on any network).
 */
export const AUTHORIZATION_TYPED_DATA_DOMAIN = { name: "QoreChain", version: "1" } as const;

/** The inputs of {@link authorizationTypedData} and {@link authorizationTypedDataHash}. */
export interface AuthorizationTypedDataInput {
  view: AuthorizationView;
  chainId: string;
  /** The account the key is linked to. */
  account: string;
  /** The 32-byte authorization digest. */
  digest: Uint8Array;
}

/** The `eth_signTypedData_v4` request body for the readable authorization. */
export interface AuthorizationTypedData {
  types: {
    EIP712Domain: { name: string; type: string }[];
    QoreChainAuthorization: { name: string; type: string }[];
  };
  domain: { name: "QoreChain"; version: "1" };
  primaryType: "QoreChainAuthorization";
  message: { action: string; chain: string; account: string; details: string; digest: `0x${string}` };
}

function detailsText(view: AuthorizationView): string {
  return view.details.map(([name, value]) => `${name}: ${value}`).join("\n");
}

/**
 * The readable authorization as EIP-712 typed data, for a 20-byte address key
 * (MetaMask) that signs with `eth_signTypedData_v4` instead of
 * `personal_sign` the text of {@link authorizationText}. The network accepts
 * either form for such a key:
 *
 * `QoreChainAuthorization(string action,string chain,string account,string details,bytes32 digest)`,
 * domain `{ name: "QoreChain", version: "1" }`, `details` = the detail lines
 * joined by one newline.
 *
 * Pass `JSON.stringify(typedData)` as the second parameter of
 * `eth_signTypedData_v4`; the 65-byte answer is the linked key's signature.
 */
export function authorizationTypedData(p: AuthorizationTypedDataInput): AuthorizationTypedData {
  if (p.digest.length !== 32) throw new Error(`digest must be 32 bytes, got ${p.digest.length}`);
  return {
    types: {
      EIP712Domain: [
        { name: "name", type: "string" },
        { name: "version", type: "string" },
      ],
      QoreChainAuthorization: [
        { name: "action", type: "string" },
        { name: "chain", type: "string" },
        { name: "account", type: "string" },
        { name: "details", type: "string" },
        { name: "digest", type: "bytes32" },
      ],
    },
    domain: { ...AUTHORIZATION_TYPED_DATA_DOMAIN },
    primaryType: "QoreChainAuthorization",
    message: {
      action: p.view.action,
      chain: p.chainId,
      account: p.account,
      details: detailsText(p.view),
      digest: `0x${hex(p.digest)}`,
    },
  };
}

/**
 * The 32-byte hash `eth_signTypedData_v4` signs for
 * {@link authorizationTypedData}: `keccak256(0x1901 ‖ domainSeparator ‖
 * hashStruct(message))`, as the network computes it.
 */
export function authorizationTypedDataHash(p: AuthorizationTypedDataInput): Uint8Array {
  if (p.digest.length !== 32) throw new Error(`digest must be 32 bytes, got ${p.digest.length}`);
  const enc = new TextEncoder();
  const k = (s: string) => keccak_256(enc.encode(s));
  const cat = (...parts: Uint8Array[]) => {
    const out = new Uint8Array(parts.reduce((n, x) => n + x.length, 0));
    let at = 0;
    for (const x of parts) {
      out.set(x, at);
      at += x.length;
    }
    return out;
  };
  const domain = keccak_256(
    cat(k("EIP712Domain(string name,string version)"), k(AUTHORIZATION_TYPED_DATA_DOMAIN.name), k(AUTHORIZATION_TYPED_DATA_DOMAIN.version)),
  );
  const struct = keccak_256(
    cat(
      k("QoreChainAuthorization(string action,string chain,string account,string details,bytes32 digest)"),
      k(p.view.action),
      k(p.chainId),
      k(p.account),
      k(detailsText(p.view)),
      p.digest,
    ),
  );
  return keccak_256(cat(Uint8Array.from([0x19, 0x01]), domain, struct));
}

/**
 * What the network asks this linked key to sign: `"readable"` when its switch is
 * enabled, `"digest"` when it is off or the network does not list it.
 *
 * @throws `ProtocolFeaturesUnavailableError` when the network could not be
 *   asked: the other form is refused, so nothing is guessed.
 */
export async function resolveAuthorizationForm(opts: {
  rest: string;
  scheme: "ed25519" | "secp256k1";
  pubkey: Uint8Array;
  fetch?: FetchLike;
}): Promise<AuthorizationForm> {
  const n = opts.pubkey.length;
  if (opts.scheme === "secp256k1" && n === 33) return "digest";
  let name: string;
  if (opts.scheme === "ed25519" && n === 32) name = AA_ED25519_SIGN_READABLE_FEATURE;
  else if (opts.scheme === "secp256k1" && n === 20) name = AA_ETH_SIGN_READABLE_FEATURE;
  else throw new Error(`unknown linked key: scheme ${opts.scheme}, ${n} bytes`);
  return (await lookupProtocolFeature({ rest: opts.rest, name, fetch: opts.fetch })) === "enabled" ? "readable" : "digest";
}
