package io.github.qorechain.query;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * REST (LCD) client for the Native routes plus QoreChain's custom REST
 * routes. Point it at the network's {@code rest} endpoint.
 *
 * <p>Covers the standard bank balance routes, the 9 custom QoreChain routes, the
 * tx/block lookup routes, and a generic {@link #get} escape hatch for any path.
 */
public final class RestClient {

    private final String baseUrl;
    private final Http.Options options;

    public RestClient(String baseUrl) {
        this(baseUrl, new Http.Options());
    }

    public RestClient(String baseUrl, Http.Options options) {
        this.baseUrl = baseUrl;
        this.options = options;
    }

    /** The REST endpoint this client reads. */
    public String baseUrl() {
        return baseUrl;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** Generic GET against an arbitrary path (with optional query). */
    public JsonNode get(String path, Map<String, String> query) {
        return Http.getJson(Http.joinUrl(baseUrl, path), query, options);
    }

    public JsonNode get(String path) {
        return get(path, null);
    }

    // ---- node ----

    /** {@code /cosmos/base/tendermint/v1beta1/node_info}. */
    public JsonNode getNodeInfo() {
        return get("/cosmos/base/tendermint/v1beta1/node_info");
    }

    /**
     * The chain id this node reports ({@code default_node_info.network} of
     * {@link #getNodeInfo}). To compare it with the chain id you expect, use
     * {@link io.github.qorechain.networks.ChainIds#check}.
     *
     * @throws IllegalStateException when the answer carries no chain id.
     */
    public String getChainId() {
        JsonNode info = getNodeInfo();
        String id = info == null ? "" : info.path("default_node_info").path("network").asText("");
        if (id.isEmpty()) {
            throw new IllegalStateException("no chain id in the node_info answer from " + baseUrl);
        }
        return id;
    }

    // ---- standard Native bank ----

    /** {@code /cosmos/bank/v1beta1/balances/{address}}. */
    public JsonNode getAllBalances(String address) {
        return get("/cosmos/bank/v1beta1/balances/" + enc(address));
    }

    /** {@code /cosmos/bank/v1beta1/balances/{address}/by_denom?denom={denom}}. */
    public JsonNode getBalance(String address, String denom) {
        Map<String, String> q = Http.query();
        q.put("denom", denom);
        return get("/cosmos/bank/v1beta1/balances/" + enc(address) + "/by_denom", q);
    }

    // ---- 9 custom QoreChain routes ----

    /** {@code /qorechain/ai/v1/stats}. */
    public JsonNode getAiStats() {
        return get("/qorechain/ai/v1/stats");
    }

    /**
     * {@code /qorechain/ai/v1/node/fee_estimate?urgency={urgency}}: a fee suggestion
     * from the node that answers, e.g. {@code {"suggested_fee":"500uqor",
     * "estimated_blocks":"3",...,"node_local":true}}. The answer is node-local advice,
     * not a value the chain enforces; size fees from simulation and the network's
     * minimum gas price instead.
     */
    public JsonNode getFeeEstimate(String urgency) {
        Map<String, String> q = Http.query();
        q.put("urgency", urgency);
        return get("/qorechain/ai/v1/node/fee_estimate", q);
    }

    /** {@code /qorechain/bridge/v1/chains}. */
    public JsonNode getBridgeChains() {
        return get("/qorechain/bridge/v1/chains");
    }

    /**
     * {@code /qorechain/pqc/v1/account/{address}} (singular, the chain's route).
     * Answers {@code {"found": bool, "account": ...}}.
     */
    public JsonNode getPqcAccount(String address) {
        return get("/qorechain/pqc/v1/account/" + enc(address));
    }

    /**
     * {@code /qorechain/pqc/v1/kem/{address}} (chain v3.2.5) - the KEM key the
     * address (bech32 or 0x) published, raw: {@code {"found": bool, "key": ...}}.
     * Decoded by {@link io.github.qorechain.pqc.KemRegistry#parseKemKey}.
     */
    public JsonNode getKemKey(String address) {
        return get("/qorechain/pqc/v1/kem/" + enc(address));
    }

    /**
     * {@code /qorechain/abstractaccount/v1/accounts/{address}/spending_rules}
     * (chain v3.2.5) - the account-wide rules ({@code rules}) and the per-key
     * rules ({@code authenticator_rules}).
     */
    public JsonNode getSpendingRules(String address) {
        return get("/qorechain/abstractaccount/v1/accounts/" + enc(address) + "/spending_rules");
    }

    /**
     * {@code /qorechain/abstractaccount/v1/accounts/{address}/authenticators}
     * (chain v3.2.5) - the linked keys, revoked ones included.
     */
    public JsonNode getAuthenticators(String address) {
        return get("/qorechain/abstractaccount/v1/accounts/" + enc(address) + "/authenticators");
    }

    /**
     * {@code /qorechain/pqc/v1/evm_window/{address}} - the account's EVM
     * authorisation window (chain v3.2.0), raw. The route answers 200 with
     * {@code found:false} when there is no window, so it is safe to poll.
     */
    public JsonNode getEvmWindow(String address) {
        return get("/qorechain/pqc/v1/evm_window/" + enc(address));
    }

    /** The same route, decoded into {@link io.github.qorechain.evm.EvmWindowStatus}. */
    public io.github.qorechain.evm.EvmWindowStatus evmWindow(String address) {
        return io.github.qorechain.evm.EvmWindowStatus.of(getEvmWindow(address));
    }

    /**
     * {@code /qorechain/pqc/v1/evm_delegation_consent/{address}} - the account's
     * EIP-7702 delegation consent (chain v3.2.2), raw. An older node has no such
     * route and answers an HTTP error, which propagates rather than reading as
     * "no consent".
     */
    public JsonNode getEvmDelegationConsent(String address) {
        return get("/qorechain/pqc/v1/evm_delegation_consent/" + enc(address));
    }

    /** The same route, decoded into {@link io.github.qorechain.evm.EvmDelegationConsent}. */
    public io.github.qorechain.evm.EvmDelegationConsent evmDelegationConsent(String address) {
        return io.github.qorechain.evm.EvmDelegationConsent.of(getEvmDelegationConsent(address));
    }

    /**
     * {@code /qorechain/pqc/v1/evm_limits} (chain v3.2.8) - the EVM gas cap and the
     * precompile input bound in force, decoded. An EVM transaction above
     * {@code txMaxGas} is refused.
     */
    public io.github.qorechain.evm.EvmLimits evmLimits() {
        return io.github.qorechain.evm.EvmLimits.fetch(this);
    }

    /** {@code /qorechain/reputation/v1/validator/{address}}: answers {@code {"reputation": {...}}}. */
    public JsonNode getReputation(String validatorAddress) {
        return get("/qorechain/reputation/v1/validator/" + enc(validatorAddress));
    }

    /** {@code /qorechain/burn/v1/stats}. */
    public JsonNode getBurnStats() {
        return get("/qorechain/burn/v1/stats");
    }

    /** {@code /qorechain/xqore/v1/position/{address}}. */
    public JsonNode getXqorePosition(String address) {
        return get("/qorechain/xqore/v1/position/" + enc(address));
    }

    /** {@code /qorechain/inflation/v1/rate}. */
    public JsonNode getInflationRate() {
        return get("/qorechain/inflation/v1/rate");
    }

    // ---- chain v3.2.9 ----

    /**
     * {@code /qorechain/pqc/v1/svm_window/{address}} - the account's SVM window
     * (chain v3.2.9), raw. Answers {@code found:false} when there is none.
     */
    public JsonNode getSvmWindow(String address) {
        return get(io.github.qorechain.pqc.SvmWindow.WINDOW_PATH + enc(address));
    }

    /** The same route, decoded into {@link io.github.qorechain.pqc.SvmWindowStatus}. */
    public io.github.qorechain.pqc.SvmWindowStatus svmWindow(String address) {
        return io.github.qorechain.pqc.SvmWindowStatus.of(getSvmWindow(address));
    }

    /**
     * {@code /qorechain/pqc/v1/svm_window_by_key/{base58 key}} - the SVM window bound
     * to one Solana key (chain v3.2.9), raw.
     */
    public JsonNode getSvmWindowByKey(String svmPubkeyBase58) {
        return get(io.github.qorechain.pqc.SvmWindow.WINDOW_BY_KEY_PATH
                + io.github.qorechain.pqc.SvmWindow.svmPubkeyBase58(svmPubkeyBase58));
    }

    /** The same route, decoded into {@link io.github.qorechain.pqc.SvmWindowStatus}. */
    public io.github.qorechain.pqc.SvmWindowStatus svmWindowByKey(String svmPubkeyBase58) {
        return io.github.qorechain.pqc.SvmWindowStatus.of(getSvmWindowByKey(svmPubkeyBase58));
    }

    /**
     * {@code /qorechain/pqc/v1/svm_window_key_proof/{base58 key}?sender=} - a key's
     * next window-proof nonce (chain v3.2.9), raw. {@code sender} may be {@code null}.
     * Use {@link io.github.qorechain.pqc.SvmWindow#prepareKeyProof} to build the
     * bytes to sign.
     */
    public JsonNode getSvmWindowKeyProof(String svmPubkeyBase58, String sender) {
        Map<String, String> q = Http.query();
        if (sender != null && !sender.isEmpty()) {
            q.put("sender", sender);
        }
        return get(io.github.qorechain.pqc.SvmWindow.KEY_PROOF_PATH
                + io.github.qorechain.pqc.SvmWindow.svmPubkeyBase58(svmPubkeyBase58), q);
    }

    /**
     * The SVM flat fee in uqor, {@code max(1, compute_budget_max / 1000)}, from
     * {@code /qorechain/svm/v1/params}.
     */
    public java.math.BigInteger svmFlatFee() {
        return io.github.qorechain.pqc.SvmWindow.fetchFlatFee(this);
    }

    /** xQORE totals: total locked and xQORE supply ({@code /qorechain/xqore/v1/totals}, chain v3.2.9). */
    public JsonNode getXqoreTotals() {
        return get("/qorechain/xqore/v1/totals");
    }

    /** xQORE module parameters ({@code /qorechain/xqore/v1/params}, chain v3.2.9). */
    public JsonNode getXqoreParams() {
        return get("/qorechain/xqore/v1/params");
    }

    /** A validator's QCA pool classification ({@code /qorechain/qca/v1/pool/{validator}}, chain v3.2.9). */
    public JsonNode getQcaPool(String validatorAddress) {
        return get("/qorechain/qca/v1/pool/" + enc(validatorAddress));
    }

    /**
     * A suggested rollup profile for a use case
     * ({@code /qorechain/rdk/v1/suggest_profile/{use_case}}, chain v3.2.9).
     */
    public JsonNode getSuggestedRollupProfile(String useCase) {
        return get("/qorechain/rdk/v1/suggest_profile/" + enc(useCase));
    }

    /**
     * An address's Babylon staking positions, paginated at most 100 per page
     * ({@code /qorechain/babylon/v1/positions/{address}}, chain v3.2.9). Pass
     * {@code pagination.next_key} of the previous page as {@code key} to continue;
     * {@code key} and {@code limit} may be {@code null}.
     */
    public JsonNode getBabylonPositions(String address, String key, Integer limit) {
        return get("/qorechain/babylon/v1/positions/" + enc(address), page(key, limit));
    }

    /** The first page of {@link #getBabylonPositions(String, String, Integer)}. */
    public JsonNode getBabylonPositions(String address) {
        return getBabylonPositions(address, null, null);
    }

    /** Fair-ordering configuration ({@code /qorechain/fairblock/v1/config}, chain v3.2.9). */
    public JsonNode getFairblockConfig() {
        return get("/qorechain/fairblock/v1/config");
    }

    // ---- QCB bridge (chain v3.2.9) ----

    /** QCB parameters ({@code /qorechain/bridge/v1/qcb/params}). */
    public JsonNode getQcbParams() {
        return get("/qorechain/bridge/v1/qcb/params");
    }

    /** QCB routes and their state ({@code /qorechain/bridge/v1/qcb/routes}). */
    public JsonNode getQcbRoutes() {
        return get("/qorechain/bridge/v1/qcb/routes");
    }

    /** The assets of one QCB route ({@code /qorechain/bridge/v1/qcb/assets/{route}}). */
    public JsonNode getQcbAssets(String route) {
        return get("/qorechain/bridge/v1/qcb/assets/" + enc(route));
    }

    /** One QCB deposit by id ({@code /qorechain/bridge/v1/qcb/deposit/{id}}). */
    public JsonNode getQcbDeposit(String id) {
        return get("/qorechain/bridge/v1/qcb/deposit/" + enc(id));
    }

    /** One QCB withdrawal by id ({@code /qorechain/bridge/v1/qcb/withdrawal/{id}}). */
    public JsonNode getQcbWithdrawal(String id) {
        return get("/qorechain/bridge/v1/qcb/withdrawal/" + enc(id));
    }

    /**
     * The withdrawals of one QCB route ({@code /qorechain/bridge/v1/qcb/withdrawals/{route}});
     * {@code key} and {@code limit} may be {@code null}.
     */
    public JsonNode getQcbWithdrawals(String route, String key, Integer limit) {
        return get("/qorechain/bridge/v1/qcb/withdrawals/" + enc(route), page(key, limit));
    }

    /** The first page of {@link #getQcbWithdrawals(String, String, Integer)}. */
    public JsonNode getQcbWithdrawals(String route) {
        return getQcbWithdrawals(route, null, null);
    }

    private static Map<String, String> page(String key, Integer limit) {
        Map<String, String> q = Http.query();
        if (key != null) {
            q.put("pagination.key", key);
        }
        if (limit != null) {
            q.put("pagination.limit", String.valueOf(limit));
        }
        return q;
    }

    // ---- tx / block lookup + search ----

    /** {@code /cosmos/tx/v1beta1/txs/{hash}}. */
    public JsonNode getTx(String hash) {
        return get("/cosmos/tx/v1beta1/txs/" + enc(hash));
    }

    /** {@code /cosmos/base/tendermint/v1beta1/blocks/{height}}. */
    public JsonNode getBlock(long height) {
        return get("/cosmos/base/tendermint/v1beta1/blocks/" + height);
    }

    /** {@code /cosmos/base/tendermint/v1beta1/blocks/latest}. */
    public JsonNode getLatestBlock() {
        return get("/cosmos/base/tendermint/v1beta1/blocks/latest");
    }

    /**
     * {@code /cosmos/tx/v1beta1/txs?query=...} - search by event query.
     *
     * <p>Cosmos SDK v0.53 reads the {@code query} parameter (predicates joined with {@code " AND
     * "}, see {@link #buildEventQuery(List)}); the old {@code events} parameter is no longer read.
     * The page size is sent as {@code limit} - the endpoint ignores {@code pagination.*}.
     */
    public JsonNode searchTxs(String query, Integer limit, String orderBy) {
        return searchTxs(query, null, limit, orderBy);
    }

    /** As {@link #searchTxs(String, Integer, String)}, with a 1-based {@code page}. */
    public JsonNode searchTxs(String query, Integer page, Integer limit, String orderBy) {
        Map<String, String> q = Http.query();
        q.put("query", query);
        if (page != null) {
            q.put("page", String.valueOf(page));
        }
        if (limit != null) {
            q.put("limit", String.valueOf(limit));
        }
        if ("asc".equals(orderBy)) {
            q.put("order_by", "ORDER_BY_ASC");
        } else if ("desc".equals(orderBy)) {
            q.put("order_by", "ORDER_BY_DESC");
        }
        return get("/cosmos/tx/v1beta1/txs", q);
    }

    /**
     * Joins {@code key=value} predicates into the chain's tx-search query string. Each value is
     * single-quoted unless already quoted; predicates without {@code =} pass through verbatim;
     * blanks are skipped; the parts are joined with {@code " AND "}.
     */
    public static String buildEventQuery(List<String> events) {
        List<String> parts = new ArrayList<>(events.size());
        for (String raw : events) {
            String e = raw == null ? "" : raw.trim();
            if (e.isEmpty()) {
                continue;
            }
            int eq = e.indexOf('=');
            if (eq < 0) {
                parts.add(e);
                continue;
            }
            String key = e.substring(0, eq).trim();
            String value = e.substring(eq + 1).trim();
            if (!value.startsWith("'") && !value.startsWith("\"")) {
                value = "'" + value + "'";
            }
            parts.add(key + "=" + value);
        }
        return String.join(" AND ", parts);
    }
}
