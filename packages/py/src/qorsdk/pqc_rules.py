"""The two official rules that derive an account's ML-DSA-87 key from a
recovery phrase, and the resolver that finds which one an account uses.

Rule 1, the phrase rule (``qorechain:pqc:v1``), for wallets that hold the
phrase words::

    generation 0:      seed = SHAKE-256("qorechain:pqc:v1|" + address + "|" + phrase, 32)
    generation 1..32:  seed = SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|"
                                        + phrase, 32)

Rule 2, the path rule (``qorechain:pqc:path:v1``), for wallets that get BIP-32
nodes but never the phrase::

    node = BIP-32 (secp256k1) from the BIP-39 seed (empty passphrase),
           path m/44'/118'/0'/20561'/i'
    seed = SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|")
                     || privkey(node), 32)                      generation 0..32

In both, ``address`` is the account's ``qor1`` address as lower-case bech32
text (a ``0x`` address is read as its ``qor1`` form), ``phrase`` is the
canonical BIP-39 spelling (NFKD, single spaces, lower case) and ``n`` is
written in decimal.

Rule 2 is defined only for the address of the classical key
m/44'/118'/0'/0/i, in Cosmos form (RIPEMD160(SHA256(compressed key))) or
eth-style form (last 20 bytes of Keccak-256 of the uncompressed key).

Two older kinds of key are recognised by the resolver but never created: the
legacy key, SHAKE-256(phrase as stored, 32), and the raw-spelling keys, rule 1
generations 0..32 over the phrase exactly as stored (before canonical form).

Every wallet that holds the phrase accepts both rules: :func:`resolve_pqc_key`
derives the candidates in the official order (rule 1 generation 0, rule 1
generations 1..32, rule 2 generations 0..32, the legacy key, the raw-spelling
keys, generations 0..32) and returns the first whose public key equals the key
registered on chain. If none matches, it raises :class:`PqcKeyNotFoundError`: never sign
with a key that is not the registered one.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
from collections.abc import MutableMapping
from dataclasses import dataclass
from typing import Any, Literal
from urllib.parse import quote

import httpx
from bip_utils import Bip32Slip10Secp256k1, Bip39SeedGenerator, EthAddrEncoder
from bip_utils.bech32 import Bech32Encoder
from dilithium_py.ml_dsa import ML_DSA_87

from .accounts import _resolve_index, canonical_mnemonic
from .authenticator import (
    canonical_account,
    derive_pqc_canonical,
    derive_pqc_legacy,
    derive_pqc_raw_spelling,
)
from .pqc import PqcKeypair
from .rest import AsyncRestClient, RestClient

#: The rule that produced a PQC key: phrase (rule 1), path (rule 2), or one of
#: the two older keys that are recognised but never created (legacy,
#: raw-spelling).
PqcKeyRule = Literal["phrase", "path", "legacy", "raw-spelling"]

#: Rule 1, the phrase rule (``qorechain:pqc:v1``).
PQC_RULE_PHRASE: PqcKeyRule = "phrase"
#: Rule 2, the path rule (``qorechain:pqc:path:v1``).
PQC_RULE_PATH: PqcKeyRule = "path"
#: The legacy key, SHAKE-256(phrase as stored): recognised, never created.
PQC_RULE_LEGACY: PqcKeyRule = "legacy"
#: The raw-spelling keys: rule 1 generations 0..32 over the phrase exactly as
#: stored (not put in canonical form). Recognised, never created.
PQC_RULE_RAW_SPELLING: PqcKeyRule = "raw-spelling"

#: The highest generation of either rule and of the raw-spelling keys
#: (generations are 0..32).
PQC_MAX_GENERATION = 32

#: The hardened BIP-32 branch of the path rule: 20561 = 0x5051.
PQC_PATH_RULE_BRANCH = 20561

_RULES: tuple[str, ...] = (PQC_RULE_PHRASE, PQC_RULE_PATH, PQC_RULE_LEGACY, PQC_RULE_RAW_SPELLING)
_GEN0_ONLY: tuple[str, ...] = (PQC_RULE_LEGACY,)


@dataclass(frozen=True)
class PqcKeyRuleMatch:
    """A rule and generation: what :func:`resolve_pqc_key` matched, and what a
    cache keeps."""

    rule: PqcKeyRule
    #: 0..32 for the phrase rule, the path rule and the raw-spelling keys;
    #: always 0 for the legacy key.
    generation: int


@dataclass(frozen=True)
class ResolvedPqcKey:
    """The key :func:`resolve_pqc_key` found: the rule, the generation and the
    keypair."""

    rule: PqcKeyRule
    generation: int
    keypair: PqcKeypair


#: A cache of the matched rule and generation per address (the lower-case
#: ``qor1`` form). A plain ``dict`` fits. It only holds the rule and generation,
#: never key material. A cached entry is tried first. When the key registered
#: on chain for the address differs from the key of the cached rule and
#: generation (the key was rotated, or replaced), or the entry is malformed, the
#: entry is removed before the full search runs; a new match is stored again.
#: The entry is also removed when the account no longer has a registered key,
#: or when nothing matches.
PqcKeyRuleCache = MutableMapping[str, PqcKeyRuleMatch]


class PqcKeyNotFoundError(Exception):
    """Raised by :func:`resolve_pqc_key` and :func:`resolve_pqc_key_offline`
    when no candidate of either rule (nor the legacy or raw-spelling keys) is
    the registered key, or when the account has no registered key. Do not
    sign: the network refuses a hybrid signature from any other key.

    When, in addition, the address is not derived from the phrase at the given
    account index, the resolvers raise the subclass
    :class:`PqcAccountIndexMismatchError` (kind ``pqc_account_index_mismatch``).
    """

    #: A short stable identifier, like :attr:`qorsdk.errors.QoreTxError.kind`:
    #: ``pqc_key_not_found``, or ``pqc_account_index_mismatch`` for
    #: :class:`PqcAccountIndexMismatchError`.
    kind = "pqc_key_not_found"

    def __init__(self, address: str, reason: Literal["no-match", "not-registered"]) -> None:
        if reason == "not-registered":
            message = f"{address} has no registered PQC key: there is nothing to match"
        else:
            message = (
                f"no PQC key derived from this phrase is the key registered for {address} "
                "(tried the phrase rule, generations 0..32, the path rule, generations "
                "0..32, the legacy key and the raw-spelling keys). Do not sign with it."
            )
        super().__init__(message)
        #: The account (lower-case ``qor1`` form).
        self.address = address
        #: ``"no-match"``: a key is registered but no candidate equals it.
        #: ``"not-registered"``: no key on chain.
        self.reason: Literal["no-match", "not-registered"] = reason


class PqcAccountIndexMismatchError(PqcKeyNotFoundError):
    """Raised by :func:`resolve_pqc_key` and :func:`resolve_pqc_key_offline`
    when no candidate is the registered key and the address is not derived
    from the phrase at the account index given (default 0): it is neither the
    m/44'/118'/0'/0/i address (Cosmos or eth-style form) nor the eth-native
    m/44'/60'/0'/0/i address. Usually the account index is wrong (pass the
    index of this address), or the phrase is not the one of this account. Do
    not sign.

    It is a :class:`PqcKeyNotFoundError` with reason ``"no-match"``, so code
    that catches that class keeps working; its ``kind`` is
    ``pqc_account_index_mismatch``.
    """

    kind = "pqc_account_index_mismatch"

    def __init__(self, address: str, account_index: int) -> None:
        super().__init__(address, "no-match")
        message = (
            f"no PQC key derived from this phrase is the key registered for {address}, "
            f"and {address} is not derived from this phrase at account index {account_index} "
            "(m/44'/118'/0'/0/i in Cosmos or eth-style form, or m/44'/60'/0'/0/i): pass the "
            "account index of this address, or check that the phrase is the one of this "
            "account. Do not sign with it."
        )
        self.args = (message,)
        #: The account index that was tried.
        self.account_index = account_index


class PqcGenerationExhaustedError(Exception):
    """Raised by :func:`next_pqc_key_rotation` (and
    :func:`derive_pqc_next_rotation`) for a key at generation 32, the last one
    of either rule. There is no generation 33 and no wrap-around: move the
    funds to a new account (a new recovery phrase) instead of rotating again.
    """

    #: A short stable identifier, like :attr:`qorsdk.errors.QoreTxError.kind`.
    kind = "pqc_generation_exhausted"

    def __init__(self, rule: PqcKeyRule, generation: int) -> None:
        super().__init__(
            f"the {rule} rule key is at generation {generation}, the last one "
            f"({PQC_MAX_GENERATION}): it cannot be rotated again. Move the funds to a new "
            "account with a new recovery phrase."
        )
        #: The rule of the current key.
        self.rule: PqcKeyRule = rule
        #: The current generation (32).
        self.generation = generation


def _check_generation(generation: int) -> int:
    if (
        not isinstance(generation, int)
        or isinstance(generation, bool)
        or generation < 0
        or generation > PQC_MAX_GENERATION
    ):
        raise ValueError(
            f"generation must be an integer in 0..{PQC_MAX_GENERATION}, got {generation!r}"
        )
    return generation


def _keypair(seed: bytes) -> PqcKeypair:
    public_key, secret_key = ML_DSA_87.key_derive(seed)
    return PqcKeypair(public_key=bytes(public_key), secret_key=bytes(secret_key))


def pqc_path_rule_hd_path(account_index: int = 0) -> str:
    """The BIP-32 path of the path rule's node: ``m/44'/118'/0'/20561'/i'``.

    :raises ValueError: if ``account_index`` is not in ``[0, 2**31 - 1]``.
    """
    index = _resolve_index(account_index)
    return f"m/44'/118'/0'/{PQC_PATH_RULE_BRANCH}'/{index}'"


def derive_pqc_phrase_rule(account: str, mnemonic: str, generation: int = 0) -> PqcKeypair:
    """Rule 1, the phrase rule, at any generation.

    Generation 0 is :func:`~qorsdk.authenticator.derive_pqc_canonical`;
    generation ``n`` (1..32) is
    ``SHAKE-256("qorechain:pqc:rotate:v1|" + address + "|" + n + "|" + phrase, 32)``.

    :raises ValueError: ``"invalid mnemonic"`` if the phrase is not a valid
        BIP-39 phrase once put in canonical form, if ``account`` is not a valid
        account address, or if ``generation`` is outside 0..32.
    """
    _check_generation(generation)
    if generation == 0:
        return derive_pqc_canonical(account, mnemonic)
    address = canonical_account(account)
    phrase = canonical_mnemonic(mnemonic)
    material = f"qorechain:pqc:rotate:v1|{address}|{generation}|{phrase}".encode()
    return _keypair(hashlib.shake_256(material).digest(32))


def pqc_path_rule_node_key(mnemonic: str, account_index: int = 0) -> bytes:
    """The 32-byte private key of the path rule's node, ``m/44'/118'/0'/20561'/i'``,
    from the BIP-39 seed of the canonical phrase (empty passphrase).

    A wallet that gets BIP-32 nodes but never the phrase asks its host for this
    node and passes the key to :func:`derive_pqc_path_rule_from_node_key`.

    :raises ValueError: ``"invalid mnemonic"`` for a phrase that is not valid
        BIP-39 in canonical form, or an account index outside ``[0, 2**31 - 1]``.
    """
    phrase = canonical_mnemonic(mnemonic)
    path = pqc_path_rule_hd_path(account_index)
    seed = bytes(Bip39SeedGenerator(phrase).Generate())
    node = Bip32Slip10Secp256k1.FromSeed(seed).DerivePath(path)
    key = bytes(node.PrivateKey().Raw().ToBytes())
    if len(key) != 32:
        raise ValueError("failed to derive the path rule node")
    return key


def derive_pqc_path_rule_from_node_key(
    account: str, node_key: bytes, generation: int = 0
) -> PqcKeypair:
    """Rule 2, the path rule, from the node's private key:
    ``SHAKE-256(UTF-8("qorechain:pqc:path:v1|" + address + "|" + n + "|") || node_key, 32)``.

    :raises ValueError: if ``node_key`` is not 32 bytes, ``account`` is not a
        valid account address, or ``generation`` is outside 0..32.
    """
    _check_generation(generation)
    node_key = bytes(node_key)
    if len(node_key) != 32:
        raise ValueError(f"the path rule node key must be 32 bytes, got {len(node_key)}")
    address = canonical_account(account)
    prefix = f"qorechain:pqc:path:v1|{address}|{generation}|".encode()
    return _keypair(hashlib.shake_256(prefix + node_key).digest(32))


def derive_pqc_path_rule(
    account: str, mnemonic: str, *, account_index: int = 0, generation: int = 0
) -> PqcKeypair:
    """Rule 2, the path rule, from the phrase: the node ``m/44'/118'/0'/20561'/i'``
    (:func:`pqc_path_rule_node_key`) fed to :func:`derive_pqc_path_rule_from_node_key`.

    :raises ValueError: ``"invalid mnemonic"`` if the phrase is not a valid
        BIP-39 phrase once put in canonical form, if ``account`` is not a valid
        account address, if the account index is not in ``[0, 2**31 - 1]``, or
        if the generation is outside 0..32.
    """
    _check_generation(generation)
    node_key = pqc_path_rule_node_key(mnemonic, account_index)
    return derive_pqc_path_rule_from_node_key(account, node_key, generation)


def _derive_pqc_raw_spelling_rule(account: str, mnemonic: str, generation: int) -> PqcKeypair:
    """A raw-spelling key: rule 1 at ``generation`` (0..32) over the phrase
    exactly as given, not its canonical form. Recognised, never created."""
    _check_generation(generation)
    if generation == 0:
        return derive_pqc_raw_spelling(account, mnemonic)
    address = canonical_account(account)
    canonical_mnemonic(mnemonic)  # refuse anything that is not a BIP-39 phrase
    material = f"qorechain:pqc:rotate:v1|{address}|{generation}|{mnemonic}".encode()
    return _keypair(hashlib.shake_256(material).digest(32))


def derive_pqc_key_by_rule(
    account: str, mnemonic: str, match: PqcKeyRuleMatch, *, account_index: int = 0
) -> PqcKeypair:
    """The key of one rule and generation.

    For the legacy and raw-spelling keys the phrase is used as given (it is
    never put in canonical form, though it must be a valid BIP-39 phrase once
    it is). The legacy key has generation 0 only; the raw-spelling keys have
    generations 0..32 (generation ``n`` >= 1 is rule 1's rotate seed over the
    phrase as given).

    :raises ValueError: for an unknown rule, a generation out of range, an
        invalid phrase, address or account index.
    """
    rule = match.rule
    if rule == PQC_RULE_PHRASE:
        return derive_pqc_phrase_rule(account, mnemonic, match.generation)
    if rule == PQC_RULE_PATH:
        return derive_pqc_path_rule(
            account, mnemonic, account_index=account_index, generation=match.generation
        )
    if rule == PQC_RULE_LEGACY:
        if match.generation != 0 or isinstance(match.generation, bool):
            raise ValueError(f"the legacy key has generation 0 only, got {match.generation!r}")
        canonical_mnemonic(mnemonic)  # refuse anything that is not a BIP-39 phrase
        return derive_pqc_legacy(mnemonic)
    if rule == PQC_RULE_RAW_SPELLING:
        return _derive_pqc_raw_spelling_rule(account, mnemonic, match.generation)
    raise ValueError(f'unknown PQC key rule "{rule}" (use phrase|path|legacy|raw-spelling)')


def pqc_key_search_order() -> list[PqcKeyRuleMatch]:
    """The official search order: rule 1 generation 0, rule 1 generations 1..32,
    rule 2 generations 0..32, the legacy key, the raw-spelling keys, generations
    0..32 (100 candidates). The resolvers skip the rule 2 entries when the
    address is not the m/44'/118'/0'/0/i address, and the raw-spelling entries
    when the phrase is already in canonical form."""
    order = [PqcKeyRuleMatch(PQC_RULE_PHRASE, n) for n in range(PQC_MAX_GENERATION + 1)]
    order += [PqcKeyRuleMatch(PQC_RULE_PATH, n) for n in range(PQC_MAX_GENERATION + 1)]
    order.append(PqcKeyRuleMatch(PQC_RULE_LEGACY, 0))
    order += [PqcKeyRuleMatch(PQC_RULE_RAW_SPELLING, n) for n in range(PQC_MAX_GENERATION + 1)]
    return order


def next_pqc_key_rotation(current: PqcKeyRuleMatch) -> PqcKeyRuleMatch:
    """The rule and generation the next rotation moves to.

    Rotation continues within the rule of the current key: phrase ``n`` to
    phrase ``n + 1``, path ``n`` to path ``n + 1``. A legacy or raw-spelling key
    (neither is ever created) rotates to the canonical rule 1 key of the same
    generation: legacy to phrase 0, raw-spelling ``n`` to phrase ``n``.

    :raises PqcGenerationExhaustedError: for a phrase or path key at generation
        32, the last one: move the funds to a new account.
    :raises ValueError: for an unknown rule or a generation outside 0..32.
    """
    rule = current.rule
    if rule == PQC_RULE_LEGACY:
        return PqcKeyRuleMatch(PQC_RULE_PHRASE, 0)
    if rule == PQC_RULE_RAW_SPELLING:
        return PqcKeyRuleMatch(PQC_RULE_PHRASE, _check_generation(current.generation))
    if rule in (PQC_RULE_PHRASE, PQC_RULE_PATH):
        _check_generation(current.generation)
        if current.generation >= PQC_MAX_GENERATION:
            raise PqcGenerationExhaustedError(rule, current.generation)
        return PqcKeyRuleMatch(rule, current.generation + 1)
    raise ValueError(f'unknown PQC key rule "{rule}"')


def derive_pqc_next_rotation(
    account: str, mnemonic: str, current: PqcKeyRuleMatch, *, account_index: int = 0
) -> ResolvedPqcKey:
    """The keypair of the next rotation of the key ``current``
    (:func:`next_pqc_key_rotation`), with its rule and generation.

    :raises PqcGenerationExhaustedError: past generation 32.
    """
    nxt = next_pqc_key_rotation(current)
    keypair = derive_pqc_key_by_rule(account, mnemonic, nxt, account_index=account_index)
    return ResolvedPqcKey(rule=nxt.rule, generation=nxt.generation, keypair=keypair)


def _cached_match(value: Any) -> PqcKeyRuleMatch | None:
    """A cache entry read as a match, or ``None`` when it is malformed."""
    rule: Any
    generation: Any
    if isinstance(value, PqcKeyRuleMatch):
        rule, generation = value.rule, value.generation
    elif isinstance(value, dict):
        rule, generation = value.get("rule"), value.get("generation")
    elif isinstance(value, (tuple, list)) and len(value) == 2:
        rule, generation = value[0], value[1]
    else:
        return None
    if rule not in _RULES:
        return None
    try:
        _check_generation(generation)
    except ValueError:
        return None
    if rule in _GEN0_ONLY and generation != 0:
        return None
    return PqcKeyRuleMatch(rule, generation)


def resolve_pqc_key_offline(
    address: str,
    phrase: str,
    registered_public_key: bytes,
    *,
    account_index: int = 0,
    cache: PqcKeyRuleCache | None = None,
) -> ResolvedPqcKey:
    """Find which rule and generation produced ``registered_public_key``,
    without the network.

    Search order: the cached match (if any), then rule 1 generation 0, rule 1
    generations 1..32, rule 2 generations 0..32, the legacy key, the
    raw-spelling keys (rule 1 generations 0..32 over the phrase exactly as
    stored). Rule 2 is tried only when ``address`` is the m/44'/118'/0'/0/i
    address, in Cosmos or eth-style form, for the ``account_index`` given (it
    is not searched: pass the index of the address); the raw-spelling keys only
    when the phrase as given is not already in canonical form. A match is
    stored in ``cache`` (keyed by the lower-case ``qor1`` address). A cached
    entry whose key is not ``registered_public_key``, or a malformed one, is
    removed before the search.

    :raises PqcAccountIndexMismatchError: when nothing matches and the address
        is not derived from the phrase at ``account_index``.
    :raises PqcKeyNotFoundError: (``"no-match"``) when nothing else matches.
    :raises ValueError: ``"invalid mnemonic"`` for a phrase that is not valid
        BIP-39 in canonical form; an invalid address or account index.
    """
    account = canonical_account(address)
    canonical = canonical_mnemonic(phrase)
    index = _resolve_index(account_index)
    registered = bytes(registered_public_key)
    raw_differs = phrase != canonical

    addresses: _PhraseAddresses | None = None

    def phrase_addresses() -> _PhraseAddresses:
        nonlocal addresses
        if addresses is None:
            addresses = _phrase_addresses(canonical, index)
        return addresses

    def path_applies() -> bool:
        return account in phrase_addresses().path

    def candidate(m: PqcKeyRuleMatch) -> PqcKeypair | None:
        if m.rule == PQC_RULE_PATH:
            if not path_applies():
                return None
            return derive_pqc_path_rule_from_node_key(
                account, phrase_addresses().node_key, m.generation
            )
        if m.rule == PQC_RULE_RAW_SPELLING and not raw_differs:
            return None
        return derive_pqc_key_by_rule(account, phrase, m, account_index=index)

    def found(m: PqcKeyRuleMatch, keypair: PqcKeypair) -> ResolvedPqcKey:
        if cache is not None:
            cache[account] = PqcKeyRuleMatch(m.rule, m.generation)
        return ResolvedPqcKey(rule=m.rule, generation=m.generation, keypair=keypair)

    if cache is not None and account in cache:
        cached = _cached_match(cache.get(account))
        if cached is not None:
            kp = candidate(cached)
            if kp is not None and hmac.compare_digest(kp.public_key, registered):
                return found(cached, kp)
        # The registered key is not the cached one (or the entry is
        # malformed): remove the entry, then search.
        cache.pop(account, None)

    for m in pqc_key_search_order():
        kp = candidate(m)
        if kp is not None and hmac.compare_digest(kp.public_key, registered):
            return found(m, kp)
    if not path_applies() and account != phrase_addresses().eth_native:
        raise PqcAccountIndexMismatchError(account, index)
    raise PqcKeyNotFoundError(account, "no-match")


@dataclass(frozen=True)
class _PhraseAddresses:
    #: The m/44'/118'/0'/0/i address in Cosmos and eth-style form (the path
    #: rule's addresses).
    path: tuple[str, str]
    #: The eth-native m/44'/60'/0'/0/i address.
    eth_native: str
    #: The path rule's node key, m/44'/118'/0'/20561'/i'.
    node_key: bytes


def _phrase_addresses(canonical: str, index: int) -> _PhraseAddresses:
    """The ``qor1`` addresses of a canonical phrase at ``index`` (empty
    passphrase), and the path rule's node key."""
    root = Bip32Slip10Secp256k1.FromSeed(bytes(Bip39SeedGenerator(canonical).Generate()))
    pub118 = root.DerivePath(f"m/44'/118'/0'/0/{index}").PublicKey()
    pub60 = root.DerivePath(f"m/44'/60'/0'/0/{index}").PublicKey()
    node = root.DerivePath(pqc_path_rule_hd_path(index))
    compressed = bytes(pub118.RawCompressed().ToBytes())
    digest = hashlib.new("ripemd160", hashlib.sha256(compressed).digest()).digest()
    cosmos = str(Bech32Encoder.Encode("qor", digest))
    eth_style = canonical_account(str(EthAddrEncoder.EncodeKey(pub118.KeyObject())))
    eth_native = canonical_account(str(EthAddrEncoder.EncodeKey(pub60.KeyObject())))
    return _PhraseAddresses(
        path=(cosmos, eth_style),
        eth_native=eth_native,
        node_key=bytes(node.PrivateKey().Raw().ToBytes()),
    )


def _registered_key_from_answer(body: Any, where: str) -> bytes | None:
    if not isinstance(body, dict) or not isinstance(body.get("found"), bool):
        raise ValueError(f'no "found" field in the answer from {where}')
    if not body["found"]:
        return None
    acct = body.get("account")
    if not isinstance(acct, dict):
        acct = {}
    public_key = acct.get("public_key", acct.get("publicKey"))
    if not isinstance(public_key, str) or not public_key:
        raise ValueError(f"the answer from {where} carries no public key")
    std = public_key.replace("-", "+").replace("_", "/")
    return base64.b64decode(std + "=" * (-len(std) % 4), validate=True)


def _account_path(account: str) -> str:
    return f"/qorechain/pqc/v1/account/{quote(account, safe='')}"


def fetch_registered_pqc_public_key(
    rest_url: str, address: str, *, client: httpx.Client | None = None
) -> bytes | None:
    """The ML-DSA public key registered for ``address``
    (``GET {rest_url}/qorechain/pqc/v1/account/{address}``), or ``None`` when the
    account has none (``{"found": false}``).

    ``address`` may be a ``0x`` or upper-case address; it is read in its
    lower-case ``qor1`` form. Anything that is not readable (an HTTP error, no
    ``found``, no key) is retried once, then raised: it is never read as "not
    registered".

    :param client: An ``httpx.Client`` to send the request with (left open).
    :raises RuntimeError: When the answer cannot be read after one retry.
    :raises ValueError: When ``address`` is not a valid account address.
    """
    account = canonical_account(address)
    base = rest_url.rstrip("/")
    path = _account_path(account)
    last: Exception | None = None
    with RestClient(base, client=client) as rest:
        for _attempt in range(2):
            try:
                return _registered_key_from_answer(rest.get(path), f"{base}{path}")
            except Exception as exc:  # noqa: BLE001 - any failure means "unknown"
                last = exc
    raise RuntimeError(f"cannot read the registered PQC key of {account}: {last}") from last


async def fetch_registered_pqc_public_key_async(
    rest_url: str, address: str, *, client: httpx.AsyncClient | None = None
) -> bytes | None:
    """Asynchronous mirror of :func:`fetch_registered_pqc_public_key`."""
    account = canonical_account(address)
    base = rest_url.rstrip("/")
    path = _account_path(account)
    last: Exception | None = None
    async with AsyncRestClient(base, client=client) as rest:
        for _attempt in range(2):
            try:
                return _registered_key_from_answer(await rest.get(path), f"{base}{path}")
            except Exception as exc:  # noqa: BLE001 - any failure means "unknown"
                last = exc
    raise RuntimeError(f"cannot read the registered PQC key of {account}: {last}") from last


def resolve_pqc_key(
    address: str,
    phrase: str,
    rest_url: str,
    *,
    account_index: int = 0,
    cache: PqcKeyRuleCache | None = None,
    client: httpx.Client | None = None,
) -> ResolvedPqcKey:
    """Read the key registered for ``address``
    (``GET {rest_url}/qorechain/pqc/v1/account/{address}``) and find which rule
    and generation of ``phrase`` produced it (:func:`resolve_pqc_key_offline`).

    The REST answer is ``{"found": false}`` for an account without a key, which
    raises :class:`PqcKeyNotFoundError` (``"not-registered"``). Anything else
    that is not readable is retried once, then raised as ``RuntimeError``: it is
    never read as "not registered".

    :raises PqcKeyNotFoundError: When nothing matches or no key is registered.
    :raises RuntimeError: When the registered key cannot be read.
    :raises ValueError: For an invalid phrase, address or account index.
    """
    account = canonical_account(address)
    canonical_mnemonic(phrase)
    registered = fetch_registered_pqc_public_key(rest_url, account, client=client)
    if registered is None:
        if cache is not None:
            cache.pop(account, None)
        raise PqcKeyNotFoundError(account, "not-registered")
    return resolve_pqc_key_offline(
        account, phrase, registered, account_index=account_index, cache=cache
    )


async def resolve_pqc_key_async(
    address: str,
    phrase: str,
    rest_url: str,
    *,
    account_index: int = 0,
    cache: PqcKeyRuleCache | None = None,
    client: httpx.AsyncClient | None = None,
) -> ResolvedPqcKey:
    """Asynchronous mirror of :func:`resolve_pqc_key`."""
    account = canonical_account(address)
    canonical_mnemonic(phrase)
    registered = await fetch_registered_pqc_public_key_async(rest_url, account, client=client)
    if registered is None:
        if cache is not None:
            cache.pop(account, None)
        raise PqcKeyNotFoundError(account, "not-registered")
    return resolve_pqc_key_offline(
        account, phrase, registered, account_index=account_index, cache=cache
    )
