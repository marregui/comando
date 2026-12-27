package dev.marregui.comando.db;

/**
 * Tunables of the database adapter.
 *
 * @param queryTimeoutSeconds driver-side statement timeout; 0 means none
 * @param maxRows             rows kept per run; the fetch stops there and the run is marked truncated
 * @param maxBytes            about the bytes of rows kept per run; the fetch stops there as at {@code maxRows}
 * @param fetchSize           rows per round trip when streaming a result, which a run of one query does
 * @param healthPeriodSeconds period of the validity check of idle open connections
 * @param abortAfterMillis    a cancelled statement still running after this long has its connection aborted
 */
public record DbSettings(int queryTimeoutSeconds, int maxRows, long maxBytes, int fetchSize, int healthPeriodSeconds,
                         long abortAfterMillis) {

    /** A quarter of the 4 GB heap comando is started with, a choice: it leaves room for other panels' results. */
    public static final long MAX_BYTES = 1L << 30;

    /**
     * Choices, none of them measured. No statement timeout: the user cancels what runs too long. 5,000,000 rows, a
     * second bound for narrow rows beside {@link #MAX_BYTES}. 5,000 rows a round trip: few trips for a large result,
     * and little held for each. A check of the idle connections every 60 s, so that a lost one is told within about a
     * minute. 2 s from a cancel to the abort: a server that heeds the cancel ends well before, and the abort costs the
     * connection. A run of the user's that meets one of them settles it.
     */
    public static final DbSettings DEFAULTS = new DbSettings(0, 5_000_000, 5_000, 60, 2_000L);

    public DbSettings {
        if (queryTimeoutSeconds < 0 || maxRows <= 0 || maxBytes <= 0 || fetchSize <= 0 || healthPeriodSeconds <= 0
                || abortAfterMillis <= 0) {
            // the parameters, not this: the fields are not yet set here
            throw new IllegalArgumentException("invalid database settings [queryTimeoutSeconds=" + queryTimeoutSeconds
                    + ", maxRows=" + maxRows + ", maxBytes=" + maxBytes + ", fetchSize=" + fetchSize
                    + ", healthPeriodSeconds=" + healthPeriodSeconds + ", abortAfterMillis=" + abortAfterMillis + ']');
        }
    }

    /** With {@link #MAX_BYTES}. */
    public DbSettings(final int queryTimeoutSeconds, final int maxRows, final int fetchSize,
                      final int healthPeriodSeconds, final long abortAfterMillis) {
        this(queryTimeoutSeconds, maxRows, MAX_BYTES, fetchSize, healthPeriodSeconds, abortAfterMillis);
    }
}
