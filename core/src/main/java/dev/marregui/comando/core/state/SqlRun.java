package dev.marregui.comando.core.state;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.model.PanelId;

/**
 * One SQL statement run from a panel. Its rows live in the result registry under {@code requestId}.
 *
 * @param requestId     identity of the run; late events for another id are dropped
 * @param rowCount      rows fetched so far
 * @param updateCount   rows changed by a statement that returns no rows, -1 otherwise
 * @param truncated     the fetch stopped at the row cap
 * @param startedMillis when the statement started executing, 0 before; the running overlay counts from it
 * @param note          what the statements after the first one did, empty when the block held one statement
 * @param noteFailed    a statement after the first one failed
 * @param background    nobody typed this run (a live plot's refresh): its outcome is not announced
 * @param from          the session or client that sent the statement through an action tool, also when a live plot
 *                      repeats it; it follows a rename of the session. Empty for the user's statement and for one
 *                      logged before this component existed
 * @param request       the id the tool gave its caller for this statement; empty for one no tool sent
 * @param earlier       the requests whose runs this panel replaced, oldest first, {@link #EARLIER_KEPT} at most
 */
public record SqlRun(
        long requestId,
        PanelId panel,
        String connection,
        String sql,
        RunStatus status,
        int rowCount,
        long updateCount,
        boolean truncated,
        long execMillis,
        long fetchMillis,
        long totalMillis,
        String error,
        long startedMillis,
        String note,
        boolean noteFailed,
        boolean background,
        String from,
        String request,
        List<Earlier> earlier) {

    /** Chosen: more statements than agents send to one panel between two looks at its state. */
    public static final int EARLIER_KEPT = 16;

    public SqlRun {
        Objects.requireNonNull(panel, "panel");
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(sql, "sql");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(error, "error");
        note = note == null ? "" : note;
        from = from == null ? "" : from;
        request = request == null ? "" : request;
        earlier = earlier == null ? List.of() : List.copyOf(earlier); // absent in a state logged before it existed
    }

    /** A run that replaced no request's. */
    public SqlRun(final long requestId, final PanelId panel, final String connection, final String sql,
            final RunStatus status, final int rowCount, final long updateCount, final boolean truncated,
            final long execMillis, final long fetchMillis, final long totalMillis, final String error,
            final long startedMillis, final String note, final boolean noteFailed, final boolean background,
            final String from, final String request) {
        this(requestId, panel, connection, sql, status, rowCount, updateCount, truncated, execMillis, fetchMillis,
                totalMillis, error, startedMillis, note, noteFailed, background, from, request, List.of());
    }

    /** A run no action tool sent. */
    @TestOnly
    public SqlRun(final long requestId, final PanelId panel, final String connection, final String sql,
            final RunStatus status, final int rowCount, final long updateCount, final boolean truncated,
            final long execMillis, final long fetchMillis, final long totalMillis, final String error,
            final long startedMillis, final String note, final boolean noteFailed, final boolean background) {
        this(requestId, panel, connection, sql, status, rowCount, updateCount, truncated, execMillis, fetchMillis,
                totalMillis, error, startedMillis, note, noteFailed, background, "", "");
    }

    @TestOnly
    public static SqlRun queued(final long requestId, final PanelId panel, final String connection, final String sql) {
        return queued(requestId, panel, connection, sql, false);
    }

    @TestOnly
    public static SqlRun queued(final long requestId, final PanelId panel, final String connection, final String sql,
            final boolean background) {
        return queued(requestId, panel, connection, sql, background, "", "");
    }

    public static SqlRun queued(final long requestId, final PanelId panel, final String connection, final String sql,
            final boolean background, final String from, final String request) {
        return new SqlRun(requestId, panel, connection, sql, RunStatus.QUEUED, 0, -1L, false, 0L, 0L, 0L, "", 0L, "",
                false, background, from, request);
    }

    public SqlRun withStatus(final RunStatus newStatus) {
        return new SqlRun(requestId, panel, connection, sql, newStatus, rowCount, updateCount, truncated, execMillis,
                fetchMillis, totalMillis, error, startedMillis, note, noteFailed, background, from, request, earlier);
    }

    public SqlRun withProgress(final int rows, final long exec, final long fetch, final long total) {
        return new SqlRun(requestId, panel, connection, sql, RunStatus.RUNNING, rows, updateCount, truncated, exec,
                fetch, total, error, startedMillis, note, noteFailed, background, from, request, earlier);
    }

    public SqlRun completed(final int rows, final long updates, final boolean wasTruncated, final long exec,
            final long fetch, final long total) {
        return new SqlRun(requestId, panel, connection, sql, RunStatus.DONE, rows, updates, wasTruncated, exec, fetch,
                total, error, startedMillis, note, noteFailed, background, from, request, earlier);
    }

    public SqlRun started(final long at) {
        return new SqlRun(requestId, panel, connection, sql, RunStatus.RUNNING, rowCount, updateCount, truncated,
                execMillis, fetchMillis, totalMillis, error, at, note, noteFailed, background, from, request, earlier);
    }

    public SqlRun withNote(final String text, final boolean failed) {
        return new SqlRun(requestId, panel, connection, sql, status, rowCount, updateCount, truncated, execMillis,
                fetchMillis, totalMillis, error, startedMillis, text, failed, background, from, request, earlier);
    }

    public SqlRun failed(final String message, final long total) {
        return new SqlRun(requestId, panel, connection, sql, RunStatus.FAILED, rowCount, updateCount, truncated,
                execMillis, fetchMillis, total, message, startedMillis, note, noteFailed, background, from, request,
                earlier);
    }

    public SqlRun withFrom(final String newFrom) {
        return new SqlRun(requestId, panel, connection, sql, status, rowCount, updateCount, truncated, execMillis,
                fetchMillis, totalMillis, error, startedMillis, note, noteFailed, background, newFrom, request,
                earlier);
    }

    /**
     * This run in the place of {@code previous}, whose request joins {@link #earlier} with the status it ended in; one
     * still active is cancelled by this run. A request keeps its first status there: the later runs of one request are
     * a live plot's.
     */
    public SqlRun replacing(final SqlRun previous) {
        final List<Earlier> requests = new ArrayList<>(previous.earlier);
        if (!previous.request.isEmpty() && requests.stream().noneMatch(e -> e.request().equals(previous.request))) {
            requests.add(new Earlier(previous.request,
                    previous.status.isActive() ? RunStatus.CANCELLED : previous.status));
        }
        return new SqlRun(requestId, panel, connection, sql, status, rowCount, updateCount, truncated, execMillis,
                fetchMillis, totalMillis, error, startedMillis, note, noteFailed, background, from, request,
                requests.subList(Math.max(0, requests.size() - EARLIER_KEPT), requests.size()));
    }

    /** A request whose run a later one replaced, and how that run ended. */
    public record Earlier(String request, RunStatus status) {
        public Earlier {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(status, "status");
        }
    }
}
