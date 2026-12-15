//! `qorechain.pqc.v1` message composers.
//!
//! The generated prost type names normalize the proto `PQC` acronym to `Pqc`
//! (e.g. `MsgRegisterPqcKey`), but the on-chain type URLs use the original proto
//! message names (`MsgRegisterPQCKey`), which is what the chain's interface
//! registry resolves - the constants below carry those exact strings.

use crate::msg::to_any;
use crate::proto::qorechain::pqc::v1 as pb;
use cosmrs::Any;

/// `/qorechain.pqc.v1.MsgRegisterPQCKey` type URL (legacy v1).
pub const REGISTER_PQC_KEY: &str = "/qorechain.pqc.v1.MsgRegisterPQCKey";
/// `/qorechain.pqc.v1.MsgRegisterPQCKeyV2` type URL.
pub const REGISTER_PQC_KEY_V2: &str = "/qorechain.pqc.v1.MsgRegisterPQCKeyV2";
/// `/qorechain.pqc.v1.MsgMigratePQCKey` type URL.
pub const MIGRATE_PQC_KEY: &str = "/qorechain.pqc.v1.MsgMigratePQCKey";
/// `/qorechain.pqc.v1.MsgDeprecateAlgorithm` type URL.
pub const DEPRECATE_ALGORITHM: &str = "/qorechain.pqc.v1.MsgDeprecateAlgorithm";
/// `/qorechain.pqc.v1.MsgDisableAlgorithm` type URL.
pub const DISABLE_ALGORITHM: &str = "/qorechain.pqc.v1.MsgDisableAlgorithm";
/// `/qorechain.pqc.v1.MsgRegisterKEMKey` type URL (chain v3.2.5).
pub const REGISTER_KEM_KEY: &str = "/qorechain.pqc.v1.MsgRegisterKEMKey";
/// `/qorechain.pqc.v1.MsgRemoveKEMKey` type URL (chain v3.2.5).
pub const REMOVE_KEM_KEY: &str = "/qorechain.pqc.v1.MsgRemoveKEMKey";
/// `/qorechain.pqc.v1.MsgRotatePQCKey` type URL.
pub const ROTATE_PQC_KEY: &str = "/qorechain.pqc.v1.MsgRotatePQCKey";
/// `/qorechain.pqc.v1.MsgProvePQCKeyPossession` type URL: proves possession
/// of the sender's already registered key. Sent hybrid-signed.
pub const PROVE_PQC_KEY_POSSESSION: &str = "/qorechain.pqc.v1.MsgProvePQCKeyPossession";

/// Builds `MsgRegisterPQCKey` (legacy v1, defaults to Dilithium-5).
pub fn register_pqc_key(
    sender: impl Into<String>,
    dilithium_pubkey: Vec<u8>,
    ecdsa_pubkey: Vec<u8>,
    key_type: impl Into<String>,
) -> pb::MsgRegisterPqcKey {
    pb::MsgRegisterPqcKey {
        sender: sender.into(),
        dilithium_pubkey,
        ecdsa_pubkey,
        key_type: key_type.into(),
    }
}

/// Builds `MsgRegisterPQCKey` packed into an `Any`.
pub fn register_pqc_key_any(
    sender: impl Into<String>,
    dilithium_pubkey: Vec<u8>,
    ecdsa_pubkey: Vec<u8>,
    key_type: impl Into<String>,
) -> Any {
    to_any(
        &register_pqc_key(sender, dilithium_pubkey, ecdsa_pubkey, key_type),
        REGISTER_PQC_KEY,
    )
}

/// Builds `MsgRegisterPQCKeyV2` with explicit algorithm selection.
pub fn register_pqc_key_v2(
    sender: impl Into<String>,
    public_key: Vec<u8>,
    algorithm_id: u32,
    ecdsa_pubkey: Vec<u8>,
    key_type: impl Into<String>,
) -> pb::MsgRegisterPqcKeyV2 {
    pb::MsgRegisterPqcKeyV2 {
        sender: sender.into(),
        public_key,
        algorithm_id,
        ecdsa_pubkey,
        key_type: key_type.into(),
        // Optional from chain v3.2.3. Left empty it stays off the wire, so a
        // node below v3.2.3 accepts the message; see `pqc_dx` for attaching it.
        proof_of_possession: Vec::new(),
    }
}

/// Builds `MsgRegisterPQCKeyV2` packed into an `Any`.
pub fn register_pqc_key_v2_any(
    sender: impl Into<String>,
    public_key: Vec<u8>,
    algorithm_id: u32,
    ecdsa_pubkey: Vec<u8>,
    key_type: impl Into<String>,
) -> Any {
    to_any(
        &register_pqc_key_v2(sender, public_key, algorithm_id, ecdsa_pubkey, key_type),
        REGISTER_PQC_KEY_V2,
    )
}

/// Builds `MsgMigratePQCKey`. `old_signature` / `new_signature` cover the
/// per-network migration sign-bytes ([`crate::signbytes::migration_sign_bytes`],
/// v1 or v2 as the chain verifies).
pub fn migrate_pqc_key(
    sender: impl Into<String>,
    old_public_key: Vec<u8>,
    new_public_key: Vec<u8>,
    new_algorithm_id: u32,
    old_signature: Vec<u8>,
    new_signature: Vec<u8>,
) -> pb::MsgMigratePqcKey {
    pb::MsgMigratePqcKey {
        sender: sender.into(),
        old_public_key,
        new_public_key,
        new_algorithm_id,
        old_signature,
        new_signature,
    }
}

/// Builds `MsgMigratePQCKey` packed into an `Any`.
pub fn migrate_pqc_key_any(
    sender: impl Into<String>,
    old_public_key: Vec<u8>,
    new_public_key: Vec<u8>,
    new_algorithm_id: u32,
    old_signature: Vec<u8>,
    new_signature: Vec<u8>,
) -> Any {
    to_any(
        &migrate_pqc_key(
            sender,
            old_public_key,
            new_public_key,
            new_algorithm_id,
            old_signature,
            new_signature,
        ),
        MIGRATE_PQC_KEY,
    )
}

/// Builds `MsgDeprecateAlgorithm`.
pub fn deprecate_algorithm(
    authority: impl Into<String>,
    algorithm_id: u32,
    migration_blocks: i64,
    replacement_algorithm_id: u32,
) -> pb::MsgDeprecateAlgorithm {
    pb::MsgDeprecateAlgorithm {
        authority: authority.into(),
        algorithm_id,
        migration_blocks,
        replacement_algorithm_id,
    }
}

/// Builds `MsgDeprecateAlgorithm` packed into an `Any`.
pub fn deprecate_algorithm_any(
    authority: impl Into<String>,
    algorithm_id: u32,
    migration_blocks: i64,
    replacement_algorithm_id: u32,
) -> Any {
    to_any(
        &deprecate_algorithm(
            authority,
            algorithm_id,
            migration_blocks,
            replacement_algorithm_id,
        ),
        DEPRECATE_ALGORITHM,
    )
}

/// Builds `MsgDisableAlgorithm`.
pub fn disable_algorithm(
    authority: impl Into<String>,
    algorithm_id: u32,
    reason: impl Into<String>,
) -> pb::MsgDisableAlgorithm {
    pb::MsgDisableAlgorithm {
        authority: authority.into(),
        algorithm_id,
        reason: reason.into(),
    }
}

/// Builds `MsgDisableAlgorithm` packed into an `Any`.
pub fn disable_algorithm_any(
    authority: impl Into<String>,
    algorithm_id: u32,
    reason: impl Into<String>,
) -> Any {
    to_any(
        &disable_algorithm(authority, algorithm_id, reason),
        DISABLE_ALGORITHM,
    )
}

/// Builds `MsgRotatePQCKey` (v3.1.85): rotates an account's PQC key to a NEW key
/// of the SAME algorithm. Both `old_signature` and `new_signature` are ML-DSA-87
/// signatures over the domain-separated rotation string (see
/// [`crate::authenticator::rotation_sign_bytes`]). The message is `sender`-signed
/// and must be broadcast hybrid-cosigned with the OLD key (still the registered
/// key until the rotation lands).
pub fn rotate_pqc_key(
    sender: impl Into<String>,
    old_public_key: Vec<u8>,
    new_public_key: Vec<u8>,
    old_signature: Vec<u8>,
    new_signature: Vec<u8>,
) -> pb::MsgRotatePqcKey {
    pb::MsgRotatePqcKey {
        sender: sender.into(),
        old_public_key,
        new_public_key,
        old_signature,
        new_signature,
    }
}

/// Builds `MsgRotatePQCKey` packed into an `Any`.
pub fn rotate_pqc_key_any(
    sender: impl Into<String>,
    old_public_key: Vec<u8>,
    new_public_key: Vec<u8>,
    old_signature: Vec<u8>,
    new_signature: Vec<u8>,
) -> Any {
    to_any(
        &rotate_pqc_key(
            sender,
            old_public_key,
            new_public_key,
            old_signature,
            new_signature,
        ),
        ROTATE_PQC_KEY,
    )
}

// --------------------------------------------------------------------------- //
// v3.2.0: the EVM authorisation window
// --------------------------------------------------------------------------- //

/// `/qorechain.pqc.v1.MsgOpenEVMWindow` type URL (chain v3.2.0).
pub const OPEN_EVM_WINDOW: &str = "/qorechain.pqc.v1.MsgOpenEVMWindow";
/// `/qorechain.pqc.v1.MsgCloseEVMWindow` type URL (chain v3.2.0).
pub const CLOSE_EVM_WINDOW: &str = "/qorechain.pqc.v1.MsgCloseEVMWindow";

/// Builds `MsgOpenEVMWindow`, validating the bounds the chain enforces in
/// `ValidateBasic` so a caller fails fast instead of paying for a refused
/// transaction.
///
/// From chain v3.2.0 an EVM-lane transaction is admitted only from an account
/// that has a registered post-quantum key AND an open, unexhausted window. This
/// message travels the **Cosmos lane**, so it carries the account's hybrid
/// signature - the classical key alone can never open a window. Opening
/// **replaces** any existing window rather than adding to it.
///
/// Every field is required: the chain refuses an omitted field rather than
/// defaulting it. `blocks` must be in `1..=17280`
/// ([`MAX_EVM_WINDOW_BLOCKS`](crate::evm_window::MAX_EVM_WINDOW_BLOCKS)),
/// `max_txs` in `1..=1000`
/// ([`MAX_EVM_WINDOW_TXS`](crate::evm_window::MAX_EVM_WINDOW_TXS)), and
/// `max_value` a positive integer uqor amount (`cosmos.Int`).
///
/// The window must carry a scope: `native_only`, or a non-empty
/// `allowed_targets` ([`EvmWindowScope::native_only`],
/// [`EvmWindowScope::allowed_targets`]). A window without either lets the
/// classical key call any contract with any calldata until it expires or is
/// used up, so it is built only from [`EvmWindowScope::unscoped`]; see
/// [`require_evm_window_scope`](crate::evm_window::require_evm_window_scope).
/// `native_only` and `allowed_targets` are chain v3.2.3 fields and the
/// `validators`, `staking_validators` and `ibc_receivers` grants v3.2.8
/// fields: a node below a field's version refuses a message that sets it.
///
/// From v3.2.8 the standard precompile methods are deny-by-default through a
/// window: staking delegate / redelegate need the validator in
/// `staking_validators`, an ICS-20 transfer needs `"<channel>/<receiver>"` in
/// `ibc_receivers`, and undelegate, votes and withdraw-address changes are
/// refused through the window (send them as a PQC-signed Cosmos
/// transaction). Rotating, migrating or re-registering the PQC key closes the
/// window.
///
/// Three traps, in full in [`crate::evm_window`]: opening **advances** the
/// account's sequence, which is also the EVM nonce (open, then read the nonce,
/// then sign the EVM transaction); `max_value` bounds the transferred value
/// **plus** the maximum fee (gas limit × gas fee cap); and 17280 blocks is NOT
/// "about 24 hours" on any live QoreChain network.
///
/// # Errors
///
/// Returns [`Error::EvmWindow`](crate::Error::EvmWindow) naming the bound or
/// the scope rule that was violated, or when the sender is not a `qor`
/// account address. The chain compares the sender exactly, so an all
/// upper-case sender is sent lower-cased and a mixed-case one is refused.
///
/// [`EvmWindowScope::native_only`]: crate::evm_window::EvmWindowScope::native_only
/// [`EvmWindowScope::allowed_targets`]: crate::evm_window::EvmWindowScope::allowed_targets
/// [`EvmWindowScope::unscoped`]: crate::evm_window::EvmWindowScope::unscoped
pub fn open_evm_window(
    sender: impl Into<String>,
    blocks: u64,
    max_txs: u64,
    max_value: &str,
    scope: &crate::evm_window::EvmWindowScope,
) -> crate::Result<pb::MsgOpenEvmWindow> {
    let sender = crate::evm_window::normalize_sender(&sender.into())?;
    let params = crate::evm_window::validate_evm_window_params(blocks, max_txs, max_value)?;
    crate::evm_window::validate_evm_window_scope(scope)?;
    crate::evm_window::require_evm_window_scope(scope)?;
    Ok(pb::MsgOpenEvmWindow {
        sender,
        blocks: params.blocks,
        max_txs: params.max_txs,
        max_value: params.max_value,
        native_only: scope.native_only,
        allowed_targets: scope.allowed_targets.clone(),
        validators: scope.validators.clone(),
        staking_validators: scope.staking_validators.clone(),
        ibc_receivers: scope.ibc_receivers.clone(),
    })
}

/// Builds `MsgOpenEVMWindow` packed into an `Any`.
///
/// # Errors
///
/// As [`open_evm_window`].
pub fn open_evm_window_any(
    sender: impl Into<String>,
    blocks: u64,
    max_txs: u64,
    max_value: &str,
    scope: &crate::evm_window::EvmWindowScope,
) -> crate::Result<Any> {
    Ok(to_any(
        &open_evm_window(sender, blocks, max_txs, max_value, scope)?,
        OPEN_EVM_WINDOW,
    ))
}

/// Builds `MsgOpenEVMWindow` narrowed to plain native transfers (`native_only`)
/// and/or to the recipients in `allowed_targets` (at most 16), chain v3.2.3.
/// At least one of the two must be set; for a window without a scope use
/// [`open_evm_window`] with
/// [`EvmWindowScope::unscoped`](crate::evm_window::EvmWindowScope::unscoped).
///
/// Both are new fields: a node below v3.2.3 refuses the whole transaction when
/// either is set, so use this only once the network has applied v3.2.3
/// ([`crate::upgrades::require_upgrade_applied`]).
///
/// # Errors
///
/// [`Error::EvmWindow`](crate::Error::EvmWindow) naming the violated rule.
pub fn open_evm_window_scoped(
    sender: impl Into<String>,
    blocks: u64,
    max_txs: u64,
    max_value: &str,
    native_only: bool,
    allowed_targets: Vec<String>,
) -> crate::Result<pb::MsgOpenEvmWindow> {
    let scope = crate::evm_window::EvmWindowScope {
        native_only,
        allowed_targets,
        ..Default::default()
    };
    open_evm_window(sender, blocks, max_txs, max_value, &scope)
}

/// [`open_evm_window`] under its earlier name: builds `MsgOpenEVMWindow` with a
/// full [`EvmWindowScope`](crate::evm_window::EvmWindowScope), under the same
/// scope rule.
///
/// # Errors
///
/// [`Error::EvmWindow`](crate::Error::EvmWindow) naming the violated rule.
pub fn open_evm_window_with_scope(
    sender: impl Into<String>,
    blocks: u64,
    max_txs: u64,
    max_value: &str,
    scope: &crate::evm_window::EvmWindowScope,
) -> crate::Result<pb::MsgOpenEvmWindow> {
    open_evm_window(sender, blocks, max_txs, max_value, scope)
}

/// Builds `MsgOpenEVMWindow` with a scope, packed into an `Any`.
///
/// # Errors
///
/// As [`open_evm_window`].
pub fn open_evm_window_with_scope_any(
    sender: impl Into<String>,
    blocks: u64,
    max_txs: u64,
    max_value: &str,
    scope: &crate::evm_window::EvmWindowScope,
) -> crate::Result<Any> {
    open_evm_window_any(sender, blocks, max_txs, max_value, scope)
}

/// Builds `MsgCloseEVMWindow`: closes the sender's window, effective in the same
/// block. The chain compares the sender exactly, so an all upper-case sender is
/// lower-cased; any other sender is used as given. Use [`try_close_evm_window`]
/// to also refuse a mixed-case sender and check it is a `qor` account address.
pub fn close_evm_window(sender: impl Into<String>) -> pb::MsgCloseEvmWindow {
    pb::MsgCloseEvmWindow {
        sender: crate::evm_window::lower_upper_sender(sender.into()),
    }
}

/// Builds `MsgCloseEVMWindow` packed into an `Any`. As [`close_evm_window`].
pub fn close_evm_window_any(sender: impl Into<String>) -> Any {
    to_any(&close_evm_window(sender), CLOSE_EVM_WINDOW)
}

/// Builds `MsgCloseEVMWindow` with the sender checked: an all upper-case sender
/// is sent lower-cased, a mixed-case one is refused (bech32 does not allow
/// mixed case, BIP-173), and it must be a `qor` account address.
///
/// # Errors
///
/// [`Error::EvmWindow`](crate::Error::EvmWindow) when the sender is not a
/// `qor` account address.
pub fn try_close_evm_window(sender: impl Into<String>) -> crate::Result<pb::MsgCloseEvmWindow> {
    Ok(pb::MsgCloseEvmWindow {
        sender: crate::evm_window::normalize_sender(&sender.into())?,
    })
}

/// Builds the checked `MsgCloseEVMWindow` packed into an `Any`.
///
/// # Errors
///
/// As [`try_close_evm_window`].
pub fn try_close_evm_window_any(sender: impl Into<String>) -> crate::Result<Any> {
    Ok(to_any(&try_close_evm_window(sender)?, CLOSE_EVM_WINDOW))
}

// --------------------------------------------------------------------------- //
// v3.2.2: EIP-7702 delegation consent
// --------------------------------------------------------------------------- //

/// `/qorechain.pqc.v1.MsgAuthorizeEVMDelegation` type URL (chain v3.2.2).
pub const AUTHORIZE_EVM_DELEGATION: &str = "/qorechain.pqc.v1.MsgAuthorizeEVMDelegation";
/// `/qorechain.pqc.v1.MsgClearEVMDelegation` type URL (chain v3.2.2).
pub const CLEAR_EVM_DELEGATION: &str = "/qorechain.pqc.v1.MsgClearEVMDelegation";

/// Builds `MsgAuthorizeEVMDelegation`: the sender's post-quantum consent to one
/// EIP-7702 delegation of its own account (chain v3.2.2). Single use, bounded in
/// blocks (`1..=17280`), replaces any earlier consent, revoked by
/// `MsgCloseEVMWindow`. Broadcasting it ADVANCES the account's nonce; see
/// [`crate::evm_delegation`] for the ordering.
///
/// An all upper-case sender is sent lower-cased (the chain compares the sender
/// exactly) and a mixed-case one is refused.
///
/// # Errors
///
/// [`Error::Pqc`](crate::Error::Pqc) when the delegate or the bound is
/// invalid; [`Error::EvmWindow`](crate::Error::EvmWindow) when the sender is
/// not a `qor` account address.
pub fn authorize_evm_delegation(
    sender: impl Into<String>,
    delegate: &str,
    blocks: u64,
) -> crate::Result<pb::MsgAuthorizeEvmDelegation> {
    let sender = crate::evm_window::normalize_sender(&sender.into())?;
    let delegate = crate::evm_delegation::validate_evm_delegation_consent(delegate, blocks)?;
    Ok(pb::MsgAuthorizeEvmDelegation {
        sender,
        delegate,
        blocks,
    })
}

/// Builds `MsgAuthorizeEVMDelegation` packed into an `Any`.
///
/// # Errors
///
/// As [`authorize_evm_delegation`].
pub fn authorize_evm_delegation_any(
    sender: impl Into<String>,
    delegate: &str,
    blocks: u64,
) -> crate::Result<Any> {
    Ok(to_any(
        &authorize_evm_delegation(sender, delegate, blocks)?,
        AUTHORIZE_EVM_DELEGATION,
    ))
}

/// Builds `MsgClearEVMDelegation`: removes the sender's installed delegation on
/// the Cosmos lane, with no EVM transaction (chain v3.2.2). An all upper-case
/// sender is lower-cased (the chain compares the sender exactly); any other
/// sender is used as given. Use [`try_clear_evm_delegation`] to also refuse a
/// mixed-case sender and check it is a `qor` account address.
pub fn clear_evm_delegation(sender: impl Into<String>) -> pb::MsgClearEvmDelegation {
    pb::MsgClearEvmDelegation {
        sender: crate::evm_window::lower_upper_sender(sender.into()),
    }
}

/// Builds `MsgClearEVMDelegation` packed into an `Any`. As
/// [`clear_evm_delegation`].
pub fn clear_evm_delegation_any(sender: impl Into<String>) -> Any {
    to_any(&clear_evm_delegation(sender), CLEAR_EVM_DELEGATION)
}

/// Builds `MsgClearEVMDelegation` with the sender checked: an all upper-case
/// sender is sent lower-cased, a mixed-case one is refused (bech32 does not
/// allow mixed case, BIP-173), and it must be a `qor` account address.
///
/// # Errors
///
/// [`Error::EvmWindow`](crate::Error::EvmWindow) when the sender is not a
/// `qor` account address.
pub fn try_clear_evm_delegation(
    sender: impl Into<String>,
) -> crate::Result<pb::MsgClearEvmDelegation> {
    Ok(pb::MsgClearEvmDelegation {
        sender: crate::evm_window::normalize_sender(&sender.into())?,
    })
}

/// Builds the checked `MsgClearEVMDelegation` packed into an `Any`.
///
/// # Errors
///
/// As [`try_clear_evm_delegation`].
pub fn try_clear_evm_delegation_any(sender: impl Into<String>) -> crate::Result<Any> {
    Ok(to_any(
        &try_clear_evm_delegation(sender)?,
        CLEAR_EVM_DELEGATION,
    ))
}

/// Builds `MsgRegisterKEMKey` (chain v3.2.5): publish `public_key` so anyone can
/// encrypt to `sender`. `algorithm_id` is a KEM algorithm of the on-chain
/// registry ([`crate::kem::KEM_ALGORITHM_ML_KEM_1024`], 2, is the one
/// registered). Sending it again replaces the published key. It must go out
/// hybrid-signed (the sender needs a registered ML-DSA-87 key); the chain has
/// no classical path for it.
///
/// # Errors
///
/// [`crate::Error::Pqc`] when an ML-KEM-1024 key fails
/// [`crate::kem::validate_kem_public_key`].
pub fn register_kem_key(
    sender: impl Into<String>,
    public_key: Vec<u8>,
    algorithm_id: u32,
) -> crate::Result<pb::MsgRegisterKemKey> {
    crate::kem::validate_kem_public_key(algorithm_id, &public_key)?;
    Ok(pb::MsgRegisterKemKey {
        sender: sender.into(),
        algorithm_id,
        public_key,
    })
}

/// Builds `MsgRegisterKEMKey` packed into an `Any`.
///
/// # Errors
///
/// As [`register_kem_key`].
pub fn register_kem_key_any(
    sender: impl Into<String>,
    public_key: Vec<u8>,
    algorithm_id: u32,
) -> crate::Result<Any> {
    Ok(to_any(
        &register_kem_key(sender, public_key, algorithm_id)?,
        REGISTER_KEM_KEY,
    ))
}

/// Builds `MsgRemoveKEMKey` (chain v3.2.5): withdraw the sender's published KEM
/// key. Hybrid-signed, like registration.
pub fn remove_kem_key(sender: impl Into<String>) -> pb::MsgRemoveKemKey {
    pb::MsgRemoveKemKey {
        sender: sender.into(),
    }
}

/// Builds `MsgRemoveKEMKey` packed into an `Any`.
pub fn remove_kem_key_any(sender: impl Into<String>) -> Any {
    to_any(&remove_kem_key(sender), REMOVE_KEM_KEY)
}

// --------------------------------------------------------------------------- //
// v3.2.9: the SVM authorisation window
// --------------------------------------------------------------------------- //

/// `/qorechain.pqc.v1.MsgOpenSVMWindow` type URL (chain v3.2.9).
pub const OPEN_SVM_WINDOW: &str = "/qorechain.pqc.v1.MsgOpenSVMWindow";
/// `/qorechain.pqc.v1.MsgCloseSVMWindow` type URL (chain v3.2.9).
pub const CLOSE_SVM_WINDOW: &str = "/qorechain.pqc.v1.MsgCloseSVMWindow";

/// Builds `MsgOpenSVMWindow` (chain v3.2.9), checking the bounds the chain
/// enforces first ([`crate::svm_window::validate_open_svm_window`]): a
/// canonical sender, a 32-byte key, `blocks >= 1`, `max_txs >= 1`, a 64-byte
/// key proof ([`crate::svm_window::sign_svm_window_key_proof`]), 32-byte base58
/// program ids, the on-behalf and bridge (chain v3.2.10) budgets against the
/// flat fee when given, and a
/// refusal on a network whose SVM lane is off when `chain_id` is given.
///
/// Opening replaces any existing SVM window of the sender. Show
/// [`crate::svm_window::svm_window_limits_notice`] to the user.
///
/// # Errors
///
/// [`Error::InvalidInput`](crate::Error::InvalidInput) naming the violated rule.
pub fn open_svm_window(
    params: &crate::svm_window::OpenSvmWindowParams,
) -> crate::Result<pb::MsgOpenSvmWindow> {
    crate::svm_window::validate_open_svm_window(params)
}

/// Builds `MsgOpenSVMWindow` packed into an `Any`.
///
/// # Errors
///
/// As [`open_svm_window`].
pub fn open_svm_window_any(params: &crate::svm_window::OpenSvmWindowParams) -> crate::Result<Any> {
    Ok(to_any(&open_svm_window(params)?, OPEN_SVM_WINDOW))
}

/// Builds `MsgCloseSVMWindow` (chain v3.2.9); the revocation takes effect at
/// once.
///
/// # Errors
///
/// [`Error::InvalidInput`](crate::Error::InvalidInput) when `sender` is not a
/// canonical (lower-case) bech32 address.
pub fn close_svm_window(sender: &str) -> crate::Result<pb::MsgCloseSvmWindow> {
    crate::address::require_canonical_bech32(sender, "sender")?;
    Ok(pb::MsgCloseSvmWindow {
        sender: sender.to_string(),
    })
}

/// Builds `MsgCloseSVMWindow` packed into an `Any`.
///
/// # Errors
///
/// As [`close_svm_window`].
pub fn close_svm_window_any(sender: &str) -> crate::Result<Any> {
    Ok(to_any(&close_svm_window(sender)?, CLOSE_SVM_WINDOW))
}

// --------------------------------------------------------------------------- //
// Proof of possession of a registered key
// --------------------------------------------------------------------------- //

/// Builds `MsgProvePQCKeyPossession`: the sender's REGISTERED key signs the
/// proof-of-possession bytes over itself (the same bytes as the proof of
/// `MsgRegisterPQCKeyV2`), and the chain marks the key `possession_proven`
/// without registering it again. Send it as a normal hybrid transaction of
/// that account. To sign the proof too, use
/// [`crate::key_integrity::build_prove_pqc_key_possession_msg`]; to check and
/// send in one call, [`crate::pqc_dx::PqcDx::ensure_pqc_possession_proven`].
pub fn prove_pqc_key_possession(
    sender: impl Into<String>,
    proof_of_possession: Vec<u8>,
) -> pb::MsgProvePqcKeyPossession {
    pb::MsgProvePqcKeyPossession {
        sender: sender.into(),
        proof_of_possession,
    }
}

/// Builds `MsgProvePQCKeyPossession` packed into an `Any`.
pub fn prove_pqc_key_possession_any(
    sender: impl Into<String>,
    proof_of_possession: Vec<u8>,
) -> Any {
    to_any(
        &prove_pqc_key_possession(sender, proof_of_possession),
        PROVE_PQC_KEY_POSSESSION,
    )
}
