/**
 * Several hybrid signers in one transaction.
 *
 * From chain v3.3.0 a transaction carries at most one post-quantum hybrid
 * signature extension, so every hybrid signer of one transaction must share
 * one post-quantum key. A transaction whose signers include two different
 * accounts that each sign with their own post-quantum key cannot execute: the
 * builders here refuse it with a {@link PqcSingleHybridExtensionError} before
 * anything is signed. Send one transaction per post-quantum signer, or use a
 * post-quantum multisig account for joint control.
 *
 * The rule the network applies:
 *
 *  - The transaction carries one `PQCHybridSignature` extension for the one
 *    registered post-quantum key among its signers. The signer order is the
 *    order of the messages' signers with repeats removed (the order of
 *    `signer_infos` and of `TxRaw.signatures`).
 *  - The extension signs the hybrid sign-bytes the single signer path signs
 *    (v1 or v2, whichever the network verifies), over the body without the
 *    hybrid extension and the full auth info (every signer info and the fee).
 *  - A signer without a registered key takes no extension. The network refuses
 *    such a signer when hybrid signatures are required, so the builders here
 *    refuse it unless the caller passes `allowKeylessSigners: true` (only for a
 *    network in optional mode).
 *  - The classical SIGN_MODE_DIRECT signatures (one per signer, each with its
 *    own account number) are over the FINAL body, the one WITH the extension.
 *
 * The result is exactly the single signer hybrid transaction
 * ({@link buildHybridTx}) when there is one signer.
 *
 * Two ways to build:
 *  - {@link buildMultiSignerHybridTx}: every key is local; returns signed
 *    `TxRaw` bytes.
 *  - Distributed: {@link multiSignerHybridSignBytes} gives the bytes to sign
 *    and the ordered list of distinct keys; each key holder signs them; then
 *    {@link attachMultiSignerHybridSignatures} checks the signatures and
 *    returns the final body, which every signer then signs classically.
 *
 * Before signing, {@link buildMultiSignerHybridTx} compares each signer's key
 * with the key the network has registered for it, whenever `rest` is given
 * (opt out with `checkRegisteredKeys: false`). The distributed flow runs the
 * same check with {@link checkMultiSignerRegisteredKeys}.
 */

import type { EncodeObject, OfflineDirectSigner, Registry } from "@cosmjs/proto-signing";
import { encodePubkey, makeAuthInfoBytes } from "@cosmjs/proto-signing";
import { encodeSecp256k1Pubkey } from "@cosmjs/amino";
import { SignMode } from "cosmjs-types/cosmos/tx/signing/v1beta1/signing";
import { SignDoc, TxBody, TxRaw } from "cosmjs-types/cosmos/tx/v1beta1/tx";
import type { Any } from "cosmjs-types/google/protobuf/any";

import {
  AlgorithmDilithium5,
  HYBRID_SIG_TYPE_URL,
  ML_DSA_87_PUBLIC_KEY_LENGTH,
  buildHybridSignatureExtension,
  pqcSign,
  pqcVerify,
  type PqcKeypair,
} from "../accounts/pqc";
import { isDegeneratePqcPublicKey } from "../pqc/key-integrity";
import { PqcSingleHybridExtensionError } from "../errors";
import { checkCosmosGasLimit, type StdFee } from "./fees";
import { encodeHybridExtension } from "./hybrid";
import {
  hybridSignBytes,
  resolveSignBytesVersion,
  type SignBytesVersion,
  type SignBytesVersionOption,
} from "./signbytes";
import type { FetchLike } from "../query/http";

/**
 * The protocol feature name that once admitted several hybrid signature
 * extensions. From chain v3.3.0 a transaction carries at most one, whatever
 * the feature reports.
 */
export const PQC_HYBRID_MULTI_SIGNER_FEATURE = "pqc-hybrid-multi-signer";

/** One signer of {@link buildMultiSignerHybridTx}. */
export interface MultiSignerHybridSigner {
  /** The classical direct signer; its first account signs. */
  signer: OfflineDirectSigner;
  /** The signer's on-chain account number. */
  accountNumber: number | bigint;
  /** The signer's current account sequence. */
  sequence: number | bigint;
  /**
   * The signer's registered ML-DSA-87 keypair. Omit (or `null`) for a signer
   * without a registered post-quantum key; see
   * {@link BuildMultiSignerHybridTxOptions.allowKeylessSigners}.
   */
  pqcKeypair?: PqcKeypair | null;
}

/** Options for {@link buildMultiSignerHybridTx}. */
export interface BuildMultiSignerHybridTxOptions {
  /** The message registry used to encode the messages. */
  registry: Registry;
  /**
   * The signers, in the transaction's signer order: the order of the
   * messages' signers with repeats removed. The first signer pays the fee.
   */
  signers: readonly MultiSignerHybridSigner[];
  /** The transaction messages. */
  messages: readonly EncodeObject[];
  /** The fee to pay. */
  fee: StdFee;
  /** Optional memo. Defaults to `""`. */
  memo?: string;
  /** The chain id. */
  chainId: string;
  /** Optional `timeoutHeight` for the tx body. */
  timeoutHeight?: bigint;
  /**
   * Admit signers without a post-quantum key. Only for a network where hybrid
   * signatures are optional: under the required mode the network refuses such
   * a transaction. Defaults to `false`.
   */
  allowKeylessSigners?: boolean;
  /** Which hybrid sign-bytes form to sign; see {@link buildHybridTx}. */
  signBytesVersion?: SignBytesVersionOption;
  /** The network's REST base URL, used by `signBytesVersion: "auto"`. */
  rest?: string;
  /** Injectable `fetch` for the `"auto"` lookup. */
  fetch?: FetchLike;
  /** Bypass the cached `"auto"` answer. */
  forceRefreshSignBytesVersion?: boolean;
  /**
   * Compare each signer's key with the key registered for its address on the
   * network ({@link checkMultiSignerRegisteredKeys}) before signing. Defaults
   * to `true` when `rest` is given; needs `rest`.
   */
  checkRegisteredKeys?: boolean;
}

/** The result of {@link buildMultiSignerHybridTx}. */
export interface BuiltMultiSignerHybridTx {
  /** The assembled transaction. */
  txRaw: TxRaw;
  /** Encoded `TxRaw` bytes, ready to broadcast. */
  txRawBytes: Uint8Array;
  /** The final body bytes (with the hybrid extensions). */
  bodyBytes: Uint8Array;
  /** The auth info bytes (every signer info and the fee). */
  authInfoBytes: Uint8Array;
  /** The bytes every post-quantum signature covers. */
  pqcSignedMessage: Uint8Array;
  /** The distinct post-quantum public keys, in extension order. */
  pqcPublicKeys: Uint8Array[];
  /** The post-quantum signatures, in extension order. */
  pqcSignatures: Uint8Array[];
  /** For each signer, the index of its key in `pqcPublicKeys`, or `null` if keyless. */
  signerKeyIndex: (number | null)[];
  /** The sign-bytes form signed. */
  signBytesVersion: SignBytesVersion;
}

/** Inputs for {@link multiSignerHybridSignBytes}. */
export interface MultiSignerHybridSignBytesInput {
  /**
   * The unsigned body bytes. Any hybrid extension in it is ignored, as the
   * network ignores it when computing what was signed.
   */
  bodyBytes: Uint8Array;
  /** The final auth info bytes: every signer info and the fee. */
  authInfoBytes: Uint8Array;
  /** The chain id. */
  chainId: string;
  /** The sign-bytes form the network verifies (resolve it first). */
  signBytesVersion: SignBytesVersion;
  /**
   * Each signer's registered post-quantum public key, in signer order; `null`
   * or `undefined` for a signer without one.
   */
  signerPqcPublicKeys: readonly (Uint8Array | null | undefined)[];
  /** Admit signers without a key (optional mode networks only). Defaults to `false`. */
  allowKeylessSigners?: boolean;
}

/** What each key holder signs, from {@link multiSignerHybridSignBytes}. */
export interface MultiSignerHybridSignBytes {
  /** The bytes every key signs (pure ML-DSA-87, empty context). */
  signBytes: Uint8Array;
  /** The distinct keys, in the order their signatures must be attached. */
  keys: Uint8Array[];
  /** For each signer, the index of its key in `keys`, or `null` if keyless. */
  signerKeyIndex: (number | null)[];
}

/** Inputs for {@link attachMultiSignerHybridSignatures}. */
export interface AttachMultiSignerHybridSignaturesInput extends MultiSignerHybridSignBytesInput {
  /** One ML-DSA-87 signature per distinct key, in the order of `keys`. */
  signatures: readonly Uint8Array[];
}

function bytesEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
  return true;
}

function hex(b: Uint8Array): string {
  let s = "";
  for (const x of b) s += x.toString(16).padStart(2, "0");
  return s;
}

/**
 * The distinct keys in first-seen order and each signer's key index. Refuses a
 * weak key, a keyless signer unless allowed, and two or more distinct keys
 * (one hybrid extension per transaction, chain v3.3.0).
 */
function orderKeys(
  keys: readonly (Uint8Array | null | undefined)[],
  allowKeyless: boolean,
): { keys: Uint8Array[]; signerKeyIndex: (number | null)[] } {
  if (keys.length === 0) throw new Error("a multi-signer hybrid transaction needs at least one signer");
  const out: Uint8Array[] = [];
  const seen = new Map<string, number>();
  const signerKeyIndex: (number | null)[] = [];
  keys.forEach((key, i) => {
    if (key === null || key === undefined || key.length === 0) {
      if (!allowKeyless) {
        throw new Error(
          `signer ${i} has no post-quantum key: a network that requires hybrid signatures refuses the transaction ` +
            "(pass allowKeylessSigners only for a network in optional mode)",
        );
      }
      signerKeyIndex.push(null);
      return;
    }
    if (key.length !== ML_DSA_87_PUBLIC_KEY_LENGTH) {
      throw new Error(
        `signer ${i}'s post-quantum key must be ${ML_DSA_87_PUBLIC_KEY_LENGTH} bytes, got ${key.length}`,
      );
    }
    if (isDegeneratePqcPublicKey(key)) {
      throw new Error(`signer ${i}'s post-quantum key: its t1 part is all zero, so anyone can forge its signatures`);
    }
    const id = hex(key);
    let idx = seen.get(id);
    if (idx === undefined) {
      idx = out.length;
      seen.set(id, idx);
      out.push(key);
    }
    signerKeyIndex.push(idx);
  });
  if (out.length === 0) {
    throw new Error("no signer holds a post-quantum key: build a classical transaction instead");
  }
  if (out.length > 1) throw new PqcSingleHybridExtensionError(out.length);
  return { keys: out, signerKeyIndex };
}

/** Decode a body and split off its hybrid extensions. */
function splitBody(bodyBytes: Uint8Array): { body: TxBody; hybrid: Any[] } {
  const body = TxBody.decode(bodyBytes);
  const hybrid = body.extensionOptions.filter((o) => o.typeUrl === HYBRID_SIG_TYPE_URL);
  body.extensionOptions = body.extensionOptions.filter((o) => o.typeUrl !== HYBRID_SIG_TYPE_URL);
  return { body, hybrid };
}

/**
 * Distributed step 1: the bytes every post-quantum key signs, and the distinct
 * keys in the order their signatures go into the transaction.
 *
 * The bytes are the single signer hybrid sign-bytes over the body without any
 * hybrid extension and the final auth info. Each key holder signs them with
 * `pqcSign(secretKey, signBytes)`.
 *
 * @throws for a weak key, or a keyless signer unless `allowKeylessSigners`;
 *   {@link PqcSingleHybridExtensionError} for two or more distinct keys.
 */
export function multiSignerHybridSignBytes(input: MultiSignerHybridSignBytesInput): MultiSignerHybridSignBytes {
  const { keys, signerKeyIndex } = orderKeys(input.signerPqcPublicKeys, input.allowKeylessSigners ?? false);
  const { body } = splitBody(input.bodyBytes);
  const b0 = TxBody.encode(body).finish();
  const signBytes = hybridSignBytes(input.signBytesVersion, input.chainId, b0, input.authInfoBytes);
  return { signBytes, keys, signerKeyIndex };
}

/**
 * Distributed step 2: check the post-quantum signatures and return the final
 * body bytes with one extension per distinct key. Every signer then signs
 * `SignDoc{ finalBody, authInfoBytes, chainId, its accountNumber }` classically.
 *
 * Refuses a body that already carries a hybrid extension, the wrong number of
 * signatures, a duplicate signature, and a signature that does not verify
 * against its key over the sign-bytes. No extension carries a public key when
 * there are two or more.
 */
export function attachMultiSignerHybridSignatures(input: AttachMultiSignerHybridSignaturesInput): Uint8Array {
  const { keys, signBytes } = multiSignerHybridSignBytes(input);
  const { body, hybrid } = splitBody(input.bodyBytes);
  if (hybrid.length > 0) {
    throw new Error(`the body already carries ${hybrid.length} hybrid signature extension(s)`);
  }
  const sigs = input.signatures;
  if (sigs.length !== keys.length) {
    throw new Error(
      `expected ${keys.length} post-quantum signature(s), one per distinct key in first-seen signer order, got ${sigs.length}`,
    );
  }
  for (let i = 0; i < sigs.length; i++) {
    for (let j = 0; j < i; j++) {
      if (bytesEqual(sigs[i], sigs[j])) throw new Error(`post-quantum signature ${i} repeats signature ${j}`);
    }
    if (!pqcVerify(keys[i], signBytes, sigs[i])) {
      throw new Error(`post-quantum signature ${i} does not verify against key ${i} over the hybrid sign-bytes`);
    }
  }
  body.extensionOptions = [
    ...body.extensionOptions,
    ...sigs.map((s) =>
      encodeHybridExtension(buildHybridSignatureExtension({ algorithmId: AlgorithmDilithium5, signature: s })),
    ),
  ];
  return TxBody.encode(body).finish();
}

/** One signer of {@link checkMultiSignerRegisteredKeys}. */
export interface MultiSignerRegisteredKeySigner {
  /** The signer's `qor1...` address. */
  address: string;
  /** The ML-DSA-87 public key the signer will sign with; `null` or omitted for none. */
  pqcPublicKey?: Uint8Array | null;
}

/** Inputs for {@link checkMultiSignerRegisteredKeys}. */
export interface CheckMultiSignerRegisteredKeysInput {
  /** The network's REST base URL. */
  rest: string;
  /** The signers, with the key each will sign with. */
  signers: readonly MultiSignerRegisteredKeySigner[];
  /** Injectable `fetch`. Defaults to `globalThis.fetch`. */
  fetch?: FetchLike;
}

/** The registered key of `address`, or `null` when it has none. Unknown answers throw. */
async function fetchRegisteredPqcKey(base: string, address: string, fetchImpl: FetchLike): Promise<Uint8Array | null> {
  const url = `${base}/qorechain/pqc/v1/account/${encodeURIComponent(address)}`;
  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const res = await fetchImpl(url);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const body = (await res.json()) as Record<string, unknown> | null;
      if (body == null || typeof body.found !== "boolean") throw new Error('no "found" field in the answer');
      if (!body.found) return null;
      const account = (body.account ?? {}) as Record<string, unknown>;
      if (typeof account.public_key !== "string" || account.public_key === "") {
        throw new Error("the answer carries no public key");
      }
      return fromBase64(account.public_key);
    } catch (e) {
      lastError = e;
    }
  }
  throw new Error(
    `cannot read the registered post-quantum key of ${address}: ${
      lastError instanceof Error ? lastError.message : String(lastError)
    }`,
  );
}

/**
 * Compare each signer's post-quantum key with the key the network has
 * registered for its address (`GET {rest}/qorechain/pqc/v1/account/{address}`).
 * Run it before signing: the network refuses a transaction whose hybrid
 * signatures do not come from the registered keys.
 *
 * @throws naming the signer's address when its key differs from the registered
 *   one, when it supplies a key but has none registered, when it supplies no
 *   key but has one registered, or when the registration cannot be read.
 */
export async function checkMultiSignerRegisteredKeys(input: CheckMultiSignerRegisteredKeysInput): Promise<void> {
  const base = input.rest.replace(/\/+$/, "");
  const fetchImpl = input.fetch ?? (globalThis.fetch as FetchLike);
  const signers = input.signers.map((s) => ({ address: s.address, key: s.pqcPublicKey ?? null }));
  const registered = await Promise.all(signers.map((s) => fetchRegisteredPqcKey(base, s.address, fetchImpl)));
  signers.forEach((s, i) => {
    const reg = registered[i];
    const supplied = s.key !== null && s.key.length > 0 ? s.key : null;
    if (supplied && !reg) {
      throw new Error(
        `signer ${s.address} has no registered post-quantum key: register it first, or sign without one`,
      );
    }
    if (!supplied && reg) {
      throw new Error(
        `signer ${s.address} has a registered post-quantum key but none was supplied: the network expects its signature`,
      );
    }
    if (supplied && reg && !bytesEqual(supplied, reg)) {
      throw new Error(`signer ${s.address}'s post-quantum key differs from the key registered on the network`);
    }
  });
}

/** Decode a standard base64 string to bytes. */
function fromBase64(b64: string): Uint8Array {
  const binary = atob(b64);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
  return out;
}

/**
 * Build a fully signed transaction for several signers, when every key is
 * local. The hybrid signers must share one post-quantum key (chain v3.3.0). See the module header for the rule.
 *
 * The messages, memo, timeout height, fee and signer list are captured when
 * the call starts.
 *
 * With `rest`, each signer's key is first compared with its registered key
 * ({@link checkMultiSignerRegisteredKeys}) unless `checkRegisteredKeys: false`.
 *
 * @throws for a weak key, a duplicate signer, a keyless signer unless
 *   `allowKeylessSigners`, or a key that is not the signer's registered key;
 *   {@link PqcSingleHybridExtensionError} for two or more distinct keys.
 */
export async function buildMultiSignerHybridTx(
  opts: BuildMultiSignerHybridTxOptions,
): Promise<BuiltMultiSignerHybridTx> {
  // Synchronous snapshot, before the first await.
  checkCosmosGasLimit(opts.fee.gas);
  const b0 = TxBody.encode(
    TxBody.fromPartial({
      messages: opts.messages.map((m) => opts.registry.encodeAsAny(m)),
      memo: opts.memo ?? "",
      timeoutHeight: opts.timeoutHeight ?? 0n,
    }),
  ).finish();
  const fee = {
    amount: opts.fee.amount.map((c) => ({ denom: c.denom, amount: c.amount })),
    gasLimit: Number(opts.fee.gas),
    granter: opts.fee.granter,
    payer: opts.fee.payer,
  };
  const signers = opts.signers.map((s) => ({
    signer: s.signer,
    accountNumber: BigInt(s.accountNumber),
    sequence: BigInt(s.sequence),
    pqcKeypair: s.pqcKeypair ?? null,
  }));
  const chainId = opts.chainId;
  const rest = opts.rest;
  const fetchImpl = opts.fetch;
  const checkRegistered = opts.checkRegisteredKeys ?? rest !== undefined;
  if (checkRegistered && rest === undefined) {
    throw new Error("checkRegisteredKeys needs `rest`, the network's REST URL");
  }
  const allowKeyless = opts.allowKeylessSigners ?? false;
  const ordered = orderKeys(
    signers.map((s) => s.pqcKeypair?.publicKey),
    allowKeyless,
  );

  const accounts = [];
  for (const s of signers) {
    const accs = await s.signer.getAccounts();
    if (accs.length === 0) throw new Error("signer exposes no accounts");
    accounts.push(accs[0]);
  }
  const addresses = new Set<string>();
  for (const a of accounts) {
    if (addresses.has(a.address)) throw new Error(`signer ${a.address} is listed twice`);
    addresses.add(a.address);
  }
  if (checkRegistered && rest !== undefined) {
    await checkMultiSignerRegisteredKeys({
      rest,
      fetch: fetchImpl,
      signers: accounts.map((a, i) => ({ address: a.address, pqcPublicKey: signers[i].pqcKeypair?.publicKey })),
    });
  }

  const authInfoBytes = makeAuthInfoBytes(
    accounts.map((a, i) => ({ pubkey: encodePubkey(encodeSecp256k1Pubkey(a.pubkey)), sequence: signers[i].sequence })),
    fee.amount,
    fee.gasLimit,
    fee.granter,
    fee.payer,
    SignMode.SIGN_MODE_DIRECT,
  );

  const signBytesVersion = await resolveSignBytesVersion({
    chainId,
    rest,
    signBytesVersion: opts.signBytesVersion,
    fetch: fetchImpl,
    forceRefresh: opts.forceRefreshSignBytesVersion,
  });
  const pqcSignedMessage = hybridSignBytes(signBytesVersion, chainId, b0, authInfoBytes);

  // One signature per distinct key, made by the first signer holding it.
  const pqcSignatures = ordered.keys.map((key) => {
    const holder = signers.find((s) => s.pqcKeypair !== null && bytesEqual(s.pqcKeypair.publicKey, key));
    if (!holder?.pqcKeypair) throw new Error("internal: no holder for a post-quantum key");
    const sig = pqcSign(holder.pqcKeypair.secretKey, pqcSignedMessage);
    if (!pqcVerify(key, pqcSignedMessage, sig)) {
      throw new Error("a post-quantum keypair's secret key does not match its public key");
    }
    return sig;
  });

  const finalBody = TxBody.decode(b0);
  finalBody.extensionOptions = pqcSignatures.map((s) =>
    encodeHybridExtension(buildHybridSignatureExtension({ algorithmId: AlgorithmDilithium5, signature: s })),
  );
  const bodyBytes = TxBody.encode(finalBody).finish();

  const classical: Uint8Array[] = [];
  for (let i = 0; i < signers.length; i++) {
    const signDoc = SignDoc.fromPartial({
      bodyBytes,
      authInfoBytes,
      chainId,
      accountNumber: signers[i].accountNumber,
    });
    const { signature } = await signers[i].signer.signDirect(accounts[i].address, signDoc);
    classical.push(fromBase64(signature.signature));
  }

  const txRaw = TxRaw.fromPartial({ bodyBytes, authInfoBytes, signatures: classical });
  return {
    txRaw,
    txRawBytes: TxRaw.encode(txRaw).finish(),
    bodyBytes,
    authInfoBytes,
    pqcSignedMessage,
    pqcPublicKeys: ordered.keys,
    pqcSignatures,
    signerKeyIndex: ordered.signerKeyIndex,
    signBytesVersion,
  };
}
