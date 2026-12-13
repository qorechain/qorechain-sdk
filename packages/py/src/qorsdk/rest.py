"""REST (LCD) read clients for QoreChain (sync + async).

Wraps the standard Native bank endpoints plus QoreChain's custom module read
routes under ``/qorechain/<module>/v1/...``. Both :class:`RestClient` and
:class:`AsyncRestClient` share the same path-building logic; only the transport
(``httpx.Client`` vs ``httpx.AsyncClient``) differs.

Failures surface as :class:`QoreHttpError` on non-2xx responses.
"""

from __future__ import annotations

from typing import Any, Literal
from urllib.parse import quote

import httpx

#: Relative urgency of a fee estimate.
FeeUrgency = Literal["fast", "normal", "slow"]

_DEFAULT_TIMEOUT = 30.0


class QoreHttpError(Exception):
    """Raised when an HTTP response has a non-2xx status."""

    def __init__(self, status: int, url: str, body: str | None = None) -> None:
        super().__init__(f"HTTP {status} for {url}")
        self.status = status
        self.url = url
        self.body = body


def _join_url(base: str, path: str) -> str:
    return f"{base.rstrip('/')}/{path.lstrip('/')}"


def _clean_params(params: dict[str, Any] | None) -> dict[str, Any] | None:
    """Drop ``None`` values so they are not serialized into the query string."""
    if not params:
        return None
    cleaned = {k: v for k, v in params.items() if v is not None}
    return cleaned or None


class _RestPaths:
    """Shared path/param builders for the REST clients.

    Each builder returns a ``(path, params)`` pair so the sync and async clients
    issue identical requests.
    """

    @staticmethod
    def all_balances(address: str) -> tuple[str, dict[str, Any] | None]:
        return f"/cosmos/bank/v1beta1/balances/{quote(address, safe='')}", None

    @staticmethod
    def ai_stats() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/ai/v1/stats", None

    @staticmethod
    def fee_estimate(urgency: FeeUrgency) -> tuple[str, dict[str, Any] | None]:
        # The node-local route; the module route answers 501 on both networks.
        return "/qorechain/ai/v1/node/fee_estimate", {"urgency": urgency}

    @staticmethod
    def bridge_chains() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/bridge/v1/chains", None

    @staticmethod
    def pqc_account(address: str) -> tuple[str, dict[str, Any] | None]:
        # Singular: the chain's route. Answers {"found": bool, "account": ...}.
        return f"/qorechain/pqc/v1/account/{quote(address, safe='')}", None

    @staticmethod
    def pqc_evm_window(address: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/pqc/v1/evm_window/{quote(address, safe='')}", None

    @staticmethod
    def reputation(validator_address: str) -> tuple[str, dict[str, Any] | None]:
        return (
            f"/qorechain/reputation/v1/validator/{quote(validator_address, safe='')}",
            None,
        )

    @staticmethod
    def burn_stats() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/burn/v1/stats", None

    @staticmethod
    def xqore_position(address: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/xqore/v1/position/{quote(address, safe='')}", None

    @staticmethod
    def inflation_rate() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/inflation/v1/rate", None

    # --- chain v3.2.9 ---
    @staticmethod
    def pqc_svm_window(address: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/pqc/v1/svm_window/{quote(address, safe='')}", None

    @staticmethod
    def pqc_svm_window_by_key(svm_pubkey: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/pqc/v1/svm_window_by_key/{quote(svm_pubkey, safe='')}", None

    @staticmethod
    def pqc_svm_window_key_proof(
        svm_pubkey: str, sender: str | None
    ) -> tuple[str, dict[str, Any] | None]:
        return (
            f"/qorechain/pqc/v1/svm_window_key_proof/{quote(svm_pubkey, safe='')}",
            {"sender": sender} if sender else None,
        )

    @staticmethod
    def svm_params() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/svm/v1/params", None

    @staticmethod
    def xqore_totals() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/xqore/v1/totals", None

    @staticmethod
    def xqore_params() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/xqore/v1/params", None

    @staticmethod
    def qca_pool(validator_address: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/qca/v1/pool/{quote(validator_address, safe='')}", None

    @staticmethod
    def suggested_rollup_profile(use_case: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/rdk/v1/suggest_profile/{quote(use_case, safe='')}", None

    @staticmethod
    def babylon_positions(
        address: str, key: str | None, limit: int | None
    ) -> tuple[str, dict[str, Any] | None]:
        return (
            f"/qorechain/babylon/v1/positions/{quote(address, safe='')}",
            {"pagination.key": key, "pagination.limit": limit},
        )

    @staticmethod
    def fairblock_config() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/fairblock/v1/config", None

    @staticmethod
    def qcb_params() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/bridge/v1/qcb/params", None

    @staticmethod
    def qcb_routes() -> tuple[str, dict[str, Any] | None]:
        return "/qorechain/bridge/v1/qcb/routes", None

    @staticmethod
    def qcb_assets(route: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/bridge/v1/qcb/assets/{quote(route, safe='')}", None

    @staticmethod
    def qcb_deposit(deposit_id: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/bridge/v1/qcb/deposit/{quote(deposit_id, safe='')}", None

    @staticmethod
    def qcb_withdrawal(withdrawal_id: str) -> tuple[str, dict[str, Any] | None]:
        return f"/qorechain/bridge/v1/qcb/withdrawal/{quote(withdrawal_id, safe='')}", None

    @staticmethod
    def qcb_withdrawals(
        route: str, key: str | None, limit: int | None
    ) -> tuple[str, dict[str, Any] | None]:
        return (
            f"/qorechain/bridge/v1/qcb/withdrawals/{quote(route, safe='')}",
            {"pagination.key": key, "pagination.limit": limit},
        )


class RestClient:
    """Synchronous Native + QoreChain REST read client."""

    def __init__(
        self,
        base_url: str,
        *,
        timeout: float = _DEFAULT_TIMEOUT,
        client: httpx.Client | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self._owns_client = client is None
        self._client = client or httpx.Client(timeout=timeout, headers=headers)

    def close(self) -> None:
        if self._owns_client:
            self._client.close()

    def __enter__(self) -> RestClient:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()

    def get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        """Generic GET escape hatch for any documented REST route."""
        url = _join_url(self.base_url, path)
        resp = self._client.get(url, params=_clean_params(params))
        if resp.status_code < 200 or resp.status_code >= 300:
            raise QoreHttpError(resp.status_code, url, resp.text)
        return resp.json()

    def _get_built(self, built: tuple[str, dict[str, Any] | None]) -> Any:
        path, params = built
        return self.get(path, params)

    # --- Standard Native bank ---
    def get_all_balances(self, address: str) -> Any:
        return self._get_built(_RestPaths.all_balances(address))

    # --- Custom QoreChain module reads ---
    def get_ai_stats(self) -> Any:
        return self._get_built(_RestPaths.ai_stats())

    def get_fee_estimate(self, urgency: FeeUrgency) -> Any:
        """The fee advice of the node that answers (``/qorechain/ai/v1/node/fee_estimate``).

        The answer is node-local advice, not a chain-wide value, for example
        ``{"suggested_fee": "500uqor", "estimated_blocks": "3", ...,
        "node_local": true}``. :func:`qorsdk.fees.estimate_fee` does not use it.
        """
        return self._get_built(_RestPaths.fee_estimate(urgency))

    def get_bridge_chains(self) -> Any:
        return self._get_built(_RestPaths.bridge_chains())

    def get_pqc_account(self, address: str) -> Any:
        return self._get_built(_RestPaths.pqc_account(address))

    def get_pqc_evm_window(self, address: str) -> Any:
        """Raw ``evm_window`` status (chain v3.2.0).

        Answers ``200`` with ``found: false`` when no window is stored, so it is
        safe to poll. :func:`qorsdk.evm_window.get_evm_window` parses the payload
        into a typed :class:`~qorsdk.evm_window.EVMWindowStatus` with exact
        integers.
        """
        return self._get_built(_RestPaths.pqc_evm_window(address))

    def get_reputation(self, validator_address: str) -> Any:
        """A validator's reputation record: ``{"reputation": {...}}``."""
        return self._get_built(_RestPaths.reputation(validator_address))

    def get_burn_stats(self) -> Any:
        return self._get_built(_RestPaths.burn_stats())

    def get_xqore_position(self, address: str) -> Any:
        return self._get_built(_RestPaths.xqore_position(address))

    def get_inflation_rate(self) -> Any:
        return self._get_built(_RestPaths.inflation_rate())

    def get_pqc_svm_window(self, address: str) -> Any:
        """Raw SVM window of an account (chain v3.2.9). Answers ``found: false`` when
        there is none; :func:`qorsdk.svm_window.parse_svm_window` types it."""
        return self._get_built(_RestPaths.pqc_svm_window(address))

    def get_pqc_svm_window_by_key(self, svm_pubkey: str) -> Any:
        """Raw SVM window bound to a base58 Solana key (chain v3.2.9)."""
        return self._get_built(_RestPaths.pqc_svm_window_by_key(svm_pubkey))

    def get_pqc_svm_window_key_proof(self, svm_pubkey: str, sender: str | None = None) -> Any:
        """Raw key-proof nonce answer for a base58 Solana key (chain v3.2.9). Use
        :func:`qorsdk.svm_window.prepare_svm_window_key_proof` to sign safely."""
        return self._get_built(_RestPaths.pqc_svm_window_key_proof(svm_pubkey, sender))

    def get_svm_params(self) -> Any:
        """x/svm parameters (``/qorechain/svm/v1/params``)."""
        return self._get_built(_RestPaths.svm_params())

    def get_xqore_totals(self) -> Any:
        """xQORE totals: total locked and xQORE supply (chain v3.2.9)."""
        return self._get_built(_RestPaths.xqore_totals())

    def get_xqore_params(self) -> Any:
        """xQORE module parameters (chain v3.2.9)."""
        return self._get_built(_RestPaths.xqore_params())

    def get_qca_pool(self, validator_address: str) -> Any:
        """A validator's QCA pool classification (chain v3.2.9)."""
        return self._get_built(_RestPaths.qca_pool(validator_address))

    def get_suggested_rollup_profile(self, use_case: str) -> Any:
        """A suggested rollup profile for a use case (chain v3.2.9)."""
        return self._get_built(_RestPaths.suggested_rollup_profile(use_case))

    def get_babylon_positions(
        self, address: str, *, key: str | None = None, limit: int | None = None
    ) -> Any:
        """An address's Babylon staking positions, at most 100 per page (chain
        v3.2.9). Pass ``pagination.next_key`` of the previous page as ``key``."""
        return self._get_built(_RestPaths.babylon_positions(address, key, limit))

    def get_fairblock_config(self) -> Any:
        """Fair-ordering configuration (chain v3.2.9)."""
        return self._get_built(_RestPaths.fairblock_config())

    def get_qcb_params(self) -> Any:
        """QCB bridge parameters (chain v3.2.9)."""
        return self._get_built(_RestPaths.qcb_params())

    def get_qcb_routes(self) -> Any:
        """QCB routes and their state (chain v3.2.9)."""
        return self._get_built(_RestPaths.qcb_routes())

    def get_qcb_assets(self, route: str) -> Any:
        """The assets of one QCB route (chain v3.2.9)."""
        return self._get_built(_RestPaths.qcb_assets(route))

    def get_qcb_deposit(self, deposit_id: str) -> Any:
        """One QCB deposit by id (chain v3.2.9)."""
        return self._get_built(_RestPaths.qcb_deposit(deposit_id))

    def get_qcb_withdrawal(self, withdrawal_id: str) -> Any:
        """One QCB withdrawal by id (chain v3.2.9)."""
        return self._get_built(_RestPaths.qcb_withdrawal(withdrawal_id))

    def get_qcb_withdrawals(
        self, route: str, *, key: str | None = None, limit: int | None = None
    ) -> Any:
        """The withdrawals of one QCB route, paginated (chain v3.2.9)."""
        return self._get_built(_RestPaths.qcb_withdrawals(route, key, limit))


class AsyncRestClient:
    """Asynchronous mirror of :class:`RestClient`."""

    def __init__(
        self,
        base_url: str,
        *,
        timeout: float = _DEFAULT_TIMEOUT,
        client: httpx.AsyncClient | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self._owns_client = client is None
        self._client = client or httpx.AsyncClient(timeout=timeout, headers=headers)

    async def aclose(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    async def __aenter__(self) -> AsyncRestClient:
        return self

    async def __aexit__(self, *exc: object) -> None:
        await self.aclose()

    async def get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        """Generic GET escape hatch for any documented REST route."""
        url = _join_url(self.base_url, path)
        resp = await self._client.get(url, params=_clean_params(params))
        if resp.status_code < 200 or resp.status_code >= 300:
            raise QoreHttpError(resp.status_code, url, resp.text)
        return resp.json()

    async def _get_built(self, built: tuple[str, dict[str, Any] | None]) -> Any:
        path, params = built
        return await self.get(path, params)

    async def get_all_balances(self, address: str) -> Any:
        return await self._get_built(_RestPaths.all_balances(address))

    async def get_ai_stats(self) -> Any:
        return await self._get_built(_RestPaths.ai_stats())

    async def get_fee_estimate(self, urgency: FeeUrgency) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_fee_estimate` (node-local advice)."""
        return await self._get_built(_RestPaths.fee_estimate(urgency))

    async def get_bridge_chains(self) -> Any:
        return await self._get_built(_RestPaths.bridge_chains())

    async def get_pqc_account(self, address: str) -> Any:
        return await self._get_built(_RestPaths.pqc_account(address))

    async def get_pqc_evm_window(self, address: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_pqc_evm_window`."""
        return await self._get_built(_RestPaths.pqc_evm_window(address))

    async def get_reputation(self, validator_address: str) -> Any:
        return await self._get_built(_RestPaths.reputation(validator_address))

    async def get_burn_stats(self) -> Any:
        return await self._get_built(_RestPaths.burn_stats())

    async def get_xqore_position(self, address: str) -> Any:
        return await self._get_built(_RestPaths.xqore_position(address))

    async def get_inflation_rate(self) -> Any:
        return await self._get_built(_RestPaths.inflation_rate())

    async def get_pqc_svm_window(self, address: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_pqc_svm_window`."""
        return await self._get_built(_RestPaths.pqc_svm_window(address))

    async def get_pqc_svm_window_by_key(self, svm_pubkey: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_pqc_svm_window_by_key`."""
        return await self._get_built(_RestPaths.pqc_svm_window_by_key(svm_pubkey))

    async def get_pqc_svm_window_key_proof(self, svm_pubkey: str, sender: str | None = None) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_pqc_svm_window_key_proof`."""
        return await self._get_built(_RestPaths.pqc_svm_window_key_proof(svm_pubkey, sender))

    async def get_svm_params(self) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_svm_params`."""
        return await self._get_built(_RestPaths.svm_params())

    async def get_xqore_totals(self) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_xqore_totals`."""
        return await self._get_built(_RestPaths.xqore_totals())

    async def get_xqore_params(self) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_xqore_params`."""
        return await self._get_built(_RestPaths.xqore_params())

    async def get_qca_pool(self, validator_address: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qca_pool`."""
        return await self._get_built(_RestPaths.qca_pool(validator_address))

    async def get_suggested_rollup_profile(self, use_case: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_suggested_rollup_profile`."""
        return await self._get_built(_RestPaths.suggested_rollup_profile(use_case))

    async def get_babylon_positions(
        self, address: str, *, key: str | None = None, limit: int | None = None
    ) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_babylon_positions`."""
        return await self._get_built(_RestPaths.babylon_positions(address, key, limit))

    async def get_fairblock_config(self) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_fairblock_config`."""
        return await self._get_built(_RestPaths.fairblock_config())

    async def get_qcb_params(self) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qcb_params`."""
        return await self._get_built(_RestPaths.qcb_params())

    async def get_qcb_routes(self) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qcb_routes`."""
        return await self._get_built(_RestPaths.qcb_routes())

    async def get_qcb_assets(self, route: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qcb_assets`."""
        return await self._get_built(_RestPaths.qcb_assets(route))

    async def get_qcb_deposit(self, deposit_id: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qcb_deposit`."""
        return await self._get_built(_RestPaths.qcb_deposit(deposit_id))

    async def get_qcb_withdrawal(self, withdrawal_id: str) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qcb_withdrawal`."""
        return await self._get_built(_RestPaths.qcb_withdrawal(withdrawal_id))

    async def get_qcb_withdrawals(
        self, route: str, *, key: str | None = None, limit: int | None = None
    ) -> Any:
        """Asynchronous mirror of :meth:`RestClient.get_qcb_withdrawals`."""
        return await self._get_built(_RestPaths.qcb_withdrawals(route, key, limit))
