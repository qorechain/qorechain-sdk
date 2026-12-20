package io.github.qorechain.tx;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.qorechain.query.ChainUpgrades;
import io.github.qorechain.query.Http;
import io.github.qorechain.query.RestClient;
import java.util.Base64;
import java.util.Map;

/**
 * Gas limits from a simulation.
 *
 * <p>{@link #simulate} runs a signed transaction through the node's
 * {@code /cosmos/tx/v1beta1/simulate} endpoint and reads {@code gas_used}.
 * {@link #gasWanted} turns that into the gas limit to sign:
 *
 * <ul>
 *   <li>A hybrid-signed native-lane transaction on a network that has applied
 *       chain {@code v3.2.5}: {@link #exactHybridGas}, {@code ceil(simulated * 1.02) + 2000}.
 *       From v3.2.5 the simulation already charges the post-quantum verification
 *       (once per signer), so only a small margin is added.
 *   <li>Everything else (an older network, a classical transaction, or a network
 *       that could not be asked): {@code ceil(simulated * 1.4)}
 *       ({@link GasPrice#DEFAULT_GAS_MULTIPLIER}).
 *   <li>A multiplier the caller passes is applied as given:
 *       {@code ceil(simulated * multiplier)}.
 * </ul>
 *
 * <p>Native-lane transactions pay the full fee for their gas limit (gas limit x
 * gas price), so a smaller margin is a smaller fee.
 *
 * <p>A transaction that runs CosmWasm (execute, instantiate, migrate) or carries a
 * {@code MsgCrossVMCall} gets at least {@code ceil(simulated * 1.3)}
 * ({@link #WASM_GAS_MULTIPLIER}) whatever rule above applies: the first call of a
 * contract code in a block costs much more than a repeat, so the margin of the
 * simulation must cover it. Use simulation (auto gas) or an explicit gas limit for
 * wasm and cross-VM transactions; see {@link GasLimits}.
 */
public final class AutoGas {

    private AutoGas() {}

    /** The margin over a v3.2.5 simulation for a hybrid transaction. */
    public static final double EXACT_GAS_MULTIPLIER = 1.02;

    /** The fixed headroom added after {@link #EXACT_GAS_MULTIPLIER}. */
    public static final long EXACT_GAS_HEADROOM = 2000L;

    /** The smallest multiplier applied to a simulation of a CosmWasm or cross-VM transaction. */
    public static final double WASM_GAS_MULTIPLIER = 1.3;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A simulation and the gas limit chosen from it. */
    public static final class Estimate {
        /** {@code gas_used} reported by the simulation. */
        public final long simulatedGas;
        /** The gas limit to sign. */
        public final long gasWanted;
        /** Whether the v3.2.5 exact rule chose {@link #gasWanted}. */
        public final boolean exact;

        public Estimate(long simulatedGas, long gasWanted, boolean exact) {
            this.simulatedGas = simulatedGas;
            this.gasWanted = gasWanted;
            this.exact = exact;
        }
    }

    /** {@code ceil(simulated * 1.02) + 2000}, in integer arithmetic. */
    public static long exactHybridGas(long simulated) {
        if (simulated < 0) {
            throw new IllegalArgumentException("simulated gas must be non-negative");
        }
        return Math.ceilDiv(Math.multiplyExact(simulated, 102L), 100L) + EXACT_GAS_HEADROOM;
    }

    /**
     * The gas limit for a simulation result.
     *
     * @param simulated {@code gas_used} from the simulation.
     * @param hybrid whether the transaction is hybrid-signed.
     * @param exactNetwork whether the network has applied v3.2.5 ({@link #exactGasApplies}).
     * @param multiplier an explicit multiplier, or {@code null} for the default rule.
     */
    public static long gasWanted(long simulated, boolean hybrid, boolean exactNetwork, Double multiplier) {
        if (multiplier != null) {
            return GasPrice.applyMultiplier(simulated, multiplier);
        }
        if (hybrid && exactNetwork) {
            return exactHybridGas(simulated);
        }
        return GasPrice.applyMultiplier(simulated, GasPrice.DEFAULT_GAS_MULTIPLIER);
    }

    /**
     * {@link #gasWanted(long, boolean, boolean, Double)}, raised to at least
     * {@code ceil(simulated * 1.3)} when {@code wasmOrCrossVm}.
     */
    public static long gasWanted(
            long simulated, boolean hybrid, boolean exactNetwork, Double multiplier, boolean wasmOrCrossVm) {
        long g = gasWanted(simulated, hybrid, exactNetwork, multiplier);
        if (wasmOrCrossVm) {
            g = Math.max(g, GasPrice.applyMultiplier(simulated, WASM_GAS_MULTIPLIER));
        }
        return g;
    }

    /**
     * Whether the network behind {@code restUrl} has applied chain v3.2.5, from the
     * cached {@code applied_plan} lookup ({@link ChainUpgrades}, keyed per REST
     * endpoint). A lookup that fails reads as {@code false}: the older rule
     * over-provisions gas, which still lands.
     */
    public static boolean exactGasApplies(String restUrl) {
        if (restUrl == null || restUrl.isEmpty()) {
            return false;
        }
        String key = restUrl.replaceAll("/+$", "");
        try {
            return ChainUpgrades.isApplied(new RestClient(key), ChainUpgrades.V3_2_5, key);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Simulate signed {@code txBytes} and return {@code gas_used}.
     *
     * @throws TxError.QoreTxException when the chain refuses the transaction: decoded
     *     from the codespace and code its text names ({@link TxError#decodeText}), or kind
     *     {@link TxError#SIMULATION_REFUSED} when it names none.
     * @throws Http.QoreHttpException for any other failed response.
     */
    public static long simulate(String restUrl, byte[] txBytes, Http.Options options) {
        if (restUrl == null || restUrl.isEmpty()) {
            throw new IllegalStateException("simulation needs the network's REST endpoint (restUrl)");
        }
        String url = Http.joinUrl(restUrl, "/cosmos/tx/v1beta1/simulate");
        JsonNode res;
        try {
            res = Http.postJson(
                    url,
                    Map.of("tx_bytes", Base64.getEncoder().encodeToString(txBytes)),
                    options == null ? new Http.Options() : options);
        } catch (Http.QoreHttpException e) {
            String text = simulationText(e.body);
            TxError.QoreTxException decoded = TxError.decodeText(text, null);
            if (decoded != null) {
                throw decoded;
            }
            if (isChainRefusal(text)) {
                // The chain refused the transaction with a reason that names no code.
                throw new TxError.QoreTxException(
                        0,
                        "sdk",
                        TxError.SIMULATION_REFUSED,
                        text,
                        null,
                        "the network refused the transaction in simulation: " + text);
            }
            throw e;
        }
        JsonNode used = res == null ? null : res.path("gas_info").get("gas_used");
        if (used == null || used.isNull() || used.asText().isEmpty()) {
            throw new IllegalStateException("simulate response has no gas_info.gas_used: " + res);
        }
        return Long.parseLong(used.asText());
    }

    /** Simulate and choose the gas limit for the network behind {@code restUrl}. */
    public static Estimate estimate(
            String restUrl, byte[] txBytes, boolean hybrid, Double multiplier, Http.Options options) {
        return estimate(restUrl, txBytes, hybrid, multiplier, options, false);
    }

    /**
     * As {@link #estimate(String, byte[], boolean, Double, Http.Options)}; with
     * {@code wasmOrCrossVm} (see {@link GasLimits#carriesWasmOrCrossVm}) the limit is
     * at least {@code ceil(simulated * 1.3)}. The result is refused when it is above
     * {@link GasLimits#MAX_COSMOS_TX_GAS}.
     */
    public static Estimate estimate(
            String restUrl,
            byte[] txBytes,
            boolean hybrid,
            Double multiplier,
            Http.Options options,
            boolean wasmOrCrossVm) {
        long simulated = simulate(restUrl, txBytes, options);
        boolean exact = multiplier == null && hybrid && exactGasApplies(restUrl);
        long wanted = gasWanted(simulated, hybrid, exact, multiplier, wasmOrCrossVm);
        GasLimits.checkCosmosTxGas(wanted);
        return new Estimate(simulated, wanted, exact);
    }

    /** The refusal text of a failed simulate response: its {@code message}, else the body. */
    /** A simulation answer that carries the chain's refusal (not a node or gateway failure). */
    static boolean isChainRefusal(String text) {
        if (text == null) {
            return false;
        }
        String l = text.toLowerCase(java.util.Locale.ROOT);
        return l.contains("desc =") || l.contains("failed to execute message") || l.contains("with gas used");
    }

    static String simulationText(String body) {
        if (body == null) {
            return "";
        }
        try {
            JsonNode n = MAPPER.readTree(body);
            JsonNode m = n == null ? null : n.get("message");
            if (m != null && m.isTextual()) {
                return m.asText();
            }
        } catch (Exception ignored) {
            // not JSON: use the body
        }
        return body;
    }
}
