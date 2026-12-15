package io.github.qorechain.networks;

import io.github.qorechain.query.RestClient;
import java.util.Locale;

/**
 * Client-side chain id checks: compare the chain id a node reports with the one
 * the caller expects before signing anything for it.
 *
 * <p>A node reports its chain id at {@value #NODE_INFO_PATH}
 * ({@code default_node_info.network}). The public REST endpoints of the
 * {@code mainnet} and {@code testnet} presets are bound to their preset chain id
 * ({@code qorechain-vladi} and {@code qorechain-diana}): an answer from one of
 * them that names another chain is refused with {@link ChainIdMismatchException}.
 */
public final class ChainIds {

    private ChainIds() {}

    /** REST path of the node info answer that carries the chain id. */
    public static final String NODE_INFO_PATH = "/cosmos/base/tendermint/v1beta1/node_info";

    /** The presets whose REST endpoint is bound to the preset chain id. */
    private static final String[] PUBLIC_PRESETS = {"mainnet", "testnet"};

    /**
     * The chain id the node behind {@code client} reports.
     *
     * @throws IllegalStateException when the answer carries no chain id.
     */
    public static String fetch(RestClient client) {
        return client.getChainId();
    }

    /**
     * Read the node's chain id and compare it with {@code expected}.
     *
     * @return the reported chain id (equal to {@code expected}).
     * @throws IllegalArgumentException when {@code expected} is null or empty.
     * @throws ChainIdMismatchException when the node reports another chain id.
     */
    public static String check(RestClient client, String expected) {
        if (expected == null || expected.isEmpty()) {
            throw new IllegalArgumentException("check: the expected chain id is required");
        }
        String reported = fetch(client);
        if (!expected.equals(reported)) {
            throw new ChainIdMismatchException(expected, reported);
        }
        return reported;
    }

    /**
     * The chain id of the public preset whose REST endpoint is {@code restUrl}
     * ({@code qorechain-vladi} for mainnet, {@code qorechain-diana} for the
     * testnet), or {@code null} for any other URL, the {@code localnet} preset
     * included. Trailing slashes and letter case are ignored.
     */
    public static String presetChainIdForRest(String restUrl) {
        String url = normalise(restUrl);
        if (url == null) {
            return null;
        }
        for (String name : PUBLIC_PRESETS) {
            NetworkConfig preset = Networks.get(name);
            if (url.equals(normalise(preset.endpoints.rest))) {
                return preset.chainId;
            }
        }
        return null;
    }

    /**
     * Refuse a reported chain id that differs from the preset chain id of
     * {@code restUrl}. Any other URL accepts whatever the node reports.
     *
     * @throws ChainIdMismatchException when {@code restUrl} is a public preset
     *     endpoint and {@code reported} is not its chain id.
     */
    public static void checkReported(String restUrl, String reported) {
        String preset = presetChainIdForRest(restUrl);
        if (preset != null && !preset.equals(reported)) {
            throw new ChainIdMismatchException(preset, reported);
        }
    }

    /**
     * The chain id to sign for when the caller configured none: the node's
     * answer, checked with {@link #checkReported} against the preset of
     * {@code client.baseUrl()}.
     *
     * @throws ChainIdMismatchException when a public preset endpoint reports
     *     another chain.
     */
    public static String fetchForSigning(RestClient client) {
        String reported = fetch(client);
        checkReported(client.baseUrl(), reported);
        return reported;
    }

    private static String normalise(String url) {
        if (url == null) {
            return null;
        }
        String u = url.trim().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
        return u.isEmpty() ? null : u;
    }
}
