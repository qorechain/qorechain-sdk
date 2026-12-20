"""Block and transaction lookup/search over the Native REST (LCD) endpoints.

Wraps the standard ``/cosmos/tx/v1beta1`` and consensus block routes: fetch a
single transaction by hash, fetch a block by height (or the latest), and search
transactions by an events query. :func:`build_events_query` turns an attribute
map (e.g. ``{"message.sender": addr}``) into the ``query=...`` parameter the
REST API expects (Cosmos SDK v0.53: predicates joined with ``" AND "``; the old
``events`` parameter is no longer read).

Responses are returned as the decoded JSON (the gateway JSON is large and
version-sensitive); the helpers cover path/param building.

From chain v3.3.0 a node refuses a ``tx_search`` / ``block_search`` whose query
matches more than :data:`MAX_SEARCH_MATCHES` transactions or blocks (its
``[rpc] max_search_matches``). The refusal is raised as
:class:`SearchTooManyMatchesError`. Search by height range
(:func:`search_txs_by_height_range`), which is also much cheaper for the node,
and walk a long history with :func:`iter_txs_by_height_windows`.
"""

from __future__ import annotations

from collections.abc import AsyncIterator, Iterator
from typing import Any, Literal
from urllib.parse import quote

from .rest import AsyncRestClient, QoreHttpError, RestClient

#: The default bound of a node's ``[rpc] max_search_matches`` (chain v3.3.0):
#: a search matching more transactions or blocks is refused.
MAX_SEARCH_MATCHES = 100_000

#: Default window, in blocks, of :func:`iter_txs_by_height_windows`.
DEFAULT_SEARCH_WINDOW_BLOCKS = 10_000

#: Default page size of :func:`iter_txs_by_height_windows` (the node's maximum).
DEFAULT_SEARCH_PAGE_LIMIT = 100

# The node's text: "the query matches too many results: more than 100000
# transactions; narrow it (for example with a height range)".
_TOO_MANY_TEXT = "matches too many results"


class SearchTooManyMatchesError(QoreHttpError):
    """The node refused a search that matches more than its bound (by default
    :data:`MAX_SEARCH_MATCHES`) of transactions or blocks. Pass a height range
    (:func:`search_txs_by_height_range`) or walk the span in windows
    (:func:`iter_txs_by_height_windows`)."""

    #: A short stable identifier.
    kind = "search_too_many_matches"

    def __init__(self, status: int, url: str, body: str | None = None) -> None:
        super().__init__(status, url, body)
        self.args = (
            "the node refuses a search matching more than "
            f"{MAX_SEARCH_MATCHES:,} transactions or blocks (by default); pass a height "
            "range (search_txs_by_height_range) or walk the span with "
            f"iter_txs_by_height_windows (HTTP {status} for {url})",
        )


def is_search_too_many_matches(err: BaseException) -> bool:
    """True when ``err`` is a node's refusal of a search with too many matches."""
    if isinstance(err, SearchTooManyMatchesError):
        return True
    text = err.body if isinstance(err, QoreHttpError) else str(err)
    return _TOO_MANY_TEXT in (text or "")


def _typed_search_error(err: QoreHttpError) -> QoreHttpError:
    if not isinstance(err, SearchTooManyMatchesError) and _TOO_MANY_TEXT in (err.body or ""):
        return SearchTooManyMatchesError(err.status, err.url, err.body)
    return err

#: Ordering for tx search.
TxOrderBy = Literal["asc", "desc"]


def build_events_query(filters: dict[str, str | int]) -> str:
    """Build the ``query`` value for the REST tx-search endpoint.

    Each ``key=value`` pair is rendered as ``key='value'`` (integers unquoted)
    and the predicates are joined with ``" AND "`` - the format
    ``/cosmos/tx/v1beta1/txs?query=...`` expects on Cosmos SDK v0.53.

    :example: ``build_events_query({"message.sender": "qor1...", "tx.height": 5})``
        → ``"message.sender='qor1...' AND tx.height=5"``
    """
    parts = []
    for key, value in filters.items():
        if isinstance(value, bool):
            raise TypeError("event filter values must be str or int, not bool")
        rendered = f"{value}" if isinstance(value, int) else f"'{value}'"
        parts.append(f"{key}={rendered}")
    return " AND ".join(parts)


def _order_by_param(order_by: TxOrderBy | None) -> str | None:
    if order_by == "asc":
        return "ORDER_BY_ASC"
    if order_by == "desc":
        return "ORDER_BY_DESC"
    return None


def get_tx(rest: RestClient, tx_hash: str) -> Any:
    """Fetch a single transaction by its (hex) hash."""
    return rest.get(f"/cosmos/tx/v1beta1/txs/{quote(tx_hash, safe='')}")


def get_block(rest: RestClient, height: int | str) -> Any:
    """Fetch a block by height."""
    return rest.get(
        f"/cosmos/base/tendermint/v1beta1/blocks/{quote(str(height), safe='')}"
    )


def get_latest_block(rest: RestClient) -> Any:
    """Fetch the latest block."""
    return rest.get("/cosmos/base/tendermint/v1beta1/blocks/latest")


def search_txs(
    rest: RestClient,
    query: str | dict[str, str | int],
    *,
    page: int | None = None,
    limit: int | None = None,
    order_by: TxOrderBy | None = None,
) -> Any:
    """Search transactions by an events query.

    :param query: A tx-search query string (predicates joined with ``" AND "``,
        see :func:`build_events_query`) or an attribute-filter dict passed
        through it. Sent as the ``query`` parameter.
    :param page: 1-based page number.
    :param limit: Page size, sent as ``limit`` (the endpoint ignores
        ``pagination.*``).
    :param order_by: Result ordering by block height.
    """
    path, params = _search_params(query, page, limit, order_by)
    try:
        return rest.get(path, params)
    except QoreHttpError as err:
        raise _typed_search_error(err) from err


def _search_params(
    query: str | dict[str, str | int],
    page: int | None,
    limit: int | None,
    order_by: TxOrderBy | None,
) -> tuple[str, dict[str, Any]]:
    q = query if isinstance(query, str) else build_events_query(query)
    params: dict[str, Any] = {
        "query": q,
        "limit": limit,
        "order_by": _order_by_param(order_by),
    }
    if page is not None:
        params["page"] = page
    return "/cosmos/tx/v1beta1/txs", params


async def search_txs_async(
    rest: AsyncRestClient,
    query: str | dict[str, str | int],
    *,
    page: int | None = None,
    limit: int | None = None,
    order_by: TxOrderBy | None = None,
) -> Any:
    """Async variant of :func:`search_txs`."""
    path, params = _search_params(query, page, limit, order_by)
    try:
        return await rest.get(path, params)
    except QoreHttpError as err:
        raise _typed_search_error(err) from err


def _check_height(name: str, value: int) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise ValueError(f"{name} must be a positive integer block height, got {value!r}")
    return value


def height_range_query(
    query: str | dict[str, str | int], from_height: int, to_height: int
) -> str:
    """``query`` restricted to ``from_height <= tx.height <= to_height``
    (``query AND tx.height>=A AND tx.height<=B``).

    :raises ValueError: A height below 1, or ``from_height > to_height``.
    """
    lo = _check_height("from_height", from_height)
    hi = _check_height("to_height", to_height)
    if lo > hi:
        raise ValueError(f"from_height {lo} is above to_height {hi}")
    q = query if isinstance(query, str) else build_events_query(query)
    rng = f"tx.height>={lo} AND tx.height<={hi}"
    return f"{q} AND {rng}" if q.strip() else rng


def search_txs_by_height_range(
    rest: RestClient,
    query: str | dict[str, str | int],
    *,
    from_height: int,
    to_height: int,
    page: int | None = None,
    limit: int | None = None,
    order_by: TxOrderBy | None = None,
) -> Any:
    """:func:`search_txs` over ``from_height..to_height`` (inclusive).

    :raises SearchTooManyMatchesError: The range still matches more than the
        node's bound; narrow it.
    """
    return search_txs(
        rest,
        height_range_query(query, from_height, to_height),
        page=page,
        limit=limit,
        order_by=order_by,
    )


async def search_txs_by_height_range_async(
    rest: AsyncRestClient,
    query: str | dict[str, str | int],
    *,
    from_height: int,
    to_height: int,
    page: int | None = None,
    limit: int | None = None,
    order_by: TxOrderBy | None = None,
) -> Any:
    """Async variant of :func:`search_txs_by_height_range`."""
    return await search_txs_async(
        rest,
        height_range_query(query, from_height, to_height),
        page=page,
        limit=limit,
        order_by=order_by,
    )


def _page_items(res: Any) -> tuple[list[Any], int | None]:
    items = res.get("tx_responses") if isinstance(res, dict) else None
    items = list(items) if isinstance(items, list) else []
    total: int | None = None
    if isinstance(res, dict):
        raw = res.get("total")
        if raw is None and isinstance(res.get("pagination"), dict):
            raw = res["pagination"].get("total")
        if isinstance(raw, (int, str)) and str(raw).isdigit():
            total = int(raw)
    return items, total


def _check_window(window_blocks: int, limit: int) -> None:
    if isinstance(window_blocks, bool) or not isinstance(window_blocks, int) or window_blocks < 1:
        raise ValueError(f"window_blocks must be a positive integer, got {window_blocks!r}")
    if isinstance(limit, bool) or not isinstance(limit, int) or limit < 1:
        raise ValueError(f"limit must be a positive integer, got {limit!r}")


def iter_txs_by_height_windows(
    rest: RestClient,
    query: str | dict[str, str | int],
    *,
    from_height: int,
    to_height: int,
    window_blocks: int = DEFAULT_SEARCH_WINDOW_BLOCKS,
    limit: int = DEFAULT_SEARCH_PAGE_LIMIT,
) -> Iterator[Any]:
    """Yield every ``tx_response`` matching ``query`` from ``from_height`` to
    ``to_height``, oldest first.

    Walks the span in windows of ``window_blocks`` blocks, each read in pages
    of ``limit``. A window the node refuses as matching too many results is
    halved and retried, down to one block.

    :raises SearchTooManyMatchesError: A single block matches more than the
        node's bound.
    """
    _check_window(window_blocks, limit)
    lo = _check_height("from_height", from_height)
    end = _check_height("to_height", to_height)
    if lo > end:
        raise ValueError(f"from_height {lo} is above to_height {end}")
    window = window_blocks
    while lo <= end:
        hi = min(end, lo + window - 1)
        q = height_range_query(query, lo, hi)
        try:
            first = search_txs(rest, q, page=1, limit=limit, order_by="asc")
        except SearchTooManyMatchesError:
            if hi == lo:
                raise
            window = max(1, (hi - lo + 1) // 2)
            continue
        items, total = _page_items(first)
        yield from items
        seen, page = len(items), 1
        while items and len(items) >= limit and (total is None or seen < total):
            page += 1
            items, _ = _page_items(search_txs(rest, q, page=page, limit=limit, order_by="asc"))
            seen += len(items)
            yield from items
        lo = hi + 1
        window = window_blocks


async def aiter_txs_by_height_windows(
    rest: AsyncRestClient,
    query: str | dict[str, str | int],
    *,
    from_height: int,
    to_height: int,
    window_blocks: int = DEFAULT_SEARCH_WINDOW_BLOCKS,
    limit: int = DEFAULT_SEARCH_PAGE_LIMIT,
) -> AsyncIterator[Any]:
    """Async variant of :func:`iter_txs_by_height_windows`."""
    _check_window(window_blocks, limit)
    lo = _check_height("from_height", from_height)
    end = _check_height("to_height", to_height)
    if lo > end:
        raise ValueError(f"from_height {lo} is above to_height {end}")
    window = window_blocks
    while lo <= end:
        hi = min(end, lo + window - 1)
        q = height_range_query(query, lo, hi)
        try:
            first = await search_txs_async(rest, q, page=1, limit=limit, order_by="asc")
        except SearchTooManyMatchesError:
            if hi == lo:
                raise
            window = max(1, (hi - lo + 1) // 2)
            continue
        items, total = _page_items(first)
        for item in items:
            yield item
        seen, page = len(items), 1
        while items and len(items) >= limit and (total is None or seen < total):
            page += 1
            res = await search_txs_async(rest, q, page=page, limit=limit, order_by="asc")
            items, _ = _page_items(res)
            seen += len(items)
            for item in items:
                yield item
        lo = hi + 1
        window = window_blocks
