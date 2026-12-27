package dev.marregui.comando.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import org.postgresql.PGConnection;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;

import dev.marregui.comando.core.dispatch.Statements;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.ResultText;

/**
 * One connection and the single thread that uses it. A JDBC connection runs one statement at a time,
 * so every run, open, close and health check of a connection is a task on its lane, in order.
 *
 * <p>Cancel crosses threads: {@link Requests} orders it against the start of the statement, so either the run is
 * refused or the caller cancels the running statement. A statement still running {@code abortAfterMillis} after its
 * cancel has its connection aborted, which unblocks a socket read the server ignores.</p>
 *
 * <p>Every call is answered whatever goes wrong: an unchecked exception (the credentials, the driver) fails the call
 * and leaves the connection in use; an {@link Error} fails it, closes the connection, whose protocol it may have left
 * half-way, and is thrown on.</p>
 *
 * <p>The connection is in autocommit, where the PostgreSQL driver reads a statement's whole result into memory before
 * it answers the first row and ignores the fetch size. A run of one SELECT outside a transaction therefore runs in a
 * transaction of its own, which streams its rows and ends with it; anything else keeps autocommit, as some statements
 * refuse a transaction and the user may have begun one. The row cap goes to the driver in both cases.</p>
 *
 * <p>A lane lives while it holds a connection or has work queued: once its last task ends with no connection
 * (closed, lost, never opened), it stops its thread and leaves the adapter, so a closed, removed or renamed
 * connection keeps no thread. A task offered to a stopped lane is refused, and the adapter starts a new lane for
 * it; every task the old lane accepted has ended by then, so a connection's intents keep their order.</p>
 */
final class Lane implements AutoCloseable {

    /** The bound on a table description; the same choice as {@link #QUERY_SECONDS}. */
    static final int DESCRIBE_SECONDS = 60;
    /**
     * The statement timeout of {@link #query}: Claude's runs and the schema loads. Unmeasured, a choice: a call to
     * comando's tools may wait an hour (the timeout {@code ClaudeAdapter} writes into a session's MCP configuration),
     * so this bound, not Claude, ends a statement that runs long. Settled by the longest schema load seen on a user's
     * database.
     */
    static final int QUERY_SECONDS = 60;
    /**
     * Added to a query's statement timeout to bound its socket reads: the driver's cancel may take its own
     * {@code cancelSignalTimeout} (2 s, {@link #driverProperties}) and the server then has to say the statement ended,
     * so a server that answers ends the query by its statement timeout and keeps the connection; only one that stopped
     * answering meets this bound, which breaks the connection.
     */
    static final int QUERY_MARGIN_SECONDS = 5;
    /** How long a close waits for the lane thread to end its task and close the connection. */
    static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(3);

    private static final System.Logger LOG = System.getLogger(Lane.class.getName());
    /** A statement that starts with SELECT; one behind a comment or a WITH is run in autocommit. */
    private static final Pattern SELECT = Pattern.compile("SELECT\\b", Pattern.CASE_INSENSITIVE);

    private final String name;
    private final IntentSink sink;
    private final Requests requests;
    private final DbSettings settings;
    private final ScheduledExecutorService timer;
    private final ExecutorService cancellers;
    private final ExecutorService thread;
    private final Consumer<Lane> onRetired;
    /** The spec the connect uses, from the one a task carries; its result is not kept. */
    private final UnaryOperator<ConnectionSpec> credentials;
    private final int querySeconds;
    private final int describeSeconds;
    /**
     * Held while a cancel is on its way to a streamed run, and by the lane thread to end the run's cancels: a cancel
     * the server gets after that would stop the next statement. The driver bounds the hold, see
     * {@link #QUERY_MARGIN_SECONDS}.
     */
    private final Object cancelFence = new Object();
    /** Written by the lane thread; read by the timer and by the thread that closes the lane. */
    private volatile Running running;
    /** Written by the thread that closes the lane; read by the lane thread before each task and after its login. */
    private volatile boolean closed;
    /**
     * Set when close runs the queued tasks on its own thread: the lane thread is still busy, and owns the connection.
     * Written by the thread that closes the lane; read by the same thread in the tasks it runs and in a second close,
     * and by the lane thread in the task that closes the connection.
     */
    private volatile boolean drained;
    private int pending; // guarded by this: tasks accepted and not yet ended
    private boolean retired; // guarded by this
    private Running streaming; // guarded by cancelFence: the streamed run a cancel may be sent for
    private Connection connection; // lane thread only
    private ConnectionSpec opened; // lane thread only: what the connection was opened for, without its password
    private boolean timeoutRefused; // lane thread only: the connection's driver takes no network timeout

    Lane(final String name,
         final IntentSink sink,
         final Requests requests,
         final DbSettings settings,
         final ScheduledExecutorService timer,
         final ExecutorService cancellers,
         final Consumer<Lane> onRetired,
         final UnaryOperator<ConnectionSpec> credentials) {
        this(name, sink, requests, settings, timer, cancellers, onRetired, credentials, QUERY_SECONDS,
                DESCRIBE_SECONDS);
    }

    /** With other statement timeouts for {@link #query} and {@link #describe}; for tests. */
    Lane(final String name,
         final IntentSink sink,
         final Requests requests,
         final DbSettings settings,
         final ScheduledExecutorService timer,
         final ExecutorService cancellers,
         final Consumer<Lane> onRetired,
         final UnaryOperator<ConnectionSpec> credentials,
         final int querySeconds,
         final int describeSeconds) {
        this.name = name;
        this.sink = sink;
        this.requests = requests;
        this.settings = settings;
        this.timer = timer;
        this.cancellers = cancellers;
        this.onRetired = onRetired;
        this.credentials = credentials;
        this.querySeconds = querySeconds;
        this.describeSeconds = describeSeconds;
        this.thread = Threads.strand("db-" + name);
    }

    /** Cancels the running statement, closes the connection on the lane, stops the thread. Idempotent. */
    @Override
    public void close() {
        beginClose();
        finishClose(System.nanoTime() + CLOSE_WAIT_NANOS);
    }

    /** Queues the connection's open; false when the lane has stopped, as for every method that queues work. */
    boolean open(final ConnectionSpec spec) {
        return work(() -> {
            try {
                ensureOpen(spec);
            } catch (final SQLException | RuntimeException | Error e) {
                sink.dispatch(new Intent.ConnectionFailed(name, message(e)));
                rethrowError(e);
            }
        });
    }

    /** Queues a run of a request {@link Requests#queue queued} before; the lane ends it. */
    boolean execute(final long requestId, final ConnectionSpec spec, final String sql) {
        return work(() -> run(requestId, spec, sql), () -> {
            requests.end(requestId);
            sink.dispatch(new Intent.SqlCancelled(requestId));
        });
    }

    /**
     * Runs {@code sql} on this lane, after the runs already queued; rows come back as text. {@code wanted} is asked
     * when the turn comes: false (the work was overtaken, such as a schema load the user's Disconnect followed) ends
     * it with {@link Overtaken} without opening the connection again.
     */
    boolean query(final ConnectionSpec spec,
                  final String sql,
                  final int maxRows,
                  final CompletableFuture<QueryPort.Rows> out,
                  final BooleanSupplier wanted) {
        final boolean accepted = work(() -> {
            if (out.isDone()) {
                return; // the caller gave up while this waited behind other runs: it must not run later
            }
            if (!wanted.getAsBoolean()) {
                out.completeExceptionally(new Overtaken(name));
                return;
            }
            try {
                ensureOpen(spec);
            } catch (final SQLException | RuntimeException | Error e) {
                failed(out, e);
                return;
            }
            if (closed) { // during the login
                out.completeExceptionally(closing());
                return;
            }
            // the statement timeout's cancel reaches a server that answers; a network timeout bounds one that
            // stopped answering, so it cannot hold the lane, and the next run opens the connection again if the
            // timeout broke it
            final boolean bounded = networkTimeout((querySeconds + QUERY_MARGIN_SECONDS) * 1000);
            try (final Statement st = connection.createStatement()) {
                st.setQueryTimeout(querySeconds);
                st.setMaxRows(rowLimit(maxRows));
                if (!st.execute(sql)) {
                    out.complete(new QueryPort.Rows(List.of(), List.of(), st.getLargeUpdateCount(), false));
                    return;
                }
                try (final ResultSet rs = st.getResultSet()) {
                    out.complete(textRows(rs, maxRows));
                }
            } catch (final SQLException | RuntimeException | Error e) {
                failed(out, e);
            } finally {
                if (bounded) {
                    networkTimeout(0);
                }
            }
        }, () -> out.completeExceptionally(closing()));
        if (accepted && closed) {
            out.completeExceptionally(new IllegalStateException("connection " + name + " is closed"));
        }
        return accepted;
    }

    /**
     * Lists the columns of {@code table}: QuestDB's {@code SHOW COLUMNS} first, then the driver's metadata,
     * whose query QuestDB does not accept.
     */
    boolean describe(final ConnectionSpec spec,
                     final String table,
                     final CompletableFuture<QueryPort.Rows> out,
                     final BooleanSupplier wanted) {
        return work(() -> {
            if (!wanted.getAsBoolean()) {
                out.completeExceptionally(new Overtaken(name));
                return;
            }
            try {
                ensureOpen(spec);
            } catch (final SQLException | RuntimeException | Error e) {
                failed(out, e);
                return;
            }
            if (closed) { // during the login
                out.completeExceptionally(closing());
                return;
            }
            // the statement timeout's cancel reaches a server that answers, and the driver's metadata takes none: a
            // network timeout bounds both steps, so a server that stopped answering cannot hold the lane, and the next
            // run opens the connection again if the timeout broke it
            final boolean bounded = networkTimeout((describeSeconds + QUERY_MARGIN_SECONDS) * 1000);
            try {
                SQLException first;
                try (final Statement st = connection.createStatement()) {
                    st.setQueryTimeout(describeSeconds);
                    try (final ResultSet rs = st.executeQuery("SHOW COLUMNS FROM " + quote(table))) {
                        out.complete(textRows(rs, 10_000)); // a choice: more columns than a table is read for
                        return;
                    }
                } catch (final SQLException e) {
                    first = e;
                }
                try (final ResultSet rs = connection.getMetaData().getColumns(null, null, table, null)) {
                    final List<List<String>> rows = new ArrayList<>();
                    while (rs.next()) {
                        // Arrays.asList, not List.of: a driver may answer SQL NULL for a type or nullability
                        rows.add(Arrays.asList(
                                rs.getString("COLUMN_NAME"), rs.getString("TYPE_NAME"), rs.getString("IS_NULLABLE")));
                    }
                    if (rows.isEmpty()) {
                        out.completeExceptionally(new IllegalStateException(message(first)));
                    } else {
                        out.complete(new QueryPort.Rows(List.of("column", "type", "nullable"), rows, -1L, false));
                    }
                } catch (final SQLException _) {
                    out.completeExceptionally(new IllegalStateException(message(first), first));
                }
            } catch (final RuntimeException | Error e) {
                failed(out, e);
            } finally {
                if (bounded) {
                    networkTimeout(0);
                }
            }
        }, () -> out.completeExceptionally(closing()));
    }

    /** A double-quoted identifier; embedded quotes are doubled. */
    static String quote(final String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    boolean disconnect() {
        return submit(() -> {
            try {
                closeConnection();
            } finally {
                sink.dispatch(new Intent.ConnectionClosed(name));
            }
        });
    }

    void checkHealth() {
        if (running != null) {
            return; // a statement in flight is its own liveness check
        }
        work(() -> {
            if (connection == null) {
                return;
            }
            boolean valid;
            try {
                valid = connection.isValid(5);
            } catch (final SQLException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "validity check failed [connection=" + name + ']', e);
                valid = false;
            }
            if (!valid) {
                loseConnection("validity check failed");
            }
        });
    }

    /**
     * The driver properties of {@code spec}, the one place they are built: the connection test must reach the server
     * the way the lane does, TLS mode included.
     */
    static Properties driverProperties(final ConnectionSpec spec) {
        final Properties props = new Properties();
        props.setProperty("user", spec.user());
        props.setProperty("password", spec.password());
        props.setProperty("ApplicationName", "comando");
        props.setProperty("loginTimeout", "20");
        props.setProperty("tcpKeepAlive", "true");
        props.setProperty("sslmode", spec.sslMode());
        props.setProperty("cancelSignalTimeout", "2");
        return props;
    }

    static String message(final Throwable e) {
        final String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m.strip();
    }

    /**
     * The first half of {@link #close}, which returns at once: cancels the running statement, arming its abort, and
     * queues the connection's close behind the queued tasks. Idempotent. Closing many lanes, each begins first, so that
     * their statements are cancelled together and the waits of {@link #finishClose} overlap.
     */
    void beginClose() {
        if (closed) {
            return;
        }
        closed = true;
        final Running r = running;
        if (r != null) {
            requests.cancel(r.requestId());
        }
        // the connection is the lane thread's: closed there, never by the tasks drained below on this thread
        submit(() -> {
            if (!drained) {
                closeConnection();
            }
        });
        thread.shutdown();
    }

    /**
     * The second half of {@link #close}: waits for the lane thread until {@code deadlineNanos}
     * ({@link System#nanoTime}); past it, the tasks still queued are run on the caller as closed. Begins the close
     * first when nobody has.
     */
    void finishClose(final long deadlineNanos) {
        beginClose();
        if (drained) {
            return;
        }
        try {
            if (!thread.awaitTermination(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                // the tasks still queued are run here as closed: each answers its caller, none runs its statement
                drained = true;
                thread.shutdownNow().forEach(Runnable::run);
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The rows to ask the driver for so that a run which keeps {@code maxRows} can tell there were more: one past
     * them, or no limit the count could pass.
     */
    private static int rowLimit(final int maxRows) {
        return maxRows == Integer.MAX_VALUE ? maxRows : maxRows + 1;
    }

    /** Throws {@code e} on when it is an {@link Error}: its caller was answered, and the thread's handler logs it. */
    private static void rethrowError(final Throwable e) {
        if (e instanceof final Error error) {
            throw error;
        }
    }

    private static QueryPort.Rows textRows(final ResultSet rs, final int maxRows) throws SQLException {
        final ColumnarResult r = ColumnarResult.of(-1L, rs.getMetaData());
        boolean truncated = false;
        while (rs.next()) {
            if (r.rowCount() == maxRows) {
                truncated = true;
                break;
            }
            r.append(rs);
        }
        return new QueryPort.Rows(ResultText.columns(r), ResultText.rows(r, r.rowCount()), -1L, truncated);
    }

    /** About what the row takes in memory: 8 bytes a cell, and a text's characters with its two object headers. */
    private static long bytes(final ColumnarResult result, final int row) {
        long bytes = 8L * result.columnCount();
        for (int c = 0; c < result.columnCount(); c++) {
            if (result.kind(c) == ColumnKind.TEXT && !result.isNull(row, c)) {
                bytes += 40L + result.getText(row, c).length();
            }
        }
        return bytes;
    }

    private static boolean isConnectionError(final SQLException e) {
        final String state = e.getSQLState();
        return state != null && state.startsWith("08");
    }

    /**
     * Whether a connection opened for {@code b} serves {@code a}: the same server, database, user and TLS mode. Another
     * password or production flag changes nothing of a login already made.
     */
    private static boolean sameLogin(final ConnectionSpec a, final ConnectionSpec b) {
        return a.sameTarget(b) && a.sslMode().equals(b.sslMode());
    }

    private static long millisSince(final long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    /** Fails {@code out} with {@code e}; an {@link Error} also costs the connection, and is thrown on. */
    private void failed(final CompletableFuture<?> out, final Throwable e) {
        out.completeExceptionally(e instanceof SQLException ? new IllegalStateException(message(e), e) : e);
        if (e instanceof Error) {
            loseConnection(message(e));
        }
        rethrowError(e);
    }

    /** Closes the connection, when there is one, and tells it as lost. */
    private void loseConnection(final String reason) {
        if (connection != null) {
            try {
                closeConnection();
            } finally {
                sink.dispatch(new Intent.ConnectionLost(name, reason));
            }
        }
    }

    /** Sets the connection's network timeout, 0 for none; false when the driver does not take one. */
    private boolean networkTimeout(final int millis) {
        try {
            connection.setNetworkTimeout(Runnable::run, millis);
            return true;
        } catch (final SQLException | RuntimeException e) {
            // a refused reset is not told: the timeout it would lift has broken the connection, and the query failed
            if (millis > 0 && !timeoutRefused) {
                timeoutRefused = true;
                LOG.log(System.Logger.Level.WARNING, "network timeout refused, a server that stops answering holds"
                        + " the connection [connection=" + name + ", millis=" + millis + ']', e);
            }
            return false;
        }
    }

    /** Queues work that runs only while the lane is open: once it closes, a queued task does nothing. */
    private boolean work(final Runnable task) {
        return work(task, () -> {
        });
    }

    /**
     * Queues work that runs only while the lane is open: a task still queued when the lane closes runs {@code
     * whenClosed} instead, so a statement queued before the user quit is not run during the exit.
     */
    private boolean work(final Runnable task, final Runnable whenClosed) {
        return submit(() -> {
            if (closed) {
                whenClosed.run();
            } else {
                task.run();
            }
        });
    }

    private IllegalStateException closing() {
        return new IllegalStateException("connection " + name + " is closing; the statement did not run");
    }

    /**
     * Queues {@code task}; false when the lane has stopped and the caller must use a new lane. A task offered after
     * {@link #close()} is dropped and counts as accepted.
     */
    private synchronized boolean submit(final Runnable task) {
        if (retired) {
            return false;
        }
        pending++;
        try {
            thread.execute(() -> {
                try {
                    task.run();
                } finally {
                    ended();
                }
            });
        } catch (final RejectedExecutionException _) {
            pending--;
            LOG.log(System.Logger.Level.DEBUG, "lane closed, task dropped [connection=" + name + ']');
        }
        return true;
    }

    /** On the lane thread, after each task: the last task to end with no connection stops the lane. */
    private void ended() {
        boolean retire;
        synchronized (this) {
            pending--;
            retire = pending == 0 && connection == null && !closed;
            if (retire) {
                retired = true;
                thread.shutdown();
            }
        }
        if (retire) {
            onRetired.accept(this);
        }
    }

    /**
     * Opens the connection {@code spec} asks for, unless it is open: one opened for another server, user or TLS mode is
     * closed first. The state tells a change only to a connection it holds as open, and a query or an open still under
     * way may have been given the spec of before.
     */
    private void ensureOpen(final ConnectionSpec spec) throws SQLException {
        final boolean held = connection != null; // one the state may show as open, live or broken
        final boolean live = held && !connection.isClosed();
        if (live && sameLogin(spec, opened)) {
            return;
        }
        try {
            if (live) {
                LOG.log(System.Logger.Level.INFO, "connection changed, closing the old one [connection=" + name
                        + ", url=" + opened.jdbcUrl() + ']');
                closeConnection();
            }
            LOG.log(System.Logger.Level.INFO, "connecting [connection=" + name + ", url=" + spec.jdbcUrl() + ']');
            connection = DriverManager.getConnection(spec.jdbcUrl(), driverProperties(credentials.apply(spec)));
            opened = spec.withPassword("");
            timeoutRefused = false;
            connection.setAutoCommit(true);
        } catch (final SQLException | RuntimeException | Error e) {
            LOG.log(System.Logger.Level.WARNING, "cannot connect [connection=" + name + ", sqlState="
                    + (e instanceof final SQLException refused ? refused.getSQLState() : null) + ']', e);
            try {
                closeConnection();
            } finally {
                if (held) { // a query tells no failed connect, and none is open
                    sink.dispatch(new Intent.ConnectionClosed(name));
                }
            }
            throw e;
        }
        sink.dispatch(new Intent.ConnectionOpened(name));
        LOG.log(System.Logger.Level.INFO, "connected [connection=" + name + ']');
    }

    private void run(final long requestId, final ConnectionSpec spec, final String sql) {
        final long startNanos = System.nanoTime();
        try {
            if (requests.isCancelled(requestId)) {
                sink.dispatch(new Intent.SqlCancelled(requestId));
                return;
            }
            try {
                ensureOpen(spec);
            } catch (final SQLException | RuntimeException | Error e) {
                sink.dispatch(new Intent.ConnectionFailed(name, message(e)));
                sink.dispatch(new Intent.SqlFailed(requestId, message(e), millisSince(startNanos)));
                rethrowError(e);
                return;
            }
            runOpened(requestId, sql, startNanos);
        } finally {
            requests.end(requestId);
        }
    }

    /** Runs the statement on the open connection. */
    private void runOpened(final long requestId, final String sql, final long startNanos) {
        Statement st = null;
        boolean streamed = false;
        try {
            streamed = streams(sql);
            if (streamed) {
                connection.setAutoCommit(false);
            }
            st = connection.createStatement();
            st.setQueryTimeout(settings.queryTimeoutSeconds());
            st.setFetchSize(settings.fetchSize());
            st.setMaxRows(rowLimit(settings.maxRows()));
            final Running run = new Running(requestId, st, connection);
            running = run;
            // the lane may have closed during the login; from here on its close sees the run and cancels it
            if (closed || !requests.start(requestId, () -> cancelStatement(run))) {
                sink.dispatch(new Intent.SqlCancelled(requestId));
                return;
            }
            sink.dispatch(new Intent.SqlStarted(requestId));
            if (streamed) {
                stream(run);
            }
            final boolean hasRows = st.execute(sql);
            final long execMillis = millisSince(startNanos);
            if (!hasRows) {
                final long updates = st.getLargeUpdateCount();
                commitStreamed();
                final long totalMillis = millisSince(startNanos);
                sink.dispatch(new Intent.SqlCompleted(requestId, 0, updates, false, execMillis,
                        totalMillis - execMillis, totalMillis));
                reportMoreResults(requestId, st);
                return;
            }
            if (fetch(requestId, st.getResultSet(), startNanos, execMillis)) {
                reportMoreResults(requestId, st);
            }
        } catch (final SQLException | RuntimeException | Error e) {
            stream(null); // the run is over once its cancel landed, as the driver's own cancel has it
            if (requests.isCancelled(requestId)) {
                sink.dispatch(new Intent.SqlCancelled(requestId));
            } else {
                sink.dispatch(new Intent.SqlFailed(requestId, message(e), millisSince(startNanos)));
            }
            if (e instanceof RuntimeException) {
                LOG.log(System.Logger.Level.WARNING, "statement failed outside the server [connection=" + name
                        + ", request=" + requestId + ']', e);
            }
            if (e instanceof Error || e instanceof final SQLException refused && isConnectionError(refused)) {
                loseConnection(message(e));
            }
            rethrowError(e);
        } finally {
            try {
                if (streamed) {
                    endStreamed(); // while the statement still counts as running, so that an ignored cancel aborts it
                }
            } finally {
                running = null; // whatever the end threw: a run left here would keep the health checks off
                if (st != null) {
                    try {
                        st.close();
                    } catch (final SQLException _) {
                        // the statement's connection may be gone; nothing left to release
                    }
                }
            }
        }
    }

    /** Whether {@code sql} is one SELECT and the connection is a PostgreSQL driver's with no transaction open. */
    private boolean streams(final String sql) throws SQLException {
        final List<String> statements = Statements.split(sql);
        return statements.size() == 1
                && SELECT.matcher(statements.getFirst()).lookingAt()
                && connection.isWrapperFor(BaseConnection.class)
                && connection.unwrap(BaseConnection.class).getTransactionState() == TransactionState.IDLE;
    }

    /** Lets cancels through to {@code run}, or to none; waits for one on its way. */
    private void stream(final Running run) {
        synchronized (cancelFence) {
            streaming = run;
        }
    }

    /**
     * Cancels what the run has the server do. The driver's statement sends nothing while a streamed run fetches, only
     * while it executes, so that run's cancel goes through the connection.
     */
    private void sendCancel(final Running r) throws SQLException {
        synchronized (cancelFence) {
            if (streaming == r) {
                r.connection().unwrap(PGConnection.class).cancelQuery();
                return;
            }
        }
        r.statement().cancel();
    }

    /** Commits a streamed SELECT, before it is told as completed: what it wrote (a function's rows) may be refused. */
    private void commitStreamed() throws SQLException {
        if (!connection.getAutoCommit()) {
            stream(null);
            connection.commit();
        }
    }

    /**
     * Puts the connection back in autocommit; a run that did not commit, failed or cancelled, is rolled back. A
     * connection that fails to is lost: kept, it would leave the next write uncommitted.
     */
    private void endStreamed() {
        stream(null);
        if (connection == null) {
            return; // the run lost it
        }
        try {
            connection.rollback();
            connection.setAutoCommit(true);
        } catch (final SQLException | RuntimeException | Error e) {
            LOG.log(System.Logger.Level.WARNING, "cannot end a run's transaction [connection=" + name + ']', e);
            loseConnection(message(e));
            rethrowError(e);
        }
    }

    /**
     * Says so when the text held more than one statement: the driver runs them all and the Results tab shows
     * the first one's result only, which would otherwise pass without a word.
     */
    private void reportMoreResults(final long requestId, final Statement st) {
        int more = 0;
        try {
            while (st.getMoreResults() || st.getLargeUpdateCount() != -1) {
                more++;
            }
        } catch (final SQLException e) {
            sink.dispatch(new Intent.SqlWarning(requestId, true,
                    "statement " + (more + 2) + " of the block failed: " + message(e)));
            return;
        }
        if (more > 0) {
            sink.dispatch(new Intent.SqlWarning(requestId, false,
                    (more + 1) + " statements ran; this is the first one's result"));
        }
    }

    /** Fetches every row into the result; false when the run was cancelled on the way. */
    private boolean fetch(final long requestId, final ResultSet rs, final long startNanos, final long execMillis)
            throws SQLException {
        try (rs) {
            final ColumnarResult result = ColumnarResult.of(requestId, rs.getMetaData());
            requests.publish(result);
            int batch = 100;
            int rows = 0;
            long bytes = 0L;
            boolean truncated = false;
            final long fetchStartNanos = System.nanoTime();
            while (rs.next()) {
                if (rows == settings.maxRows() || bytes >= settings.maxBytes()) {
                    truncated = true;
                    break;
                }
                result.append(rs);
                bytes += bytes(result, rows);
                rows++;
                final boolean told = rows % batch == 0;
                // before each round trip too: a cancel that reaches the server between two of them stops nothing
                if ((told || rows % settings.fetchSize() == 0) && requests.isCancelled(requestId)) {
                    sink.dispatch(new Intent.SqlCancelled(requestId));
                    return false;
                }
                if (told) {
                    batch = Math.min(batch * 2, 50_000);
                    sink.dispatch(new Intent.SqlRows(requestId, rows, execMillis, millisSince(fetchStartNanos),
                            millisSince(startNanos)));
                }
            }
            commitStreamed();
            final long totalMillis = millisSince(startNanos);
            sink.dispatch(new Intent.SqlCompleted(requestId, rows, -1L, truncated, execMillis,
                    millisSince(fetchStartNanos), totalMillis));
            return true;
        }
    }

    /**
     * Sends the driver's cancel off the caller's thread (pgjdbc waits for the server to close the cancel
     * socket) and arms the abort that unblocks a statement the server does not stop.
     */
    private void cancelStatement(final Running r) {
        timer.schedule(() -> abortIfStillRunning(r), settings.abortAfterMillis(), TimeUnit.MILLISECONDS);
        try {
            cancellers.execute(() -> {
                try {
                    sendCancel(r);
                } catch (final SQLException e) {
                    LOG.log(System.Logger.Level.WARNING, "cancel failed [connection=" + name
                            + ", request=" + r.requestId() + ']', e);
                }
            });
        } catch (final RejectedExecutionException _) {
            LOG.log(System.Logger.Level.DEBUG, "adapter closed, cancel left to the abort [connection=" + name + ']');
        }
    }

    private void abortIfStillRunning(final Running r) {
        final Running now = running;
        if (now == null || now.requestId() != r.requestId()) {
            return;
        }
        LOG.log(System.Logger.Level.WARNING, "statement ignored cancel, aborting connection [connection=" + name
                + ", request=" + r.requestId() + ']');
        try {
            now.connection().abort(Runnable::run);
        } catch (final SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "abort failed [connection=" + name + ']', e);
        }
    }

    /** Closes the connection, when there is one; an {@link Error} is thrown on, so the close is told in a finally. */
    private void closeConnection() {
        final Connection c = connection;
        connection = null;
        if (c != null) {
            try {
                c.close();
            } catch (final SQLException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "close failed [connection=" + name + ']', e);
            }
        }
    }

    /** Work the connection's close, removal or change overtook before its turn came: it did not run. */
    static final class Overtaken extends IllegalStateException {
        Overtaken(final String connection) {
            super("connection " + connection + " was closed or changed before this ran");
        }
    }

    /** The statement the lane runs now. */
    private record Running(long requestId, Statement statement, Connection connection) {
    }
}
