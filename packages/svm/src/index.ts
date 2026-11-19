/**
 * `@qorechain/svm` - a thin, type-safe adapter over
 * [`@solana/web3.js`](https://solana-labs.github.io/solana-web3.js/) for
 * QoreChain's Solana-compatible JSON-RPC.
 *
 * It does not reimplement an SVM client; `@solana/web3.js` is a peer dependency.
 * This package adds QoreChain-specific conveniences: a client factory targeting
 * the SVM RPC endpoint, key helpers, typed read wrappers, SOL transfer
 * build/sign/send, and minimal native-program instruction builders (Memo,
 * SPL-Token, Associated Token Account) plus a generic program-invoke builder.
 */

/** Package version. */
export const VERSION = "0.8.0";

export {
  createSvmClient,
  DEFAULT_SVM_RPC_URL,
  type CreateSvmClientOptions,
  type SvmClient,
  type SvmEndpoints,
  type TransferSolArgs,
  type SignatureResult,
} from "./client";

export { svmKeypairFromSecretKey, svmAddress } from "./keys";

export {
  PROGRAM_IDS,
  SYSTEM_PROGRAM_ID,
  TOKEN_PROGRAM_ID,
  ASSOCIATED_TOKEN_PROGRAM_ID,
  MEMO_PROGRAM_ID,
  createMemoInstruction,
  createTransferTokenInstruction,
  createAssociatedTokenAccountInstruction,
  getAssociatedTokenAddress,
  createInvokeInstruction,
  type TransferTokenInstructionArgs,
  type CreateAssociatedTokenAccountInstructionArgs,
} from "./programs";

export {
  getSvmWallet,
  detectSvmProvider,
  type InjectedSvmWallet,
  type GetSvmWalletOptions,
  type SvmWalletConnection,
  type SvmSignableTransaction,
} from "./wallet";

export {
  decodeSvmError,
  type DecodedSvmError,
  SvmRpcError,
  SVM_RPC_NODE_STARTING,
  SVM_RPC_BUSY,
  SVM_RPC_INSUFFICIENT_PRIORITY_FEE,
  svmRpcErrorCode,
  isRetryableSvmError,
  readSvmFeeQuote,
  type SvmFeeQuote,
} from "./errors";

export { sendSvmTransactionRaw, type SendSvmTransactionRawOptions, type SvmFetchLike } from "./rpc";

export {
  onLogs,
  onAccountChange,
  onSlotChange,
  type SvmSubscription,
} from "./subscribe";

export {
  fees,
  withComputeBudget,
  estimatePriorityFee,
  computeBudgetFromQuote,
  type ComputeBudgetOptions,
} from "./fees";
