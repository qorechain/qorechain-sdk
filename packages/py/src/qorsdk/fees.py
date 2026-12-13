"""Native-transaction fee sizing for QoreChain.

:func:`estimate_fee` returns a deterministic static fee shaped as a Native
``StdFee``-style dict (``{"amount": [...], "gas": ...}``), computed from a
configurable gas price in the base denom - ``ceil(gas * gas_price)`` - using
integer math (no floats). It sends no request: the chain-wide fee estimate
route is not served, and the node-local advice at
``/qorechain/ai/v1/node/fee_estimate`` (:meth:`qorsdk.rest.RestClient.get_fee_estimate`)
is one node's view, so the static fee is used directly. The result is the same
as before, with one request less.

The fixed fallback gas (:data:`STATIC_FALLBACK_GAS`) is NOT used for a
transaction that carries a CosmWasm execute / instantiate / migrate or a
``MsgCrossVMCall``: the first call of a contract code in a block costs far more
than a repeat, so a fixed limit runs out on a cold load. Pass ``messages`` and
:func:`estimate_fee` refuses such a tx unless ``gas`` is given explicitly; use
auto / simulation (:func:`qorsdk.gas.auto_fee`) for wasm and cross-VM gas.
"""

from __future__ import annotations

from collections.abc import Iterable
from typing import Any

from .gas import needs_simulated_gas
from .rest import FeeUrgency, RestClient

#: Default static fee parameters used by :func:`estimate_fee`.
#: Sits above the chain's genesis min-gas-price (BaseFee) of ``0.1uqor``/gas,
#: which is enforced on both networks.
STATIC_FALLBACK_GAS_PRICE = "0.15"
STATIC_FALLBACK_DENOM = "uqor"
STATIC_FALLBACK_GAS = "200000"


def _static_fee(gas: str, gas_price: str, denom: str) -> dict[str, Any]:
    """Compute a static fee as ``ceil(gas * gas_price)`` in ``denom``.

    Uses integer math on a scaled value to avoid floating-point drift.
    """
    gas_units = int(gas)
    int_part, _, frac_part = gas_price.partition(".")
    scale = 10 ** len(frac_part)
    numerator = int(int_part or "0") * scale + int(frac_part or "0")
    raw = gas_units * numerator
    amount = (raw + scale - 1) // scale  # ceil division
    return {"amount": [{"denom": denom, "amount": str(amount)}], "gas": gas}


def estimate_fee(
    rest: RestClient,
    *,
    urgency: FeeUrgency = "normal",
    gas: int | str | None = None,
    fallback_gas_price: str = STATIC_FALLBACK_GAS_PRICE,
    denom: str = STATIC_FALLBACK_DENOM,
    messages: Iterable[Any] | None = None,
) -> dict[str, Any]:
    """Size a transaction fee from the static gas price.

    Returns a Native ``StdFee``-shaped dict, ``ceil(gas * fallback_gas_price)``
    in ``denom``. ``gas`` defaults to :data:`STATIC_FALLBACK_GAS`. No request is
    sent: ``rest`` and ``urgency`` are kept so existing calls keep working. For
    a simulated gas limit use :func:`qorsdk.gas.auto_fee`.

    :param messages: The tx's messages. When they include a CosmWasm execute /
        instantiate / migrate or a ``MsgCrossVMCall`` and ``gas`` is not given,
        the fixed fallback is refused.
    :raises ValueError: For such a tx without an explicit ``gas``.
    """
    del rest, urgency  # kept for compatibility; the static fee needs neither
    if gas is None:
        if messages is not None and needs_simulated_gas(messages):
            raise ValueError(
                "this transaction carries a CosmWasm or cross-VM call, whose gas varies "
                "widely (the first call of a code in a block costs much more): use "
                "simulation (qorsdk.gas.auto_fee / estimate_gas) or pass an explicit gas limit "
                "instead of the fixed fallback"
            )
        gas = STATIC_FALLBACK_GAS
    gas_str = str(int(gas)) if isinstance(gas, int) else gas
    return _static_fee(gas_str, fallback_gas_price, denom)
