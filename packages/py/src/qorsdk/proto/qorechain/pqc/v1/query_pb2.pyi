from google.api import annotations_pb2 as _annotations_pb2
from google.protobuf.internal import containers as _containers
from google.protobuf import descriptor as _descriptor
from google.protobuf import message as _message
from typing import ClassVar as _ClassVar, Iterable as _Iterable, Mapping as _Mapping, Optional as _Optional, Union as _Union

DESCRIPTOR: _descriptor.FileDescriptor

class QueryParamsRequest(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class QueryParamsResponse(_message.Message):
    __slots__ = ("params",)
    PARAMS_FIELD_NUMBER: _ClassVar[int]
    params: ParamsView
    def __init__(self, params: _Optional[_Union[ParamsView, _Mapping]] = ...) -> None: ...

class ParamsView(_message.Message):
    __slots__ = ("pqc_primary", "allow_classical_fallback", "min_security_level", "default_migration_blocks", "default_signature_algo", "default_signature_algo_name", "hybrid_signature_mode", "hybrid_signature_mode_name")
    PQC_PRIMARY_FIELD_NUMBER: _ClassVar[int]
    ALLOW_CLASSICAL_FALLBACK_FIELD_NUMBER: _ClassVar[int]
    MIN_SECURITY_LEVEL_FIELD_NUMBER: _ClassVar[int]
    DEFAULT_MIGRATION_BLOCKS_FIELD_NUMBER: _ClassVar[int]
    DEFAULT_SIGNATURE_ALGO_FIELD_NUMBER: _ClassVar[int]
    DEFAULT_SIGNATURE_ALGO_NAME_FIELD_NUMBER: _ClassVar[int]
    HYBRID_SIGNATURE_MODE_FIELD_NUMBER: _ClassVar[int]
    HYBRID_SIGNATURE_MODE_NAME_FIELD_NUMBER: _ClassVar[int]
    pqc_primary: bool
    allow_classical_fallback: bool
    min_security_level: int
    default_migration_blocks: int
    default_signature_algo: int
    default_signature_algo_name: str
    hybrid_signature_mode: int
    hybrid_signature_mode_name: str
    def __init__(self, pqc_primary: bool = ..., allow_classical_fallback: bool = ..., min_security_level: _Optional[int] = ..., default_migration_blocks: _Optional[int] = ..., default_signature_algo: _Optional[int] = ..., default_signature_algo_name: _Optional[str] = ..., hybrid_signature_mode: _Optional[int] = ..., hybrid_signature_mode_name: _Optional[str] = ...) -> None: ...

class QueryKEMKeyRequest(_message.Message):
    __slots__ = ("address",)
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    address: str
    def __init__(self, address: _Optional[str] = ...) -> None: ...

class QueryKEMKeyResponse(_message.Message):
    __slots__ = ("found", "key")
    FOUND_FIELD_NUMBER: _ClassVar[int]
    KEY_FIELD_NUMBER: _ClassVar[int]
    found: bool
    key: KEMKeyView
    def __init__(self, found: bool = ..., key: _Optional[_Union[KEMKeyView, _Mapping]] = ...) -> None: ...

class KEMKeyView(_message.Message):
    __slots__ = ("address", "algorithm_id", "algorithm_name", "public_key", "registered_height")
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    ALGORITHM_ID_FIELD_NUMBER: _ClassVar[int]
    ALGORITHM_NAME_FIELD_NUMBER: _ClassVar[int]
    PUBLIC_KEY_FIELD_NUMBER: _ClassVar[int]
    REGISTERED_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    address: str
    algorithm_id: int
    algorithm_name: str
    public_key: bytes
    registered_height: int
    def __init__(self, address: _Optional[str] = ..., algorithm_id: _Optional[int] = ..., algorithm_name: _Optional[str] = ..., public_key: _Optional[bytes] = ..., registered_height: _Optional[int] = ...) -> None: ...

class QueryProtocolFeaturesRequest(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class ProtocolFeatureStatus(_message.Message):
    __slots__ = ("name", "enabled", "known", "staged")
    NAME_FIELD_NUMBER: _ClassVar[int]
    ENABLED_FIELD_NUMBER: _ClassVar[int]
    KNOWN_FIELD_NUMBER: _ClassVar[int]
    STAGED_FIELD_NUMBER: _ClassVar[int]
    name: str
    enabled: bool
    known: bool
    staged: bool
    def __init__(self, name: _Optional[str] = ..., enabled: bool = ..., known: bool = ..., staged: bool = ...) -> None: ...

class QueryProtocolFeaturesResponse(_message.Message):
    __slots__ = ("features", "height")
    FEATURES_FIELD_NUMBER: _ClassVar[int]
    HEIGHT_FIELD_NUMBER: _ClassVar[int]
    features: _containers.RepeatedCompositeFieldContainer[ProtocolFeatureStatus]
    height: int
    def __init__(self, features: _Optional[_Iterable[_Union[ProtocolFeatureStatus, _Mapping]]] = ..., height: _Optional[int] = ...) -> None: ...

class QueryEVMDelegationConsentRequest(_message.Message):
    __slots__ = ("address",)
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    address: str
    def __init__(self, address: _Optional[str] = ...) -> None: ...

class QueryEVMDelegationConsentResponse(_message.Message):
    __slots__ = ("found", "live", "delegate", "granted_height", "expiry_height", "current_delegate", "nonce")
    FOUND_FIELD_NUMBER: _ClassVar[int]
    LIVE_FIELD_NUMBER: _ClassVar[int]
    DELEGATE_FIELD_NUMBER: _ClassVar[int]
    GRANTED_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    EXPIRY_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    CURRENT_DELEGATE_FIELD_NUMBER: _ClassVar[int]
    NONCE_FIELD_NUMBER: _ClassVar[int]
    found: bool
    live: bool
    delegate: str
    granted_height: int
    expiry_height: int
    current_delegate: str
    nonce: int
    def __init__(self, found: bool = ..., live: bool = ..., delegate: _Optional[str] = ..., granted_height: _Optional[int] = ..., expiry_height: _Optional[int] = ..., current_delegate: _Optional[str] = ..., nonce: _Optional[int] = ...) -> None: ...

class QueryEVMWindowRequest(_message.Message):
    __slots__ = ("address",)
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    address: str
    def __init__(self, address: _Optional[str] = ...) -> None: ...

class QueryEVMWindowResponse(_message.Message):
    __slots__ = ("found", "live", "opened_height", "expiry_height", "max_txs", "used_txs", "max_value", "used_value", "remaining_blocks", "remaining_txs", "remaining_value", "native_only", "allowed_targets", "validators", "staking_validators", "ibc_receivers")
    FOUND_FIELD_NUMBER: _ClassVar[int]
    LIVE_FIELD_NUMBER: _ClassVar[int]
    OPENED_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    EXPIRY_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    MAX_TXS_FIELD_NUMBER: _ClassVar[int]
    USED_TXS_FIELD_NUMBER: _ClassVar[int]
    MAX_VALUE_FIELD_NUMBER: _ClassVar[int]
    USED_VALUE_FIELD_NUMBER: _ClassVar[int]
    REMAINING_BLOCKS_FIELD_NUMBER: _ClassVar[int]
    REMAINING_TXS_FIELD_NUMBER: _ClassVar[int]
    REMAINING_VALUE_FIELD_NUMBER: _ClassVar[int]
    NATIVE_ONLY_FIELD_NUMBER: _ClassVar[int]
    ALLOWED_TARGETS_FIELD_NUMBER: _ClassVar[int]
    VALIDATORS_FIELD_NUMBER: _ClassVar[int]
    STAKING_VALIDATORS_FIELD_NUMBER: _ClassVar[int]
    IBC_RECEIVERS_FIELD_NUMBER: _ClassVar[int]
    found: bool
    live: bool
    opened_height: int
    expiry_height: int
    max_txs: int
    used_txs: int
    max_value: str
    used_value: str
    remaining_blocks: int
    remaining_txs: int
    remaining_value: str
    native_only: bool
    allowed_targets: _containers.RepeatedScalarFieldContainer[str]
    validators: _containers.RepeatedScalarFieldContainer[str]
    staking_validators: _containers.RepeatedScalarFieldContainer[str]
    ibc_receivers: _containers.RepeatedScalarFieldContainer[str]
    def __init__(self, found: bool = ..., live: bool = ..., opened_height: _Optional[int] = ..., expiry_height: _Optional[int] = ..., max_txs: _Optional[int] = ..., used_txs: _Optional[int] = ..., max_value: _Optional[str] = ..., used_value: _Optional[str] = ..., remaining_blocks: _Optional[int] = ..., remaining_txs: _Optional[int] = ..., remaining_value: _Optional[str] = ..., native_only: bool = ..., allowed_targets: _Optional[_Iterable[str]] = ..., validators: _Optional[_Iterable[str]] = ..., staking_validators: _Optional[_Iterable[str]] = ..., ibc_receivers: _Optional[_Iterable[str]] = ...) -> None: ...

class QuerySVMWindowRequest(_message.Message):
    __slots__ = ("address",)
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    address: str
    def __init__(self, address: _Optional[str] = ...) -> None: ...

class QuerySVMWindowByKeyRequest(_message.Message):
    __slots__ = ("svm_pubkey",)
    SVM_PUBKEY_FIELD_NUMBER: _ClassVar[int]
    svm_pubkey: str
    def __init__(self, svm_pubkey: _Optional[str] = ...) -> None: ...

class QuerySVMWindowResponse(_message.Message):
    __slots__ = ("found", "address", "svm_pubkey", "live", "opened_height", "expiry_height", "max_txs", "used_txs", "max_value", "used_value", "remaining_blocks", "remaining_txs", "remaining_value", "allowed_programs", "key_proven", "key_proof_required", "key_usable", "key_proof_nonce", "bridge_max_txs", "bridge_used_txs", "bridge_max_value", "bridge_used_value")
    FOUND_FIELD_NUMBER: _ClassVar[int]
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    SVM_PUBKEY_FIELD_NUMBER: _ClassVar[int]
    LIVE_FIELD_NUMBER: _ClassVar[int]
    OPENED_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    EXPIRY_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    MAX_TXS_FIELD_NUMBER: _ClassVar[int]
    USED_TXS_FIELD_NUMBER: _ClassVar[int]
    MAX_VALUE_FIELD_NUMBER: _ClassVar[int]
    USED_VALUE_FIELD_NUMBER: _ClassVar[int]
    REMAINING_BLOCKS_FIELD_NUMBER: _ClassVar[int]
    REMAINING_TXS_FIELD_NUMBER: _ClassVar[int]
    REMAINING_VALUE_FIELD_NUMBER: _ClassVar[int]
    ALLOWED_PROGRAMS_FIELD_NUMBER: _ClassVar[int]
    KEY_PROVEN_FIELD_NUMBER: _ClassVar[int]
    KEY_PROOF_REQUIRED_FIELD_NUMBER: _ClassVar[int]
    KEY_USABLE_FIELD_NUMBER: _ClassVar[int]
    KEY_PROOF_NONCE_FIELD_NUMBER: _ClassVar[int]
    BRIDGE_MAX_TXS_FIELD_NUMBER: _ClassVar[int]
    BRIDGE_USED_TXS_FIELD_NUMBER: _ClassVar[int]
    BRIDGE_MAX_VALUE_FIELD_NUMBER: _ClassVar[int]
    BRIDGE_USED_VALUE_FIELD_NUMBER: _ClassVar[int]
    found: bool
    address: str
    svm_pubkey: str
    live: bool
    opened_height: int
    expiry_height: int
    max_txs: int
    used_txs: int
    max_value: str
    used_value: str
    remaining_blocks: int
    remaining_txs: int
    remaining_value: str
    allowed_programs: _containers.RepeatedScalarFieldContainer[str]
    key_proven: bool
    key_proof_required: bool
    key_usable: bool
    key_proof_nonce: int
    bridge_max_txs: int
    bridge_used_txs: int
    bridge_max_value: str
    bridge_used_value: str
    def __init__(self, found: bool = ..., address: _Optional[str] = ..., svm_pubkey: _Optional[str] = ..., live: bool = ..., opened_height: _Optional[int] = ..., expiry_height: _Optional[int] = ..., max_txs: _Optional[int] = ..., used_txs: _Optional[int] = ..., max_value: _Optional[str] = ..., used_value: _Optional[str] = ..., remaining_blocks: _Optional[int] = ..., remaining_txs: _Optional[int] = ..., remaining_value: _Optional[str] = ..., allowed_programs: _Optional[_Iterable[str]] = ..., key_proven: bool = ..., key_proof_required: bool = ..., key_usable: bool = ..., key_proof_nonce: _Optional[int] = ..., bridge_max_txs: _Optional[int] = ..., bridge_used_txs: _Optional[int] = ..., bridge_max_value: _Optional[str] = ..., bridge_used_value: _Optional[str] = ...) -> None: ...

class QuerySVMWindowKeyProofRequest(_message.Message):
    __slots__ = ("svm_pubkey", "sender")
    SVM_PUBKEY_FIELD_NUMBER: _ClassVar[int]
    SENDER_FIELD_NUMBER: _ClassVar[int]
    svm_pubkey: str
    sender: str
    def __init__(self, svm_pubkey: _Optional[str] = ..., sender: _Optional[str] = ...) -> None: ...

class QuerySVMWindowKeyProofResponse(_message.Message):
    __slots__ = ("svm_pubkey", "nonce", "key_proof_required", "sign_bytes", "chain_id")
    SVM_PUBKEY_FIELD_NUMBER: _ClassVar[int]
    NONCE_FIELD_NUMBER: _ClassVar[int]
    KEY_PROOF_REQUIRED_FIELD_NUMBER: _ClassVar[int]
    SIGN_BYTES_FIELD_NUMBER: _ClassVar[int]
    CHAIN_ID_FIELD_NUMBER: _ClassVar[int]
    svm_pubkey: str
    nonce: int
    key_proof_required: bool
    sign_bytes: str
    chain_id: str
    def __init__(self, svm_pubkey: _Optional[str] = ..., nonce: _Optional[int] = ..., key_proof_required: bool = ..., sign_bytes: _Optional[str] = ..., chain_id: _Optional[str] = ...) -> None: ...

class QueryAccountRequest(_message.Message):
    __slots__ = ("address",)
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    address: str
    def __init__(self, address: _Optional[str] = ...) -> None: ...

class QueryAccountResponse(_message.Message):
    __slots__ = ("found", "account")
    FOUND_FIELD_NUMBER: _ClassVar[int]
    ACCOUNT_FIELD_NUMBER: _ClassVar[int]
    found: bool
    account: PQCAccountView
    def __init__(self, found: bool = ..., account: _Optional[_Union[PQCAccountView, _Mapping]] = ...) -> None: ...

class PQCAccountView(_message.Message):
    __slots__ = ("address", "public_key", "algorithm_id", "algorithm_name", "ecdsa_pubkey", "key_type", "created_at_height", "migration_public_key", "migration_algorithm_id", "classical_key_source", "possession_proven")
    ADDRESS_FIELD_NUMBER: _ClassVar[int]
    PUBLIC_KEY_FIELD_NUMBER: _ClassVar[int]
    ALGORITHM_ID_FIELD_NUMBER: _ClassVar[int]
    ALGORITHM_NAME_FIELD_NUMBER: _ClassVar[int]
    ECDSA_PUBKEY_FIELD_NUMBER: _ClassVar[int]
    KEY_TYPE_FIELD_NUMBER: _ClassVar[int]
    CREATED_AT_HEIGHT_FIELD_NUMBER: _ClassVar[int]
    MIGRATION_PUBLIC_KEY_FIELD_NUMBER: _ClassVar[int]
    MIGRATION_ALGORITHM_ID_FIELD_NUMBER: _ClassVar[int]
    CLASSICAL_KEY_SOURCE_FIELD_NUMBER: _ClassVar[int]
    POSSESSION_PROVEN_FIELD_NUMBER: _ClassVar[int]
    address: str
    public_key: bytes
    algorithm_id: int
    algorithm_name: str
    ecdsa_pubkey: bytes
    key_type: str
    created_at_height: int
    migration_public_key: bytes
    migration_algorithm_id: int
    classical_key_source: str
    possession_proven: bool
    def __init__(self, address: _Optional[str] = ..., public_key: _Optional[bytes] = ..., algorithm_id: _Optional[int] = ..., algorithm_name: _Optional[str] = ..., ecdsa_pubkey: _Optional[bytes] = ..., key_type: _Optional[str] = ..., created_at_height: _Optional[int] = ..., migration_public_key: _Optional[bytes] = ..., migration_algorithm_id: _Optional[int] = ..., classical_key_source: _Optional[str] = ..., possession_proven: bool = ...) -> None: ...
