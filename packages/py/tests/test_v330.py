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
    log = (
        "malformed PQC multisig signature extension: "
        "a transaction carries at most one PQC multisig extension"
    )
    assert decode_tx_error(322, "pqc", log).kind != "pqc_single_hybrid_extension"


# --------------------------------------------------------------------------- #
# Cross-VM from the EVM: executeCrossVMCallWithCallback
# --------------------------------------------------------------------------- #

import pytest  # noqa: E402

from qorsdk import (  # noqa: E402
    CROSSVM_BRIDGE_CALL_SELECTOR,
    CROSSVM_BRIDGE_CALLBACK_SELECTOR,
    CROSSVM_BRIDGE_CALLBACK_SIGNATURE,
    CROSSVM_BRIDGE_PRECOMPILE,
    CrossVmTargetVmError,
    bridge_svm_call_data,
    bridge_svm_call_request,
    crossvm_call_data,
    crossvm_call_with_callback_data,
    keccak256,
)


def _w(n: int) -> str:
    return f"{n:064x}"


# executeCrossVMCall(1, "qor1xyz", b'{"ping":{}}'), built word by word.
ARGS_HEX = (
    _w(1)
    + _w(0x60)
    + _w(0xA0)
    + _w(7)
    + b"qor1xyz".hex().ljust(64, "0")
    + _w(11)
    + b'{"ping":{}}'.hex().ljust(64, "0")
)

SVM_ARGS_HEX = (
    "0000000000000000000000000000000000000000000000000000000000000002000000000000000000000000000000000000000000000000000000000000006000000000000000000000000000000000000000000000000000000000000000a000000000000000000000000000000000000000000000000000000000000000203131313131313131313131313131313131313131313131313131313131313131000000000000000000000000000000000000000000000000000000000000003d00000000000000010102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2003000000000000000c0200000040420f0000000000000000"
)


def test_selectors_are_keccak() -> None:
    assert CROSSVM_BRIDGE_CALLBACK_SIGNATURE == "executeCrossVMCallWithCallback(uint8,string,bytes)"
    assert "0x" + keccak256(CROSSVM_BRIDGE_CALLBACK_SIGNATURE)[:4].hex() == "0xe152b7a0"
    assert CROSSVM_BRIDGE_CALLBACK_SELECTOR == "0xe152b7a0"
    assert "0x" + keccak256("executeCrossVMCall(uint8,string,bytes)")[:4].hex() == "0x3c11078c"
    assert CROSSVM_BRIDGE_CALL_SELECTOR == "0x3c11078c"


def test_plain_call_calldata() -> None:
    got = crossvm_call_data(1, "qor1xyz", b'{"ping":{}}')
    assert got == "0x3c11078c" + ARGS_HEX
    assert crossvm_call_data(1, "qor1xyz", "0x" + b'{"ping":{}}'.hex()) == got


def test_callback_calldata() -> None:
    assert crossvm_call_with_callback_data(1, "qor1xyz", b'{"ping":{}}') == "0xe152b7a0" + ARGS_HEX


@pytest.mark.parametrize("vm", [0x80, 0x81, 0x82, 0xFF])
def test_plain_call_refuses_callback_bit(vm: int) -> None:
    with pytest.raises(CrossVmTargetVmError) as e:
        crossvm_call_data(vm, "qor1xyz", b"")
    assert e.value.kind == "crossvm_callback_bit"
    assert e.value.target_vm == vm
    assert "executeCrossVMCallWithCallback" in str(e.value)
    assert isinstance(e.value, ValueError)


@pytest.mark.parametrize("vm", [0, 3, 0x81, 0x82])
def test_callback_takes_only_cosmwasm_or_svm(vm: int) -> None:
    with pytest.raises(CrossVmTargetVmError) as e:
        crossvm_call_with_callback_data(vm, "qor1xyz", b"")
    assert e.value.kind == "crossvm_callback_target_vm"


@pytest.mark.parametrize("vm", [-1, 256])
def test_target_vm_is_a_uint8(vm: int) -> None:
    with pytest.raises(ValueError):
        crossvm_call_data(vm, "qor1xyz", b"")


def test_svm_bridge_call_with_callback() -> None:
    kw = dict(
        program="11111111111111111111111111111111",
        accounts=[{"address": bytes(range(1, 33)), "is_signer": True, "is_writable": True}],
        data=bytes.fromhex("0200000040420f0000000000"),
    )
    assert bridge_svm_call_data(**kw) == "0x3c11078c" + SVM_ARGS_HEX
    assert bridge_svm_call_data(**kw, callback=True) == "0xe152b7a0" + SVM_ARGS_HEX
    req = bridge_svm_call_request(**kw, callback=True)
    assert req == {"to": CROSSVM_BRIDGE_PRECOMPILE, "data": "0xe152b7a0" + SVM_ARGS_HEX, "value": 0}


# --------------------------------------------------------------------------- #
# tx_search height ranges and the 100,000 match bound
# --------------------------------------------------------------------------- #

import asyncio  # noqa: E402
import re  # noqa: E402
from urllib.parse import parse_qs, urlparse  # noqa: E402

import httpx  # noqa: E402
import respx  # noqa: E402

from qorsdk import (  # noqa: E402
    MAX_SEARCH_MATCHES,
    AsyncRestClient,
    QoreHttpError,
    RestClient,
    SearchTooManyMatchesError,
    aiter_txs_by_height_windows,
    height_range_query,
    is_search_too_many_matches,
    iter_txs_by_height_windows,
    search_txs,
    search_txs_by_height_range,
    search_txs_by_height_range_async,
)

REST = "http://rest.test"
TOO_MANY = (
    '{"code":2,"message":"the query matches too many results: more than 100000 '
    'transactions; narrow it (for example with a height range)","details":[]}'
)


def test_height_range_query() -> None:
    assert MAX_SEARCH_MATCHES == 100_000
    assert (
        height_range_query("message.sender='qor1a'", 10, 20)
        == "message.sender='qor1a' AND tx.height>=10 AND tx.height<=20"
    )
    assert height_range_query({"message.sender": "qor1a"}, 5, 5) == (
        "message.sender='qor1a' AND tx.height>=5 AND tx.height<=5"
    )
    assert height_range_query("", 1, 2) == "tx.height>=1 AND tx.height<=2"
    for bad in [(0, 5), (6, 5), (-1, 3)]:
        with pytest.raises(ValueError):
            height_range_query("a='b'", *bad)


@respx.mock
def test_search_txs_maps_too_many_matches() -> None:
    respx.get(f"{REST}/cosmos/tx/v1beta1/txs").mock(return_value=httpx.Response(500, text=TOO_MANY))
    with RestClient(REST) as rest, pytest.raises(SearchTooManyMatchesError) as e:
        search_txs(rest, "message.sender='qor1a'")
    assert e.value.kind == "search_too_many_matches"
    assert "height range" in str(e.value)
    assert isinstance(e.value, QoreHttpError) and e.value.status == 500
    assert is_search_too_many_matches(e.value)
    assert not is_search_too_many_matches(QoreHttpError(500, "u", "boom"))


@respx.mock
def test_search_by_height_range_sends_the_range() -> None:
    route = respx.get(f"{REST}/cosmos/tx/v1beta1/txs").mock(
        return_value=httpx.Response(200, json={"tx_responses": [], "total": "0"})
    )
    with RestClient(REST) as rest:
        search_txs_by_height_range(
            rest, "message.sender='qor1a'", from_height=7, to_height=9, page=2, limit=50
        )
    q = parse_qs(urlparse(str(route.calls.last.request.url)).query)
    assert q["query"] == ["message.sender='qor1a' AND tx.height>=7 AND tx.height<=9"]
    assert q["page"] == ["2"] and q["limit"] == ["50"]


_RANGE = re.compile(r"tx\.height>=(\d+) AND tx\.height<=(\d+)")


def _fake_index(heights: list[int], bound: int):
    """A REST tx-search endpoint over txs at ``heights`` (one per entry) that
    refuses a query matching more than ``bound``."""
    calls: list[tuple[int, int, int]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        q = parse_qs(urlparse(str(request.url)).query)
        lo, hi = map(int, _RANGE.search(q["query"][0]).groups())
        page = int(q.get("page", ["1"])[0])
        limit = int(q.get("limit", ["100"])[0])
        calls.append((lo, hi, page))
        match = [h for h in heights if lo <= h <= hi]
        if len(match) > bound:
            return httpx.Response(500, text=TOO_MANY)
        chunk = match[(page - 1) * limit : page * limit]
        return httpx.Response(
            200,
            json={
                "tx_responses": [{"txhash": f"H{h}", "height": str(h)} for h in chunk],
                "total": str(len(match)),
            },
        )

    return handler, calls


@respx.mock
def test_window_iterator_walks_and_halves() -> None:
    heights = list(range(1, 41)) + [100] * 5
    handler, calls = _fake_index(heights, bound=12)
    respx.get(f"{REST}/cosmos/tx/v1beta1/txs").mock(side_effect=handler)
    with RestClient(REST) as rest:
        got = [
            t["height"]
            for t in iter_txs_by_height_windows(
                rest,
                "message.sender='qor1a'",
                from_height=1,
                to_height=120,
                window_blocks=40,
                limit=5,
            )
        ]
    assert got == [str(h) for h in heights]
    # The first window (1..40, 40 matches) was refused and halved.
    assert calls[0][:2] == (1, 40)
    assert any(hi - lo + 1 < 40 for lo, hi, _ in calls)


@respx.mock
def test_window_iterator_gives_up_at_one_block() -> None:
    handler, _ = _fake_index([5] * 20, bound=3)
    respx.get(f"{REST}/cosmos/tx/v1beta1/txs").mock(side_effect=handler)
    with RestClient(REST) as rest, pytest.raises(SearchTooManyMatchesError):
        list(iter_txs_by_height_windows(rest, "a='b'", from_height=1, to_height=10))


@respx.mock
def test_async_variants() -> None:
    heights = [3, 4, 9]
    handler, _ = _fake_index(heights, bound=100)
    respx.get(f"{REST}/cosmos/tx/v1beta1/txs").mock(side_effect=handler)

    async def run() -> tuple[object, list[str]]:
        async with AsyncRestClient(REST) as rest:
            page = await search_txs_by_height_range_async(rest, "a='b'", from_height=1, to_height=5)
            items = [
                t["txhash"]
                async for t in aiter_txs_by_height_windows(
                    rest, "a='b'", from_height=1, to_height=10, window_blocks=4
                )
            ]
            return page, items

    page, items = asyncio.run(run())
    assert [t["txhash"] for t in page["tx_responses"]] == ["H3", "H4"]
    assert items == ["H3", "H4", "H9"]


# --------------------------------------------------------------------------- #
# Riding through the upgrade pause: never resend, poll by hash
# --------------------------------------------------------------------------- #

import base64  # noqa: E402
import hashlib  # noqa: E402
import json  # noqa: E402
import threading  # noqa: E402
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer  # noqa: E402

from qorsdk import (  # noqa: E402
    TxInclusionTimeoutError,
    broadcast_and_wait,
    broadcast_tx_bytes_and_wait,
    is_transient_network_error,
    tx_hash_of,
    wait_for_tx,
)

TX = b"\x0a\x03abc"
TX_HASH = hashlib.sha256(TX).hexdigest().upper()


class _Node:
    """A local REST node: POST /cosmos/tx/v1beta1/txs and GET .../txs/{hash}.

    ``script`` maps a request kind to a list of answers used in order (the last
    one repeats): an int status, ``"drop"`` (close the connection), or a JSON
    body (200)."""

    def __init__(self, post: list, get: list) -> None:
        self.script = {"POST": post, "GET": get}
        self.count = {"POST": 0, "GET": 0}
        self.posted: list[bytes] = []
        node = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):  # noqa: ANN002
                pass

            def _answer(self, kind: str) -> None:
                answers = node.script[kind]
                a = answers[min(node.count[kind], len(answers) - 1)]
                node.count[kind] += 1
                if a == "drop":
                    self.close_connection = True
                    self.connection.close()
                    return
                if isinstance(a, int):
                    self.send_response(a)
                    self.end_headers()
                    self.wfile.write(b"node unavailable")
                    return
                body = json.dumps(a).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self) -> None:
                n = int(self.headers.get("Content-Length", "0"))
                node.posted.append(base64.b64decode(json.loads(self.rfile.read(n))["tx_bytes"]))
                self._answer("POST")

            def do_GET(self) -> None:
                assert self.path.endswith("/cosmos/tx/v1beta1/txs/" + TX_HASH), self.path
                self._answer("GET")

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


INCLUDED = {"tx_response": {"txhash": TX_HASH, "height": "4881501", "code": 0}}
ACCEPTED = {"tx_response": {"txhash": TX_HASH, "code": 0}}


def test_tx_hash_of() -> None:
    assert tx_hash_of(TX) == TX_HASH and len(TX_HASH) == 64


def test_transient_errors() -> None:
    req = httpx.Request("GET", "http://x")
    assert is_transient_network_error(httpx.ConnectError("refused", request=req))
    assert is_transient_network_error(httpx.ReadTimeout("slow", request=req))
    assert is_transient_network_error(QoreHttpError(502, "u", "bad gateway"))
    assert is_transient_network_error(QoreHttpError(429, "u", ""))
    assert is_transient_network_error(
        httpx.HTTPStatusError("503", request=req, response=httpx.Response(503, request=req))
    )
    assert is_transient_network_error(ConnectionResetError())
    assert not is_transient_network_error(QoreHttpError(400, "u", "bad"))
    assert not is_transient_network_error(ValueError("x"))


def test_wait_rides_through_a_pause() -> None:
    node = _Node(post=[ACCEPTED], get=[503, "drop", 502, 404, INCLUDED])
    try:
        with RestClient(node.url) as rest:
            got = wait_for_tx(rest, TX_HASH, timeout=10, poll_interval=0.01)
        assert got.height == 4881501
        assert node.count["GET"] == 5
    finally:
        node.close()


def test_broadcast_sends_once_and_polls_after_a_failed_post() -> None:
    # The POST fails (the node may still have the tx): never resend, poll the hash.
    node = _Node(post=[503], get=[404, 500, INCLUDED])
    try:
        got = broadcast_tx_bytes_and_wait(node.url, TX, timeout=10, poll_interval=0.01)
        assert got.tx_hash == TX_HASH
        assert node.count["POST"] == 1 and node.posted == [TX]
    finally:
        node.close()


def test_broadcast_dropped_connection_then_included() -> None:
    node = _Node(post=["drop"], get=["drop", INCLUDED])
    try:
        got = broadcast_tx_bytes_and_wait(node.url, TX, timeout=10, poll_interval=0.01)
        assert got.height == 4881501 and node.count["POST"] == 1
    finally:
        node.close()


def test_broadcast_already_in_mempool_polls() -> None:
    in_cache = {"tx_response": {"txhash": TX_HASH, "code": 19, "raw_log": "tx already in mempool"}}
    node = _Node(post=[in_cache], get=[404, INCLUDED])
    try:
        assert broadcast_tx_bytes_and_wait(node.url, TX, timeout=10, poll_interval=0.01).code == 0
        assert node.count["POST"] == 1
    finally:
        node.close()


def test_broadcast_check_tx_refusal_raises() -> None:
    refused = {"tx_response": {"txhash": TX_HASH, "code": 5, "raw_log": "insufficient funds"}}
    node = _Node(post=[refused], get=[INCLUDED])
    try:
        with pytest.raises(QoreTxError) as e:
            broadcast_tx_bytes_and_wait(node.url, TX, timeout=10, poll_interval=0.01)
        assert e.value.kind == "insufficient_funds" and node.count["GET"] == 0
    finally:
        node.close()


def test_timeout_carries_the_hash() -> None:
    node = _Node(post=[503], get=[503])
    try:
        with pytest.raises(TxInclusionTimeoutError) as e:
            broadcast_tx_bytes_and_wait(node.url, TX, timeout=0.2, poll_interval=0.02)
        err = e.value
        assert err.kind == "tx_inclusion_timeout"
        assert err.tx_hash == TX_HASH
        assert TX_HASH in str(err) and "do not send it again" in str(err)
        assert isinstance(err, TimeoutError)
        assert node.count["POST"] == 1
    finally:
        node.close()


def test_broadcast_and_wait_with_known_hash() -> None:
    def broadcaster() -> str:
        raise httpx.ConnectError("refused", request=httpx.Request("POST", "http://x"))

    seen = []

    def fetcher(h: str):
        seen.append(h)
        return INCLUDED

    got = broadcast_and_wait(broadcaster, fetcher, timeout=5, poll_interval=0.01, tx_hash=TX_HASH)
    assert got.tx_hash == TX_HASH and seen == [TX_HASH]
    with pytest.raises(httpx.ConnectError):
        broadcast_and_wait(broadcaster, fetcher, timeout=5, poll_interval=0.01)


# --------------------------------------------------------------------------- #
# EVM gas cap: "gas required exceeds allowance"
# --------------------------------------------------------------------------- #

from qorsdk import (  # noqa: E402
    AsyncQorClient,
    EvmGasCapExceededError,
    JsonRpcError,
    QorClient,
    classify_evm_gas_cap_error,
    estimate_evm_gas,
    estimate_evm_gas_async,
)

RPC = "http://evm.test"
NODE_TEXT = "gas required exceeds allowance (16777216)"


def _rpc_error(request: httpx.Request) -> httpx.Response:
    body = json.loads(request.read())
    assert body["method"] == "eth_estimateGas"
    return httpx.Response(
        200,
        json={
            "jsonrpc": "2.0",
            "id": body["id"],
            "error": {"code": -32000, "message": NODE_TEXT},
        },
    )


def test_classify() -> None:
    err = classify_evm_gas_cap_error(JsonRpcError(-32000, NODE_TEXT))
    assert isinstance(err, EvmGasCapExceededError)
    assert err.kind == "evm_gas_cap_exceeded"
    assert "16,777,216" in str(err) and "balance" in str(err)
    assert err.node_message == NODE_TEXT
    assert classify_evm_gas_cap_error(QoreHttpError(500, "u", NODE_TEXT)) is not None
    assert classify_evm_gas_cap_error(JsonRpcError(3, "execution reverted")) is None


@respx.mock
def test_estimate_maps_the_cap() -> None:
    respx.post(RPC).mock(side_effect=_rpc_error)
    with QorClient(RPC) as c:
        with pytest.raises(EvmGasCapExceededError) as e:
            estimate_evm_gas(c, {"from": "0x" + "11" * 20, "data": "0x"})
        assert isinstance(e.value.__cause__, JsonRpcError)
        with pytest.raises(EvmGasCapExceededError):
            c.simulate_with_risk_score({"from": "0x" + "11" * 20})


@respx.mock
def test_estimate_ok_and_async() -> None:
    respx.post(RPC).mock(
        return_value=httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": "0x5208"})
    )
    with QorClient(RPC) as c:
        assert estimate_evm_gas(c, {"from": "0x" + "11" * 20}) == 21000

    async def run() -> None:
        respx.post(RPC).mock(side_effect=_rpc_error)
        async with AsyncQorClient(RPC) as c:
            with pytest.raises(EvmGasCapExceededError):
                await estimate_evm_gas_async(c, {"from": "0x" + "11" * 20})
            with pytest.raises(EvmGasCapExceededError):
                await c.simulate_with_risk_score({"from": "0x" + "11" * 20})

    asyncio.run(run())


# --------------------------------------------------------------------------- #
# Possession already proven (pqc 231, "the key of ... is already proven")
# --------------------------------------------------------------------------- #

PROVEN_LOG = (
    "failed to execute message; message index: 0: PQC proof of possession does not "
    "verify: the key of qor1abc is already proven"
)
PROVEN_HINT = "this key's possession is already proven; nothing to send"


def test_decode_already_proven() -> None:
    d = decode_tx_error(231, "pqc", PROVEN_LOG)
    assert d.kind == "pqc_possession_already_proven"
    assert d.message.startswith(PROVEN_HINT) and PROVEN_LOG in d.message
    t = decode_tx_error(0, None, PROVEN_LOG)
    assert (t.kind, t.codespace, t.code) == ("pqc_possession_already_proven", "pqc", 231)
    # The generic 231 hint still applies to a proof that does not verify.
    assert decode_tx_error(231, "pqc", "PQC proof of possession does not verify").kind == (
        "pqc_proof_of_possession_invalid"
    )
    # A bridge deposit "already proven" is not this.
    bridge = "deposit 0xab is already proven"
    assert decode_tx_error(9, "bridge", bridge).kind != "pqc_possession_already_proven"
