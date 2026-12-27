package dev.marregui.comando.app.cdb;

import java.time.Duration;
import java.util.Optional;

/**
 * All one instance knows of the machine's cdb and does with it, one immutable value: whether its switch is free
 * ({@link Idle}) or a start, stop, restart or move holds it ({@link Busy}), and in either what the last live check
 * found and what the watchdog counts.
 */
sealed interface CdbState {

    /** The watchdog's wait after its first failed restart, doubled per failure since (Miguel, 2026-12-11). */
    Duration BACKOFF_FIRST = Duration.ofSeconds(1);
    /** The watchdog's longest wait between two restarts (Miguel, 2026-12-11). */
    Duration BACKOFF_MAX = Duration.ofSeconds(60);

    /** Free, no server seen, the last live check counted as made at {@code checkedAtNanos}. */
    static CdbState initial(final long checkedAtNanos) {
        return new Idle(new Seen(null, null, checkedAtNanos), new Unarmed());
    }

    /** The watchdog's wait after {@code failures} failed restarts: {@link #BACKOFF_FIRST} doubled, at most the cap. */
    static Duration backoff(final int failures) {
        final Duration wait = BACKOFF_FIRST.multipliedBy(1L << Math.min(Math.max(failures - 1, 0), 16));
        return wait.compareTo(BACKOFF_MAX) > 0 ? BACKOFF_MAX : wait;
    }

    /** This state with the switch held, {@code doing} what is done. */
    default CdbState busy(final String doing) {
        return new Busy(doing, seen(), watch());
    }

    /** This state with the switch free. */
    default CdbState idle() {
        return new Idle(seen(), watch());
    }

    Seen seen();

    Watch watch();

    /** This state, the switch as it is, with another check and watch. */
    CdbState with(Seen seen, Watch watch);

    /** A start, stop, restart or move holds the switch; {@code doing} is empty before and after its own part. */
    record Busy(String doing, Seen seen, Watch watch) implements CdbState {

        @Override
        public CdbState with(final Seen seen, final Watch watch) {
            return new Busy(doing, seen, watch);
        }
    }

    /** The switch is free. */
    record Idle(Seen seen, Watch watch) implements CdbState {

        @Override
        public CdbState with(final Seen seen, final Watch watch) {
            return new Idle(seen, watch);
        }
    }

    /**
     * The last live check: the registry's live entry, null when it found none, and when, by {@link System#nanoTime}.
     * {@code answered} is the process that last answered a check, its handle taken before the token was asked, null
     * before one: the only process the watchdog stops for not answering, and only while that same process lives, never
     * another that got its pid.
     */
    record Seen(MachineCdb.Entry live, ProcessHandle answered, long atNanos) {

        Seen checked(final MachineCdb.Entry found, final Optional<ProcessHandle> process, final long nowNanos) {
            return new Seen(found, process.orElse(answered), nowNanos);
        }
    }

    /** What the watchdog counts. */
    sealed interface Watch {

        /** This watch once armed, every first try due since {@code startedNanos}. */
        Armed armed(long startedNanos);
    }

    /** The instance has not seen the server live: a server that is not there is not restarted. */
    record Unarmed() implements Watch {

        @Override
        public Armed armed(final long startedNanos) {
            return new Armed(0, 0, 0, startedNanos, false, startedNanos, "", false, startedNanos);
        }
    }

    /**
     * The instance has seen the server live once, or had it, so its watchdog restarts a server that goes. Times are by
     * {@link System#nanoTime}.
     *
     * @param restarts restarts and moves tried, failed or not
     * @param unanswered the checks in a row that found this instance's server alive and not answering
     * @param failures the failed restarts since the last success, which set the backoff; above 0, the first was told
     *     as a warning and no recovery since
     * @param restartDueNanos when a restart may next be tried
     * @param jarSettled the live server's jar need not be compared with this comando's again: they are the same, or a
     *     move ended on either
     * @param moveDueNanos when a move to this comando's cdb may next be tried
     * @param resumedTable the table the server was last restarted for, empty once a check finds none suspended: it is
     *     not restarted for again
     * @param stuckTold {@code resumedTable} is still suspended and told as a warning
     * @param tablesDueNanos when the server is next asked for suspended tables
     */
    record Armed(
            int restarts,
            int unanswered,
            int failures,
            long restartDueNanos,
            boolean jarSettled,
            long moveDueNanos,
            String resumedTable,
            boolean stuckTold,
            long tablesDueNanos
    ) implements Watch {

        @Override
        public Armed armed(final long startedNanos) {
            return this;
        }

        /** A check found the server live: also the recovery when restarts were failing. */
        Armed live() {
            return new Armed(restarts, 0, 0, restartDueNanos, jarSettled, moveDueNanos, resumedTable, stuckTold,
                    tablesDueNanos);
        }

        Armed moved() {
            return new Armed(restarts + 1, unanswered, failures, restartDueNanos, true, moveDueNanos, resumedTable,
                    stuckTold, tablesDueNanos);
        }

        Armed moveRefused(final long againNanos) {
            return new Armed(restarts + 1, unanswered, failures, restartDueNanos, jarSettled, againNanos, resumedTable,
                    stuckTold, tablesDueNanos);
        }

        Armed noneSuspended() {
            return new Armed(restarts, unanswered, failures, restartDueNanos, jarSettled, moveDueNanos, "", false,
                    tablesDueNanos);
        }

        /** A restart failed: the next one, and the next ask for tables, wait for the doubled backoff. */
        Armed restartFailed(final long nowNanos) {
            final long againNanos = nowNanos + backoff(failures + 1).toNanos();
            return new Armed(restarts + 1, unanswered, failures + 1, againNanos, jarSettled, moveDueNanos, resumedTable,
                    stuckTold, againNanos);
        }

        /** A restart succeeded, for {@code table} unless that is empty. */
        Armed restarted(final long nowNanos, final long tablesNanos, final String table) {
            return new Armed(restarts + 1, unanswered, 0, nowNanos, jarSettled, moveDueNanos,
                    table.isEmpty() ? resumedTable : table, stuckTold, tablesNanos);
        }

        Armed settled() {
            return new Armed(restarts, unanswered, failures, restartDueNanos, true, moveDueNanos, resumedTable,
                    stuckTold, tablesDueNanos);
        }

        Armed tablesAsked(final long againNanos) {
            return new Armed(restarts, unanswered, failures, restartDueNanos, jarSettled, moveDueNanos, resumedTable,
                    stuckTold, againNanos);
        }

        Armed toldStuck() {
            return new Armed(restarts, unanswered, failures, restartDueNanos, jarSettled, moveDueNanos, resumedTable,
                    true, tablesDueNanos);
        }

        Armed unansweredOnce() {
            return new Armed(restarts, unanswered + 1, failures, restartDueNanos, jarSettled, moveDueNanos,
                    resumedTable, stuckTold, tablesDueNanos);
        }

        Armed uncounted() {
            return new Armed(restarts, 0, failures, restartDueNanos, jarSettled, moveDueNanos, resumedTable, stuckTold,
                    tablesDueNanos);
        }
    }
}
