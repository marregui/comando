package dev.marregui.comando.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import org.postgresql.PGConnection;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;
import org.postgresql.util.PSQLState;

import dev.marregui.comando.core.dispatch.Statements;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.ResultText;
import dev.marregui.comando.core.state.Notice;

/**
 * One connection and the single thread that uses it. A JDBC connection runs one statement at a time,
 * so every run, open, close and health check of a connection is a task on its lane, in order.
 *
 * <p>Cancel crosses threads: {@link Requests} orders it against the start of the statement, so either the run is
 * refused or the caller cancels the running statement. A statement still running {@code abortAfterMillis} after its
 * cancel has its connection aborted, which unblocks a socket read the server ignores. A cancel during the login made
 * for a run ends that login, see {@link Login}, and the next task logs in anew.</p>
 *
 * <p>Every call is answered whatever goes wrong: an unchecked exception (the credentials, the driver) fails the call
 * and leaves the connection in use; an {@link Error} fails it, closes the connection, whose protocol it may have left
 * half-way, and is thrown on. What the clean-up after it throws is logged and attached to it.</p>
 *
 * <p>The connection is in autocommit, where the PostgreSQL driver, outside a transaction, reads a statement's whole
 * result into memory before it answers the first row and ignores the fetch size. A run of one query ({@link #QUERY})
 * therefore runs in a transaction of its own, which streams its rows and ends with it, or in the one the user began,
 * where they stream too; anything else keeps autocommit, as some statements refuse a transaction. The row cap goes to
 * the driver in every case; the cap in bytes bounds what is read only where the rows stream.</p>
 *
 * <p>A PostgreSQL server ends a transaction in which a statement fails: it refuses every one after it and answers a
 * commit by rolling back. So a description, a schema load and an agent's statement run behind a savepoint while the
 * user has a transaction open, and their failure goes back to there; an agent's that would end the transaction is
 * refused. QuestDB has no savepoints and drops what the transaction wrote before a statement that fails: there an agent
 * is refused, and a schema load waits for the transaction's end, the newest one only. A server that is neither (cdb)
 * is asked as it is.</p>
 *
 * <p>The end of a transaction is told as what the server did: a commit it answers with a rollback, one that kept only
 * part of the transaction, and the end of a transaction that was lost with its connection are told as failed.</p>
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
     * {@link #CANCEL_SIGNAL_SECONDS} and the server then has to say the statement ended,
     * so a server that answers ends the query by its statement timeout and keeps the connection; only one that stopped
     * answering meets this bound, which breaks the connection.
     */
    static final int QUERY_MARGIN_SECONDS = 5;
    /**
     * The pause before a cancel is sent again to a run that has not ended: one sent before the driver, or the server,
     * has the statement is dropped. A choice: short beside {@code abortAfterMillis} (2 s by default), which ends it.
     */
    static final long CANCEL_AGAIN_MILLIS = 100L;
    /**
     * How long a close waits for the lane thread to end its task and close the connection. A choice, not measured:
     * longer than {@code abortAfterMillis} (2 s by default), so that a statement which ignores its cancel is aborted
     * within it, and short, as the user's quit waits for it. A login the close ended may outlast it, in the name
     * service say, and is then closed as it ends.
     */
    static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(3);

    private static final System.Logger LOG = System.getLogger(Lane.class.getName());
    /**
     * The first word of a statement that answers rows and that a transaction never refuses. The others that answer rows
     * (EXPLAIN, SHOW, a write's RETURNING) run in autocommit, as all that is not a query does.
     */
    private static final Pattern QUERY = Pattern.compile("(?:SELECT|WITH|VALUES|TABLE)\\b", Pattern.CASE_INSENSITIVE);
    /** The first word of a statement that commits a transaction, or the first half of a commit in two phases. */
    private static final Pattern COMMIT = Pattern.compile("(?:COMMIT(?! PREPARED)|END|PREPARE TRANSACTION)\\b",
            Pattern.CASE_INSENSITIVE);
    /** The first words of a statement that ends a transaction by undoing it; going back to a savepoint does not. */
    private static final Pattern ROLLBACK = Pattern.compile(
            "(?:ROLLBACK(?! PREPARED|(?: WORK| TRANSACTION)? TO)|ABORT)\\b", Pattern.CASE_INSENSITIVE);
    /** The first word of a statement that begins a transaction. */
    private static final Pattern BEGIN = Pattern.compile("(?:BEGIN|START)\\b", Pattern.CASE_INSENSITIVE);
    /** The first words of a statement that begins or ends a transaction, or changes its savepoints. */
    private static final Pattern CONTROL = Pattern.compile(
            "(?:BEGIN|START|COMMIT|END|ROLLBACK|ABORT|SAVEPOINT|RELEASE|PREPARE TRANSACTION)\\b",
            Pattern.CASE_INSENSITIVE);
    /**
     * The first words of a statement that begins a transaction or sets something in it, and so can run again. A
     * snapshot the user names is theirs to keep, and may not be there to name again.
     */
    private static final Pattern OPENING = Pattern.compile(
            "(?:BEGIN|START|SET(?!(?: SESSION)? TRANSACTION SNAPSHOT))\\b", Pattern.CASE_INSENSITIVE);
    /** The first words of a statement that ends a transaction and begins the next one with its characteristics. */
    private static final Pattern CHAIN = Pattern.compile(
            "(?:COMMIT|END|ROLLBACK|ABORT)(?: WORK| TRANSACTION)? AND CHAIN\\b", Pattern.CASE_INSENSITIVE);
    /** The savepoint of a query or a description; one of the user's own of that name is only hidden while it is set. */
    private static final String SAVEPOINT = "comando_question";
    /** How often the savepoint's end is tried. A choice: a cancel stops one statement, and a question gets few. */
    private static final int RELEASES = 3;
    /**
     * How long a server may take to answer a health check before its connection is told lost. A choice, not measured:
     * the lane's next task waits behind the check. Settled by the slowest answer seen of a server that was up.
     */
    private static final int HEALTH_SECONDS = 5;
    /**
     * The driver's bound on a login. A choice, not measured: a login through a tunnel or to a server that starts is
     * slow, and the lane's queue waits for it. Settled by the longest login seen that succeeded.
     */
    private static final int LOGIN_SECONDS = 20;
    /**
     * The driver's bound on sending one cancel. A choice, not measured: no longer than {@code abortAfterMillis} (2 s by
     * default), after which the run's connection is aborted and its cancel serves nothing.
     */
    private static final int CANCEL_SIGNAL_SECONDS = 2;
    /** A tracked cancel gets the query receive margin before the lane must retire the connection. */
    private static final int CANCEL_RECEIVE_MILLIS = QUERY_MARGIN_SECONDS * 1000;
    private static final String ROLLED_BACK = "The transaction was rolled back, not committed: a statement in it had"
            + " failed, so the server kept none of its changes";
    private static final String HALF_KEPT = "The commit was sent, but a statement of the transaction had failed:"
            + " QuestDB then drops what was written before that statement, keeps what was written after it, and does"
            + " not say so";
    private static final String LOST = "The connection was lost while the transaction was open: the transaction was not"
            + " committed, and what ran after the loss ran outside it";
    private static final String LOST_UNSURE = "The connection was lost while the transaction was open: the server did"
            + " not say whether it kept the transaction's changes";
    /** The request id of a query or a description, which no request asked for. */
    private static final long NO_REQUEST = -1L;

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
    /**
     * Lane thread only: what begins the user's transaction again, while it only began and set the transaction: the
     * rollback, which chains when the transaction was chained, then what ran since; empty once anything else ran.
     */
    private final List<String> opening = new ArrayList<>();
    /**
     * Guarded by this, as a close that gives up on the lane thread takes them too: the questions that wait for the
     * transaction's end. Those of one schema load at most, a newer load's take their place, see {@link #defer}; a load
     * asks one at a time, or one per table up to {@link DbAdapter#MAX_CATALOGUE_TABLES}.
     */
    private final List<Waiting> deferred = new ArrayList<>();
    /**
     * Written by the lane thread; read by the timer (the health check, the abort, a cancel sent again), by the threads
     * that send the cancels and by the thread that closes the lane.
     */
    private volatile Running running;
    /** Written by the lane; read by cancel and close callers, cancel workers and the abort timer. */
    private volatile Running awaitingDeadline;
    /**
     * The login under way, or the last one. Written by the lane thread; read by the thread that closes the lane and by
     * the one that asks for a disconnect.
     */
    private volatile Login login;
    /**
     * Written by the thread that closes the lane; read by the lane thread (before each task, after a login, between a
     * description's two steps and as a task ends), by the threads that queue a query, and by the thread of a close, in
     * a second one and in the tasks it runs once it gave up on the lane thread.
     */
    private volatile boolean closed;
    /**
     * Set when close gave up on the lane thread and ran the queued tasks on its own. Written by the thread that closes
     * the lane; read by the thread of a second close.
     */
    private volatile boolean drained;
    private int pending; // guarded by this: tasks accepted and not yet ended
    private boolean retired; // guarded by this
    private Running streaming; // guarded by cancelFence: the streamed run a cancel may be sent for
    /** Lane thread only, until the lane is closed and its last task has ended: see {@link #ended}. */
    private Connection connection;
    private ConnectionSpec opened; // lane thread only: what the connection was opened for, without its password
    private boolean timeoutRefused; // lane thread only: the connection's driver takes no network timeout
    private boolean savepoint; // lane thread only: the question that runs has one to go back to
    private boolean postgres; // lane thread only: the server said at login it is PostgreSQL, which has savepoints
    private boolean questDb; // lane thread only: the server said at login it is QuestDB
    private boolean begun; // lane thread only: the last statement left a transaction open
    private boolean agents; // lane thread only: an agent began the open transaction, and the user ran nothing in it
    private boolean committing; // lane thread only: the text that runs commits
    private boolean failedOnQuestDb; // lane thread only: a statement failed since QuestDB last told no transaction
    /**
     * Lane thread only, see {@link #ended}: what to tell the user when they end the transaction that was lost with its
     * connection; null for none. The lane lives on while it is set.
     */
    private String lost;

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
                ensureOpen(spec, new Login(true));
            } catch (final LoginEnded _) {
                // the disconnect that ended it tells the connection closed, and after a close nobody is told
            } catch (final SQLException | RuntimeException | Error e) {
                sink.dispatch(new Intent.ConnectionFailed(name, message(e)));
                rethrowError(e);
            }
        });
    }

    /** Queues a run of a request {@link Requests#queue queued} before; the lane ends it. */
    boolean execute(final long requestId, final ConnectionSpec spec, final String sql) {
        return work(() -> run(requestId, spec, sql), () -> {
            tellCancelled(requestId);
            requests.end(requestId);
        });
    }

    /**
     * Runs {@code sql} on this lane, after the runs already queued; rows come back as text. {@code load} is the schema
     * load the query is part of, null for an agent's. One that is no longer wanted when its turn comes (the user's
     * Disconnect followed it), or whose place a newer load took, ends with {@link Overtaken}, without opening the
     * connection again.
     */
    boolean query(final ConnectionSpec spec,
                  final String sql,
                  final int maxRows,
                  final CompletableFuture<QueryPort.Rows> out,
                  final Load load) {
        final boolean accepted = question(spec, load, out, () -> {
            if (out.isDone()) {
                return; // the caller gave up while this waited behind other runs: it must not run later
            }
            if (load != null && !load.wanted()) {
                out.completeExceptionally(new Overtaken(name));
                return;
            }
            ask(spec, querySeconds, sql, load != null, out, (st, answer) -> {
                final String undone = undone(sql, false);
                st.setMaxRows(rowLimit(maxRows));
                if (!savepoint) {
                    noteOpening(sql);
                }
                final boolean hasRows = st.execute(sql);
                noteChain(sql);
                if (undone != null) {
                    final int after = Statements.split(sql).size() - 1; // they ran: a retry would run them again
                    throw new IllegalStateException(after == 0 ? undone
                            : undone + ". Statements of the text that ran after the commit: " + after);
                }
                if (!hasRows) {
                    answer.complete(new QueryPort.Rows(List.of(), List.of(), st.getLargeUpdateCount(), false));
                    return;
                }
                try (final ResultSet rs = st.getResultSet()) {
                    answer.complete(textRows(rs, maxRows));
                }
            });
        });
        if (accepted && closed) {
            if (out instanceof final QueryFuture direct) {
                direct.failBeforeStart(closing());
            } else {
                out.completeExceptionally(closing());
            }
        }
        return accepted;
    }

    /**
     * Lists the columns of {@code table}: QuestDB's {@code SHOW COLUMNS} first, then the driver's metadata,
     * whose query QuestDB does not accept. {@code load} is as for {@link #query}.
     */
    boolean describe(final ConnectionSpec spec,
                     final String table,
                     final CompletableFuture<QueryPort.Rows> out,
                     final Load load) {
        final String sql = "SHOW COLUMNS FROM " + quote(table);
        return question(spec, load, out, () -> {
            if (load != null && !load.wanted()) {
                out.completeExceptionally(new Overtaken(name));
                return;
            }
            ask(spec, describeSeconds, sql, true, out, (st, answer) -> {
                final SQLException first;
                try (final ResultSet rs = st.executeQuery(sql)) {
                    answer.complete(textRows(rs, 10_000)); // a choice: more columns than a table is read for
                    return;
                } catch (final SQLException e) {
                    if (isQueryCancelled(e) || isConnectionError(e) || broken()) {
                        throw e;
                    }
                    first = e;
                    failedOnQuestDb = questDb;
                }
                if (closed) { // the close may be what stopped the first step
                    answer.completeExceptionally(closing());
                    return;
                }
                backToSavepoint(st);
                try (final ResultSet rs = connection.getMetaData().getColumns(null, null, table, null)) {
                    final List<List<String>> rows = new ArrayList<>();
                    while (rs.next()) {
                        // Arrays.asList, not List.of: a driver may answer SQL NULL for a type or nullability
                        rows.add(Arrays.asList(
                                rs.getString("COLUMN_NAME"), rs.getString("TYPE_NAME"), rs.getString("IS_NULLABLE")));
                    }
                    if (rows.isEmpty()) {
                        answer.completeExceptionally(new IllegalStateException(message(first)));
                    } else {
                        answer.complete(
                                new QueryPort.Rows(List.of("column", "type", "nullable"), rows, -1L, false));
                    }
                } catch (final SQLException e) {
                    if (isQueryCancelled(e) || isConnectionError(e)) {
                        e.addSuppressed(first);
                        throw e;
                    }
                    answer.completeExceptionally(new IllegalStateException(message(first), first));
                }
            });
        });
    }

    /** A double-quoted identifier; embedded quotes are doubled. */
    static String quote(final String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    /** Queues the connection's close, and ends the login of an open under way: nobody waits for that one now. */
    boolean disconnect() {
        final Login l = login;
        final boolean queued = work(() -> {
            final Throwable untold = cleanUp(null, this::tellOpenTransaction);
            final Throwable failure = cleanUp(untold, this::closeConnection);
            lost = null; // the user closed what a commit could be meant for
            sink.dispatch(new Intent.ConnectionClosed(name));
            rethrowError(failure);
        }, () -> sink.dispatch(new Intent.ConnectionClosed(name))); // the lane's last task closes it
        if (l != null && l.open) {
            l.end(); // after the close is queued: the lane stops once it has no work
        }
        return queued;
    }

    void checkHealth() {
        if (running != null) {
            return; // a statement in flight is its own liveness check
        }
        work(() -> {
            if (connection == null) {
                return;
            }
            final boolean valid;
            try {
                valid = connection.isValid(HEALTH_SECONDS);
            } catch (final SQLException | RuntimeException | Error e) {
                LOG.log(System.Logger.Level.WARNING, "validity check failed [connection=" + name + ']', e);
                rethrowError(cleanUp(e, () -> loseConnection("validity check failed")));
                return;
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
        props.setProperty("loginTimeout", Integer.toString(LOGIN_SECONDS));
        props.setProperty("connectExecutor", LoginThread.class.getName());
        props.setProperty("tcpKeepAlive", "true");
        props.setProperty("sslmode", spec.sslMode());
        props.setProperty("cancelSignalTimeout", Integer.toString(CANCEL_SIGNAL_SECONDS));
        props.setProperty("socketFactory", CancelSockets.class.getName());
        return props;
    }

    static String message(final Throwable e) {
        final String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m.strip();
    }

    /**
     * The first half of {@link #close}, which returns at once: ends the login under way, cancels the running statement,
     * arming its abort, and queues the connection's close behind the queued tasks. Idempotent. Closing many lanes, each
     * begins first, so that their statements are cancelled together and the waits of {@link #finishClose} overlap.
     */
    void beginClose() {
        if (closed) {
            return;
        }
        closed = true;
        final Login l = login; // read after closed is written, as the lane writes login before it reads closed
        if (l != null) {
            l.end();
        }
        final Running r = running;
        if (r != null) {
            if (r.requestId() == NO_REQUEST) {
                cancelStatement(r);
            } else {
                requests.cancel(r.requestId());
            }
        }
        work(() -> {
            // the last task of a closed lane closes the connection as it ends: this one, when none is left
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

    /** What the server said of itself at login; nothing for a driver that is not PostgreSQL's. */
    private static Map<String, String> reported(final Connection connection) throws SQLException {
        return connection.isWrapperFor(PGConnection.class)
                ? connection.unwrap(PGConnection.class).getParameterStatuses() : Map.of();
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

    /** The index of the statement's first word, past the empty statements before it, which run nothing. */
    private static int firstWord(final String sql) {
        int i = nextWord(sql, 0);
        while (i < sql.length() && sql.charAt(i) == ';') {
            i = nextWord(sql, i + 1);
        }
        return i;
    }

    /** The index of the first word from {@code from} on, past blanks, comments and opening parentheses. */
    private static int nextWord(final String sql, final int from) {
        int i = from;
        while (i < sql.length()) {
            final char c = sql.charAt(i);
            final int end;
            if (sql.startsWith("--", i)) {
                end = Statements.lineCommentEnd(sql, i);
            } else if (sql.startsWith("/*", i)) {
                end = Statements.blockCommentEnd(sql, i);
            } else if (c == '(' || Character.isWhitespace(c)) {
                end = i + 1;
            } else {
                return i;
            }
            i = end < 0 ? sql.length() : end;
        }
        return i;
    }

    /** Whether the statement's first words, past blanks and comments and with one blank between them, are the ones. */
    private static boolean starts(final Pattern words, final String sql) {
        final StringBuilder start = new StringBuilder();
        int i = firstWord(sql);
        for (int n = 0; n < 4 && i < sql.length() && Character.isLetter(sql.charAt(i)); n++) { // the longest pattern's
            while (i < sql.length() && Character.isJavaIdentifierPart(sql.charAt(i))) {
                start.append(sql.charAt(i++));
            }
            start.append(' ');
            i = nextWord(sql, i);
        }
        return words.matcher(start).lookingAt();
    }

    /** Whether {@code sql} is one statement, and a query. */
    private static boolean isQuery(final String sql) {
        return Statements.split(sql).size() == 1 && starts(QUERY, sql);
    }

    /** Whether a statement of {@code sql} begins or ends a transaction, or changes its savepoints. */
    private static boolean controls(final String sql) {
        return Statements.split(sql).stream().anyMatch(s -> starts(CONTROL, s));
    }

    private static boolean isQueryCancelled(final SQLException e) {
        return PSQLState.QUERY_CANCELED.getState().equals(e.getSQLState());
    }

    /**
     * Runs {@code question} for {@code out} on the connection {@code spec} asks for, as the running statement, so that
     * the lane's close cancels it. With pgjdbc the lane owns the deadline, including for metadata returned by the
     * question. The network timeout also bounds a silent server, including during savepoint setup and cleanup.
     *
     * <p>In an open transaction of a server with savepoints the question runs behind one, given up after it. {@code
     * own} is for a question of comando's, {@code sql} for its text: it leaves nothing to keep, so a transaction the
     * user has only begun is begun again after it, see {@link #beginAgain}.</p>
     */
    private void ask(final ConnectionSpec spec,
                     final int seconds,
                     final String sql,
                     final boolean own,
                     final CompletableFuture<QueryPort.Rows> out,
                     final Question question) {
        boolean bounded = false;
        try {
            ensureOpen(spec, new Login(false));
            bounded = networkTimeout((seconds + QUERY_MARGIN_SECONDS) * 1000);
            try (final Statement st = connection.createStatement()) {
                running = new Running(NO_REQUEST, st, connection);
                // read after running is written, as the close writes closed before it reads running (both volatile): a
                // close from here on finds the statement, one before it is seen here
                if (closed) {
                    out.completeExceptionally(closing());
                    return;
                }
                final PGConnection target = deadlineTarget(seconds);
                if (target == null) {
                    st.setQueryTimeout(seconds);
                }
                savepoint = false;
                final boolean open = transactionState() == TransactionState.OPEN;
                if (open && !agents) {
                    refuse(sql);
                }
                if (open && postgres && !controls(sql)) {
                    st.execute("SAVEPOINT " + SAVEPOINT);
                    savepoint = true;
                }
                final CompletableFuture<QueryPort.Rows> answer = new CompletableFuture<>();
                try {
                    if (!answerQuestion(st, out, question, answer, target, seconds)) {
                        endApart(st, true);
                        return;
                    }
                } catch (final SQLException | RuntimeException e) {
                    failedOnQuestDb = questDb;
                    endApart(st, true);
                    throw e;
                }
                if (!endApart(st, own) && !own) {
                    throw new SQLException("The statement was undone: a cancel came as it ended");
                }
                answer.whenComplete((rows, e) -> { // told once the user's transaction is as they left it
                    if (e == null) {
                        out.complete(rows);
                    } else {
                        out.completeExceptionally(e);
                    }
                });
            }
        } catch (final SQLException | RuntimeException | Error e) {
            failed(out, e);
        } finally {
            running = null;
            if (broken()) {
                loseConnection("the connection broke during a query"); // whose failure was answered without this
            }
            noteTransaction(true);
            if (bounded && connection != null) {
                liftNetworkTimeout();
            }
        }
    }

    private boolean answerQuestion(final Statement st,
                                   final CompletableFuture<QueryPort.Rows> out,
                                   final Question question,
                                   final CompletableFuture<QueryPort.Rows> answer,
                                   final PGConnection target,
                                   final int seconds) throws SQLException {
        final QueryFuture direct = out instanceof final QueryFuture query ? query : null;
        final CancelSend stop = direct != null && target != null ? new CancelSend(target) : null;
        if (direct != null && !direct.start(stop == null ? () -> {} : stop::request)) {
            return false;
        }
        try {
            withDeadline(target, seconds, stop, false, () -> {
                question.ask(st, answer);
                return null;
            }, UnaryOperator.identity());
        } catch (final SQLException e) {
            if (stop != null && isConnectionError(e)) {
                throw new SQLException("The connection was lost before the database answered. Final outcome unknown."
                        + " Check before retrying a write. " + message(e), e.getSQLState(), e);
            }
            throw e;
        }
        return true;
    }

    /** Only pgjdbc's cancel socket gives the lane a receipt. A zero timeout asks for no deadline. */
    private PGConnection deadlineTarget(final int seconds) throws SQLException {
        return seconds > 0 && connection.isWrapperFor(PGConnection.class)
                ? connection.unwrap(PGConnection.class) : null;
    }

    /** Settles a timed operation's cancel sends before the lane uses its connection again. */
    private <T> T withDeadline(final PGConnection target,
                               final int seconds,
                               final CancelSend stop,
                               final boolean streamed,
                               final SqlCall<T> operation,
                               final UnaryOperator<T> beforeRetire) throws SQLException {
        if (target == null) {
            return operation.call();
        }
        final CancelSend expiry = new CancelSend(target);
        ScheduledFuture<?> deadline = null;
        Throwable failure = null;
        T answer = null;
        try {
            deadline = timer.schedule(expiry::request, seconds, TimeUnit.SECONDS);
            answer = operation.call();
        } catch (final SQLException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
            if (!deadlineSettled(stop, expiry, failure)) {
                try {
                    if (failure == null) {
                        answer = beforeRetire.apply(answer);
                    }
                } catch (final RuntimeException | Error e) {
                    failure = e;
                    throw e;
                } finally {
                    retireAfterDeadline(failure, streamed);
                }
            }
        }
        return answer;
    }

    private boolean deadlineSettled(final CancelSend stop, final CancelSend expiry, final Throwable failure) {
        // Both sends share one wait bound: the driver's connect allowance plus the receive allowance.
        final long waitUntilNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(CANCEL_SIGNAL_SECONDS * 1000L + CANCEL_RECEIVE_MILLIS);
        awaitingDeadline = running;
        try {
            final boolean stopSettled = stop == null || stop.settled(failure, waitUntilNanos);
            final boolean expirySettled = expiry.settled(failure, waitUntilNanos);
            return stopSettled && expirySettled;
        } finally {
            awaitingDeadline = null;
        }
    }

    private void retireAfterDeadline(final Throwable failure, final boolean streamed) throws SQLException {
        final boolean question = running.requestId() == NO_REQUEST;
        if (!streamed && !broken()) {
            noteTransaction(question);
        }
        final boolean transactionLost = begun;
        savepoint = false; // no more SQL on this backend, including savepoint cleanup
        final String reason = "could not confirm the end of the cancel request";
        final String message = transactionLost ? reason + ". The open transaction ended with it" : reason;
        rethrowError(cleanUp(failure, () -> loseConnection(message)));
        // A panel run reports the SQL it completed. The connection-loss intent reports the open transaction.
        if (failure == null && transactionLost && question) {
            throw new SQLException(lost);
        }
        if (failure == null && streamed) {
            throw new SQLException("The connection was lost before the streamed result completed");
        }
    }

    /**
     * Throws, with the reason, for a text that may not run in the transaction the user has open: any on QuestDB, whose
     * transaction a failure would cost its rows, and one that ends the transaction or its savepoints on PostgreSQL.
     */
    private void refuse(final String sql) throws SQLException {
        final String open = "The user has a transaction open on connection " + name;
        if (questDb) {
            throw new SQLException(open + ": QuestDB drops what they wrote in it when a later statement fails, so"
                    + " nothing was run. Ask again once they have committed it or rolled it back");
        }
        if (postgres && controls(sql)) {
            throw new SQLException(open + ", which is theirs to end: nothing was run, as the text begins or ends a"
                    + " transaction or changes its savepoints");
        }
    }

    /** Undoes a failed step of the question, so that the next one runs and the user's transaction can commit. */
    private void backToSavepoint(final Statement st) throws SQLException {
        if (savepoint && transactionState() == TransactionState.FAILED) {
            st.execute("ROLLBACK TO SAVEPOINT " + SAVEPOINT);
        }
    }

    /** Keeps {@code sql}, about to run for the user or an agent, while it only opens a transaction. */
    private void noteOpening(final String sql) throws SQLException {
        final boolean opens = Statements.split(sql).stream().allMatch(s -> starts(OPENING, s));
        final boolean idle = transactionState() == TransactionState.IDLE;
        final boolean untouched = idle || !opening.isEmpty();
        if (idle || !opens) {
            opening.clear();
        }
        if (opens && untouched) {
            if (idle) {
                opening.add("ROLLBACK");
            }
            opening.add(sql);
        }
    }

    /**
     * Notes what begins the transaction again that {@code sql} left only begun, by the last statement in it that ended
     * one: that chained the next, or was followed by a BEGIN. Called once it ran: one that did not leaves the user's
     * transaction open, with what they wrote in it. A text with a backslash notes nothing: with
     * standard_conforming_strings off the server ends a literal elsewhere than {@link Statements#split} does.
     */
    private void noteChain(final String sql) {
        if (sql.indexOf('\\') >= 0) {
            return;
        }
        final List<String> all = Statements.split(sql);
        for (int i = all.size() - 1; i >= 0; i--) {
            final boolean chains = starts(CHAIN, all.get(i));
            if (chains || starts(COMMIT, all.get(i)) || starts(ROLLBACK, all.get(i))) {
                final List<String> since = all.subList(i + 1, all.size());
                if (since.stream().allMatch(s -> starts(OPENING, s))
                        && (chains || !since.isEmpty() && starts(BEGIN, since.getFirst()))) {
                    opening.clear();
                    opening.add(chains ? "ROLLBACK AND CHAIN" : "ROLLBACK");
                    opening.addAll(since);
                }
                return;
            }
        }
    }

    /**
     * Leaves the user's transaction as it was before the question, when that left {@code nothing} to keep. What an
     * agent's statement did (rows, a lock, a setting) stays, and the transaction is then no longer only begun. False
     * when it did not stay.
     */
    private boolean endApart(final Statement st, final boolean nothing) {
        if (!savepoint) {
            return true;
        }
        final boolean kept = releaseSavepoint(st);
        if (kept && !nothing) {
            opening.clear();
        } else if (!opening.isEmpty()) {
            beginAgain(st);
        }
        return kept;
    }

    /**
     * Begins the user's transaction again, with what they set in it: the question was its first query, after which the
     * server refuses SET TRANSACTION ISOLATION LEVEL and, from REPEATABLE READ on, shows no later commit. A connection
     * that fails to is lost: kept, it would commit the user's next write alone.
     */
    private void beginAgain(final Statement st) {
        try {
            for (final String sql : opening) {
                st.execute(sql);
            }
        } catch (final SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot begin the transaction again [connection=" + name + ']', e);
            loseConnection(message(e));
        }
    }

    /**
     * Ends the question's savepoint. A cancel meant for the question may stop this instead, which would leave the
     * user's transaction failed: then what the question did is undone, and the savepoint ended after. False when so.
     */
    private boolean releaseSavepoint(final Statement st) {
        for (int attempt = 0; attempt < RELEASES && !broken(); attempt++) {
            try {
                backToSavepoint(st);
                st.execute("RELEASE SAVEPOINT " + SAVEPOINT);
                return attempt == 0;
            } catch (final SQLException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot release the savepoint [connection=" + name + ", attempt="
                        + attempt + ']', e);
            }
        }
        return false;
    }

    /** Fails {@code out} with {@code e}; an {@link Error} is thrown on, and as a broken connection costs it. */
    private void failed(final CompletableFuture<?> out, final Throwable e) {
        out.completeExceptionally(e instanceof SQLException ? new IllegalStateException(message(e), e) : e);
        if (e instanceof Error || e instanceof final SQLException refused && isConnectionError(refused) || broken()) {
            rethrowError(cleanUp(e, () -> loseConnection(message(e))));
        }
    }

    /** Whether the connection held is closed, as the driver leaves one that broke or that the server ended. */
    private boolean broken() {
        try {
            return connection != null && connection.isClosed();
        } catch (final SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot tell whether the connection is closed [connection=" + name
                    + ", cause=" + e.getMessage() + ']');
            return false;
        }
    }

    /** Keeps what the statement that ended, an agent's or the user's, left of a transaction. */
    private void noteTransaction(final boolean agent) {
        committing = false;
        if (connection == null) {
            return;
        }
        try {
            final boolean open = transactionState() != TransactionState.IDLE;
            agents = agent && open && (agents || !begun);
            begun = open;
        } catch (final SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot tell the transaction's state [connection=" + name + ", cause="
                    + e.getMessage() + ']');
        }
    }

    /** Keeps what to tell the user of the transaction that ends with its connection, when one was open. */
    private void noteLost() {
        if (begun) {
            lost = postgres && !committing ? LOST : LOST_UNSURE;
        }
    }

    /**
     * Runs a step of the clean-up after {@code failure}, null for none so far, and answers the failure to go on with:
     * the first one, unless only the step's is an {@link Error}. What the step throws is logged, and the failure not
     * answered is attached to the one that is.
     */
    private Throwable cleanUp(final Throwable failure, final Runnable step) {
        try {
            step.run();
            return failure;
        } catch (final RuntimeException | Error later) {
            LOG.log(System.Logger.Level.WARNING, "clean-up failed [connection=" + name + ']', later);
            if (failure == null || failure == later) {
                return later;
            }
            if (later instanceof Error && !(failure instanceof Error)) {
                later.addSuppressed(failure);
                return later;
            }
            failure.addSuppressed(later);
            return failure;
        }
    }

    /** Closes the connection, when there is one, and tells it as lost. */
    private void loseConnection(final String reason) {
        if (connection != null) {
            noteLost();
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

    /** Lifts the bound of a query that has been answered; an {@link Error} costs the connection, and is thrown on. */
    private void liftNetworkTimeout() {
        try {
            networkTimeout(0);
        } catch (final Error e) {
            rethrowError(cleanUp(e, () -> loseConnection(message(e))));
        }
    }

    /**
     * Queues a question as {@link #work(Runnable, Runnable)} does, whose {@code out} fails when the lane closes first;
     * a schema load's may be {@link #deferred}.
     */
    private boolean question(
            final ConnectionSpec spec,
            final Load load,
            final CompletableFuture<QueryPort.Rows> out,
            final Runnable task
    ) {
        return work(() -> {
            if (load != null && begun && questDb && connection != null && sameLogin(spec, opened)) {
                defer(new Waiting(load, out, task));
            } else {
                task.run();
            }
        }, () -> out.completeExceptionally(closing()));
    }

    /**
     * Has the question wait for the transaction's end. One load waits, the newest: it reads the schema as it is when it
     * runs, so the questions of an older one end with {@link Overtaken}, whichever of the two came first.
     */
    private void defer(final Waiting question) {
        final Load newest;
        final List<Waiting> overtaken;
        synchronized (this) {
            final Load waits = deferred.isEmpty() ? question.load() : deferred.getFirst().load();
            if (waits.number > question.load().number) {
                newest = waits;
                overtaken = List.of(question);
            } else {
                newest = question.load();
                overtaken = waits == newest ? List.of() : List.copyOf(deferred);
                if (waits != newest) {
                    deferred.clear();
                }
                deferred.add(question);
            }
        }
        for (final Waiting older : overtaken) {
            newest.replace(older.load());
            older.out().completeExceptionally(new Overtaken(name));
        }
    }

    /**
     * Runs what waited for the transaction's end, once it ended, its connection is gone or the lane closes. The lane
     * thread and a close that gave up on it may both be here: each question is taken by one of them.
     */
    private void resume() {
        final List<Waiting> due;
        synchronized (this) {
            if (deferred.isEmpty() || !closed && connection != null && begun) {
                return;
            }
            due = List.copyOf(deferred);
            deferred.clear();
        }
        Throwable failure = null;
        for (final Waiting question : due) {
            failure = cleanUp(failure,
                    closed ? () -> question.out().completeExceptionally(closing()) : question.task());
        }
        rethrowError(failure);
    }

    /** Queues work that runs only while the lane is open: once it closes, a queued task does nothing. */
    private boolean work(final Runnable task) {
        return work(task, () -> {
        });
    }

    /**
     * Queues work that runs only while the lane is open: a task still queued when the lane closes runs {@code
     * whenClosed} instead, so a statement queued before the user quit is not run during the exit. One that comes after
     * the close runs {@code whenClosed} on its caller's thread, and counts as accepted.
     */
    private boolean work(final Runnable task, final Runnable whenClosed) {
        try {
            return submit(() -> {
                if (closed) {
                    whenClosed.run();
                } else {
                    task.run();
                }
            });
        } catch (final RejectedExecutionException _) {
            LOG.log(System.Logger.Level.DEBUG, "lane closed, task dropped [connection=" + name + ']');
            whenClosed.run();
            return true;
        }
    }

    private IllegalStateException closing() {
        return new IllegalStateException("connection " + name + " is closing; the statement did not run");
    }

    /**
     * Queues {@code task}; false when the lane has stopped and the caller must use a new lane.
     *
     * @throws RejectedExecutionException when the lane has closed: the task is not queued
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
                    try {
                        resume();
                    } finally {
                        ended();
                    }
                }
            });
        } catch (final RejectedExecutionException e) {
            pending--;
            throw e;
        }
        return true;
    }

    /**
     * After each task, on the thread that ran it. The last task to end with no connection stops the lane, unless the
     * end of a lost transaction is still to be told. The last one of a closed lane closes the connection: the lane
     * thread's, also when it outlived the close's wait (in a login, say), or the closing thread's, when the lane thread
     * had ended its own; the lock hands the connection over.
     */
    private void ended() {
        final boolean last;
        final boolean retire;
        synchronized (this) {
            pending--;
            last = closed && pending == 0;
            retire = !closed && pending == 0 && connection == null && lost == null;
            if (retire) {
                retired = true;
                thread.shutdown();
            }
        }
        if (retire) {
            onRetired.accept(this);
        }
        if (last) {
            cleanUp(null, this::closeConnection); // logged, not thrown: the lane is over, and other lanes close next
        }
    }

    /**
     * Opens the connection {@code spec} asks for, unless it is open: one opened for another server, user or TLS mode is
     * closed first. The state tells a change only to a connection it holds as open, and a query or an open still under
     * way may have been given the spec of before.
     *
     * @throws LoginEnded when {@code attempt} was ended before the login was done
     */
    private void ensureOpen(final ConnectionSpec spec, final Login attempt) throws SQLException {
        final boolean held = connection != null; // one the state may show as open, live or broken
        try {
            final boolean live = held && !connection.isClosed();
            if (live && sameLogin(spec, opened)) {
                return;
            }
            if (live) {
                LOG.log(System.Logger.Level.INFO, "connection changed, closing the old one [connection=" + name
                        + ", url=" + opened.jdbcUrl() + ']');
                tellOpenTransaction();
                closeConnection();
            }
            if (held && !live) {
                noteLost();
            }
            LOG.log(System.Logger.Level.INFO, "connecting [connection=" + name + ", url=" + spec.jdbcUrl() + ']');
            connection = logIn(spec, attempt);
            opened = spec.withPassword("");
            timeoutRefused = false;
            forgetTransaction();
            final Map<String, String> reported = reported(connection);
            postgres = reported.containsKey("IntervalStyle"); // since 8.4; servers of its protocol leave it out
            questDb = reported.containsKey("questdb_version");
            connection.setAutoCommit(true);
        } catch (final SQLException | RuntimeException | Error e) {
            if (e instanceof LoginEnded) {
                LOG.log(System.Logger.Level.INFO, "login ended before it was done [connection=" + name + ']');
            } else {
                LOG.log(System.Logger.Level.WARNING, "cannot connect [connection=" + name + ", sqlState="
                        + (e instanceof final SQLException refused ? refused.getSQLState() : null) + ']', e);
            }
            final Throwable failure = cleanUp(e, this::closeConnection);
            if (held) { // a query tells no failed connect, and none is open
                sink.dispatch(new Intent.ConnectionClosed(name));
            }
            rethrowError(failure);
            throw e;
        }
        sink.dispatch(new Intent.ConnectionOpened(name));
        LOG.log(System.Logger.Level.INFO, "connected [connection=" + name + ']');
    }

    /** Logs in, unless {@code attempt} is ended first; a login that is done just before keeps its connection. */
    private Connection logIn(final ConnectionSpec spec, final Login attempt) throws SQLException {
        login = attempt;
        final Properties properties = driverProperties(credentials.apply(spec));
        // closed is read after login is written: a close from here on finds the login, one before it is seen here
        if (closed || !attempt.begin()) {
            throw new LoginEnded(name);
        }
        try {
            return DriverManager.getConnection(spec.jdbcUrl(), properties);
        } catch (final SQLException | RuntimeException e) {
            if (attempt.done()) {
                throw new LoginEnded(name);
            }
            throw e;
        } finally {
            attempt.done();
        }
    }

    /**
     * Says that the connection, about to be closed for the user's close or change of it, ends a transaction they left
     * open. About no subject: a notice about the connection goes as soon as it opens again, before it is read.
     */
    private void tellOpenTransaction() {
        try {
            if (connection != null && transactionState() != TransactionState.IDLE) {
                sink.dispatch(new Intent.Notify(Notice.Level.WARN, "Connection " + name
                        + " was closed with a transaction open: the server rolls it back", false, ""));
            }
        } catch (final SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot tell an open transaction [connection=" + name + ']', e);
        }
    }

    /** The transaction's state as the server last told it; idle for a driver that is not PostgreSQL's. */
    private TransactionState transactionState() throws SQLException {
        return connection.isWrapperFor(BaseConnection.class)
                ? connection.unwrap(BaseConnection.class).getTransactionState() : TransactionState.IDLE;
    }

    /**
     * What to tell of {@code sql}, about to run, when it begins with a commit the server will answer without an error
     * and not do, or do in part, as a statement of the transaction failed; null for none. JDBC does not pass on the
     * command the server says it ran, and QuestDB tells the failure nowhere. The end of a transaction that was lost
     * with its connection is not sent: it is thrown as the statement's failure, to the user once.
     */
    private String undone(final String sql, final boolean users) throws SQLException {
        final boolean commits = starts(COMMIT, sql);
        final boolean idle = transactionState() == TransactionState.IDLE;
        if (idle && lost != null && (commits || starts(ROLLBACK, sql))) {
            final String told = lost;
            if (users) {
                lost = null;
            }
            throw new SQLException(told);
        }
        if (users && starts(BEGIN, sql)) {
            lost = null;
        }
        committing = Statements.split(sql).stream().anyMatch(s -> starts(COMMIT, s));
        failedOnQuestDb &= !idle;
        if (!commits) {
            return null;
        }
        if (failedOnQuestDb) {
            return HALF_KEPT;
        }
        return transactionAborted() ? ROLLED_BACK : null;
    }

    /**
     * Whether the server refuses every statement until the transaction ends, and so keeps nothing of it. The state it
     * tells does not say so alone: cdb tells a failed statement the same way, runs the next ones and keeps the writes.
     */
    private boolean transactionAborted() throws SQLException {
        if (transactionState() != TransactionState.FAILED) {
            return false;
        }
        try (final Statement st = connection.createStatement()) {
            st.execute("SELECT 1");
            return false;
        } catch (final SQLException e) {
            if (PSQLState.IN_FAILED_SQL_TRANSACTION.getState().equals(e.getSQLState())) {
                return true;
            }
            throw e;
        }
    }

    /** Tells a request cancelled, unless its end was told. */
    private void tellCancelled(final long requestId) {
        if (requests.tell(requestId)) {
            sink.dispatch(new Intent.SqlCancelled(requestId));
        }
    }

    private void run(final long requestId, final ConnectionSpec spec, final String sql) {
        final long startNanos = System.nanoTime();
        try {
            final Login attempt = new Login(false);
            if (!requests.login(requestId, attempt::end)) {
                tellCancelled(requestId);
                return;
            }
            try {
                ensureOpen(spec, attempt);
            } catch (final LoginEnded _) {
                tellCancelled(requestId);
                return;
            } catch (final SQLException | RuntimeException | Error e) {
                sink.dispatch(new Intent.ConnectionFailed(name, message(e)));
                if (requests.tell(requestId)) { // a cancel may have, during the login
                    sink.dispatch(new Intent.SqlFailed(requestId, message(e), millisSince(startNanos)));
                }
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
        Throwable failure = null;
        try {
            streamed = streams(sql);
            if (streamed) {
                connection.setAutoCommit(false);
            }
            st = connection.createStatement();
            final int seconds = settings.queryTimeoutSeconds();
            final PGConnection target = deadlineTarget(seconds);
            if (target == null) {
                st.setQueryTimeout(seconds);
            }
            st.setFetchSize(settings.fetchSize());
            st.setMaxRows(rowLimit(settings.maxRows()));
            final Running run = new Running(requestId, st, connection);
            running = run;
            // the lane may have closed during the login; from here on its close sees the run and cancels it
            if (closed || !requests.start(requestId, () -> cancelStatement(run))) {
                tellCancelled(requestId);
                return;
            }
            sink.dispatch(new Intent.SqlStarted(requestId));
            if (streamed) {
                stream(run);
            }
            final String undone = undone(sql, true);
            noteOpening(sql);
            final boolean cursor = streamed;
            final PanelAnswer answer = withDeadline(target, seconds, null, streamed,
                    () -> executePanel(run, sql, cursor, target != null),
                    rows -> keepBufferedResult(run, sql, startNanos, rows, cursor, undone));
            if (answer == PanelAnswer.ANSWERED) {
                return;
            }
            if (streamed && requests.isCancelled(requestId)) {
                tellCancelled(requestId);
                return;
            }
            final long execMillis = millisSince(startNanos);
            noteChain(sql);
            if (undone != null) {
                if (requests.tell(requestId)) {
                    sink.dispatch(new Intent.SqlFailed(requestId, undone, execMillis));
                }
                reportMoreResults(requestId, st);
                return;
            }
            if (answer == PanelAnswer.UPDATE) {
                final long updates = st.getLargeUpdateCount();
                commitStreamed();
                final long totalMillis = millisSince(startNanos);
                tellCompleted(new Intent.SqlCompleted(requestId, 0, updates, false, execMillis,
                        totalMillis - execMillis, totalMillis));
                reportMoreResults(requestId, st);
                return;
            }
            if (connection == null) {
                resultUnavailable(requestId, startNanos, execMillis, "the connection was retired");
            } else if (fetch(requestId, st.getResultSet(), startNanos, execMillis)) {
                reportMoreResults(requestId, st);
            }
        } catch (final SQLException | RuntimeException | Error e) {
            failure = e;
            failedOnQuestDb = questDb;
            stream(null); // the run is over once its cancel landed, as the driver's own cancel has it
            final boolean cancelled = requests.isCancelled(requestId);
            if (requests.tell(requestId)) {
                sink.dispatch(cancelled ? new Intent.SqlCancelled(requestId)
                        : new Intent.SqlFailed(requestId, message(e), millisSince(startNanos)));
            }
            if (e instanceof RuntimeException) {
                LOG.log(System.Logger.Level.WARNING, "statement failed outside the server [connection=" + name
                        + ", request=" + requestId + ']', e);
            }
            if (e instanceof Error || e instanceof final SQLException refused && isConnectionError(refused)
                    || broken()) {
                failure = cleanUp(e, () -> loseConnection(message(e)));
            }
        } finally {
            if (streamed) {
                // while the statement still counts as running, so that an ignored cancel aborts it
                failure = cleanUp(failure, this::endStreamed);
            }
            running = null; // whatever the end threw: a run left here would keep the health checks off
            if (st != null) {
                final Statement used = st;
                failure = cleanUp(failure, () -> closeStatement(used));
            }
            noteTransaction(false);
            rethrowError(failure);
        }
    }

    private PanelAnswer executePanel(final Running run,
                                     final String sql,
                                     final boolean streamed,
                                     final boolean tracked) throws SQLException {
        final boolean hasRows = run.statement().execute(sql);
        if (tracked && !streamed) {
            // An abort while awaiting a receipt must not erase the transaction state this answer reported.
            noteTransaction(false);
        }
        return hasRows ? PanelAnswer.ROWS : PanelAnswer.UPDATE;
    }

    /** Tries to read the buffered rows before retirement, only when there is no transaction or cursor to protect. */
    private PanelAnswer keepBufferedResult(final Running run,
                                          final String sql,
                                          final long startNanos,
                                          final PanelAnswer answer,
                                          final boolean streamed,
                                          final String undone) {
        if (answer != PanelAnswer.ROWS || streamed || begun || undone != null || broken()
                || !networkTimeout(CANCEL_RECEIVE_MILLIS)) {
            return answer;
        }
        final Statement st = run.statement();
        final long execMillis = millisSince(startNanos);
        try {
            if (fetch(run.requestId(), st.getResultSet(), startNanos, execMillis)) {
                reportMoreResults(run.requestId(), st);
            }
        } catch (final SQLException e) {
            resultUnavailable(run.requestId(), startNanos, execMillis, message(e));
        }
        noteChain(sql);
        return PanelAnswer.ANSWERED;
    }

    /** Reports an executed statement separately from a result the client could not read. */
    private void resultUnavailable(final long requestId, final long startNanos, final long execMillis,
                                   final String reason) {
        final long totalMillis = millisSince(startNanos);
        tellCompleted(new Intent.SqlCompleted(requestId, 0, -1L, false, execMillis,
                totalMillis - execMillis, totalMillis));
        sink.dispatch(new Intent.SqlWarning(requestId, false,
                "The statement completed, but its result could not be read: " + reason));
    }

    /** Tells a run completed as its one end: what fails after it, in the results left or their close, tells none. */
    private void tellCompleted(final Intent.SqlCompleted completed) {
        if (requests.tell(completed.requestId())) {
            sink.dispatch(completed);
        }
    }

    /** Whether {@code sql} is one query and the connection is a PostgreSQL driver's with no transaction open. */
    private boolean streams(final String sql) throws SQLException {
        return isQuery(sql) && connection.isWrapperFor(BaseConnection.class)
                && transactionState() == TransactionState.IDLE;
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

    /** Commits a streamed query, before it is told as completed: what it wrote (a function's rows) may be refused. */
    private void commitStreamed() throws SQLException {
        if (connection != null && !connection.getAutoCommit()) {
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
            rethrowError(cleanUp(e, () -> loseConnection(message(e))));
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
                    tellCancelled(requestId);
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
            tellCompleted(new Intent.SqlCompleted(requestId, rows, -1L, truncated, execMillis,
                    millisSince(fetchStartNanos), totalMillis));
            return true;
        }
    }

    /** Cancels the statement, and arms the abort that unblocks one the server does not stop. */
    private void cancelStatement(final Running r) {
        if (!canCancel(r)) {
            return;
        }
        timer.schedule(() -> abortIfStillRunning(r), settings.abortAfterMillis(), TimeUnit.MILLISECONDS);
        cancelUntilEnded(r, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.abortAfterMillis()));
    }

    /**
     * Sends the driver's cancel off the caller's thread (pgjdbc waits for the server to close the cancel socket), and
     * again every {@link #CANCEL_AGAIN_MILLIS} until the run has ended or its abort is due at {@code abortNanos}: a
     * cancel ahead of its statement is dropped without a word.
     */
    private void cancelUntilEnded(final Running r, final long abortNanos) {
        try {
            cancellers.execute(() -> {
                if (!canCancel(r)) {
                    return;
                }
                try {
                    sendCancel(r);
                    if (abortNanos - System.nanoTime() > 0) {
                        timer.schedule(() -> cancelUntilEnded(r, abortNanos), CANCEL_AGAIN_MILLIS,
                                TimeUnit.MILLISECONDS);
                    }
                } catch (final SQLException e) {
                    LOG.log(System.Logger.Level.WARNING, "cancel failed [connection=" + name
                            + ", request=" + r.requestId() + ']', e);
                } catch (final RejectedExecutionException _) {
                    LOG.log(System.Logger.Level.DEBUG, "adapter closed, cancel not sent again [connection=" + name
                            + ']');
                }
            });
        } catch (final RejectedExecutionException _) {
            LOG.log(System.Logger.Level.DEBUG, "adapter closed, cancel left to the abort [connection=" + name + ']');
        }
    }

    private void abortIfStillRunning(final Running r) {
        if (!canCancel(r)) {
            return;
        }
        LOG.log(System.Logger.Level.WARNING, "statement ignored cancel, aborting connection [connection=" + name
                + ", request=" + r.requestId() + ']');
        try {
            r.connection().abort(Runnable::run);
        } catch (final SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "abort failed [connection=" + name + ']', e);
        }
    }

    /** Closing may end the connection while it waits for a receipt; a panel stop must leave the receipt to settle. */
    private boolean canCancel(final Running r) {
        return running == r && (closed || awaitingDeadline != r);
    }

    /** Forgets the transaction of a connection that ended, whose end is told or kept in {@link #lost} by the caller. */
    private void forgetTransaction() {
        opening.clear();
        begun = false;
        agents = false;
        failedOnQuestDb = false;
    }

    /** Closes the connection, when there is one; an {@link Error} is thrown on, so the close is told in a finally. */
    private void closeConnection() {
        final Connection c = connection;
        connection = null;
        forgetTransaction();
        if (c != null) {
            try {
                c.close();
            } catch (final SQLException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "close failed [connection=" + name + ']', e);
            }
        }
    }

    /** Closes the statement; one whose connection is gone may fail to, and leaves nothing to release. */
    private void closeStatement(final Statement st) {
        try {
            st.close();
        } catch (final SQLException e) {
            LOG.log(System.Logger.Level.DEBUG, "statement close failed [connection=" + name + ']', e);
        }
    }

    /** One cancel send, which the lane settles before using the connection again. */
    private final class CancelSend {

        /** The caller and lane race to claim the send. If the lane wins, no task can send after this SQL. */
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final FutureTask<Boolean> receipt;

        CancelSend(final PGConnection target) {
            receipt = new FutureTask<>(() -> CancelSockets.send(target, CANCEL_RECEIVE_MILLIS));
        }

        private void request() {
            if (claimed.compareAndSet(false, true)) {
                try {
                    cancellers.execute(receipt);
                } catch (final RejectedExecutionException _) {
                    receipt.cancel(false); // the adapter is closing and no packet was sent
                }
            }
        }

        /** True if no cancel was sent or its socket reached EOF. Otherwise the lane must retire the connection. */
        private boolean settled(final Throwable failure, final long waitUntilNanos) {
            if (claimed.compareAndSet(false, true)) {
                return true;
            }
            try {
                return receipt.get(Math.max(0, waitUntilNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (final CancellationException _) {
                return true;
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (final ExecutionException e) {
                final Throwable cause = e.getCause();
                LOG.log(System.Logger.Level.WARNING, "cancel receipt failed [connection=" + name + ']', e);
                if (cause instanceof final Error fatal && failure != null && cause != failure) {
                    fatal.addSuppressed(failure);
                }
                rethrowError(cause);
            } catch (final TimeoutException _) {
                receipt.cancel(false);
            }
            return false;
        }
    }

    /** A login ended by the cancel, the disconnect or the close that no longer wants it. */
    private static final class LoginEnded extends IllegalStateException {
        LoginEnded(final String connection) {
            super("connection " + connection + " is closing; the statement did not run");
        }
    }

    /**
     * One login, which another thread may end. The driver logs in on a thread of its own while the lane thread waits:
     * an interrupt of that wait makes it give up on the login and interrupt its thread, see {@link LoginThread}. The
     * lock keeps the interrupt inside the wait, so that it never meets what the lane thread does next.
     */
    private static final class Login {

        /** Whether it is for the user's open, and not for a statement. */
        private final boolean open;
        private Thread waiting; // guarded by this: the lane thread while it logs in, else null
        private boolean ended; // guarded by this

        Login(final boolean open) {
            this.open = open;
        }

        /** Ends the login under way, or the one about to begin; one that is done is left as it is. */
        synchronized void end() {
            ended = true;
            if (waiting != null) {
                waiting.interrupt();
            }
        }

        /** The lane thread is about to log in; false when the login was ended already. */
        private synchronized boolean begin() {
            if (!ended) {
                waiting = Thread.currentThread();
            }
            return !ended;
        }

        /** The lane thread is done with the login; true when that was ended before. Idempotent. */
        private synchronized boolean done() {
            if (waiting != null && ended) {
                Thread.interrupted(); // the interrupt was for the login only
            }
            waiting = null;
            return ended;
        }
    }

    /** Work that the connection's close, removal or change, or a newer schema load, overtook: it did not run. */
    static final class Overtaken extends IllegalStateException {
        Overtaken(final String connection) {
            super("connection " + connection
                    + " was closed or changed, or its schema asked for again, before this ran");
        }
    }

    /** A load of the connection's schema, which asks one question or several. */
    static final class Load {

        /** The load's place among the adapter's: a later load has a higher one. */
        private final long number;
        private final BooleanSupplier wanted;
        /**
         * Written by the thread that asks for the load, and by the lane thread as the load takes another's place; read
         * by the thread that answers the load's last question.
         */
        private volatile boolean show;

        /** {@code wanted} turns false once the load is overtaken; {@code show} is whether the user is to see it. */
        Load(final long number, final BooleanSupplier wanted, final boolean show) {
            this.number = number;
            this.wanted = wanted;
            this.show = show;
        }

        boolean wanted() {
            return wanted.getAsBoolean();
        }

        boolean show() {
            return show;
        }

        /** Takes the place of {@code older}: what the user asked to see is still shown. */
        private void replace(final Load older) {
            if (older.show && older.wanted()) {
                show = true;
            }
        }
    }

    /** What a query or a description does with its statement: it completes the answer, or throws. */
    @FunctionalInterface
    private interface Question {
        void ask(Statement st, CompletableFuture<QueryPort.Rows> answer) throws SQLException;
    }

    @FunctionalInterface
    private interface SqlCall<T> {
        T call() throws SQLException;
    }

    private enum PanelAnswer {
        ROWS, UPDATE, ANSWERED
    }

    /** A question that waits for the transaction's end, and the future it answers. */
    private record Waiting(Load load, CompletableFuture<QueryPort.Rows> out, Runnable task) {
    }

    /** The statement the lane runs now, for the request of that id or for {@link #NO_REQUEST}. */
    private record Running(long requestId, Statement statement, Connection connection) {
    }
}
