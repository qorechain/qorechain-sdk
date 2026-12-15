package io.github.qorechain.networks;

/**
 * The chain id a node reports differs from the chain id the client expects.
 *
 * <p>Thrown before anything is signed, so nothing was sent. It extends
 * {@link IllegalStateException}, so code that already catches that type keeps
 * working.
 */
public class ChainIdMismatchException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final String expected;
    private final String reported;

    /**
     * @param expected the chain id the client is configured for.
     * @param reported the chain id the node reports.
     */
    public ChainIdMismatchException(String expected, String reported) {
        super("node reports chain id \"" + reported + "\", client configured for \"" + expected + "\"");
        this.expected = expected;
        this.reported = reported;
    }

    /** The chain id the client is configured for. */
    public String expected() {
        return expected;
    }

    /** The chain id the node reports. */
    public String reported() {
        return reported;
    }
}
