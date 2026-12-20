"""Transaction tracking, broadcast-and-wait, and a transient-error retry helper.

After a ``sync``/``async`` broadcast you hold only a tx hash; the tx is in the
mempool but not yet in a block. :func:`wait_for_tx` polls the REST tx endpoint
until the tx is included (or a timeout elapses), decoding the result and raising
a typed :class:`~qorechain.errors.QoreTxError` if it landed with a non-zero code.

:func:`broadcast_and_wait` chains a ``sync`` broadcast with :func:`wait_for_tx`.
:func:`with_retry` retries a callable with exponential backoff - useful for
wrapping flaky read RPC calls.

Riding through a pause of the network (a chain upgrade stops blocks for a short
while and the REST endpoints stall or answer 5xx):

* :func:`wait_for_tx` reads a connection error, a timeout or a 5xx / 408 / 429
  answer as "unknown" and keeps polling until its deadline;
* :func:`broadcast_tx_bytes_and_wait` sends the signed bytes ONCE and then
  polls by the hash it computes locally (:func:`tx_hash_of`), so a broadcast
  whose answer was lost is never sent again;
* at the deadline :class:`TxInclusionTimeoutError` carries the hash, so the
  caller can look the transaction up later instead of sending it again.
"""

from __future__ import annotations

import base64
import hashlib
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import httpx

from .errors import parse_tx_code, tx_error_from, unreadable_code_error
from .rest import QoreHttpError, RestClient
from .search import get_tx

#: :attr:`TxInclusionTimeoutError.kind`.
TX_INCLUSION_TIMEOUT_KIND = "tx_inclusion_timeout"


class TxInclusionTimeoutError(TimeoutError):
    """The transaction was not seen in a block before the deadline.

    It may still be included: look it up later by :attr:`tx_hash`
    (:func:`~qorsdk.search.get_tx`) and do not send it again.
    """

    #: A short stable identifier, like :attr:`qorsdk.errors.QoreTxError.kind`.
    kind = TX_INCLUSION_TIMEOUT_KIND

    def __init__(self, tx_hash: str, timeout: float) -> None:
        super().__init__(
            f"transaction {tx_hash} was not seen in a block within {timeout}s; it may "
            "still be included: look it up by hash later and do not send it again"
        )
        #: The transaction hash to look up.
        self.tx_hash = tx_hash
        #: The seconds waited.
        self.timeout = timeout


def tx_hash_of(tx_bytes: bytes) -> str:
    """The hash a node gives the signed ``TxRaw`` bytes: upper-case hex SHA-256."""
    return hashlib.sha256(bytes(tx_bytes)).hexdigest().upper()


_TRANSIENT_STATUS = frozenset({408, 425, 429})


def is_transient_network_error(err: BaseException) -> bool:
    """True when ``err`` says nothing about a transaction's fate: a connection
    error, a timeout, or a 5xx / 408 / 425 / 429 answer. A node pausing for an
    upgrade answers like this."""
    if isinstance(err, httpx.TransportError):
        return True
    if isinstance(err, httpx.HTTPStatusError):
        status = err.response.status_code
        return status >= 500 or status in _TRANSIENT_STATUS
    if isinstance(err, QoreHttpError):
        return err.status >= 500 or err.status in _TRANSIENT_STATUS
    return isinstance(err, (ConnectionError, TimeoutError))

#: A function that fetches a tx by hash; defaults to :func:`~qorechain.search.get_tx`.
GetTxFn = Callable[[str], Any]


@dataclass(frozen=True)
class IncludedTx:
    """The decoded result of an included transaction."""

    #: The transaction hash.
    tx_hash: str
    #: Block height the tx was included in.
    height: int
    #: ABCI result code (``0`` = success).
    code: int
    #: Gas used, when reported.
    gas_used: int | None
    #: Gas wanted, when reported.
    gas_wanted: int | None
    #: Raw ABCI log.
    raw_log: str | None
    #: The full REST response, for callers that need more.
    raw: Any


def _is_not_found(err: Exception) -> bool:
    """A REST "tx not found yet" error is expected while polling."""
    if isinstance(err, QoreHttpError):
        if err.status == 404:
            return True
        body = (err.body or "").lower()
        if "not found" in body or "tx not found" in body or "code = 5" in body:
            return True
    return False


def _to_included_tx(tx_hash: str, res: Any) -> IncludedTx | None:
    """Map a REST tx response into an :class:`IncludedTx`, or ``None`` if pending.

    An answer without a ``tx_response`` object, or whose ``tx_response`` has no
    ``txhash``, is not an inclusion and reads as pending. A ``code`` that is not
    an integer raises :class:`~qorsdk.errors.QoreTxError`; an absent code is
    ``0`` (proto3 JSON leaves a zero field out).
    """
    r = res.get("tx_response") if isinstance(res, dict) else None
    if not isinstance(r, dict) or not r.get("txhash"):
        return None
    raw_code = r.get("code")
    code = parse_tx_code(raw_code)
    if code is None:
        raise unreadable_code_error(
            raw_code,
            codespace=r.get("codespace") or None,
            raw_log=r.get("raw_log") or None,
            tx_hash=str(r["txhash"]),
        )
    return IncludedTx(
        tx_hash=str(r["txhash"]),
        height=int(r["height"]) if r.get("height") else 0,
        code=code,
        gas_used=int(r["gas_used"]) if r.get("gas_used") else None,
        gas_wanted=int(r["gas_wanted"]) if r.get("gas_wanted") else None,
        raw_log=r.get("raw_log"),
        raw=res,
    )


def wait_for_tx(
    fetcher: RestClient | GetTxFn,
    tx_hash: str,
    *,
    timeout: float = 60.0,
    poll_interval: float = 2.0,
) -> IncludedTx:
    """Poll for a transaction until it is included in a block or times out.

    :param fetcher: A :class:`~qorechain.rest.RestClient` (uses
        :func:`~qorechain.search.get_tx`) or a custom ``GetTxFn``.
    :param tx_hash: The transaction hash to wait for.
    :param timeout: Total seconds to wait before giving up.
    :param poll_interval: Seconds between polls.
    :returns: The decoded :class:`IncludedTx` once found.
    A connection error, a timeout or a 5xx / 408 / 429 answer while polling is
    read as "unknown" and polling goes on until the deadline.

    :raises QoreTxError: If the tx is included with a non-zero code, or with a
        code that is not an integer.
    :raises TxInclusionTimeoutError: (a ``TimeoutError``) If the tx is not seen
        within ``timeout``; it carries the hash to look up later.
    """
    if isinstance(fetcher, RestClient):
        rest = fetcher
        get: GetTxFn = lambda h: get_tx(rest, h)  # noqa: E731
    else:
        get = fetcher

    deadline = time.monotonic() + timeout
    while True:
        res: Any = None
        try:
            res = get(tx_hash)
        except Exception as err:  # noqa: BLE001 - re-raised unless benign
            # Not found yet, or no answer at all (a pause): keep polling.
            if not (_is_not_found(err) or is_transient_network_error(err)):
                raise

        included = _to_included_tx(tx_hash, res) if res is not None else None
        if included is not None:
            if included.code != 0:
                codespace = None
                if isinstance(res, dict):
                    codespace = (res.get("tx_response") or {}).get("codespace")
                raise tx_error_from(
                    included.code,
                    codespace=codespace,
                    raw_log=included.raw_log,
                    tx_hash=included.tx_hash,
                )
            return included

        if time.monotonic() + poll_interval > deadline:
            raise TxInclusionTimeoutError(tx_hash, timeout)
        time.sleep(poll_interval)


#: A broadcaster returning a tx hash.
SyncBroadcaster = Callable[[], str]


def broadcast_and_wait(
    broadcaster: SyncBroadcaster,
    fetcher: RestClient | GetTxFn,
    *,
    timeout: float = 60.0,
    poll_interval: float = 2.0,
    tx_hash: str | None = None,
) -> IncludedTx:
    """Broadcast (sync) and then wait for inclusion.

    :param broadcaster: A callable that submits the tx and returns its hash.
        It is called once and never again.
    :param fetcher: A :class:`~qorechain.rest.RestClient` or ``GetTxFn`` to poll.
    :param tx_hash: The transaction's hash when known in advance
        (:func:`tx_hash_of` of the signed bytes). Then a broadcaster that fails
        with a connection error, a timeout or a 5xx answer is not an answer
        about the transaction: the hash is polled instead of sending again.
    """
    try:
        sent_hash = broadcaster()
    except Exception as err:  # noqa: BLE001 - re-raised unless the outcome is unknown
        if tx_hash is None or not is_transient_network_error(err):
            raise
        sent_hash = tx_hash
    return wait_for_tx(fetcher, sent_hash, timeout=timeout, poll_interval=poll_interval)


def broadcast_tx_bytes_and_wait(
    rest_url: str,
    tx_bytes: bytes,
    *,
    timeout: float = 60.0,
    poll_interval: float = 2.0,
    client: httpx.Client | None = None,
    request_timeout: float = 30.0,
) -> IncludedTx:
    """Send signed ``TxRaw`` bytes once (``BROADCAST_MODE_SYNC``) and wait until
    they are in a block, riding through a pause of the network.

    The hash is computed locally (:func:`tx_hash_of`). When the POST fails with
    a connection error, a timeout or a 5xx answer the node may still have the
    transaction, so it is NOT sent again: the hash is polled until ``timeout``.
    A CheckTx answer "already in the mempool" (``sdk`` 19) is polled too; any
    other non-zero CheckTx code raises.

    :raises QoreTxError: CheckTx refused the transaction, or the block did.
    :raises TxInclusionTimeoutError: Not seen in a block within ``timeout``.
    """
    tx_hash = tx_hash_of(tx_bytes)
    url = f"{rest_url.rstrip('/')}/cosmos/tx/v1beta1/txs"
    payload = {
        "tx_bytes": base64.b64encode(bytes(tx_bytes)).decode("ascii"),
        "mode": "BROADCAST_MODE_SYNC",
    }
    owns = client is None
    http = client or httpx.Client(timeout=request_timeout)
    try:
        answer: Any = None
        try:
            resp = http.post(url, json=payload)
            resp.raise_for_status()
            answer = resp.json()
        except (httpx.HTTPError, ValueError) as err:
            if not (is_transient_network_error(err) or isinstance(err, ValueError)):
                raise
        _raise_if_refused(answer, tx_hash)
        with RestClient(rest_url) as rest:
            return wait_for_tx(rest, tx_hash, timeout=timeout, poll_interval=poll_interval)
    finally:
        if owns:
            http.close()


def _raise_if_refused(answer: Any, tx_hash: str) -> None:
    """Raise when a sync broadcast answer is a definite CheckTx refusal."""
    tx = answer.get("tx_response", answer) if isinstance(answer, dict) else None
    if not isinstance(tx, dict):
        return
    raw_code = tx.get("code")
    code = parse_tx_code(raw_code)
    log = tx.get("raw_log") or tx.get("log") or None
    if code is None:
        raise unreadable_code_error(
            raw_code, codespace=tx.get("codespace") or None, raw_log=log, tx_hash=tx_hash
        )
    space = tx.get("codespace") or "sdk"
    if code == 0 or (code == 19 and space == "sdk"):
        return
    raise tx_error_from(code, codespace=tx.get("codespace") or None, raw_log=log, tx_hash=tx_hash)


def with_retry(
    fn: Callable[[int], Any],
    *,
    retries: int = 3,
    backoff: float = 0.25,
    max_backoff: float = 5.0,
    should_retry: Callable[[Exception, int], bool] | None = None,
) -> Any:
    """Run ``fn``, retrying on failure with exponential backoff.

    :param fn: The operation to run (receives the 0-based attempt number).
    :param retries: Number of retries after the first attempt.
    :param backoff: Initial backoff in seconds (doubled each retry).
    :param max_backoff: Maximum backoff in seconds.
    :param should_retry: Predicate deciding whether an error is retryable;
        defaults to retrying every error.
    :returns: The first successful result.
    :raises Exception: The last error if all attempts fail or ``should_retry``
        returns ``False``.
    """
    predicate = should_retry or (lambda _err, _attempt: True)
    last_error: Exception | None = None
    for attempt in range(retries + 1):
        try:
            return fn(attempt)
        except Exception as err:  # noqa: BLE001 - generic retry wrapper
            last_error = err
            if attempt == retries or not predicate(err, attempt):
                raise
            delay = min(backoff * (2**attempt), max_backoff)
            if delay > 0:
                time.sleep(delay)
    assert last_error is not None
    raise last_error
