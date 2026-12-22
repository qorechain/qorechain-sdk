//! Crate-wide error type.

use thiserror::Error;

/// Errors returned across the QoreChain SDK.
#[derive(Debug, Error)]
pub enum Error {
    /// The named network preset is unknown.
    #[error("unknown network: {0}")]
    UnknownNetwork(String),

    /// A required endpoint URL was not configured.
    #[error("endpoint \"{0}\" is not configured - pass it via create_client endpoints")]
    MissingEndpoint(String),

    /// A network preset serves no endpoint of this kind (for example `evm_ws`
    /// on mainnet, `grpc` and `svm_rpc` on the public presets).
    #[error("{endpoint} is not configured for the {network} preset; set endpoints.{endpoint} (or use your own node)")]
    EndpointNotConfigured {
        /// The endpoint key (`grpc`, `evm_ws`, `svm_rpc`, ...).
        endpoint: String,
        /// The preset name.
        network: String,
    },

    /// A decimal/base amount or exponent was invalid.
    #[error("{0}")]
    Denom(String),

    /// A bech32 or hex address was invalid.
    #[error("{0}")]
    Address(String),

    /// The BIP-39 mnemonic failed word-list and/or checksum validation.
    #[error("invalid mnemonic")]
    InvalidMnemonic,

    /// HD derivation produced an invalid key (caller should try the next index).
    #[error("HD derivation error: {0}")]
    Derivation(String),

    /// A post-quantum (ML-DSA-87) operation failed.
    #[error("PQC error: {0}")]
    Pqc(String),

    /// An EVM authorisation window bound was violated client-side, or a window
    /// status could not be parsed. The message names the bound. See
    /// [`crate::evm_window`].
    #[error("evm window: {0}")]
    EvmWindow(String),

    /// A spending rule was refused client-side before encoding. The message
    /// names the rule index and the problem. See
    /// [`crate::msg::abstractaccount::validate_spending_rules`].
    #[error("{0}")]
    SpendingRule(String),

    /// A staking-tier message was refused client-side before encoding (chain
    /// v3.2.4). The message names the field. See
    /// [`crate::stakingtier::validate_lock_delegation`].
    #[error("{0}")]
    StakingTier(String),

    /// An argument was refused before anything was sent (an authenticator key
    /// that is not hex, a non-positive IBC timeout). The message names it.
    #[error("{0}")]
    InvalidInput(String),

    /// The chain id a node reports is not the one the client expects. Nothing
    /// was signed. See [`crate::chain_id::check_chain_id`].
    #[error("node reports chain id \"{reported}\", client configured for \"{expected}\"")]
    ChainIdMismatch {
        /// The chain id the caller expects (configured or from the preset).
        expected: String,
        /// The chain id the node reported.
        reported: String,
    },

    /// A non-2xx HTTP response was received.
    #[error("HTTP {status} for {url}")]
    Http {
        /// HTTP status code.
        status: u16,
        /// Requested URL.
        url: String,
        /// Response body (may be empty).
        body: String,
    },

    /// A JSON-RPC response carried an error member.
    #[error("JSON-RPC error {code}: {message}")]
    JsonRpc {
        /// JSON-RPC error code.
        code: i64,
        /// JSON-RPC error message.
        message: String,
    },

    /// A network/transport error occurred.
    #[error("transport error: {0}")]
    Transport(String),

    /// A response body could not be parsed as expected JSON.
    #[error("invalid response: {0}")]
    InvalidResponse(String),

    /// A broadcast/confirmed transaction returned a non-zero ABCI result code.
    #[error(transparent)]
    Tx(#[from] crate::tx::QoreTxError),

    /// The account already has a PQC key and it is not the caller's keypair
    /// (from [`crate::pqc_dx::PqcDx::ensure_pqc_registered`]). Nothing was sent.
    #[error(transparent)]
    PqcKeyMismatch(#[from] crate::pqc_dx::PqcKeyMismatchError),

    /// A proof of possession that is not for this account, key and message
    /// (see [`crate::key_integrity::assert_proof_of_possession`]). Nothing was
    /// sent.
    #[error(transparent)]
    ProofOfPossessionMismatch(#[from] crate::key_integrity::ProofOfPossessionMismatchError),

    /// The post-quantum sign-bytes version (v1 / v2) could not be chosen or
    /// parsed. The message says what to pass instead (a REST URL, or an explicit
    /// version). See [`crate::signbytes`].
    #[error("sign-bytes: {0}")]
    SignBytes(String),

    /// An authorised `MsgExecuteEVM` / `MsgExecuteCosmos` failed inside a
    /// transaction that succeeded (code 0, chain v3.2.8). See
    /// [`crate::abstractaccount::require_executions_succeeded`].
    #[error("execution failed: {0}")]
    ExecutionFailed(String),

    /// A refusal or outcome with a stable kind string shared with the other
    /// SDKs (for example [`KIND_TX_INCLUSION_TIMEOUT`] or
    /// [`KIND_SEARCH_TOO_MANY_MATCHES`]). Branch on [`Error::kind`].
    #[error(transparent)]
    Kind(#[from] KindError),

    /// An API was removed because it was unsafe. The message names the
    /// replacement and, where funds may be at risk, what the caller must do.
    #[error("{0}")]
    Removed(String),
}

/// The cross-VM bridge was asked for a callback through bit 0x80 of the old
/// `executeCrossVMCall` target VM; from chain v3.3.0 the network refuses that.
pub const KIND_CROSSVM_CALLBACK_BIT: &str = "crossvm_callback_bit";
/// `executeCrossVMCallWithCallback` takes target VM 1 (CosmWasm) or 2 (SVM) only.
pub const KIND_CROSSVM_CALLBACK_TARGET_VM: &str = "crossvm_callback_target_vm";
/// A transaction would carry more than one post-quantum hybrid signature.
pub const KIND_PQC_SINGLE_HYBRID_EXTENSION: &str = "pqc_single_hybrid_extension";
/// A tx or block search matched more results than the node serves.
pub const KIND_SEARCH_TOO_MANY_MATCHES: &str = "search_too_many_matches";
/// A transaction was not seen in a block before the deadline.
pub const KIND_TX_INCLUSION_TIMEOUT: &str = "tx_inclusion_timeout";
/// `eth_estimateGas` answered "gas required exceeds allowance".
pub const KIND_EVM_GAS_CAP_EXCEEDED: &str = "evm_gas_cap_exceeded";
/// No ML-DSA key derived from the phrase (either official rule, any
/// generation, or the legacy key) is the key registered for the account, or the
/// account has no registered key. See [`crate::pqc_rules::PqcKeyNotFoundError`].
pub const KIND_PQC_KEY_NOT_FOUND: &str = "pqc_key_not_found";
/// No ML-DSA key derived from the phrase is the key registered for the account,
/// and the address is not derived from the phrase at the account index given.
/// See [`crate::pqc_rules::PqcAccountIndexMismatchError`].
pub const KIND_PQC_ACCOUNT_INDEX_MISMATCH: &str = "pqc_account_index_mismatch";
/// A phrase or path PQC key is at generation 32, the last one: it cannot be
/// rotated again; move the funds to a new account with a new recovery phrase.
/// See [`crate::pqc_rules::PqcGenerationExhaustedError`].
pub const KIND_PQC_GENERATION_EXHAUSTED: &str = "pqc_generation_exhausted";

/// An error with a stable kind string (the same kinds the other SDKs use).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KindError {
    /// The stable kind, one of the `KIND_*` constants.
    pub kind: &'static str,
    /// A readable message that says what to do.
    pub message: String,
    /// The transaction hash, when the error concerns one transaction.
    pub tx_hash: Option<String>,
}

impl KindError {
    /// A kind error without a transaction hash.
    pub fn new(kind: &'static str, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
            tx_hash: None,
        }
    }
}

impl std::fmt::Display for KindError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for KindError {}

impl Error {
    /// The stable kind of this error, when it has one: a [`KindError`]'s kind,
    /// or the kind of a decoded transaction refusal
    /// ([`crate::tx::QoreTxError::kind`]).
    pub fn kind(&self) -> Option<&'static str> {
        match self {
            Error::Kind(k) => Some(k.kind),
            Error::Tx(t) => t.kind(),
            _ => None,
        }
    }

    /// The transaction hash this error concerns, when known.
    pub fn tx_hash(&self) -> Option<&str> {
        match self {
            Error::Kind(k) => k.tx_hash.as_deref(),
            Error::Tx(t) if !t.tx_hash.is_empty() => Some(&t.tx_hash),
            _ => None,
        }
    }
}

/// Convenience result type used throughout the crate.
pub type Result<T> = std::result::Result<T, Error>;

impl From<reqwest::Error> for Error {
    fn from(e: reqwest::Error) -> Self {
        Error::Transport(e.to_string())
    }
}
