"""Tests for typed message composers, the registry, and generic tx building.

The network is mocked: broadcasting is out of scope, so a custom-message tx is
asserted purely on its local encoding and on the byte-for-byte hybrid contract.
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest
from cosmpy.protos.cosmos.base.v1beta1.coin_pb2 import Coin
from cosmpy.protos.cosmos.tx.v1beta1.tx_pb2 import TxBody, TxRaw

from qorsdk import (
    HYBRID_SIG_TYPE_URL,
    build_hybrid_tx,
    decode_any,
    derive_native_account,
    generate_pqc_keypair,
    msg,
    pqc_verify,
    qorechain_registry,
    resolve_message_type,
    send_messages,
)
from qorsdk.messages import Msg
from qorsdk.messages.qorechain import (
    abstractaccount,
    amm,
    bridge,
    crossvm,
    license,
    lightnode,
    multilayer,
    pqc,
    rdk,
    rlconsensus,
    svm,
)

# Every field of the v3.2.8 params messages (the composers refuse a missing one).
SVM_PARAMS_ALL = {
    "max_program_size": 1024,
    "max_account_data_size": 2048,
    "compute_budget_max": 1_400_000,
    "lamports_per_byte": 7,
    "rent_exemption_multi": "2.000000000000000000",
    "enabled": False,
    "svm_slot_offset": -3,
    "default_sig_scheme": 1,
    "max_cpi": 4,
    "max_custody_uqor": 0,
    "max_custody_hard_uqor": 0,
    "max_account_excess_uqor": 0,
}
CROSSVM_V328_FIELDS = {
    "bridge_allowed_targets": [],
    "bridge_target_pins": [],
    "max_pending_per_sender": 0,
    "max_cosmos_tx_gas": 0,
    "record_retention_blocks": 0,
    "max_block_wasm_gas": 0,
    "max_tx_wasm_share_bps": 0,
    "max_block_level_wasm_gas": 0,
    "queue_wasm_reserve_bps": 0,
    "wasm_congestion_max_factor": 0,
    "wasm_congestion_target_bps": 0,
    "max_block_upload_bps": 0,
    "max_queue_timeouts_per_block": 0,
}
RDK_V328_FIELDS = {
    "finalized_batch_retention_blocks": 0,
    "max_posted_data_bytes": 0,
    "max_posted_data_bytes_per_block": 0,
    "posted_data_fee_per_byte": 0,
    "posted_data_retention_blocks": 0,
    "min_submitter_bond": 0,
}

TEST_MNEMONIC = (
    "abandon abandon abandon abandon abandon abandon abandon abandon "
    "abandon abandon abandon about"
)
CHAIN_ID = "qorechain-diana"
FEE = {"amount": [{"denom": "uqor", "amount": "5000"}], "gas": "200000"}

# A valid-shaped ML-KEM-1024 key: every 12-bit coefficient 1 (< 3329), then rho.
# An honestly generated ML-KEM-1024 key (the shared key structure vectors).
V325_KEM_KEY = bytes.fromhex(
    next(
        v["PublicKey"]
        for v in json.loads(
            (Path(__file__).parent / "fixtures" / "key-structure-v2-vectors.json").read_text()
        )["vectors"]
        if v["Name"] == "mlkem1024 honest 0"
    )
)

# The EVM window and delegation composers check the sender is a qor account.
EVM_SENDER = "qor1qypqxpq9qcrsszg2pvxq6rs0zqg3yyc5tfman7"

# Every QoreChain composer call -> the exact typeUrl it must emit. Covers all 66.
QORECHAIN_COMPOSER_CASES = [
    # amm (7)
    (amm.create_pool(creator="qor1"), "/qorechain.amm.v1.MsgCreatePool"),
    (amm.add_liquidity(sender="qor1"), "/qorechain.amm.v1.MsgAddLiquidity"),
    (amm.remove_liquidity(sender="qor1"), "/qorechain.amm.v1.MsgRemoveLiquidity"),
    (amm.swap_exact_in(sender="qor1"), "/qorechain.amm.v1.MsgSwapExactIn"),
    (amm.swap_exact_out(sender="qor1"), "/qorechain.amm.v1.MsgSwapExactOut"),
    (amm.pause_pool(authority="qor1"), "/qorechain.amm.v1.MsgPausePool"),
    (amm.resume_pool(authority="qor1"), "/qorechain.amm.v1.MsgResumePool"),
    # bridge (8)
    (bridge.bridge_deposit(sender="qor1"), "/qorechain.bridge.v1.MsgBridgeDeposit"),
    (bridge.bridge_withdraw(sender="qor1"), "/qorechain.bridge.v1.MsgBridgeWithdraw"),
    (bridge.qcb_withdraw(sender="qor1"), "/qorechain.bridge.v1.MsgQCBWithdraw"),
    (bridge.qcb_cancel_withdrawal(signer="qor1"), "/qorechain.bridge.v1.MsgQCBCancelWithdrawal"),
    (
        bridge.register_bridge_validator(validator_address="qor1"),
        "/qorechain.bridge.v1.MsgRegisterBridgeValidator",
    ),
    (
        bridge.bridge_attestation(validator="qor1", amount="1"),
        "/qorechain.bridge.v1.MsgBridgeAttestation",
    ),
    (
        bridge.update_eth_light_client(relayer="qor1"),
        "/qorechain.bridge.v1.MsgUpdateEthLightClient",
    ),
    (
        bridge.update_chain_config(admin="qor1"),
        "/qorechain.bridge.v1.MsgUpdateChainConfig",
    ),
    (
        bridge.set_verifier_bootstrap(admin="qor1"),
        "/qorechain.bridge.v1.MsgSetVerifierBootstrap",
    ),
    (
        bridge.update_circuit_breaker_limits(admin="qor1"),
        "/qorechain.bridge.v1.MsgUpdateCircuitBreakerLimits",
    ),
    # rdk (8)
    (rdk.create_rollup(creator="qor1"), "/qorechain.rdk.v1.MsgCreateRollup"),
    (rdk.submit_batch(sequencer="qor1"), "/qorechain.rdk.v1.MsgSubmitBatch"),
    (rdk.challenge_batch(challenger="qor1"), "/qorechain.rdk.v1.MsgChallengeBatch"),
    (rdk.resolve_challenge(resolver="qor1"), "/qorechain.rdk.v1.MsgResolveChallenge"),
    (rdk.pause_rollup(creator="qor1"), "/qorechain.rdk.v1.MsgPauseRollup"),
    (rdk.resume_rollup(creator="qor1"), "/qorechain.rdk.v1.MsgResumeRollup"),
    (rdk.stop_rollup(creator="qor1"), "/qorechain.rdk.v1.MsgStopRollup"),
    (
        rdk.execute_withdrawal(submitter="qor1"),
        "/qorechain.rdk.v1.MsgExecuteWithdrawal",
    ),
    # multilayer (7)
    (
        multilayer.register_sidechain(creator="qor1"),
        "/qorechain.multilayer.v1.MsgRegisterSidechain",
    ),
    (
        multilayer.register_paychain(creator="qor1"),
        "/qorechain.multilayer.v1.MsgRegisterPaychain",
    ),
    (multilayer.anchor_state(relayer="qor1"), "/qorechain.multilayer.v1.MsgAnchorState"),
    (
        multilayer.route_transaction(sender="qor1"),
        "/qorechain.multilayer.v1.MsgRouteTransaction",
    ),
    (
        multilayer.update_layer_status(authority="qor1"),
        "/qorechain.multilayer.v1.MsgUpdateLayerStatus",
    ),
    (
        multilayer.challenge_anchor(challenger="qor1"),
        "/qorechain.multilayer.v1.MsgChallengeAnchor",
    ),
    (
        multilayer.update_params(authority="qor1"),
        "/qorechain.multilayer.v1.MsgUpdateParams",
    ),
    # pqc (11)
    (pqc.register_pqc_key(sender="qor1"), "/qorechain.pqc.v1.MsgRegisterPQCKey"),
    (pqc.register_pqc_key_v2(sender="qor1"), "/qorechain.pqc.v1.MsgRegisterPQCKeyV2"),
    (pqc.migrate_pqc_key(sender="qor1"), "/qorechain.pqc.v1.MsgMigratePQCKey"),
    (pqc.rotate_pqc_key(sender="qor1"), "/qorechain.pqc.v1.MsgRotatePQCKey"),
    (
        pqc.deprecate_algorithm(authority="qor1"),
        "/qorechain.pqc.v1.MsgDeprecateAlgorithm",
    ),
    (pqc.disable_algorithm(authority="qor1"), "/qorechain.pqc.v1.MsgDisableAlgorithm"),
    (
        pqc.open_evm_window(
            sender=EVM_SENDER, blocks=300, max_txs=5, max_value="2000000", native_only=True
        ),
        "/qorechain.pqc.v1.MsgOpenEVMWindow",
    ),
    (pqc.close_evm_window(sender=EVM_SENDER), "/qorechain.pqc.v1.MsgCloseEVMWindow"),
    (pqc.open_svm_window(sender="qor1"), "/qorechain.pqc.v1.MsgOpenSVMWindow"),
    (pqc.close_svm_window(sender="qor1"), "/qorechain.pqc.v1.MsgCloseSVMWindow"),
    (
        pqc.prove_pqc_key_possession(sender="qor1"),
        "/qorechain.pqc.v1.MsgProvePQCKeyPossession",
    ),
    (
        pqc.authorize_evm_delegation(
            sender=EVM_SENDER, delegate="0x" + "11" * 20, blocks=1
        ),
        "/qorechain.pqc.v1.MsgAuthorizeEVMDelegation",
    ),
    (pqc.clear_evm_delegation(sender=EVM_SENDER), "/qorechain.pqc.v1.MsgClearEVMDelegation"),
    # svm (5)
    (svm.deploy_program(sender="qor1"), "/qorechain.svm.v1.MsgDeployProgram"),
    (svm.create_account(sender="qor1"), "/qorechain.svm.v1.MsgCreateAccount"),
    (svm.execute_program(sender="qor1"), "/qorechain.svm.v1.MsgExecuteProgram"),
    (svm.register_svm_pqc_key(sender="qor1"), "/qorechain.svm.v1.MsgRegisterSVMPQCKey"),
    (svm.solana_transaction(relayer="qor1"), "/qorechain.svm.v1.MsgSolanaTransaction"),
    (
        svm.update_params(authority="qor1", params=SVM_PARAMS_ALL),
        "/qorechain.svm.v1.MsgUpdateParams",
    ),
    # lightnode (4)
    (
        lightnode.register_light_node(operator="qor1"),
        "/qorechain.lightnode.v1.MsgRegisterLightNode",
    ),
    (lightnode.heartbeat(operator="qor1"), "/qorechain.lightnode.v1.MsgHeartbeat"),
    (
        lightnode.deregister_light_node(operator="qor1"),
        "/qorechain.lightnode.v1.MsgDeregisterLightNode",
    ),
    (
        lightnode.claim_light_node_rewards(operator="qor1"),
        "/qorechain.lightnode.v1.MsgClaimLightNodeRewards",
    ),
    # license (5)
    (license.grant_license(authority="qor1"), "/qorechain.license.v1.MsgGrantLicense"),
    (license.revoke_license(authority="qor1"), "/qorechain.license.v1.MsgRevokeLicense"),
    (
        license.suspend_license(authority="qor1"),
        "/qorechain.license.v1.MsgSuspendLicense",
    ),
    (license.resume_license(authority="qor1"), "/qorechain.license.v1.MsgResumeLicense"),
    (license.update_authority(authority="qor1"), "/qorechain.license.v1.MsgUpdateAuthority"),
    # abstractaccount (6)
    (
        abstractaccount.create_abstract_account(owner="qor1"),
        "/qorechain.abstractaccount.v1.MsgCreateAbstractAccount",
    ),
    (
        abstractaccount.update_spending_rules(owner="qor1"),
        "/qorechain.abstractaccount.v1.MsgUpdateSpendingRules",
    ),
    (
        abstractaccount.register_authenticator(owner="qor1", possession_proof=b"\x01"),
        "/qorechain.abstractaccount.v1.MsgRegisterAuthenticator",
    ),
    (
        abstractaccount.revoke_authenticator(owner="qor1"),
        "/qorechain.abstractaccount.v1.MsgRevokeAuthenticator",
    ),
    (
        abstractaccount.execute_evm(relayer="qor1"),
        "/qorechain.abstractaccount.v1.MsgExecuteEVM",
    ),
    (
        abstractaccount.execute_cosmos(relayer="qor1"),
        "/qorechain.abstractaccount.v1.MsgExecuteCosmos",
    ),
    # crossvm (2)
    (crossvm.cross_vm_call(sender="qor1"), "/qorechain.crossvm.v1.MsgCrossVMCall"),
    (crossvm.process_queue(authority="qor1"), "/qorechain.crossvm.v1.MsgProcessQueue"),
    # rlconsensus (4)
    (
        rlconsensus.set_agent_mode(authority="qor1"),
        "/qorechain.rlconsensus.v1.MsgSetAgentMode",
    ),
    (
        rlconsensus.resume_agent(authority="qor1"),
        "/qorechain.rlconsensus.v1.MsgResumeAgent",
    ),
    (
        rlconsensus.update_policy(authority="qor1"),
        "/qorechain.rlconsensus.v1.MsgUpdatePolicy",
    ),
    (
        rlconsensus.update_reward_weights(authority="qor1"),
        "/qorechain.rlconsensus.v1.MsgUpdateRewardWeights",
    ),
    # stakingtier (4)
    (
        msg.stakingtier.lock_delegation(
            delegator="qor1", validator="qorvaloper1", amount="1", months=3
        ),
        "/qorechain.stakingtier.v1.MsgLockDelegation",
    ),
    (
        msg.stakingtier.unlock_early(delegator="qor1", lock_id=1),
        "/qorechain.stakingtier.v1.MsgUnlockEarly",
    ),
    (msg.stakingtier.claim_bonus(holder="qor1"), "/qorechain.stakingtier.v1.MsgClaimBonus"),
    (
        msg.stakingtier.update_params(authority="qor1"),
        "/qorechain.stakingtier.v1.MsgUpdateParams",
    ),
    # chain v3.2.5 (full field checks in test_v325.py)
    (
        msg.pqc.register_kem_key(sender="qor1", public_key=V325_KEM_KEY),
        "/qorechain.pqc.v1.MsgRegisterKEMKey",
    ),
    (msg.pqc.remove_kem_key(sender="qor1"), "/qorechain.pqc.v1.MsgRemoveKEMKey"),
    (
        msg.abstractaccount.update_config(
            authority="qor1", enabled=True, max_session_keys=10,
            max_spending_rules=5, default_session_ttl=86400,
        ),
        "/qorechain.abstractaccount.v1.MsgUpdateConfig",
    ),
    (
        msg.crossvm.update_params(
            authority="qor1", max_message_size=65536, max_queue_size=1000,
            queue_timeout_blocks=100, enabled=True, **CROSSVM_V328_FIELDS,
        ),
        "/qorechain.crossvm.v1.MsgUpdateParams",
    ),
    (
        msg.rdk.update_params(
            authority="qor1", max_rollups=100, min_stake_for_rollup=1,
            rollup_creation_burn_rate="0.01", default_challenge_window=604800,
            max_da_blob_size=1 << 20, blob_retention_blocks=1000, max_batches_per_block=10,
            **RDK_V328_FIELDS,
        ),
        "/qorechain.rdk.v1.MsgUpdateParams",
    ),
]


def test_all_81_qorechain_composers_covered():
    assert len(QORECHAIN_COMPOSER_CASES) == 81
    type_urls = {tu for _m, tu in QORECHAIN_COMPOSER_CASES}
    assert len(type_urls) == 81


@pytest.mark.parametrize("built_msg,type_url", QORECHAIN_COMPOSER_CASES)
def test_qorechain_composer_returns_exact_type_url(built_msg, type_url):
    assert isinstance(built_msg, Msg)
    assert built_msg.type_url == type_url


# Standard Cosmos builders -> exact typeUrls.
COSMOS_COMPOSER_CASES = [
    (msg.bank.send(from_address="qor1"), "/cosmos.bank.v1beta1.MsgSend"),
    (msg.bank.multi_send(), "/cosmos.bank.v1beta1.MsgMultiSend"),
    (msg.staking.delegate(delegator_address="qor1"), "/cosmos.staking.v1beta1.MsgDelegate"),
    (
        msg.staking.undelegate(delegator_address="qor1"),
        "/cosmos.staking.v1beta1.MsgUndelegate",
    ),
    (
        msg.staking.redelegate(delegator_address="qor1"),
        "/cosmos.staking.v1beta1.MsgBeginRedelegate",
    ),
    (
        msg.distribution.withdraw_delegator_reward(delegator_address="qor1"),
        "/cosmos.distribution.v1beta1.MsgWithdrawDelegatorReward",
    ),
    (msg.gov.vote(voter="qor1", proposal_id=1), "/cosmos.gov.v1.MsgVote"),
    (msg.gov.deposit(depositor="qor1", proposal_id=1), "/cosmos.gov.v1.MsgDeposit"),
    (msg.authz.exec(grantee="qor1"), "/cosmos.authz.v1beta1.MsgExec"),
    (msg.feegrant.revoke(), "/cosmos.feegrant.v1beta1.MsgRevokeAllowance"),
    (msg.ibc.transfer(sender="qor1"), "/ibc.applications.transfer.v1.MsgTransfer"),
]


@pytest.mark.parametrize("built_msg,type_url", COSMOS_COMPOSER_CASES)
def test_cosmos_composer_returns_exact_type_url(built_msg, type_url):
    assert isinstance(built_msg, Msg)
    assert built_msg.type_url == type_url


def test_registry_covers_all_81_qorechain_and_18_cosmos():
    reg = qorechain_registry()
    qc = [k for k in reg if k.startswith("/qorechain.")]
    assert len(qc) == 81
    assert len(reg) == 81 + 18


def test_registry_extra_types_override():
    sentinel = object()
    reg = qorechain_registry({"/qorechain.amm.v1.MsgSwapExactIn": sentinel})  # type: ignore[dict-item]
    assert reg["/qorechain.amm.v1.MsgSwapExactIn"] is sentinel


def test_encode_decode_round_trip():
    m = amm.swap_exact_in(
        sender="qor1abc",
        pool_id=7,
        token_in=Coin(denom="uqor", amount="100"),
        denom_out="uother",
        min_out="90",
    )
    raw = m.value.SerializeToString()
    decoded = decode_any(m.type_url, raw)
    assert decoded.sender == "qor1abc"
    assert decoded.pool_id == 7
    assert decoded.denom_out == "uother"
    assert decoded.min_out == "90"


def test_rdk_execute_withdrawal_round_trip():
    m = rdk.execute_withdrawal(
        submitter="qor1submit",
        rollup_id="roll-1",
        batch_index=4,
        withdrawal_index=2,
        recipient="qor1recv",
        denom="uqor",
        amount=1000,
        proof=[b"\x01\x02", b"\x03\x04"],
    )
    assert m.type_url == "/qorechain.rdk.v1.MsgExecuteWithdrawal"
    decoded = decode_any(m.type_url, m.value.SerializeToString())
    assert decoded.submitter == "qor1submit"
    assert decoded.rollup_id == "roll-1"
    assert decoded.batch_index == 4
    assert decoded.withdrawal_index == 2
    assert decoded.recipient == "qor1recv"
    assert decoded.denom == "uqor"
    assert decoded.amount == 1000
    assert list(decoded.proof) == [b"\x01\x02", b"\x03\x04"]


def test_svm_update_params_round_trip():
    """The v3.1.97 governance message that replaces SVMParams wholesale."""
    m = svm.update_params(authority="qor1gov", params=SVM_PARAMS_ALL)
    assert m.type_url == "/qorechain.svm.v1.MsgUpdateParams"
    decoded = decode_any(m.type_url, m.value.SerializeToString())
    assert decoded.authority == "qor1gov"
    assert decoded.params.max_program_size == 1024
    assert decoded.params.max_account_data_size == 2048
    assert decoded.params.compute_budget_max == 1_400_000
    assert decoded.params.lamports_per_byte == 7
    assert decoded.params.rent_exemption_multi == "2.000000000000000000"
    assert decoded.params.enabled is False
    assert decoded.params.svm_slot_offset == -3
    assert decoded.params.default_sig_scheme == 1
    assert decoded.params.max_cpi == 4


def test_svm_update_params_resolves_through_registry():
    assert (
        resolve_message_type("/qorechain.svm.v1.MsgUpdateParams").DESCRIPTOR.full_name
        == "qorechain.svm.v1.MsgUpdateParams"
    )


def test_rdk_submit_batch_carries_withdrawals_root():
    m = rdk.submit_batch(sequencer="qor1seq", withdrawals_root=b"\xaa\xbb")
    decoded = decode_any(m.type_url, m.value.SerializeToString())
    assert decoded.withdrawals_root == b"\xaa\xbb"


def test_bridge_admin_composers_round_trip():
    eth = bridge.update_eth_light_client(relayer="qor1relay", update=b"\x10\x20")
    decoded_eth = decode_any(eth.type_url, eth.value.SerializeToString())
    assert eth.type_url == "/qorechain.bridge.v1.MsgUpdateEthLightClient"
    assert decoded_eth.relayer == "qor1relay"
    assert decoded_eth.update == b"\x10\x20"

    cfg = bridge.update_chain_config(
        admin="qor1admin",
        chain_id="eth-mainnet",
        status="active",
        verifier="light_client",
    )
    decoded_cfg = decode_any(cfg.type_url, cfg.value.SerializeToString())
    assert cfg.type_url == "/qorechain.bridge.v1.MsgUpdateChainConfig"
    assert decoded_cfg.admin == "qor1admin"
    assert decoded_cfg.chain_id == "eth-mainnet"
    assert decoded_cfg.status == "active"
    assert decoded_cfg.verifier == "light_client"

    boot = bridge.set_verifier_bootstrap(
        admin="qor1admin",
        chain_id="sol-mainnet",
        starknet_state_root=b"\x99",
    )
    decoded_boot = decode_any(boot.type_url, boot.value.SerializeToString())
    assert boot.type_url == "/qorechain.bridge.v1.MsgSetVerifierBootstrap"
    assert decoded_boot.admin == "qor1admin"
    assert decoded_boot.starknet_state_root == b"\x99"


def test_resolve_message_type_unknown_raises():
    with pytest.raises(KeyError):
        resolve_message_type("/qorechain.nope.v1.MsgNope")


def test_send_messages_carries_custom_amm_message():
    account = derive_native_account(TEST_MNEMONIC)
    m = amm.swap_exact_in(
        sender=account.address,
        pool_id=1,
        token_in=Coin(denom="uqor", amount="100"),
        denom_out="uother",
        min_out="90",
    )
    built = send_messages(
        account=account,
        messages=[m],
        chain_id=CHAIN_ID,
        account_number=4,
        sequence=2,
        fee=FEE,
    )
    tx = TxRaw()
    tx.ParseFromString(built.tx_raw_bytes)
    body = TxBody()
    body.ParseFromString(tx.body_bytes)
    assert len(body.messages) == 1
    assert body.messages[0].type_url == "/qorechain.amm.v1.MsgSwapExactIn"
    assert len(tx.signatures) == 1 and len(tx.signatures[0]) == 64


def test_send_messages_rejects_empty():
    account = derive_native_account(TEST_MNEMONIC)
    with pytest.raises(ValueError):
        send_messages(
            account=account,
            messages=[],
            chain_id=CHAIN_ID,
            account_number=0,
            sequence=0,
            fee=FEE,
        )


def test_hybrid_tx_with_custom_message_preserves_b0_exclude_extension():
    """The ML-DSA-87 signature must cover B0 (body WITHOUT the PQC extension)."""
    account = derive_native_account(TEST_MNEMONIC)
    keypair = generate_pqc_keypair()
    m = amm.swap_exact_in(
        sender=account.address,
        pool_id=3,
        token_in=Coin(denom="uqor", amount="500"),
        denom_out="uother",
        min_out="450",
    )
    built = build_hybrid_tx(
        account=account,
        pqc_keypair=keypair,
        messages=[m],
        fee=FEE,
        chain_id=CHAIN_ID,
        sign_bytes_version="v2",
        account_number=8,
        sequence=1,
    )

    # The final broadcast body DOES carry the PQC extension...
    tx = TxRaw()
    tx.ParseFromString(built.tx_raw_bytes)
    final_body = TxBody()
    final_body.ParseFromString(tx.body_bytes)
    assert len(final_body.extension_options) == 1
    assert final_body.extension_options[0].type_url == HYBRID_SIG_TYPE_URL

    # ...but the PQC-signed framing reconstructs B0 (body WITHOUT the extension),
    # and the PQC signature verifies against exactly that framing.
    b0_body = TxBody(
        messages=list(final_body.messages),
        memo=final_body.memo,
        timeout_height=final_body.timeout_height,
    )
    b0 = b0_body.SerializeToString()
    a = built.auth_info_bytes
    cid = CHAIN_ID.encode()
    expected = (
        b"qorechain-pqc-hybrid-v2"
        + len(cid).to_bytes(8, "big")
        + cid
        + len(b0).to_bytes(4, "big")
        + b0
        + len(a).to_bytes(4, "big")
        + a
    )
    assert built.pqc_signed_message == expected
    assert pqc_verify(keypair.public_key, built.pqc_signed_message, built.pqc_signature)
