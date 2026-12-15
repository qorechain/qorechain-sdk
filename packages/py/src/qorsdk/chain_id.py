"""Compare the chain id a node reports with the one the client expects.

A client signs for the chain id it is configured with (a network preset or an
explicit ``chain_id``), never for the one a node happens to report. These
helpers ask a node which chain it serves, through the REST route
``/cosmos/base/tendermint/v1beta1/node_info`` (``default_node_info.network``),
so a caller can refuse to go on when the node is on another chain:

.. code-block:: python

    from qorsdk import check_chain_id

    check_chain_id("https://api.qore.host", "qorechain-vladi")

:func:`check_chain_id` raises :class:`~qorsdk.errors.ChainIdMismatchError` (a
``ValueError``) when the two differ, and returns the reported chain id when
they match.
"""

from __future__ import annotations

from typing import Any

import httpx

from .errors import ChainIdMismatchError
from .rest import QoreHttpError

#: The REST route that reports the node's chain id.
NODE_INFO_PATH = "/cosmos/base/tendermint/v1beta1/node_info"

_DEFAULT_TIMEOUT = 30.0


def node_info_url(rest_url: str) -> str:
    """The full URL of the node info route on ``rest_url``."""
    return f"{rest_url.rstrip('/')}{NODE_INFO_PATH}"


def parse_node_chain_id(payload: Any) -> str:
    """The chain id (``default_node_info.network``) of a node info answer.

    :raises ValueError: The answer carries no chain id.
    """
    info = payload.get("default_node_info") if isinstance(payload, dict) else None
    network = info.get("network") if isinstance(info, dict) else None
    if not isinstance(network, str) or not network:
        raise ValueError("node info answer carries no chain id (default_node_info.network)")
    return network


def _parse_response(resp: httpx.Response, url: str) -> str:
    if resp.status_code < 200 or resp.status_code >= 300:
        raise QoreHttpError(resp.status_code, url, resp.text)
    try:
        payload = resp.json()
    except ValueError as exc:
        raise ValueError(f"node info answer from {url} is not JSON; no chain id") from exc
    return parse_node_chain_id(payload)


def _compare(expected: str, reported: str) -> str:
    if reported != expected:
        raise ChainIdMismatchError(expected=expected, reported=reported)
    return reported


def _require_expected(expected: str) -> None:
    if not isinstance(expected, str) or not expected:
        raise ValueError("expected chain id must be a non-empty string")


def fetch_chain_id(rest_url: str, *, http_client: httpx.Client | None = None) -> str:
    """The chain id the node at ``rest_url`` reports.

    :param rest_url: The node's REST base URL.
    :param http_client: An ``httpx.Client`` to send the request with; it is left
        open. Without one a short-lived client is used.
    :raises ~qorsdk.rest.QoreHttpError: The node answered with a non-2xx status.
    :raises ValueError: The answer carries no chain id.
    """
    url = node_info_url(rest_url)
    if http_client is not None:
        return _parse_response(http_client.get(url), url)
    with httpx.Client(timeout=_DEFAULT_TIMEOUT) as http:
        return _parse_response(http.get(url), url)


async def fetch_chain_id_async(
    rest_url: str, *, http_client: httpx.AsyncClient | None = None
) -> str:
    """Async :func:`fetch_chain_id` (takes an ``httpx.AsyncClient``)."""
    url = node_info_url(rest_url)
    if http_client is not None:
        return _parse_response(await http_client.get(url), url)
    async with httpx.AsyncClient(timeout=_DEFAULT_TIMEOUT) as http:
        return _parse_response(await http.get(url), url)


def check_chain_id(rest_url: str, expected: str, *, http_client: httpx.Client | None = None) -> str:
    """Check that the node at ``rest_url`` reports the ``expected`` chain id.

    :returns: The reported chain id (equal to ``expected``).
    :raises ChainIdMismatchError: The node reports another chain id.
    :raises ValueError: ``expected`` is empty, or the answer carries no chain id.
    :raises ~qorsdk.rest.QoreHttpError: The node answered with a non-2xx status.
    """
    _require_expected(expected)
    return _compare(expected, fetch_chain_id(rest_url, http_client=http_client))


async def check_chain_id_async(
    rest_url: str, expected: str, *, http_client: httpx.AsyncClient | None = None
) -> str:
    """Async :func:`check_chain_id` (takes an ``httpx.AsyncClient``)."""
    _require_expected(expected)
    return _compare(expected, await fetch_chain_id_async(rest_url, http_client=http_client))


__all__ = [
    "NODE_INFO_PATH",
    "ChainIdMismatchError",
    "check_chain_id",
    "check_chain_id_async",
    "fetch_chain_id",
    "fetch_chain_id_async",
    "node_info_url",
    "parse_node_chain_id",
]
