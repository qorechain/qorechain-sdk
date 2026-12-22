//! QoreChain SDK for Rust.
//!
//! This crate mirrors the QoreChain TypeScript, Python, and Go SDKs and
//! provides the building blocks dApp developers need to talk to a QoreChain
//! network:
//!
//! - [`mod@networks`] - built-in network presets: `mainnet` and `testnet` on the
//!   public endpoints, `localnet` on localhost.
//! - [`denom`] - exact integer conversion between display and base amounts.
//! - [`address`] - bech32 / hex address conversion and validation.
//! - [`accounts`] - BIP-39 mnemonics and HD derivation of native (QoreChain Native
//!   secp256k1), EVM (secp256k1), and SVM (ed25519) accounts.
//! - [`pqc`] - post-quantum ML-DSA-87 (FIPS 204) keygen / sign / verify and the
//!   on-chain hybrid-signature extension builder.
//! - [`query`] - async REST (LCD) and JSON-RPC read clients, including the typed
//!   `qor_*` namespace.
//! - [`client`] - the top-level [`create_client`](client::create_client)
//!   factory.
//! - [`tx`] - native bank-send building/signing, REST broadcast, and end-to-end
//!   hybrid (classical + ML-DSA-87) transaction signing.
//! - [`ai`] - EVM AI pre-flight precompiles (`aiRiskScore` / `aiAnomalyCheck`)
//!   over `eth_call`, plus an advisory `simulate_with_risk_score`.
//! - [`cross_vm`] - high-level unified cross-VM call helper (build / sign /
//!   broadcast `MsgCrossVMCall`, including atomic multi-call txs).
//! - [`pqc_dx`] - high-level PQC key helper (idempotent PQC-key
//!   registration, status reads, key rotation, and a bound hybrid send path).
//! - [`unified`] - the unified eth-native wallet: one secp256k1 key rendered as
//!   all three address encodings (native/EVM/SVM) plus a deterministic ML-DSA-87
//!   keypair, so a single identity shares one balance across all lanes.
//! - [`recovery`] - `QRC1-…` PQC recovery codes: the second secret a raw-seed
//!   unified account's ML-DSA-87 key is derived from.
//! - [`sign_eth`] - `eth_secp256k1` native-lane signing (classical + hybrid) for
//!   the unified account: secp256k1 over `keccak256(SignDoc)` with the
//!   `eth_secp256k1` pubkey type.
//! - [`signbytes`] - the per-network post-quantum sign-bytes forms (v1 / v2)
//!   for hybrid txs, key migrations and bridge attestations, the rule that
//!   picks one per chain, and a cached resolver that asks the node.
//! - [`evm_window`] - the v3.2.0 EVM authorisation window: the bounds the chain
//!   enforces, the `evm_window` status query, and the classifier that turns an
//!   EVM-lane refusal into a state plus a remedy.
//! - [`stakingtier`] - chain v3.2.4 staking tiers: the lock checks, the
//!   params / locks / pool reads and the error kinds (composers in
//!   [`msg::stakingtier`]).
//! - [`protocol_features`] - chain v3.2.4 protocol feature switches, read by
//!   name; the first source for upgrade-dependent "auto" choices.
//! - [`kem`] - chain v3.2.5 KEM key registry: the key check and the read
//!   (composers in [`msg::pqc`]).
//! - [`abstractaccount`] - chain v3.2.5 abstract-account reads: stored
//!   spending rules and linked keys.
//! - [`svm_window`] - chain v3.2.9 SVM authorisation window: the ed25519 key
//!   proof, the open / close checks, the status reads, the flat fee, the limits
//!   notice and the refusal classifier (composers in [`msg::pqc`]).
//! - [`qcb`] - chain v3.2.9 QCB bridge, user side: hex32 normalisation and the
//!   withdraw parameters (composers in [`msg::bridge`]).
//! - [`crossvm_svm`] - chain v3.2.10 cross-VM calls into SVM programs: the
//!   instruction payload codec, the EVM bridge calldata, the bridge program
//!   query and the allowlist entry with its pin (the `MsgUpdateParams` rules
//!   are in [`msg::crossvm`]).

#![forbid(unsafe_code)]
#![warn(missing_docs)]

pub mod abstractaccount;
pub mod accounts;
pub mod address;
pub mod ai;
pub mod authenticator;
pub mod authorization;
pub mod chain_id;
pub mod classical_key;
pub mod client;
pub mod cross_vm;
pub mod crossvm_svm;
pub mod denom;
pub mod error;
pub mod evm_delegation;
pub mod evm_window;
pub mod kem;
pub mod key_integrity;
pub mod key_structure;
pub mod msg;
pub mod networks;
pub mod pqc;
pub mod pqc_dx;
pub mod pqc_rules;
pub mod proto;
pub mod protocol_features;
pub mod qcb;
pub mod query;
pub mod recovery;
pub mod sign_eth;
pub mod signbytes;
pub mod stakingtier;
pub mod subscribe;
pub mod svm_window;
pub mod tx;
pub mod unified;
pub mod upgrades;
pub mod utils;

pub use error::{
    Error, KindError, Result, KIND_CROSSVM_CALLBACK_BIT, KIND_CROSSVM_CALLBACK_TARGET_VM,
    KIND_EVM_GAS_CAP_EXCEEDED, KIND_PQC_ACCOUNT_INDEX_MISMATCH, KIND_PQC_GENERATION_EXHAUSTED,
    KIND_PQC_KEY_NOT_FOUND, KIND_PQC_SINGLE_HYBRID_EXTENSION, KIND_SEARCH_TOO_MANY_MATCHES,
    KIND_TX_INCLUSION_TIMEOUT,
};

pub use networks::{
    evm_chain_id, get_network, list_networks, networks, Bech32Prefixes, CoinInfo, Endpoints,
    NetworkConfig,
};

pub use denom::{from_base, to_base, DEFAULT_EXPONENT};

pub use address::{
    bech32_to_hex, bytes_to_bech32, evm_to_qor, hex_to_bech32, is_canonical_bech32,
    is_valid_account_address, is_valid_bech32, is_valid_consensus_address,
    is_valid_validator_address, qor_to_evm, require_canonical_bech32, validate_account_address,
    validate_consensus_address, validate_validator_address, ACCOUNT_PREFIX, CONSENSUS_PREFIX,
    DEFAULT_PREFIX, VALIDATOR_PREFIX,
};

pub use accounts::{
    derive_evm_account, derive_native_account, derive_svm_account, generate_mnemonic,
    validate_mnemonic, Ed25519Account, Secp256k1Account,
};

pub use pqc::{
    build_hybrid_signature_extension, generate_pqc_keypair, is_valid_pqc_public_key_len,
    is_valid_pqc_secret_key_len, is_valid_pqc_signature_len, pqc_keypair_from_seed, pqc_sign,
    pqc_sign_hedged, pqc_verify, HybridSignatureExtension, PqcKeypair, ALGORITHM_DILITHIUM5,
    ALGORITHM_MLKEM1024, HYBRID_SIG_TYPE_URL, MLDSA87_PUBLIC_KEY_LEN, MLDSA87_SECRET_KEY_LEN,
    MLDSA87_SIGNATURE_LEN,
};

pub use authenticator::{
    auth_nonce_path, canonical_account, canonical_mnemonic, cosmos_auth_sign_bytes,
    derive_pqc_canonical, derive_pqc_legacy, derive_pqc_raw_spelling, detect_pqc_derivation,
    evm_auth_sign_bytes, fetch_auth_nonce, parse_auth_nonce, rotate_pqc_key_from_raw_spelling,
    rotate_pqc_key_msg_from_mnemonic, rotation_sign_bytes, try_derive_pqc_canonical, AuthNonce,
    AuthPubkey, PqcDerivationKind, RotateFromMnemonic, RotateFromMnemonicOptions,
    DERIVATION_CANONICAL, DERIVATION_LEGACY, DERIVATION_RAW_SPELLING,
};

pub use pqc_rules::{
    derive_pqc_key_by_rule, derive_pqc_next_rotation, derive_pqc_path_rule,
    derive_pqc_path_rule_from_node_key, derive_pqc_phrase_rule, fetch_registered_pqc_public_key,
    next_pqc_key_rotation, pqc_key_search_order, pqc_path_rule_hd_path, pqc_path_rule_node_key,
    resolve_pqc_key, resolve_pqc_key_offline, PqcAccountIndexMismatchError,
    PqcGenerationExhaustedError, PqcKeyNotFoundError, PqcKeyNotFoundReason, PqcKeyRule,
    PqcKeyRuleCache, PqcKeyRuleMatch, ResolvePqcKeyOptions, ResolvedPqcKey, PQC_MAX_GENERATION,
    PQC_PATH_RULE_BRANCH, PQC_RULE_LEGACY, PQC_RULE_PATH, PQC_RULE_PHRASE, PQC_RULE_RAW_SPELLING,
};

pub use authorization::{
    authorization_details_text, authorization_is_readable, authorization_text,
    authorization_typed_data, authorization_typed_data_hash, cosmos_authorization_text,
    cosmos_authorization_typed_data_hash, evm_authorization_text,
    evm_authorization_typed_data_hash, format_wei_as_qor, sign_authorization_typed_data,
    AA_ED25519_SIGN_READABLE_FEATURE, AA_ETH_SIGN_READABLE_FEATURE, AUTHORIZATION_TEXT_HEADER,
    AUTHORIZATION_TYPED_DOMAIN_NAME, AUTHORIZATION_TYPED_DOMAIN_VERSION,
    AUTHORIZATION_TYPED_PRIMARY_TYPE,
};

pub use authenticator::{
    authenticator_link_message, authenticator_link_proof_ed25519, authenticator_link_proof_eip191,
    authenticator_link_proof_secp256k1, eip191_digest, verify_authenticator_link_proof,
    AuthenticatorLinkProof, AUTHENTICATOR_LINK_HEADER,
};

pub use unified::{
    addresses_from_20, derive_unified_account, qore_addresses, unified_account_from_seed,
    SeedPqcOptions, UnifiedAccount, UnifiedAddresses,
};

pub use recovery::{
    generate_pqc_recovery_code, is_valid_recovery_code, normalize_recovery_code,
    pqc_key_from_recovery_code, pqc_recovery_code_from_secret, PQC_RECOVERY_CODE_PREFIX,
};

pub use sign_eth::{
    parse_ethsecp256k1_pubkey, sign_classical_eth, sign_hybrid_eth,
    unified_account_from_phantom_signature, EthBuiltTx, EthSignParams, ETHSECP256K1_PUBKEY_TYPE,
};

pub use signbytes::{
    bridge_attestation_sign_bytes, broadcast_with_sign_bytes_retry, clear_sign_bytes_cache,
    default_sign_bytes_resolver, hybrid_sign_bytes, is_hybrid_sign_bytes_rejection,
    is_legacy_sign_bytes_chain, migration_sign_bytes, resolve_sign_bytes_version,
    sign_bytes_version_for, sign_bytes_version_from_protocol_features, BridgeAttestationSignFields,
    HybridBroadcast, MigrationSignFields, SignBytesMode, SignBytesResolver, SignBytesVersion,
    PQC_SIGN_BYTES_V2_FEATURE, SIGN_BYTES_V2_UPGRADE, SIGN_BYTES_V2_UPGRADES,
};

pub use evm_window::{
    classify_evm_window_error, classify_tx_error, evm_window_path, get_evm_window,
    parse_evm_window, require_evm_window_scope, validate_evm_window_blocks,
    validate_evm_window_max_txs, validate_evm_window_max_value, validate_evm_window_params,
    validate_evm_window_scope, EvmWindowParams, EvmWindowRefusal, EvmWindowScope, EvmWindowStatus,
    ERR_EVM_WINDOW_EXHAUSTED, ERR_INVALID_EVM_WINDOW, ERR_NO_EVM_WINDOW, EVM_WINDOW_CODESPACE,
    EVM_WINDOW_QUERY_PATH, MAX_EVM_WINDOW_BLOCKS, MAX_EVM_WINDOW_TARGETS, MAX_EVM_WINDOW_TXS,
};

pub use classical_key::{validate_classical_key_for_sender, ClassicalKeyMatch};
pub use evm_delegation::{
    classify_evm_delegation_error, get_evm_delegation_consent, EvmDelegationConsent,
    EvmDelegationRefusal, EVM_DELEGATION_CLEAR, MAX_EVM_DELEGATION_CONSENT_BLOCKS,
};
pub use msg::abstractaccount::{
    check_value_permission_rules, link_authenticator_msgs, validate_spending_rules,
    LinkAuthenticatorParams, MAX_ALLOWED_EVM_CALLS, MAX_DENOM_LIMITS, VALUE_PERMISSIONS,
};
pub use query::{JsonRpcClient, QorClient, RestClient, TypedQueryClient, QOR_METHODS};
pub use upgrades::{
    clear_upgrade_cache, is_upgrade_applied, require_upgrade_applied, upgrade_applied_height,
    CHAIN_UPGRADE_V3_2_10, CHAIN_UPGRADE_V3_2_2, CHAIN_UPGRADE_V3_2_3, CHAIN_UPGRADE_V3_2_4,
    CHAIN_UPGRADE_V3_2_5, CHAIN_UPGRADE_V3_3_0,
};

pub use abstractaccount::{
    execution_results, fetch_authenticators, fetch_spending_rules, require_executions_succeeded,
    AuthenticatorRule, AuthenticatorView, ExecutionLane, ExecutionResult, SpendingRules,
    EXECUTION_FAILED_EVENT,
};

pub use kem::{
    fetch_kem_key, kem_error_name, kem_key_path, validate_kem_public_key, KemKey, KemKeyLookup,
    KEM_ALGORITHM_ML_KEM_1024, KEM_ERROR_CODES, KEM_REGISTRY_FEATURE, ML_KEM_1024_PUBLIC_KEY_LEN,
};

pub use protocol_features::{
    classify_protocol_feature, fetch_protocol_features, is_protocol_feature_enabled,
    parse_protocol_features, read_protocol_feature, ProtocolFeature, ProtocolFeatureState,
    ProtocolFeatures, PROTOCOL_FEATURES_PATH,
};

pub use key_integrity::{
    build_prove_pqc_key_possession_msg, clear_proof_of_possession_cache,
    proof_of_possession_accepted, resolve_proof_of_possession, ProofOfPossessionMode,
    PQC_POSSESSION_FLAG_FEATURE, PROOF_OF_POSSESSION_CACHE_TTL,
};
pub use key_structure::{
    has_weak_key_structure, key_structure_probe_mldsa87, key_structure_probe_signature,
    key_structure_probe_verifies, key_structure_probe_verifies_mldsa87,
    structure_probe_signature_ml_dsa_87, structure_probe_verifies_ml_dsa_87,
    KEY_STRUCTURE_PROBE_MESSAGE, WEAK_KEY_STRUCTURE_MESSAGE,
};

pub use stakingtier::{
    fetch_staking_locks, fetch_staking_tier_params, fetch_staking_tier_pool,
    stakingtier_error_kind, validate_lock_delegation, StakingLock, StakingLockTier, StakingLocks,
    StakingTierParams, StakingTierPool, STAKING_LOCK_MONTHS,
};

pub use msg::cosmos::{ibc_timeout_timestamp, ibc_timeout_timestamp_at, MSG_TRANSFER};

pub use chain_id::{
    accept_node_chain_id, check_chain_id, fetch_chain_id, preset_chain_id_for_rest_url,
};
pub use client::{create_client, Client, ClientBuilder, Fees};

pub use tx::{
    bank_send, broadcast, broadcast_and_wait, broadcast_hybrid_tx, build_hybrid_tx, calculate_fee,
    classify_evm_estimate_error, decode_tx_error, estimate_fee, estimate_gas, estimate_gas_wanted,
    exact_hybrid_gas, fee_from_estimate, get_block, get_latest_block, get_tx, height_range_query,
    hybrid_gas_wanted, is_evm_gas_cap_exceeded, is_hybrid_tx, is_search_too_many_matches,
    is_transient_error, search_txs, search_txs_by_height_range, search_txs_in_height_windows,
    send_messages, tx_hash_of, wait_for_tx, with_retry, BankSendParams, BroadcastMode,
    BuildHybridTxParams, BuiltTx, Coin, Fee, GasEstimate, GasPrice, Message, QoreTxError,
    SendMessagesParams, TxResult, TxSearchResult, WaitOptions, MAX_SEARCH_MATCHES,
    MSG_SEND_TYPE_URL,
};

pub use subscribe::{Event, SubscribeClient, Subscription};

pub use ai::{
    AiClient, Anomaly, Preflight, PreflightTx, RiskScore, Score, AI_ANOMALY_CHECK_PRECOMPILE,
    AI_RISK_SCORE_PRECOMPILE,
};

pub use cross_vm::{
    clear_async_gas_cache, default_source_vm, require_async_gas_supported, CallOptions, CrossVm,
    CrossVmCallResponse, Payload, CROSSVM_ASYNC_ESCROW_FEATURE, CROSSVM_ASYNC_GAS_CACHE_TTL,
    CROSSVM_ASYNC_GAS_PRICED_FEATURE, VM_TYPES, VM_TYPE_COSMWASM, VM_TYPE_EVM, VM_TYPE_SVM,
};

pub use pqc_dx::{
    clear_pqc_status_cache, fetch_pqc_status, is_registered_pqc_key, pqc_status_public_key,
    EnsureResult, HybridSendPath, MigrateKeyOptions, PqcDx, PqcKeyMismatchError, PqcStatus,
    ProveResult, DEFAULT_KEY_TYPE, PQC_KEY_STATUS_PRECOMPILE, PQC_POSSESSION_PROOF_FEATURE,
};

pub use utils::{
    format_units, hash160, is_valid_evm_address, is_valid_svm_address, keccak256, parse_units,
    ripemd160, sha256, to_checksum_address,
};

pub use svm_window::{
    assert_svm_writes_allowed, classify_svm_window_refusal, classify_svm_window_tx_error,
    fetch_svm_flat_fee, fetch_svm_window, fetch_svm_window_by_key, fetch_svm_window_key_proof,
    parse_svm_flat_fee, parse_svm_window, parse_svm_window_key_proof, prepare_svm_window_key_proof,
    refuse_svm_writes, sign_svm_window_key_proof, svm_flat_fee_from_compute_budget_max,
    svm_pubkey_base58, svm_pubkey_bytes, svm_window_by_key_path, svm_window_key_proof_path,
    svm_window_key_proof_sign_bytes, svm_window_limits_notice, svm_window_path,
    validate_open_svm_window, verify_svm_window_key_proof, OpenSvmWindowParams,
    PreparedSvmWindowKeyProof, SvmPubkeyInput, SvmWindowKeyProofInfo, SvmWindowKeyProofParams,
    SvmWindowStatus, SPL_TOKEN_2022_PROGRAM_ID, SPL_TOKEN_PROGRAM_ID, SVM_DISABLED_CHAIN_IDS,
    SVM_PARAMS_PATH, SVM_WINDOW_GRANT_REFUSED_TEXT, SVM_WINDOW_KEY_PROOF_PREFIX,
    SVM_WRITE_TYPE_URLS,
};

pub use qcb::{to_qcb_hex32, QcbHex32Input, QcbWithdrawParams};

pub use crossvm_svm::{
    bridge_svm_allowlist_entry, bridge_svm_call_data, bridge_svm_call_with_callback_data,
    bridge_svm_program_path, bridge_svm_target, crossvm_call_data, crossvm_call_with_callback_data,
    decode_bridge_answer, decode_crossvm_svm_instruction, encode_crossvm_svm_instruction,
    encode_crossvm_svm_instruction_hex, fetch_bridge_svm_program, is_canonical_svm_program,
    parse_bridge_svm_program, BridgeSvmAllowlistEntry, BridgeSvmPinMode, BridgeSvmProgram,
    SvmAccountMeta, SvmAccountMetaInput, SvmInstruction, CROSSVM_BRIDGE_CALLBACK_BIT,
    CROSSVM_BRIDGE_CALL_SELECTOR, CROSSVM_BRIDGE_CALL_SIGNATURE,
    CROSSVM_BRIDGE_CALL_WITH_CALLBACK_SELECTOR, CROSSVM_BRIDGE_CALL_WITH_CALLBACK_SIGNATURE,
    CROSSVM_BRIDGE_PRECOMPILE, CROSSVM_BRIDGE_TARGET_VM_COSMWASM, CROSSVM_BRIDGE_TARGET_VM_SVM,
};

pub use msg::crossvm::{
    fetch_strict_delisted, is_crossvm_bridge_svm_enabled, strict_delisted_from_rest_json,
    CrossvmValidateOptions, CROSSVM_BRIDGE_SVM_FEATURE, SVM_BRIDGE_BUILTIN_PROGRAMS,
};
