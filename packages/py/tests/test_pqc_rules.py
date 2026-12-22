"""The two official ML-DSA-87 derivation rules and the resolver.

Known answers come from the shared vector file every SDK language reads
(``test-vectors/pqc-derivation-rules.json`` at the repository root), plus the
literals published in the derivation spec.
"""

from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
from typing import Any

import httpx
import pytest
import respx
from dilithium_py.ml_dsa import ML_DSA_87

from qorsdk import (
    PQC_MAX_GENERATION,
    PQC_PATH_RULE_BRANCH,
    PQC_RULE_LEGACY,
    PQC_RULE_PATH,
    PQC_RULE_PHRASE,
    PQC_RULE_RAW_SPELLING,
    PqcAccountIndexMismatchError,
    PqcGenerationExhaustedError,
    PqcKeyNotFoundError,
    PqcKeyRuleMatch,
    derive_pqc_canonical,
    derive_pqc_key_by_rule,
    derive_pqc_legacy,
    derive_pqc_next_rotation,
    derive_pqc_path_rule,
    derive_pqc_path_rule_from_node_key,
    derive_pqc_phrase_rule,
    derive_pqc_raw_spelling,
    fetch_registered_pqc_public_key,
    next_pqc_key_rotation,
    pqc_key_search_order,
    pqc_path_rule_hd_path,
    pqc_path_rule_node_key,
    resolve_pqc_key,
    resolve_pqc_key_async,
    resolve_pqc_key_offline,
)

# The one vector file every SDK language reads (not copied).
VECTORS_PATH = (
    Path(__file__).resolve().parent
    / ".."
    / ".."
    / ".."
    / "test-vectors"
    / "pqc-derivation-rules.json"
)
VECTORS: dict[str, Any] = json.loads(VECTORS_PATH.read_text(encoding="utf-8"))
CASES: list[dict[str, Any]] = VECTORS["cases"]


def _case(name: str) -> dict[str, Any]:
    return next(c for c in CASES if c["name"] == name)


SPEC = _case("spec-24-word")
REST = "https://rest.example"
ROUTE = f"{REST}/qorechain/pqc/v1/account/{SPEC['address']}"


def _sha(pk: bytes) -> str:
    return hashlib.sha256(pk).hexdigest()


def _serve(registered: bytes | None, url: str = ROUTE) -> respx.Route:
    body: dict[str, Any] = (
        {"found": False}
        if registered is None
        else {
            "found": True,
            "account": {
                "public_key": base64.b64encode(registered).decode(),
                "algorithm_id": 1,
            },
        }
    )
    return respx.get(url).mock(return_value=httpx.Response(200, json=body))


# --------------------------------------------------------------------------- #
# spec vectors
# --------------------------------------------------------------------------- #


def test_rule2_generation_0_and_1_match_the_published_values() -> None:
    n0 = derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=0)
    assert n0.public_key[:16].hex() == "cca02668df442156df6aefdc861adec2"
    assert _sha(n0.public_key) == (
        "6e3abda4323844c217a63c7a3893aa8e9ab3227b7c4bd32ef208cdd08599c722"
    )
    n1 = derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=1)
    assert n1.public_key[:16].hex() == "7966f79915e00c211cab80039c4b622c"
    assert _sha(n1.public_key) == (
        "0d68838756ea98e46a8f770d36b7a052836846325de131c2b12a5cee2896e102"
    )
    seeds = [k["seed"][:32] for k in SPEC["keys"] if k["rule"] == "path"]
    assert seeds[:2] == ["f2d8ef6d4440d2378614b4b75a392d5c", "f406c8302b769a026436cbd6797f0c83"]


def test_rule1_generation_0_is_the_existing_canonical_vector() -> None:
    c = _case("sdk-12-word")
    kp = derive_pqc_phrase_rule(c["address"], c["phrase"], 0)
    assert _sha(kp.public_key) == (
        "3d7bd2b98be09288b43a2fa18049789782d35c408f93099724417249707d1585"
    )
    assert kp.public_key == derive_pqc_canonical(c["address"], c["phrase"]).public_key


def test_path_rule_node_path() -> None:
    assert PQC_PATH_RULE_BRANCH == 20561
    assert pqc_path_rule_hd_path() == "m/44'/118'/0'/20561'/0'"
    assert pqc_path_rule_hd_path(7) == "m/44'/118'/0'/20561'/7'"
    with pytest.raises(ValueError):
        pqc_path_rule_hd_path(-1)
    with pytest.raises(ValueError):
        pqc_path_rule_hd_path(2**31)


# --------------------------------------------------------------------------- #
# shared vector file
# --------------------------------------------------------------------------- #

_VECTOR_PARAMS = [
    pytest.param(c, k, id=f"{c['name']}-{k['rule']}-{k['generation']}")
    for c in CASES
    for k in c["keys"]
]


@pytest.mark.parametrize(("case", "key"), _VECTOR_PARAMS)
def test_shared_vector(case: dict[str, Any], key: dict[str, Any]) -> None:
    public_key, _ = ML_DSA_87.key_derive(bytes.fromhex(key["seed"]))
    assert bytes(public_key)[:16].hex() == key["publicKeyPrefix"]
    assert _sha(bytes(public_key)) == key["publicKeySha256"]
    match = PqcKeyRuleMatch(key["rule"], key["generation"])
    for address in case["addressInputs"]:
        kp = derive_pqc_key_by_rule(
            address, case["phrase"], match, account_index=case["accountIndex"]
        )
        assert kp.public_key[:16].hex() == key["publicKeyPrefix"]
        assert _sha(kp.public_key) == key["publicKeySha256"]


def test_vector_file_header() -> None:
    assert VECTORS["maxGeneration"] == PQC_MAX_GENERATION
    assert VECTORS["pathRuleHdPath"] == "m/44'/118'/0'/20561'/{accountIndex}'"


def test_path_rule_from_node_key_equals_path_rule_from_phrase() -> None:
    node = pqc_path_rule_node_key(SPEC["phrase"], 0)
    assert len(node) == 32
    assert (
        derive_pqc_path_rule_from_node_key(SPEC["address"], node, 1).public_key
        == derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=1).public_key
    )


def test_canonical_phrase_for_rules_and_phrase_as_given_for_legacy() -> None:
    typed = "  " + SPEC["phrase"].upper().replace(" ", "   ") + " "
    assert (
        derive_pqc_phrase_rule(SPEC["address"], typed, 3).public_key
        == derive_pqc_phrase_rule(SPEC["address"], SPEC["phrase"], 3).public_key
    )
    assert (
        derive_pqc_path_rule(SPEC["address"], typed, generation=2).public_key
        == derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=2).public_key
    )
    legacy = derive_pqc_key_by_rule(SPEC["address"], typed, PqcKeyRuleMatch("legacy", 0))
    assert legacy.public_key == derive_pqc_legacy(typed).public_key
    assert legacy.public_key != derive_pqc_legacy(SPEC["phrase"]).public_key


def test_refuses_bad_generation_phrase_and_node_key() -> None:
    a, p = SPEC["address"], SPEC["phrase"]
    with pytest.raises(ValueError, match="generation"):
        derive_pqc_phrase_rule(a, p, 33)
    with pytest.raises(ValueError, match="generation"):
        derive_pqc_phrase_rule(a, p, -1)
    with pytest.raises(ValueError, match="generation"):
        derive_pqc_path_rule(a, p, generation=1.5)  # type: ignore[arg-type]
    with pytest.raises(ValueError, match="generation"):
        derive_pqc_path_rule(a, p, generation=True)
    with pytest.raises(ValueError):
        derive_pqc_key_by_rule(a, p, PqcKeyRuleMatch("legacy", 1))
    with pytest.raises(ValueError, match="unknown PQC key rule"):
        derive_pqc_key_by_rule(a, p, PqcKeyRuleMatch("other", 0))  # type: ignore[arg-type]
    with pytest.raises(ValueError, match="invalid mnemonic"):
        derive_pqc_path_rule(a, "abandon abandon abandon")
    with pytest.raises(ValueError, match="invalid mnemonic"):
        derive_pqc_key_by_rule(a, "abandon abandon abandon", PqcKeyRuleMatch("legacy", 0))
    with pytest.raises(ValueError, match="32 bytes"):
        derive_pqc_path_rule_from_node_key(a, bytes(31))
    with pytest.raises(ValueError):
        derive_pqc_phrase_rule("qor1notanaddress", p, 1)


# --------------------------------------------------------------------------- #
# search order
# --------------------------------------------------------------------------- #


def test_search_order() -> None:
    order = pqc_key_search_order()
    assert len(order) == 3 * (PQC_MAX_GENERATION + 1) + 1 == 100
    assert order[0] == PqcKeyRuleMatch(PQC_RULE_PHRASE, 0)
    assert order[32] == PqcKeyRuleMatch(PQC_RULE_PHRASE, 32)
    assert order[33] == PqcKeyRuleMatch(PQC_RULE_PATH, 0)
    assert order[65] == PqcKeyRuleMatch(PQC_RULE_PATH, 32)
    assert order[66] == PqcKeyRuleMatch(PQC_RULE_LEGACY, 0)
    assert order[67] == PqcKeyRuleMatch(PQC_RULE_RAW_SPELLING, 0)
    assert order[68] == PqcKeyRuleMatch(PQC_RULE_RAW_SPELLING, 1)
    assert order[99] == PqcKeyRuleMatch(PQC_RULE_RAW_SPELLING, 32)


# --------------------------------------------------------------------------- #
# next rotation
# --------------------------------------------------------------------------- #


def test_next_rotation_continues_within_the_rule() -> None:
    assert next_pqc_key_rotation(PqcKeyRuleMatch("phrase", 0)) == PqcKeyRuleMatch("phrase", 1)
    assert next_pqc_key_rotation(PqcKeyRuleMatch("path", 31)) == PqcKeyRuleMatch("path", 32)
    assert next_pqc_key_rotation(PqcKeyRuleMatch("legacy", 0)) == PqcKeyRuleMatch("phrase", 0)
    assert next_pqc_key_rotation(PqcKeyRuleMatch("raw-spelling", 0)) == PqcKeyRuleMatch("phrase", 0)
    # A raw-spelling key rotates to the canonical rule 1 key of the same generation.
    assert next_pqc_key_rotation(PqcKeyRuleMatch("raw-spelling", 5)) == PqcKeyRuleMatch("phrase", 5)
    assert next_pqc_key_rotation(PqcKeyRuleMatch("raw-spelling", 32)) == PqcKeyRuleMatch(
        "phrase", 32
    )
    with pytest.raises(ValueError, match="generation"):
        next_pqc_key_rotation(PqcKeyRuleMatch("raw-spelling", 33))
    raw = _case("raw-spelling-24-word")
    nxt = derive_pqc_next_rotation(
        raw["address"], raw["phrase"], PqcKeyRuleMatch("raw-spelling", 1)
    )
    assert (nxt.rule, nxt.generation) == ("phrase", 1)
    assert (
        nxt.keypair.public_key
        == derive_pqc_phrase_rule(raw["address"], SPEC["phrase"], 1).public_key
    )
    nxt = derive_pqc_next_rotation(SPEC["address"], SPEC["phrase"], PqcKeyRuleMatch("path", 1))
    assert (nxt.rule, nxt.generation) == ("path", 2)
    assert (
        nxt.keypair.public_key
        == derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=2).public_key
    )
    nxt = derive_pqc_next_rotation(
        SPEC["address"], SPEC["phrase"], PqcKeyRuleMatch("raw-spelling", 0)
    )
    assert (nxt.rule, nxt.generation) == ("phrase", 0)
    assert (
        nxt.keypair.public_key == derive_pqc_canonical(SPEC["address"], SPEC["phrase"]).public_key
    )


@pytest.mark.parametrize("rule", ["phrase", "path"])
def test_next_rotation_exhausted_past_generation_32(rule: str) -> None:
    with pytest.raises(PqcGenerationExhaustedError) as exc:
        derive_pqc_next_rotation(
            SPEC["address"],
            SPEC["phrase"],
            PqcKeyRuleMatch(rule, 32),  # type: ignore[arg-type]
        )
    err = exc.value
    assert err.kind == "pqc_generation_exhausted"
    assert err.rule == rule
    assert err.generation == 32
    assert "move the funds to a new account" in str(err).lower()
    assert "abandon" not in str(err)


def test_next_rotation_refuses_bad_input() -> None:
    with pytest.raises(ValueError, match="generation"):
        next_pqc_key_rotation(PqcKeyRuleMatch("phrase", 33))
    with pytest.raises(ValueError, match="unknown PQC key rule"):
        next_pqc_key_rotation(PqcKeyRuleMatch("other", 0))  # type: ignore[arg-type]


# --------------------------------------------------------------------------- #
# resolver (mocked REST)
# --------------------------------------------------------------------------- #

_TARGETS = [
    PqcKeyRuleMatch("phrase", 0),
    PqcKeyRuleMatch("phrase", 1),
    PqcKeyRuleMatch("phrase", 32),
    PqcKeyRuleMatch("path", 0),
    PqcKeyRuleMatch("path", 1),
    PqcKeyRuleMatch("path", 32),
    PqcKeyRuleMatch("legacy", 0),
]


@pytest.mark.parametrize("target", _TARGETS, ids=lambda t: f"{t.rule}-{t.generation}")
@respx.mock
def test_resolve_finds(target: PqcKeyRuleMatch) -> None:
    registered = derive_pqc_key_by_rule(SPEC["address"], SPEC["phrase"], target).public_key
    route = _serve(registered)
    got = resolve_pqc_key(SPEC["address"], SPEC["phrase"], f"{REST}/")
    assert (got.rule, got.generation) == (target.rule, target.generation)
    assert got.keypair.public_key == registered
    assert route.call_count == 1
    assert str(route.calls[0].request.url) == ROUTE


@respx.mock
async def test_resolve_async_finds_path_rule() -> None:
    registered = derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=3).public_key
    route = _serve(registered)
    got = await resolve_pqc_key_async(SPEC["address"], SPEC["phrase"], REST)
    assert (got.rule, got.generation) == ("path", 3)
    assert route.call_count == 1


@respx.mock
def test_resolve_reads_0x_address_as_qor1() -> None:
    registered = derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=2).public_key
    route = _serve(registered)
    hex_input = SPEC["addressInputs"][2]
    assert hex_input.startswith("0x")
    got = resolve_pqc_key(hex_input, SPEC["phrase"], REST)
    assert (got.rule, got.generation) == ("path", 2)
    assert str(route.calls[0].request.url) == ROUTE


@respx.mock
def test_resolve_uses_account_index_for_path_rule() -> None:
    c = _case("spec-24-word-index-1")
    k = next(x for x in c["keys"] if x["rule"] == "path" and x["generation"] == 5)
    registered = derive_pqc_path_rule(
        c["address"], c["phrase"], account_index=1, generation=5
    ).public_key
    assert _sha(registered) == k["publicKeySha256"]
    _serve(registered, f"{REST}/qorechain/pqc/v1/account/{c['address']}")
    got = resolve_pqc_key(c["address"], c["phrase"], REST, account_index=1)
    assert (got.rule, got.generation) == ("path", 5)
    with pytest.raises(PqcAccountIndexMismatchError) as exc:
        resolve_pqc_key(c["address"], c["phrase"], REST, account_index=0)
    assert exc.value.reason == "no-match"


# Every key of every vector case is found by the resolver.
@pytest.mark.parametrize(("case", "key"), _VECTOR_PARAMS)
def test_every_vector_key_is_found(case: dict[str, Any], key: dict[str, Any]) -> None:
    if key["rule"] == "path":
        assert case["addressKind"] in ("cosmos", "eth-style")
    registered = bytes(ML_DSA_87.key_derive(bytes.fromhex(key["seed"]))[0])
    for address in case["addressInputs"]:
        got = resolve_pqc_key_offline(
            address, case["phrase"], registered, account_index=case["accountIndex"]
        )
        assert (got.rule, got.generation) == (key["rule"], key["generation"])


def test_path_rule_key_over_an_eth_native_address_is_not_found() -> None:
    # sdk-12-word's address is the eth-native m/44'/60'/0'/0/0 address: rule 2 is
    # not defined for it.
    c = _case("sdk-12-word")
    assert c["addressKind"] == "eth-native"
    off_spec = derive_pqc_path_rule(c["address"], c["phrase"], generation=0).public_key
    with pytest.raises(PqcKeyNotFoundError) as exc:
        resolve_pqc_key_offline(c["address"], c["phrase"], off_spec)
    assert not isinstance(exc.value, PqcAccountIndexMismatchError)
    assert exc.value.kind == "pqc_key_not_found"


@pytest.mark.parametrize("name", ["sdk-12-word-cosmos", "sdk-12-word-eth-style"])
@respx.mock
def test_resolve_finds_path_rule_for_both_address_forms(name: str) -> None:
    c = _case(name)
    registered = derive_pqc_path_rule(c["address"], c["phrase"], generation=1).public_key
    route = _serve(registered, f"{REST}/qorechain/pqc/v1/account/{c['address']}")
    for address in c["addressInputs"]:
        got = resolve_pqc_key(address, c["phrase"], REST)
        assert (got.rule, got.generation) == ("path", 1)
    assert route.call_count == len(c["addressInputs"])


@respx.mock
def test_resolve_account_index_mismatch() -> None:
    c = _case("spec-24-word-index-1")
    other = bytes(ML_DSA_87.key_derive(bytes([5]) * 32)[0])
    _serve(other, f"{REST}/qorechain/pqc/v1/account/{c['address']}")
    with pytest.raises(PqcAccountIndexMismatchError) as exc:
        resolve_pqc_key(c["address"], c["phrase"], REST)
    err = exc.value
    assert isinstance(err, PqcKeyNotFoundError)
    assert err.kind == "pqc_account_index_mismatch"
    assert err.reason == "no-match"
    assert err.account_index == 0
    assert err.address == c["address"]
    assert "account index 0" in str(err)
    assert "abandon" not in str(err)
    # At the right index it is a plain no-match.
    with pytest.raises(PqcKeyNotFoundError) as exc2:
        resolve_pqc_key(c["address"], c["phrase"], REST, account_index=1)
    assert not isinstance(exc2.value, PqcAccountIndexMismatchError)
    # An eth-native m/44'/60'/0'/0/i address at its index is a plain no-match too.
    eth = _case("sdk-12-word")
    with pytest.raises(PqcKeyNotFoundError) as exc3:
        resolve_pqc_key_offline(eth["address"], eth["phrase"], other)
    assert exc3.value.kind == "pqc_key_not_found"
    # The phrase rule does not depend on the index: its keys are still found.
    r1 = derive_pqc_phrase_rule(c["address"], c["phrase"], 3).public_key
    got = resolve_pqc_key_offline(c["address"], c["phrase"], r1)
    assert (got.rule, got.generation) == ("phrase", 3)


@respx.mock
def test_resolve_no_match() -> None:
    other = bytes(ML_DSA_87.key_derive(bytes([7]) * 32)[0])
    _serve(other)
    with pytest.raises(PqcKeyNotFoundError) as exc:
        resolve_pqc_key(SPEC["address"], SPEC["phrase"], REST)
    err = exc.value
    assert err.reason == "no-match"
    assert err.kind == "pqc_key_not_found"
    assert err.address == SPEC["address"]
    assert "abandon" not in str(err)
    assert "art" not in str(err).split()


@respx.mock
def test_resolve_not_registered() -> None:
    _serve(None)
    with pytest.raises(PqcKeyNotFoundError) as exc:
        resolve_pqc_key(SPEC["address"], SPEC["phrase"], REST)
    assert exc.value.reason == "not-registered"
    assert exc.value.kind == "pqc_key_not_found"
    assert "abandon" not in str(exc.value)


@respx.mock
def test_resolve_unreadable_answer_is_retried_once_then_raised() -> None:
    route = respx.get(ROUTE).mock(return_value=httpx.Response(502, json={}))
    with pytest.raises(RuntimeError, match="cannot read the registered PQC key"):
        resolve_pqc_key(SPEC["address"], SPEC["phrase"], REST)
    assert route.call_count == 2


@respx.mock
def test_resolve_answer_without_found_or_key_is_not_not_registered() -> None:
    route = respx.get(ROUTE).mock(
        side_effect=[
            httpx.Response(200, json={"account": {}}),
            httpx.Response(200, json={"found": True, "account": {}}),
        ]
    )
    with pytest.raises(RuntimeError, match="cannot read the registered PQC key"):
        fetch_registered_pqc_public_key(REST, SPEC["address"])
    assert route.call_count == 2


@respx.mock
def test_resolve_retry_recovers() -> None:
    registered = derive_pqc_phrase_rule(SPEC["address"], SPEC["phrase"], 2).public_key
    good = {"found": True, "account": {"public_key": base64.b64encode(registered).decode()}}
    route = respx.get(ROUTE).mock(
        side_effect=[httpx.Response(500, text="boom"), httpx.Response(200, json=good)]
    )
    got = resolve_pqc_key(SPEC["address"], SPEC["phrase"], REST)
    assert (got.rule, got.generation) == ("phrase", 2)
    assert route.call_count == 2


@respx.mock
def test_cache_stores_uses_replaces_and_ignores_malformed() -> None:
    cache: dict[str, Any] = {}
    registered = derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=4).public_key
    _serve(registered)
    resolve_pqc_key(SPEC["address"], SPEC["phrase"], REST, cache=cache)
    assert cache == {SPEC["address"]: PqcKeyRuleMatch("path", 4)}

    # The cached entry is used (an upper-case address reads the same entry).
    got = resolve_pqc_key_offline(SPEC["addressInputs"][1], SPEC["phrase"], registered, cache=cache)
    assert (got.rule, got.generation) == ("path", 4)

    # A stale entry (the key was rotated) is replaced after the full search.
    rotated = derive_pqc_phrase_rule(SPEC["address"], SPEC["phrase"], 1).public_key
    got = resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], rotated, cache=cache)
    assert (got.rule, got.generation) == ("phrase", 1)
    assert cache[SPEC["address"]] == PqcKeyRuleMatch("phrase", 1)

    # Malformed entries are ignored.
    for bad in (
        PqcKeyRuleMatch("path", 99),
        PqcKeyRuleMatch("legacy", 3),
        PqcKeyRuleMatch("nope", 0),  # type: ignore[arg-type]
        "garbage",
        None,
        {"rule": "path"},
    ):
        cache[SPEC["address"]] = bad
        got = resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], rotated, cache=cache)
        assert (got.rule, got.generation) == ("phrase", 1)
        assert cache[SPEC["address"]] == PqcKeyRuleMatch("phrase", 1)


class _RecordingCache(dict):  # type: ignore[type-arg]
    """A dict that records every removed address."""

    def __init__(self) -> None:
        super().__init__()
        self.removed: list[str] = []

    def pop(self, key: Any, *default: Any) -> Any:
        self.removed.append(key)
        return super().pop(key, *default)

    def __delitem__(self, key: Any) -> None:
        self.removed.append(key)
        super().__delitem__(key)


def test_cache_drops_entry_when_registered_key_differs() -> None:
    cache = _RecordingCache()
    gen0 = derive_pqc_phrase_rule(SPEC["address"], SPEC["phrase"], 0).public_key
    resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], gen0, cache=cache)
    # Same registered key: kept, nothing removed.
    resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], gen0, cache=cache)
    assert cache.removed == []
    assert cache[SPEC["address"]] == PqcKeyRuleMatch("phrase", 0)

    # The key on chain moved to generation 2: removed, then the new match stored.
    gen2 = derive_pqc_phrase_rule(SPEC["address"], SPEC["phrase"], 2).public_key
    got = resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], gen2, cache=cache)
    assert (got.rule, got.generation) == ("phrase", 2)
    assert cache.removed == [SPEC["address"]]
    assert cache[SPEC["address"]] == PqcKeyRuleMatch("phrase", 2)


def test_cache_has_no_entry_after_no_match() -> None:
    cache: dict[str, Any] = {SPEC["address"]: PqcKeyRuleMatch("path", 3)}
    other = ML_DSA_87.key_derive(bytes([9]) * 32)[0]
    with pytest.raises(PqcKeyNotFoundError):
        resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], other, cache=cache)
    assert SPEC["address"] not in cache


@respx.mock
def test_cache_has_no_entry_after_not_registered() -> None:
    cache: dict[str, Any] = {SPEC["address"]: PqcKeyRuleMatch("phrase", 0)}
    _serve(None)
    with pytest.raises(PqcKeyNotFoundError) as e:
        resolve_pqc_key(SPEC["address"], SPEC["phrase"], REST, cache=cache)
    assert e.value.reason == "not-registered"
    assert SPEC["address"] not in cache


@respx.mock
async def test_cache_has_no_entry_after_not_registered_async() -> None:
    cache: dict[str, Any] = {SPEC["address"]: PqcKeyRuleMatch("phrase", 0)}
    _serve(None)
    with pytest.raises(PqcKeyNotFoundError):
        await resolve_pqc_key_async(SPEC["address"], SPEC["phrase"], REST, cache=cache)
    assert SPEC["address"] not in cache


def test_cached_match_is_tried_first() -> None:
    """A cached path-rule entry matches without deriving the phrase-rule candidates."""
    registered = derive_pqc_path_rule(SPEC["address"], SPEC["phrase"], generation=7).public_key
    cache = {SPEC["address"]: PqcKeyRuleMatch("path", 7)}
    import qorsdk.pqc_rules as mod

    calls: list[int] = []
    original = mod.derive_pqc_phrase_rule

    def spy(account: str, mnemonic: str, generation: int = 0) -> Any:
        calls.append(generation)
        return original(account, mnemonic, generation)

    mp = pytest.MonkeyPatch()
    mp.setattr(mod, "derive_pqc_phrase_rule", spy)
    try:
        got = resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], registered, cache=cache)
    finally:
        mp.undo()
    assert (got.rule, got.generation) == ("path", 7)
    assert calls == []


@respx.mock
def test_resolve_finds_raw_spelling_from_the_typed_phrase() -> None:
    c = _case("raw-spelling-24-word")
    k = next(x for x in c["keys"] if x["rule"] == "raw-spelling" and x["generation"] == 0)
    registered = derive_pqc_raw_spelling(c["address"], c["phrase"]).public_key
    assert _sha(registered) == k["publicKeySha256"]
    _serve(registered, f"{REST}/qorechain/pqc/v1/account/{c['address']}")
    got = resolve_pqc_key(c["address"], c["phrase"], REST)
    assert (got.rule, got.generation) == ("raw-spelling", 0)
    assert got.keypair.public_key == registered
    # The canonical spelling cannot reach it: it is recognised from the typed phrase only.
    with pytest.raises(PqcKeyNotFoundError):
        resolve_pqc_key_offline(c["address"], SPEC["phrase"], registered)
    # For a typed phrase, the phrase rule still matches first when it is the registered key.
    canonical = derive_pqc_canonical(c["address"], c["phrase"]).public_key
    got = resolve_pqc_key_offline(c["address"], c["phrase"], canonical)
    assert (got.rule, got.generation) == ("phrase", 0)


@respx.mock
def test_resolve_finds_raw_spelling_rotations() -> None:
    c = _case("raw-spelling-24-word")
    route_url = f"{REST}/qorechain/pqc/v1/account/{c['address']}"
    for k in c["keys"]:
        if k["rule"] != "raw-spelling" or k["generation"] == 0:
            continue
        match = PqcKeyRuleMatch("raw-spelling", k["generation"])
        registered = derive_pqc_key_by_rule(c["address"], c["phrase"], match).public_key
        expected = hashlib.shake_256(
            f"qorechain:pqc:rotate:v1|{c['address']}|{k['generation']}|{c['phrase']}".encode()
        ).digest(32)
        assert expected.hex() == k["seed"]
        assert _sha(registered) == k["publicKeySha256"]
        _serve(registered, route_url)
        got = resolve_pqc_key(c["address"], c["phrase"], REST)
        assert (got.rule, got.generation) == ("raw-spelling", k["generation"])
        # Recognised from the phrase as stored only, never from the canonical spelling.
        with pytest.raises(PqcKeyNotFoundError):
            resolve_pqc_key_offline(c["address"], SPEC["phrase"], registered)
    # The cache keeps a raw-spelling generation like any other.
    cache: dict[str, PqcKeyRuleMatch] = {}
    gen2 = derive_pqc_key_by_rule(
        c["address"], c["phrase"], PqcKeyRuleMatch("raw-spelling", 2)
    ).public_key
    resolve_pqc_key_offline(c["address"], c["phrase"], gen2, cache=cache)
    assert cache[c["address"]] == PqcKeyRuleMatch("raw-spelling", 2)


def test_raw_spelling_generations_are_0_to_32() -> None:
    with pytest.raises(ValueError, match="generation"):
        derive_pqc_key_by_rule(SPEC["address"], SPEC["phrase"], PqcKeyRuleMatch("raw-spelling", 33))


def test_legacy_and_raw_spelling_need_a_valid_phrase() -> None:
    junk = "not a valid phrase at all"
    with pytest.raises(ValueError, match="invalid mnemonic"):
        resolve_pqc_key_offline(SPEC["address"], junk, derive_pqc_legacy(junk).public_key)
    with pytest.raises(ValueError, match="invalid mnemonic"):
        derive_pqc_key_by_rule(SPEC["address"], junk, PqcKeyRuleMatch("raw-spelling", 0))


def test_offline_variant() -> None:
    registered = derive_pqc_legacy(SPEC["phrase"]).public_key
    got = resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], registered)
    assert (got.rule, got.generation) == ("legacy", 0)
    assert got.keypair.public_key == registered
    with pytest.raises(PqcKeyNotFoundError) as exc:
        resolve_pqc_key_offline(SPEC["address"], SPEC["phrase"], bytes(2592))
    assert exc.value.reason == "no-match"
    with pytest.raises(ValueError, match="invalid mnemonic"):
        resolve_pqc_key_offline(SPEC["address"], "abandon abandon", registered)
