"""Client-side chain id check: the node's reported chain id against the expected one."""

from __future__ import annotations

import asyncio

import httpx
import pytest
import respx

from qorsdk import (
    NODE_INFO_PATH,
    ChainIdMismatchError,
    QoreHttpError,
    check_chain_id,
    check_chain_id_async,
    create_client,
    fetch_chain_id,
    fetch_chain_id_async,
)
from qorsdk.networks import PUBLIC_ENDPOINTS

REST = "http://node.example:1317"
NODE_INFO_URL = f"{REST}{NODE_INFO_PATH}"


def _node_info(network: str) -> httpx.Response:
    return httpx.Response(
        200,
        json={
            "default_node_info": {"network": network, "moniker": "n1"},
            "application_version": {"name": "qorechain"},
        },
    )


def test_node_info_path():
    assert NODE_INFO_PATH == "/cosmos/base/tendermint/v1beta1/node_info"


def test_error_type_and_message():
    err = ChainIdMismatchError(expected="qorechain-vladi", reported="qorechain-diana")
    assert isinstance(err, ValueError)
    assert err.expected == "qorechain-vladi"
    assert err.reported == "qorechain-diana"
    assert str(err) == (
        'node reports chain id "qorechain-diana", client configured for "qorechain-vladi"'
    )


@respx.mock
def test_fetch_chain_id_reads_default_node_info_network():
    route = respx.get(NODE_INFO_URL).mock(return_value=_node_info("qorechain-diana"))
    assert fetch_chain_id(REST) == "qorechain-diana"
    assert route.called


@respx.mock
def test_fetch_chain_id_tolerates_trailing_slash():
    respx.get(NODE_INFO_URL).mock(return_value=_node_info("qorechain-diana"))
    assert fetch_chain_id(REST + "/") == "qorechain-diana"


def test_fetch_chain_id_uses_given_http_client():
    seen: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url))
        return _node_info("qorechain-vladi")

    with httpx.Client(transport=httpx.MockTransport(handler)) as http:
        assert fetch_chain_id(REST, http_client=http) == "qorechain-vladi"
        assert not http.is_closed
    assert seen == [NODE_INFO_URL]


@respx.mock
def test_fetch_chain_id_http_error_raises():
    respx.get(NODE_INFO_URL).mock(return_value=httpx.Response(503, text="down"))
    with pytest.raises(QoreHttpError):
        fetch_chain_id(REST)


@pytest.mark.parametrize(
    "body",
    [
        {},
        {"default_node_info": {}},
        {"default_node_info": {"network": ""}},
        {"default_node_info": {"network": 7}},
        ["unexpected"],
    ],
)
@respx.mock
def test_fetch_chain_id_malformed_answer_raises(body):
    respx.get(NODE_INFO_URL).mock(return_value=httpx.Response(200, json=body))
    with pytest.raises(ValueError, match="chain id"):
        fetch_chain_id(REST)


@respx.mock
def test_check_chain_id_match_returns_reported():
    respx.get(NODE_INFO_URL).mock(return_value=_node_info("qorechain-vladi"))
    assert check_chain_id(REST, "qorechain-vladi") == "qorechain-vladi"


@respx.mock
def test_check_chain_id_mismatch_raises_typed_error():
    respx.get(NODE_INFO_URL).mock(return_value=_node_info("qorechain-diana"))
    with pytest.raises(ChainIdMismatchError) as info:
        check_chain_id(REST, "qorechain-vladi")
    assert info.value.expected == "qorechain-vladi"
    assert info.value.reported == "qorechain-diana"


def test_check_chain_id_refuses_empty_expected():
    with pytest.raises(ValueError, match="expected"):
        check_chain_id(REST, "")


def test_async_variants():
    def handler(request: httpx.Request) -> httpx.Response:
        return _node_info("qorechain-diana")

    async def run() -> None:
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http:
            assert await fetch_chain_id_async(REST, http_client=http) == "qorechain-diana"
            assert (
                await check_chain_id_async(REST, "qorechain-diana", http_client=http)
                == "qorechain-diana"
            )
            with pytest.raises(ChainIdMismatchError):
                await check_chain_id_async(REST, "qorechain-vladi", http_client=http)

    asyncio.run(run())


@respx.mock
def test_async_variants_without_client():
    respx.get(NODE_INFO_URL).mock(return_value=_node_info("qorechain-diana"))
    assert asyncio.run(fetch_chain_id_async(REST)) == "qorechain-diana"


@respx.mock
def test_client_check_chain_id_uses_resolved_rest_and_chain_id():
    rest = PUBLIC_ENDPOINTS["mainnet"]["rest"]
    respx.get(f"{rest}{NODE_INFO_PATH}").mock(return_value=_node_info("qorechain-vladi"))
    with create_client(network="mainnet") as client:
        assert client.check_chain_id() == "qorechain-vladi"


@respx.mock
def test_client_check_chain_id_mismatch():
    respx.get(NODE_INFO_URL).mock(return_value=_node_info("qorechain-diana"))
    with create_client(network="mainnet", endpoints={"rest": REST}) as client:
        with pytest.raises(ChainIdMismatchError) as info:
            client.check_chain_id()
    assert info.value.expected == "qorechain-vladi"
    assert info.value.reported == "qorechain-diana"


@respx.mock
def test_client_check_chain_id_honours_chain_id_override():
    respx.get(NODE_INFO_URL).mock(return_value=_node_info("my-devnet-1"))
    with create_client(
        network="localnet", endpoints={"rest": REST}, chain_id="my-devnet-1"
    ) as client:
        assert client.check_chain_id() == "my-devnet-1"


def test_create_client_sends_no_request():
    # Building a client stays offline; the check runs only when asked.
    with respx.mock(assert_all_called=False) as router:
        route = router.get(url__regex=r".*node_info.*")
        create_client(network="mainnet").close()
        assert not route.called
