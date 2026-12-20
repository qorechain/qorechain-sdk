"""Chain v3.3.0 client support."""

from __future__ import annotations

from qorsdk import CHAIN_UPGRADE_V3_3_0, decode_tx_error, error_from_text
from qorsdk.errors import (
    PQC_SINGLE_HYBRID_EXTENSION_KIND,
    PQC_SINGLE_HYBRID_EXTENSION_MESSAGE,
    QoreTxError,
    tx_error_from,
)


def test_plan_name() -> None:
    assert CHAIN_UPGRADE_V3_3_0 == "v3.3.0"


# --------------------------------------------------------------------------- #
# One post-quantum hybrid signature extension per transaction
# --------------------------------------------------------------------------- #

CHAIN_LOG = (
    "malformed PQC extension payload: 2 PQC hybrid signature extensions; "
    "a transaction carries at most one"
)


def test_message_text() -> None:
    assert PQC_SINGLE_HYBRID_EXTENSION_MESSAGE == (
        "a transaction carries at most one post-quantum signature; send one transaction "
        "per post-quantum signer or use a post-quantum multisig account"
    )


def test_decode_chain_refusal() -> None:
    d = decode_tx_error(24, "pqc", CHAIN_LOG)
    assert d.kind == PQC_SINGLE_HYBRID_EXTENSION_KIND == "pqc_single_hybrid_extension"
    assert d.code == 24 and d.codespace == "pqc"
    assert d.message.startswith(PQC_SINGLE_HYBRID_EXTENSION_MESSAGE)
    assert CHAIN_LOG in d.message


def test_decode_text_only() -> None:
    d = decode_tx_error(0, None, f"rpc error: code = Unknown desc = {CHAIN_LOG}")
    assert d.kind == "pqc_single_hybrid_extension"
    assert (d.codespace, d.code) == ("pqc", 24)
    assert error_from_text(CHAIN_LOG) == ("pqc", 24)
    err = tx_error_from(24, "pqc", CHAIN_LOG, tx_hash="AB")
    assert isinstance(err, QoreTxError) and err.kind == "pqc_single_hybrid_extension"


def test_multisig_variant_is_not_this_kind() -> None:
    log = "malformed PQC multisig signature extension: a transaction carries at most one PQC multisig extension"
    assert decode_tx_error(322, "pqc", log).kind != "pqc_single_hybrid_extension"
