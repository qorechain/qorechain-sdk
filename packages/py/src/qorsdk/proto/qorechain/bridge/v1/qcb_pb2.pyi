from cosmos.msg.v1 import msg_pb2 as _msg_pb2
from cosmos_proto import cosmos_pb2 as _cosmos_pb2
from gogoproto import gogo_pb2 as _gogo_pb2
from google.protobuf.internal import containers as _containers
from google.protobuf import descriptor as _descriptor
from google.protobuf import message as _message
from typing import ClassVar as _ClassVar, Iterable as _Iterable, Mapping as _Mapping, Optional as _Optional, Union as _Union

DESCRIPTOR: _descriptor.FileDescriptor

class QCBParams(_message.Message):
    __slots__ = ("require_pqc_submitter", "timelock_secs", "challenge_period_secs", "withdraw_expiry_secs", "refund_grace_secs", "max_queue_per_block", "fee_collector", "outbound_enabled", "wqor_enabled", "fee_burn_bps", "max_withdrawals_per_account_per_block", "max_new_deposits_per_attestor_per_block", "deposit_vote_ttl_secs", "max_open_votes_per_attestor")
    REQUIRE_PQC_SUBMITTER_FIELD_NUMBER: _ClassVar[int]
    TIMELOCK_SECS_FIELD_NUMBER: _ClassVar[int]
    CHALLENGE_PERIOD_SECS_FIELD_NUMBER: _ClassVar[int]
    WITHDRAW_EXPIRY_SECS_FIELD_NUMBER: _ClassVar[int]
    REFUND_GRACE_SECS_FIELD_NUMBER: _ClassVar[int]
    MAX_QUEUE_PER_BLOCK_FIELD_NUMBER: _ClassVar[int]
    FEE_COLLECTOR_FIELD_NUMBER: _ClassVar[int]
    OUTBOUND_ENABLED_FIELD_NUMBER: _ClassVar[int]
    WQOR_ENABLED_FIELD_NUMBER: _ClassVar[int]
    FEE_BURN_BPS_FIELD_NUMBER: _ClassVar[int]
    MAX_WITHDRAWALS_PER_ACCOUNT_PER_BLOCK_FIELD_NUMBER: _ClassVar[int]
    MAX_NEW_DEPOSITS_PER_ATTESTOR_PER_BLOCK_FIELD_NUMBER: _ClassVar[int]
    DEPOSIT_VOTE_TTL_SECS_FIELD_NUMBER: _ClassVar[int]
    MAX_OPEN_VOTES_PER_ATTESTOR_FIELD_NUMBER: _ClassVar[int]
    require_pqc_submitter: bool
    timelock_secs: int
    challenge_period_secs: int
    withdraw_expiry_secs: int
    refund_grace_secs: int
    max_queue_per_block: int
    fee_collector: str
    outbound_enabled: bool
    wqor_enabled: bool
    fee_burn_bps: int
    max_withdrawals_per_account_per_block: int
    max_new_deposits_per_attestor_per_block: int
    deposit_vote_ttl_secs: int
    max_open_votes_per_attestor: int
    def __init__(self, require_pqc_submitter: bool = ..., timelock_secs: _Optional[int] = ..., challenge_period_secs: _Optional[int] = ..., withdraw_expiry_secs: _Optional[int] = ..., refund_grace_secs: _Optional[int] = ..., max_queue_per_block: _Optional[int] = ..., fee_collector: _Optional[str] = ..., outbound_enabled: bool = ..., wqor_enabled: bool = ..., fee_burn_bps: _Optional[int] = ..., max_withdrawals_per_account_per_block: _Optional[int] = ..., max_new_deposits_per_attestor_per_block: _Optional[int] = ..., deposit_vote_ttl_secs: _Optional[int] = ..., max_open_votes_per_attestor: _Optional[int] = ...) -> None: ...

class QCBCommitteeMember(_message.Message):
    __slots__ = ("account", "key", "pq_key")
    ACCOUNT_FIELD_NUMBER: _ClassVar[int]
    KEY_FIELD_NUMBER: _ClassVar[int]
    PQ_KEY_FIELD_NUMBER: _ClassVar[int]
    account: str
    key: str
    pq_key: str
    def __init__(self, account: _Optional[str] = ..., key: _Optional[str] = ..., pq_key: _Optional[str] = ...) -> None: ...

class QCBRoute(_message.Message):
    __slots__ = ("route", "kind", "counterparty_chain_id", "vault", "status", "deposits_open", "withdrawals_open", "verifier", "attestation_threshold", "min_attestors", "committee", "committee_threshold", "guardians", "next_withdrawal_nonce", "pq_committee_threshold", "committee_epoch", "vault_reserved_recipients")
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    KIND_FIELD_NUMBER: _ClassVar[int]
    COUNTERPARTY_CHAIN_ID_FIELD_NUMBER: _ClassVar[int]
    VAULT_FIELD_NUMBER: _ClassVar[int]
    STATUS_FIELD_NUMBER: _ClassVar[int]
    DEPOSITS_OPEN_FIELD_NUMBER: _ClassVar[int]
    WITHDRAWALS_OPEN_FIELD_NUMBER: _ClassVar[int]
    VERIFIER_FIELD_NUMBER: _ClassVar[int]
    ATTESTATION_THRESHOLD_FIELD_NUMBER: _ClassVar[int]
    MIN_ATTESTORS_FIELD_NUMBER: _ClassVar[int]
    COMMITTEE_FIELD_NUMBER: _ClassVar[int]
    COMMITTEE_THRESHOLD_FIELD_NUMBER: _ClassVar[int]
    GUARDIANS_FIELD_NUMBER: _ClassVar[int]
    NEXT_WITHDRAWAL_NONCE_FIELD_NUMBER: _ClassVar[int]
    PQ_COMMITTEE_THRESHOLD_FIELD_NUMBER: _ClassVar[int]
    COMMITTEE_EPOCH_FIELD_NUMBER: _ClassVar[int]
    VAULT_RESERVED_RECIPIENTS_FIELD_NUMBER: _ClassVar[int]
    route: str
    kind: str
    counterparty_chain_id: int
    vault: str
    status: str
    deposits_open: bool
    withdrawals_open: bool
    verifier: str
    attestation_threshold: int
    min_attestors: int
    committee: _containers.RepeatedCompositeFieldContainer[QCBCommitteeMember]
    committee_threshold: int
    guardians: _containers.RepeatedScalarFieldContainer[str]
    next_withdrawal_nonce: int
    pq_committee_threshold: int
    committee_epoch: int
    vault_reserved_recipients: _containers.RepeatedScalarFieldContainer[str]
    def __init__(self, route: _Optional[str] = ..., kind: _Optional[str] = ..., counterparty_chain_id: _Optional[int] = ..., vault: _Optional[str] = ..., status: _Optional[str] = ..., deposits_open: bool = ..., withdrawals_open: bool = ..., verifier: _Optional[str] = ..., attestation_threshold: _Optional[int] = ..., min_attestors: _Optional[int] = ..., committee: _Optional[_Iterable[_Union[QCBCommitteeMember, _Mapping]]] = ..., committee_threshold: _Optional[int] = ..., guardians: _Optional[_Iterable[str]] = ..., next_withdrawal_nonce: _Optional[int] = ..., pq_committee_threshold: _Optional[int] = ..., committee_epoch: _Optional[int] = ..., vault_reserved_recipients: _Optional[_Iterable[str]] = ...) -> None: ...

class QCBCommitteeEpoch(_message.Message):
    __slots__ = ("route", "epoch", "committee", "committee_threshold", "pq_committee_threshold", "until")
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    EPOCH_FIELD_NUMBER: _ClassVar[int]
    COMMITTEE_FIELD_NUMBER: _ClassVar[int]
    COMMITTEE_THRESHOLD_FIELD_NUMBER: _ClassVar[int]
    PQ_COMMITTEE_THRESHOLD_FIELD_NUMBER: _ClassVar[int]
    UNTIL_FIELD_NUMBER: _ClassVar[int]
    route: str
    epoch: int
    committee: _containers.RepeatedCompositeFieldContainer[QCBCommitteeMember]
    committee_threshold: int
    pq_committee_threshold: int
    until: int
    def __init__(self, route: _Optional[str] = ..., epoch: _Optional[int] = ..., committee: _Optional[_Iterable[_Union[QCBCommitteeMember, _Mapping]]] = ..., committee_threshold: _Optional[int] = ..., pq_committee_threshold: _Optional[int] = ..., until: _Optional[int] = ...) -> None: ...

class QCBAsset(_message.Message):
    __slots__ = ("route", "token", "symbol", "decimals", "enabled", "min_withdraw", "withdraw_fee", "max_per_transfer_in", "max_per_transfer_out", "daily_in", "daily_out", "max_minted", "large_deposit_threshold", "qor_native", "vault_min_release", "vault_max_per_transfer_out", "vault_daily_out")
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    TOKEN_FIELD_NUMBER: _ClassVar[int]
    SYMBOL_FIELD_NUMBER: _ClassVar[int]
    DECIMALS_FIELD_NUMBER: _ClassVar[int]
    ENABLED_FIELD_NUMBER: _ClassVar[int]
    MIN_WITHDRAW_FIELD_NUMBER: _ClassVar[int]
    WITHDRAW_FEE_FIELD_NUMBER: _ClassVar[int]
    MAX_PER_TRANSFER_IN_FIELD_NUMBER: _ClassVar[int]
    MAX_PER_TRANSFER_OUT_FIELD_NUMBER: _ClassVar[int]
    DAILY_IN_FIELD_NUMBER: _ClassVar[int]
    DAILY_OUT_FIELD_NUMBER: _ClassVar[int]
    MAX_MINTED_FIELD_NUMBER: _ClassVar[int]
    LARGE_DEPOSIT_THRESHOLD_FIELD_NUMBER: _ClassVar[int]
    QOR_NATIVE_FIELD_NUMBER: _ClassVar[int]
    VAULT_MIN_RELEASE_FIELD_NUMBER: _ClassVar[int]
    VAULT_MAX_PER_TRANSFER_OUT_FIELD_NUMBER: _ClassVar[int]
    VAULT_DAILY_OUT_FIELD_NUMBER: _ClassVar[int]
    route: str
    token: str
    symbol: str
    decimals: int
    enabled: bool
    min_withdraw: str
    withdraw_fee: str
    max_per_transfer_in: str
    max_per_transfer_out: str
    daily_in: str
    daily_out: str
    max_minted: str
    large_deposit_threshold: str
    qor_native: bool
    vault_min_release: str
    vault_max_per_transfer_out: str
    vault_daily_out: str
    def __init__(self, route: _Optional[str] = ..., token: _Optional[str] = ..., symbol: _Optional[str] = ..., decimals: _Optional[int] = ..., enabled: bool = ..., min_withdraw: _Optional[str] = ..., withdraw_fee: _Optional[str] = ..., max_per_transfer_in: _Optional[str] = ..., max_per_transfer_out: _Optional[str] = ..., daily_in: _Optional[str] = ..., daily_out: _Optional[str] = ..., max_minted: _Optional[str] = ..., large_deposit_threshold: _Optional[str] = ..., qor_native: bool = ..., vault_min_release: _Optional[str] = ..., vault_max_per_transfer_out: _Optional[str] = ..., vault_daily_out: _Optional[str] = ...) -> None: ...

class QCBAssetState(_message.Message):
    __slots__ = ("minted", "escrowed_out", "fees_accrued", "day_in", "day_out", "day_start", "in_hours", "out_hours", "hour_head")
    MINTED_FIELD_NUMBER: _ClassVar[int]
    ESCROWED_OUT_FIELD_NUMBER: _ClassVar[int]
    FEES_ACCRUED_FIELD_NUMBER: _ClassVar[int]
    DAY_IN_FIELD_NUMBER: _ClassVar[int]
    DAY_OUT_FIELD_NUMBER: _ClassVar[int]
    DAY_START_FIELD_NUMBER: _ClassVar[int]
    IN_HOURS_FIELD_NUMBER: _ClassVar[int]
    OUT_HOURS_FIELD_NUMBER: _ClassVar[int]
    HOUR_HEAD_FIELD_NUMBER: _ClassVar[int]
    minted: str
    escrowed_out: str
    fees_accrued: str
    day_in: str
    day_out: str
    day_start: int
    in_hours: _containers.RepeatedScalarFieldContainer[str]
    out_hours: _containers.RepeatedScalarFieldContainer[str]
    hour_head: int
    def __init__(self, minted: _Optional[str] = ..., escrowed_out: _Optional[str] = ..., fees_accrued: _Optional[str] = ..., day_in: _Optional[str] = ..., day_out: _Optional[str] = ..., day_start: _Optional[int] = ..., in_hours: _Optional[_Iterable[str]] = ..., out_hours: _Optional[_Iterable[str]] = ..., hour_head: _Optional[int] = ...) -> None: ...

class QCBAttestationRecord(_message.Message):
    __slots__ = ("attestor", "kind", "body", "pqc_signature", "height", "pqc_signature_sha256")
    ATTESTOR_FIELD_NUMBER: _ClassVar[int]
    KIND_FIELD_NUMBER: _ClassVar[int]
    BODY_FIELD_NUMBER: _ClassVar[int]
    PQC_SIGNATURE_FIELD_NUMBER: _ClassVar[int]
    HEIGHT_FIELD_NUMBER: _ClassVar[int]
    PQC_SIGNATURE_SHA256_FIELD_NUMBER: _ClassVar[int]
    attestor: str
    kind: int
    body: bytes
    pqc_signature: bytes
    height: int
    pqc_signature_sha256: bytes
    def __init__(self, attestor: _Optional[str] = ..., kind: _Optional[int] = ..., body: _Optional[bytes] = ..., pqc_signature: _Optional[bytes] = ..., height: _Optional[int] = ..., pqc_signature_sha256: _Optional[bytes] = ...) -> None: ...

class QCBDepositData(_message.Message):
    __slots__ = ("nonce", "token", "recipient", "amount", "src_tx_ref")
    NONCE_FIELD_NUMBER: _ClassVar[int]
    TOKEN_FIELD_NUMBER: _ClassVar[int]
    RECIPIENT_FIELD_NUMBER: _ClassVar[int]
    AMOUNT_FIELD_NUMBER: _ClassVar[int]
    SRC_TX_REF_FIELD_NUMBER: _ClassVar[int]
    nonce: int
    token: str
    recipient: str
    amount: str
    src_tx_ref: str
    def __init__(self, nonce: _Optional[int] = ..., token: _Optional[str] = ..., recipient: _Optional[str] = ..., amount: _Optional[str] = ..., src_tx_ref: _Optional[str] = ...) -> None: ...

class QCBDeposit(_message.Message):
    __slots__ = ("id", "route", "src_chain_id", "vault", "data", "digest", "status", "attestations", "ready_at", "created_height", "denom", "proven")
    ID_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    SRC_CHAIN_ID_FIELD_NUMBER: _ClassVar[int]
    VAULT_FIELD_NUMBER: _ClassVar[int]
    DATA_FIELD_NUMBER: _ClassVar[int]
    DIGEST_FIELD_NUMBER: _ClassVar[int]
    STATUS_FIELD_NUMBER: _ClassVar[int]
    ATTESTATIONS_FIELD_NUMBER: _ClassVar[int]
    READY_AT_FIELD_NUMBER: _ClassVar[int]
    CREATED_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    DENOM_FIELD_NUMBER: _ClassVar[int]
    PROVEN_FIELD_NUMBER: _ClassVar[int]
    id: str
    route: str
    src_chain_id: int
    vault: str
    data: QCBDepositData
    digest: str
    status: str
    attestations: _containers.RepeatedCompositeFieldContainer[QCBAttestationRecord]
    ready_at: int
    created_height: int
    denom: str
    proven: bool
    def __init__(self, id: _Optional[str] = ..., route: _Optional[str] = ..., src_chain_id: _Optional[int] = ..., vault: _Optional[str] = ..., data: _Optional[_Union[QCBDepositData, _Mapping]] = ..., digest: _Optional[str] = ..., status: _Optional[str] = ..., attestations: _Optional[_Iterable[_Union[QCBAttestationRecord, _Mapping]]] = ..., ready_at: _Optional[int] = ..., created_height: _Optional[int] = ..., denom: _Optional[str] = ..., proven: bool = ...) -> None: ...

class QCBReleaseSig(_message.Message):
    __slots__ = ("signer", "key", "signature", "pq_signature", "pq_signature_sha256", "pq_key", "committee_epoch")
    SIGNER_FIELD_NUMBER: _ClassVar[int]
    KEY_FIELD_NUMBER: _ClassVar[int]
    SIGNATURE_FIELD_NUMBER: _ClassVar[int]
    PQ_SIGNATURE_FIELD_NUMBER: _ClassVar[int]
    PQ_SIGNATURE_SHA256_FIELD_NUMBER: _ClassVar[int]
    PQ_KEY_FIELD_NUMBER: _ClassVar[int]
    COMMITTEE_EPOCH_FIELD_NUMBER: _ClassVar[int]
    signer: str
    key: str
    signature: bytes
    pq_signature: bytes
    pq_signature_sha256: bytes
    pq_key: str
    committee_epoch: int
    def __init__(self, signer: _Optional[str] = ..., key: _Optional[str] = ..., signature: _Optional[bytes] = ..., pq_signature: _Optional[bytes] = ..., pq_signature_sha256: _Optional[bytes] = ..., pq_key: _Optional[str] = ..., committee_epoch: _Optional[int] = ...) -> None: ...

class QCBWithdrawal(_message.Message):
    __slots__ = ("id", "route", "dst_chain_id", "vault", "nonce", "token", "recipient", "amount", "fee", "expiry", "sender", "denom", "status", "attestations", "release_sigs", "created_height", "dst_tx_ref_hash", "cancel_requested", "not_released_proven", "created_at", "cancel_by_guardian", "cancel_after_authorize", "vault_cancel_proven")
    ID_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    DST_CHAIN_ID_FIELD_NUMBER: _ClassVar[int]
    VAULT_FIELD_NUMBER: _ClassVar[int]
    NONCE_FIELD_NUMBER: _ClassVar[int]
    TOKEN_FIELD_NUMBER: _ClassVar[int]
    RECIPIENT_FIELD_NUMBER: _ClassVar[int]
    AMOUNT_FIELD_NUMBER: _ClassVar[int]
    FEE_FIELD_NUMBER: _ClassVar[int]
    EXPIRY_FIELD_NUMBER: _ClassVar[int]
    SENDER_FIELD_NUMBER: _ClassVar[int]
    DENOM_FIELD_NUMBER: _ClassVar[int]
    STATUS_FIELD_NUMBER: _ClassVar[int]
    ATTESTATIONS_FIELD_NUMBER: _ClassVar[int]
    RELEASE_SIGS_FIELD_NUMBER: _ClassVar[int]
    CREATED_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    DST_TX_REF_HASH_FIELD_NUMBER: _ClassVar[int]
    CANCEL_REQUESTED_FIELD_NUMBER: _ClassVar[int]
    NOT_RELEASED_PROVEN_FIELD_NUMBER: _ClassVar[int]
    CREATED_AT_FIELD_NUMBER: _ClassVar[int]
    CANCEL_BY_GUARDIAN_FIELD_NUMBER: _ClassVar[int]
    CANCEL_AFTER_AUTHORIZE_FIELD_NUMBER: _ClassVar[int]
    VAULT_CANCEL_PROVEN_FIELD_NUMBER: _ClassVar[int]
    id: str
    route: str
    dst_chain_id: int
    vault: str
    nonce: int
    token: str
    recipient: str
    amount: str
    fee: str
    expiry: int
    sender: str
    denom: str
    status: str
    attestations: _containers.RepeatedCompositeFieldContainer[QCBAttestationRecord]
    release_sigs: _containers.RepeatedCompositeFieldContainer[QCBReleaseSig]
    created_height: int
    dst_tx_ref_hash: str
    cancel_requested: bool
    not_released_proven: bool
    created_at: int
    cancel_by_guardian: bool
    cancel_after_authorize: bool
    vault_cancel_proven: bool
    def __init__(self, id: _Optional[str] = ..., route: _Optional[str] = ..., dst_chain_id: _Optional[int] = ..., vault: _Optional[str] = ..., nonce: _Optional[int] = ..., token: _Optional[str] = ..., recipient: _Optional[str] = ..., amount: _Optional[str] = ..., fee: _Optional[str] = ..., expiry: _Optional[int] = ..., sender: _Optional[str] = ..., denom: _Optional[str] = ..., status: _Optional[str] = ..., attestations: _Optional[_Iterable[_Union[QCBAttestationRecord, _Mapping]]] = ..., release_sigs: _Optional[_Iterable[_Union[QCBReleaseSig, _Mapping]]] = ..., created_height: _Optional[int] = ..., dst_tx_ref_hash: _Optional[str] = ..., cancel_requested: bool = ..., not_released_proven: bool = ..., created_at: _Optional[int] = ..., cancel_by_guardian: bool = ..., cancel_after_authorize: bool = ..., vault_cancel_proven: bool = ...) -> None: ...

class QCBPendingChange(_message.Message):
    __slots__ = ("id", "kind", "route", "asset", "proposer", "ready_at", "base_route", "base_asset")
    ID_FIELD_NUMBER: _ClassVar[int]
    KIND_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    ASSET_FIELD_NUMBER: _ClassVar[int]
    PROPOSER_FIELD_NUMBER: _ClassVar[int]
    READY_AT_FIELD_NUMBER: _ClassVar[int]
    BASE_ROUTE_FIELD_NUMBER: _ClassVar[int]
    BASE_ASSET_FIELD_NUMBER: _ClassVar[int]
    id: int
    kind: str
    route: QCBRoute
    asset: QCBAsset
    proposer: str
    ready_at: int
    base_route: QCBRoute
    base_asset: QCBAsset
    def __init__(self, id: _Optional[int] = ..., kind: _Optional[str] = ..., route: _Optional[_Union[QCBRoute, _Mapping]] = ..., asset: _Optional[_Union[QCBAsset, _Mapping]] = ..., proposer: _Optional[str] = ..., ready_at: _Optional[int] = ..., base_route: _Optional[_Union[QCBRoute, _Mapping]] = ..., base_asset: _Optional[_Union[QCBAsset, _Mapping]] = ...) -> None: ...

class MsgQCBAttest(_message.Message):
    __slots__ = ("attestor", "kind", "route", "subject", "deposit", "dst_tx_ref", "reason", "pqc_signature")
    ATTESTOR_FIELD_NUMBER: _ClassVar[int]
    KIND_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    DEPOSIT_FIELD_NUMBER: _ClassVar[int]
    DST_TX_REF_FIELD_NUMBER: _ClassVar[int]
    REASON_FIELD_NUMBER: _ClassVar[int]
    PQC_SIGNATURE_FIELD_NUMBER: _ClassVar[int]
    attestor: str
    kind: int
    route: str
    subject: str
    deposit: QCBDepositData
    dst_tx_ref: str
    reason: int
    pqc_signature: bytes
    def __init__(self, attestor: _Optional[str] = ..., kind: _Optional[int] = ..., route: _Optional[str] = ..., subject: _Optional[str] = ..., deposit: _Optional[_Union[QCBDepositData, _Mapping]] = ..., dst_tx_ref: _Optional[str] = ..., reason: _Optional[int] = ..., pqc_signature: _Optional[bytes] = ...) -> None: ...

class MsgQCBAttestResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBWithdraw(_message.Message):
    __slots__ = ("sender", "route", "token", "recipient", "amount")
    SENDER_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    TOKEN_FIELD_NUMBER: _ClassVar[int]
    RECIPIENT_FIELD_NUMBER: _ClassVar[int]
    AMOUNT_FIELD_NUMBER: _ClassVar[int]
    sender: str
    route: str
    token: str
    recipient: str
    amount: str
    def __init__(self, sender: _Optional[str] = ..., route: _Optional[str] = ..., token: _Optional[str] = ..., recipient: _Optional[str] = ..., amount: _Optional[str] = ...) -> None: ...

class MsgQCBWithdrawResponse(_message.Message):
    __slots__ = ("withdrawal_id", "nonce")
    WITHDRAWAL_ID_FIELD_NUMBER: _ClassVar[int]
    NONCE_FIELD_NUMBER: _ClassVar[int]
    withdrawal_id: str
    nonce: int
    def __init__(self, withdrawal_id: _Optional[str] = ..., nonce: _Optional[int] = ...) -> None: ...

class MsgQCBReleaseSignature(_message.Message):
    __slots__ = ("signer", "subject", "signature", "pq_signature")
    SIGNER_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    SIGNATURE_FIELD_NUMBER: _ClassVar[int]
    PQ_SIGNATURE_FIELD_NUMBER: _ClassVar[int]
    signer: str
    subject: str
    signature: bytes
    pq_signature: bytes
    def __init__(self, signer: _Optional[str] = ..., subject: _Optional[str] = ..., signature: _Optional[bytes] = ..., pq_signature: _Optional[bytes] = ...) -> None: ...

class MsgQCBReleaseSignatureResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBSetRoute(_message.Message):
    __slots__ = ("authority", "route")
    AUTHORITY_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    authority: str
    route: QCBRoute
    def __init__(self, authority: _Optional[str] = ..., route: _Optional[_Union[QCBRoute, _Mapping]] = ...) -> None: ...

class MsgQCBSetRouteResponse(_message.Message):
    __slots__ = ("change_id",)
    CHANGE_ID_FIELD_NUMBER: _ClassVar[int]
    change_id: int
    def __init__(self, change_id: _Optional[int] = ...) -> None: ...

class MsgQCBSetAsset(_message.Message):
    __slots__ = ("authority", "asset")
    AUTHORITY_FIELD_NUMBER: _ClassVar[int]
    ASSET_FIELD_NUMBER: _ClassVar[int]
    authority: str
    asset: QCBAsset
    def __init__(self, authority: _Optional[str] = ..., asset: _Optional[_Union[QCBAsset, _Mapping]] = ...) -> None: ...

class MsgQCBSetAssetResponse(_message.Message):
    __slots__ = ("change_id",)
    CHANGE_ID_FIELD_NUMBER: _ClassVar[int]
    change_id: int
    def __init__(self, change_id: _Optional[int] = ...) -> None: ...

class MsgQCBSetParams(_message.Message):
    __slots__ = ("authority", "params")
    AUTHORITY_FIELD_NUMBER: _ClassVar[int]
    PARAMS_FIELD_NUMBER: _ClassVar[int]
    authority: str
    params: QCBParams
    def __init__(self, authority: _Optional[str] = ..., params: _Optional[_Union[QCBParams, _Mapping]] = ...) -> None: ...

class MsgQCBSetParamsResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBCancelPendingChange(_message.Message):
    __slots__ = ("signer", "change_id")
    SIGNER_FIELD_NUMBER: _ClassVar[int]
    CHANGE_ID_FIELD_NUMBER: _ClassVar[int]
    signer: str
    change_id: int
    def __init__(self, signer: _Optional[str] = ..., change_id: _Optional[int] = ...) -> None: ...

class MsgQCBCancelPendingChangeResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBGuardianAction(_message.Message):
    __slots__ = ("guardian", "route", "action", "subject")
    GUARDIAN_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    ACTION_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    guardian: str
    route: str
    action: str
    subject: str
    def __init__(self, guardian: _Optional[str] = ..., route: _Optional[str] = ..., action: _Optional[str] = ..., subject: _Optional[str] = ...) -> None: ...

class MsgQCBGuardianActionResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBResolveChallenge(_message.Message):
    __slots__ = ("authority", "subject", "approve", "new_recipient")
    AUTHORITY_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    APPROVE_FIELD_NUMBER: _ClassVar[int]
    NEW_RECIPIENT_FIELD_NUMBER: _ClassVar[int]
    authority: str
    subject: str
    approve: bool
    new_recipient: str
    def __init__(self, authority: _Optional[str] = ..., subject: _Optional[str] = ..., approve: bool = ..., new_recipient: _Optional[str] = ...) -> None: ...

class MsgQCBResolveChallengeResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBProveDeposit(_message.Message):
    __slots__ = ("submitter", "route", "subject", "proof")
    SUBMITTER_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    PROOF_FIELD_NUMBER: _ClassVar[int]
    submitter: str
    route: str
    subject: str
    proof: bytes
    def __init__(self, submitter: _Optional[str] = ..., route: _Optional[str] = ..., subject: _Optional[str] = ..., proof: _Optional[bytes] = ...) -> None: ...

class MsgQCBProveDepositResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBEthBootstrap(_message.Message):
    __slots__ = ("authority", "bootstrap")
    AUTHORITY_FIELD_NUMBER: _ClassVar[int]
    BOOTSTRAP_FIELD_NUMBER: _ClassVar[int]
    authority: str
    bootstrap: bytes
    def __init__(self, authority: _Optional[str] = ..., bootstrap: _Optional[bytes] = ...) -> None: ...

class MsgQCBEthBootstrapResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBCancelWithdrawal(_message.Message):
    __slots__ = ("signer", "subject")
    SIGNER_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    signer: str
    subject: str
    def __init__(self, signer: _Optional[str] = ..., subject: _Optional[str] = ...) -> None: ...

class MsgQCBCancelWithdrawalResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBProveNotReleased(_message.Message):
    __slots__ = ("submitter", "route", "subject", "proof")
    SUBMITTER_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    PROOF_FIELD_NUMBER: _ClassVar[int]
    submitter: str
    route: str
    subject: str
    proof: bytes
    def __init__(self, submitter: _Optional[str] = ..., route: _Optional[str] = ..., subject: _Optional[str] = ..., proof: _Optional[bytes] = ...) -> None: ...

class MsgQCBProveNotReleasedResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBFinaliseDeposit(_message.Message):
    __slots__ = ("submitter", "route", "subject", "digest")
    SUBMITTER_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    SUBJECT_FIELD_NUMBER: _ClassVar[int]
    DIGEST_FIELD_NUMBER: _ClassVar[int]
    submitter: str
    route: str
    subject: str
    digest: str
    def __init__(self, submitter: _Optional[str] = ..., route: _Optional[str] = ..., subject: _Optional[str] = ..., digest: _Optional[str] = ...) -> None: ...

class MsgQCBFinaliseDepositResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class MsgQCBSweepFees(_message.Message):
    __slots__ = ("authority", "route", "token", "destination")
    AUTHORITY_FIELD_NUMBER: _ClassVar[int]
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    TOKEN_FIELD_NUMBER: _ClassVar[int]
    DESTINATION_FIELD_NUMBER: _ClassVar[int]
    authority: str
    route: str
    token: str
    destination: str
    def __init__(self, authority: _Optional[str] = ..., route: _Optional[str] = ..., token: _Optional[str] = ..., destination: _Optional[str] = ...) -> None: ...

class MsgQCBSweepFeesResponse(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class QueryQCBParamsRequest(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class QueryQCBParamsResponse(_message.Message):
    __slots__ = ("params",)
    PARAMS_FIELD_NUMBER: _ClassVar[int]
    params: QCBParams
    def __init__(self, params: _Optional[_Union[QCBParams, _Mapping]] = ...) -> None: ...

class QueryQCBRoutesRequest(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class QueryQCBRoutesResponse(_message.Message):
    __slots__ = ("routes",)
    ROUTES_FIELD_NUMBER: _ClassVar[int]
    routes: _containers.RepeatedCompositeFieldContainer[QCBRoute]
    def __init__(self, routes: _Optional[_Iterable[_Union[QCBRoute, _Mapping]]] = ...) -> None: ...

class QueryQCBAssetsRequest(_message.Message):
    __slots__ = ("route",)
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    route: str
    def __init__(self, route: _Optional[str] = ...) -> None: ...

class QueryQCBAssetsResponse(_message.Message):
    __slots__ = ("assets", "states")
    ASSETS_FIELD_NUMBER: _ClassVar[int]
    STATES_FIELD_NUMBER: _ClassVar[int]
    assets: _containers.RepeatedCompositeFieldContainer[QCBAsset]
    states: _containers.RepeatedCompositeFieldContainer[QCBAssetState]
    def __init__(self, assets: _Optional[_Iterable[_Union[QCBAsset, _Mapping]]] = ..., states: _Optional[_Iterable[_Union[QCBAssetState, _Mapping]]] = ...) -> None: ...

class QueryQCBDepositRequest(_message.Message):
    __slots__ = ("id",)
    ID_FIELD_NUMBER: _ClassVar[int]
    id: str
    def __init__(self, id: _Optional[str] = ...) -> None: ...

class QueryQCBDepositResponse(_message.Message):
    __slots__ = ("deposit",)
    DEPOSIT_FIELD_NUMBER: _ClassVar[int]
    deposit: QCBDeposit
    def __init__(self, deposit: _Optional[_Union[QCBDeposit, _Mapping]] = ...) -> None: ...

class QueryQCBWithdrawalRequest(_message.Message):
    __slots__ = ("id",)
    ID_FIELD_NUMBER: _ClassVar[int]
    id: str
    def __init__(self, id: _Optional[str] = ...) -> None: ...

class QueryQCBWithdrawalResponse(_message.Message):
    __slots__ = ("withdrawal", "release_signatures", "authorisation_signatures", "previous_release_signatures")
    WITHDRAWAL_FIELD_NUMBER: _ClassVar[int]
    RELEASE_SIGNATURES_FIELD_NUMBER: _ClassVar[int]
    AUTHORISATION_SIGNATURES_FIELD_NUMBER: _ClassVar[int]
    PREVIOUS_RELEASE_SIGNATURES_FIELD_NUMBER: _ClassVar[int]
    withdrawal: QCBWithdrawal
    release_signatures: _containers.RepeatedCompositeFieldContainer[QCBReleaseSig]
    authorisation_signatures: _containers.RepeatedCompositeFieldContainer[QCBAttestationRecord]
    previous_release_signatures: _containers.RepeatedCompositeFieldContainer[QCBReleaseSig]
    def __init__(self, withdrawal: _Optional[_Union[QCBWithdrawal, _Mapping]] = ..., release_signatures: _Optional[_Iterable[_Union[QCBReleaseSig, _Mapping]]] = ..., authorisation_signatures: _Optional[_Iterable[_Union[QCBAttestationRecord, _Mapping]]] = ..., previous_release_signatures: _Optional[_Iterable[_Union[QCBReleaseSig, _Mapping]]] = ...) -> None: ...

class QueryQCBWithdrawalsRequest(_message.Message):
    __slots__ = ("route", "status", "start_nonce", "limit")
    ROUTE_FIELD_NUMBER: _ClassVar[int]
    STATUS_FIELD_NUMBER: _ClassVar[int]
    START_NONCE_FIELD_NUMBER: _ClassVar[int]
    LIMIT_FIELD_NUMBER: _ClassVar[int]
    route: str
    status: str
    start_nonce: int
    limit: int
    def __init__(self, route: _Optional[str] = ..., status: _Optional[str] = ..., start_nonce: _Optional[int] = ..., limit: _Optional[int] = ...) -> None: ...

class QueryQCBWithdrawalsResponse(_message.Message):
    __slots__ = ("withdrawals", "next_nonce")
    WITHDRAWALS_FIELD_NUMBER: _ClassVar[int]
    NEXT_NONCE_FIELD_NUMBER: _ClassVar[int]
    withdrawals: _containers.RepeatedCompositeFieldContainer[QCBWithdrawal]
    next_nonce: int
    def __init__(self, withdrawals: _Optional[_Iterable[_Union[QCBWithdrawal, _Mapping]]] = ..., next_nonce: _Optional[int] = ...) -> None: ...

class QueryQCBEthLightClientRequest(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class QCBBeaconHeader(_message.Message):
    __slots__ = ("slot", "proposer_index", "parent_root", "state_root", "body_root", "co_signed", "co_signers")
    SLOT_FIELD_NUMBER: _ClassVar[int]
    PROPOSER_INDEX_FIELD_NUMBER: _ClassVar[int]
    PARENT_ROOT_FIELD_NUMBER: _ClassVar[int]
    STATE_ROOT_FIELD_NUMBER: _ClassVar[int]
    BODY_ROOT_FIELD_NUMBER: _ClassVar[int]
    CO_SIGNED_FIELD_NUMBER: _ClassVar[int]
    CO_SIGNERS_FIELD_NUMBER: _ClassVar[int]
    slot: int
    proposer_index: int
    parent_root: str
    state_root: str
    body_root: str
    co_signed: bool
    co_signers: int
    def __init__(self, slot: _Optional[int] = ..., proposer_index: _Optional[int] = ..., parent_root: _Optional[str] = ..., state_root: _Optional[str] = ..., body_root: _Optional[str] = ..., co_signed: bool = ..., co_signers: _Optional[int] = ...) -> None: ...

class QueryQCBEthLightClientResponse(_message.Message):
    __slots__ = ("bootstrapped", "finalized", "current_period", "has_next_committee", "schedule_json", "stored_finalized")
    BOOTSTRAPPED_FIELD_NUMBER: _ClassVar[int]
    FINALIZED_FIELD_NUMBER: _ClassVar[int]
    CURRENT_PERIOD_FIELD_NUMBER: _ClassVar[int]
    HAS_NEXT_COMMITTEE_FIELD_NUMBER: _ClassVar[int]
    SCHEDULE_JSON_FIELD_NUMBER: _ClassVar[int]
    STORED_FINALIZED_FIELD_NUMBER: _ClassVar[int]
    bootstrapped: bool
    finalized: QCBBeaconHeader
    current_period: int
    has_next_committee: bool
    schedule_json: str
    stored_finalized: _containers.RepeatedCompositeFieldContainer[QCBBeaconHeader]
    def __init__(self, bootstrapped: bool = ..., finalized: _Optional[_Union[QCBBeaconHeader, _Mapping]] = ..., current_period: _Optional[int] = ..., has_next_committee: bool = ..., schedule_json: _Optional[str] = ..., stored_finalized: _Optional[_Iterable[_Union[QCBBeaconHeader, _Mapping]]] = ...) -> None: ...

class QueryQCBPendingChangesRequest(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class QueryQCBPendingChangesResponse(_message.Message):
    __slots__ = ("changes",)
    CHANGES_FIELD_NUMBER: _ClassVar[int]
    changes: _containers.RepeatedCompositeFieldContainer[QCBPendingChange]
    def __init__(self, changes: _Optional[_Iterable[_Union[QCBPendingChange, _Mapping]]] = ...) -> None: ...
