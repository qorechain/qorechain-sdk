"""Top-level ``create_client`` factory for the QoreChain Python SDK.

:func:`create_client` resolves a :class:`~qorechain.networks.NetworkConfig`
(applying any endpoint overrides) and composes the read clients
(:class:`~qorechain.rest.RestClient` and the ``qor_`` :class:`~qorechain.qor.QorClient`)
plus a fee-estimate convenience.

Network resolution rules:
  - The default network is ``testnet``. ``testnet`` and ``mainnet`` use the
    public endpoints (:data:`~qorsdk.networks.PUBLIC_ENDPOINTS`); ``localnet``
    uses a node on this machine. ``endpoints`` overrides any single endpoint.
  - An endpoint the preset leaves unset (``grpc``, ``svm_rpc``, and ``evm_ws``
    on mainnet) stays ``None`` and is never replaced by a localhost default.
"""

from __future__ import annotations

from dataclasses import dataclass, replace
from typing import Any

from .chain_id import NODE_INFO_PATH, parse_node_chain_id
from .errors import ChainIdMismatchError
from .fees import estimate_fee
from .networks import NETWORKS, NetworkConfig, NetworkEndpoints, require_endpoint
from .qor import QorClient
from .rest import FeeUrgency, RestClient

_ENDPOINT_KEYS = ("rest", "grpc", "rpc", "evm_rpc", "evm_ws", "svm_rpc")


class _Fees:
    """Fee-estimate convenience surface bound to a :class:`RestClient`."""

    def __init__(self, rest: RestClient) -> None:
        self._rest = rest

    def estimate(self, urgency: FeeUrgency = "normal") -> dict[str, Any]:
        """A static fee (:func:`qorsdk.fees.estimate_fee`); sends no request.

        Returns a Native ``StdFee``-shaped dict: ``{"amount": [...], "gas": ...}``.
        For a simulated gas limit use :func:`qorsdk.gas.auto_fee`.
        """
        return estimate_fee(self._rest, urgency=urgency)


@dataclass
class QoreChainClient:
    """A composed QoreChain client: resolved config, read clients, fee helper."""

    network: NetworkConfig
    rest: RestClient
    qor: QorClient
    fees: _Fees

    def check_chain_id(self) -> str:
        """Check that the node at the REST endpoint serves this client's chain.

        Compares the chain id the node reports (REST ``node_info``) with
        ``network.chain_id`` (the preset's, or the ``chain_id`` override). Call
        it before signing; :func:`create_client` itself sends no request.

        :returns: The reported chain id (equal to ``network.chain_id``).
        :raises ~qorsdk.errors.ChainIdMismatchError: The node reports another
            chain id (a ``ValueError``).
        :raises ValueError: The node's answer carries no chain id.
        :raises ~qorsdk.rest.QoreHttpError: The node answered with a non-2xx status.
        """
        reported = parse_node_chain_id(self.rest.get(NODE_INFO_PATH))
        if reported != self.network.chain_id:
            raise ChainIdMismatchError(expected=self.network.chain_id, reported=reported)
        return reported

    def close(self) -> None:
        self.rest.close()
        self.qor.close()

    def __enter__(self) -> QoreChainClient:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


def _resolve_network(
    network: str, endpoints: dict[str, str] | None, chain_id: str | None
) -> NetworkConfig:
    overrides = endpoints or {}
    bad = set(overrides) - set(_ENDPOINT_KEYS)
    if bad:
        raise ValueError(f"unknown endpoint keys: {sorted(bad)}")

    base = NETWORKS.get(network)
    if base is None:
        raise ValueError(f"unknown network: {network}")

    # Overlay endpoint overrides onto the preset's endpoints.
    current = {k: getattr(base.endpoints, k) for k in _ENDPOINT_KEYS}
    current.update(overrides)
    return replace(
        base,
        chain_id=chain_id or base.chain_id,
        endpoints=NetworkEndpoints(**current),
    )


def _require_endpoint(network: NetworkConfig, key: str) -> str:
    return require_endpoint(network, key)


def create_client(
    network: str = "testnet",
    endpoints: dict[str, str] | None = None,
    *,
    chain_id: str | None = None,
    timeout: float = 30.0,
) -> QoreChainClient:
    """Create a composed :class:`QoreChainClient`.

    :param network: Network preset to target. Defaults to ``"testnet"``.
    :param endpoints: Endpoint overrides (keys: ``rest``, ``grpc``, ``rpc``,
        ``evm_rpc``, ``evm_ws``, ``svm_rpc``). ``testnet`` and ``mainnet``
        default to the public endpoints, ``localnet`` to localhost.
    :param chain_id: Chain ID override.
    :raises ValueError: If the network or an endpoint key is unknown.
    :raises ~qorsdk.networks.EndpointNotConfiguredError: If ``rest`` or
        ``evm_rpc`` is unset (a ``ValueError``).
    """
    resolved = _resolve_network(network, endpoints, chain_id)
    rest = RestClient(_require_endpoint(resolved, "rest"), timeout=timeout)
    qor = QorClient(_require_endpoint(resolved, "evm_rpc"), timeout=timeout)
    return QoreChainClient(network=resolved, rest=rest, qor=qor, fees=_Fees(rest))


__all__ = ["QoreChainClient", "create_client"]
