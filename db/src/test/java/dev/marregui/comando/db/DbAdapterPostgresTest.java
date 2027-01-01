package dev.marregui.comando.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultView;
import dev.marregui.comando.core.schema.Schema;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/// [DbAdapter] against PostgreSQL 16 in a container; skipped without Docker.
///
/// - Integer, float, boolean, text, timestamp and null values take their result column kinds.
/// - A cancel returns at once and ends a running statement.
/// - One query, whatever its shape, streams its rows, and leaves a transaction the user began alone.
/// - A cancel stops a SELECT between its first row and its last, a statement it was ahead of, and none after it.
/// - A result stops at its bound in bytes as at its bound in rows.
/// - A query withdrawn while it waits on the lane never runs.
/// - An edit of the connection moves the next statement to the new database, and says when it ended a transaction.
/// - A close stops what runs and keeps what waits from the server; a session the server ended is replaced.
/// - The schema comes from the information schema, a table's columns from the driver's metadata; neither they nor a
///   statement of an agent's end a transaction the user began, and what an agent's statement did in it is kept.
/// - A commit the server answers with a rollback is told as failed, and so is the end of a transaction that was lost
///   with its connection.
@Testcontainers(disabledWithoutDocker = true)
class DbAdapterPostgresTest {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:16-alpine");

    /** The bound on each wait, which a passing test ends early; a choice, generous for a loaded CI runner. */
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static ConnectionSpec spec;
    private final RecordingSink sink = new RecordingSink();
    private final ResultRegistry results = new ResultRegistry();
    private final SchemaRegistry schemas = new SchemaRegistry();
    private DbAdapter db;

    @BeforeAll
    static void spec() {
        spec = new ConnectionSpec("pg", PG.getHost(), PG.getMappedPort(5432), PG.getDatabaseName(), PG.getUsername(),
                PG.getPassword(), false, "disable");
    }

    @BeforeEach
    void setUp() {
        db = new DbAdapter(sink, results, schemas, new DbSettings(0, 1_000, 500, 60, 1_000L));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    /// [DbAdapter#execute] maps PostgreSQL integer, float, boolean, text, timestamp, and null values to their result
    /// kinds, retaining the timestamp's microsecond epoch value.
    @Test
    void typesMapToColumnKinds() {
        db.execute(1L, spec, "SELECT 1::int i, 2.5::float8 d, true b, 'x'::text t, "
                + "TIMESTAMP '2024-01-01 00:00:01' ts, NULL::int n");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
        final ResultView r = results.get(1L);
        assertThat(List.of(r.kind(0), r.kind(1), r.kind(2), r.kind(3), r.kind(4)))
                .containsExactly(ColumnKind.LONG, ColumnKind.DOUBLE, ColumnKind.BOOLEAN, ColumnKind.TEXT,
                        ColumnKind.TIMESTAMP);
        assertThat(r.getMicros(0, 4)).isEqualTo(1_704_067_201_000_000L);
        assertThat(r.isNull(0, 5)).isTrue();
    }

    /// A `timestamptz` value, which the driver reports as a plain timestamp, is read as the instant it names, in
    /// microseconds since the epoch; `now()` runs too.
    @Test
    void aTimestampWithTimeZoneIsReadAsItsInstant() {
        db.execute(6L, spec, "SELECT TIMESTAMPTZ '2024-01-01 00:00:01+00' ts, now() n");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 6L, WAIT);
        final ResultView r = results.get(6L);
        assertThat(r.kind(0)).isEqualTo(ColumnKind.TIMESTAMP);
        assertThat(r.getMicros(0, 0)).isEqualTo(1_704_067_201_000_000L);
    }

    /// [DbAdapter#cancel] returns in under a second for `pg_sleep(30)` once the server runs it (it does not wait for
    /// the statement) and publishes the cancellation within ten seconds, so a running PostgreSQL query does not block
    /// the caller.
    @Test
    void cancelStopsASleepingQueryAtOnce() {
        db.execute(2L, spec, "SELECT pg_sleep(30)");
        sink.await(Intent.SqlStarted.class, c -> c.requestId() == 2L, WAIT);
        // started on comando's side; a cancel reaches it once the server runs it
        await("the statement running on the server").atMost(WAIT).until(() -> running("SELECT pg_sleep(30)"));
        final long startNanos = System.nanoTime();
        db.cancel(2L);
        assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofSeconds(1));
        sink.await(Intent.SqlCancelled.class, c -> c.requestId() == 2L, Duration.ofSeconds(15));
        assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofSeconds(10));
    }

    /// A SELECT whose 700th row fails, fetched 500 rows at a time, fails with its first rows already in the result:
    /// the rows are read as the server sends them, not once it sent them all. The next statement runs in autocommit.
    @Test
    void oneSelectStreamsItsRows() throws Exception {
        db.execute(10L, spec, "SELECT 1 / (700 - x) v FROM generate_series(1, 900) x");
        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 10L, WAIT);

        final ResultView partial = results.get(10L);
        assertThat(partial).as("the rows before the failure").isNotNull();
        assertThat(partial.rowCount()).isBetween(500, 699);
        db.execute(11L, spec, "VACUUM");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 11L, WAIT); // refused inside a transaction
    }

    /// A SELECT inside a transaction the user began neither commits nor ends it: the ROLLBACK after it still undoes the
    /// insert before it.
    @Test
    void aSelectInsideTheUsersTransactionLeavesItOpen() throws Exception {
        db.query(spec, "CREATE TABLE IF NOT EXISTS begun (id int)", 1).get(30, TimeUnit.SECONDS);
        final List<String> block = List.of("BEGIN", "INSERT INTO begun VALUES (1)", "SELECT * FROM begun", "ROLLBACK");
        for (int i = 0; i < block.size(); i++) {
            db.execute(20L + i, spec, block.get(i));
        }
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 23L, WAIT);

        assertThat(results.get(22L).rowCount()).isEqualTo(1);
        assertThat(db.query(spec, "SELECT count(*) FROM begun", 1).get(30, TimeUnit.SECONDS).rows())
                .containsExactly(List.of("0"));
    }

    /// A SELECT cancelled while the server works on its second 500 rows (2.5 s, past the 1 s that aborts a
    /// connection) ends as cancelled, and the connection stays the same session of the server.
    @Test
    void aCancelStopsASelectThatIsStreaming() throws Exception {
        final String slow = "SELECT x, pg_sleep(0.005) FROM generate_series(1, 100000) x";
        final String session = backend();
        db.execute(30L, spec, slow);
        await("the first rows").atMost(WAIT)
                .until(() -> results.get(30L) != null && results.get(30L).rowCount() == 500);
        await("the next rows under way").atMost(WAIT).until(() -> running(slow));
        db.cancel(30L);
        sink.await(Intent.SqlCancelled.class, c -> c.requestId() == 30L, WAIT);

        assertThat(backend()).isEqualTo(session);
    }

    /// A cancel sent 0.2 s before its SELECT ends, and held back 0.5 s by a proxy, does not stop the statement after
    /// the SELECT, which takes a second in autocommit.
    @Test
    void aCancelNeverReachesTheNextStatement() throws Exception {
        final Duration hold = Duration.ofMillis(500);
        final String select = "SELECT x, pg_sleep(0.002) FROM generate_series(1, 600) x";
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(0, 1_000, 500, 60, 20_000L));
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), hold)) {
            final ConnectionSpec held = new ConnectionSpec("held", "127.0.0.1", proxy.port(), spec.database(),
                    spec.user(), spec.password(), false, "disable");
            db.execute(100L, held, select);
            db.execute(101L, held, "DO $$ BEGIN PERFORM pg_sleep(1); END $$");
            await("the first rows").atMost(WAIT)
                    .until(() -> results.get(100L) != null && results.get(100L).rowCount() == 500);
            db.cancel(100L);
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 101L, WAIT);

            assertThat(proxy.cancels()).as("the cancel went through the proxy").isEqualTo(1);
        }
    }

    /// With 100 kB allowed, rows of 10,000 characters stop at the tenth and the run says it was cut short.
    @Test
    void aResultStopsAtItsBytes() {
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(0, 1_000, 100_000L, 500, 60, 1_000L));
        db.execute(40L, spec, "SELECT repeat('x', 10000) t FROM generate_series(1, 50)");
        final Intent.SqlCompleted done = sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 40L, WAIT);
        assertThat(done.truncated()).isTrue();
        assertThat(done.rows()).isEqualTo(10);
        assertThat(results.get(40L).rowCount()).isEqualTo(10);
    }

    /// Every shape of one query streams as a plain SELECT does: behind a comment, in parentheses or after a WITH, the
    /// rows before a failure at the 700th are in the result.
    @Test
    void everyShapeOfAQueryStreamsItsRows() {
        final String select = "SELECT 1 / (700 - x) v FROM generate_series(1, 900) x";
        final List<String> shapes = List.of("-- a line\n" + select, "/* a /* nested */ block */ " + select,
                "(" + select + ")", "WITH s AS (" + select + ") SELECT v FROM s", "with s as (" + select + ") table s");
        for (int i = 0; i < shapes.size(); i++) {
            final long id = 50L + i;
            db.execute(id, spec, shapes.get(i));
            sink.await(Intent.SqlFailed.class, f -> f.requestId() == id, WAIT);

            assertThat(results.get(id)).as(shapes.get(i)).isNotNull();
            assertThat(results.get(id).rowCount()).as(shapes.get(i)).isBetween(500, 699);
        }
    }

    /// A WITH that writes is committed, as it was in autocommit: another session sees its row.
    @Test
    void aWithThatWritesIsCommitted() throws Exception {
        elsewhere("CREATE TABLE written (id int)");
        db.execute(60L, spec, "WITH w AS (INSERT INTO written VALUES (1) RETURNING id) SELECT id FROM w");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 60L, WAIT);

        assertThat(elsewhere("SELECT count(*) FROM written")).isEqualTo("1");
    }

    /// A query in a transaction the user began streams too: the rows before a failure at the 700th are in the result.
    @Test
    void aQueryInTheUsersTransactionStreamsItsRows() {
        db.execute(70L, spec, "BEGIN");
        db.execute(71L, spec, "SELECT 1 / (700 - x) v FROM generate_series(1, 900) x");
        db.execute(72L, spec, "ROLLBACK");
        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 71L, WAIT);

        assertThat(results.get(71L)).isNotNull();
        assertThat(results.get(71L).rowCount()).isBetween(500, 699);
    }

    /// Where rows do not stream, as in a text of two statements, the server is asked for no more than the rows kept and
    /// one: a query that would fail at its 5,000th row completes, cut short.
    @Test
    void theRowLimitHoldsOnTheServerWhereRowsDoNotStream() {
        db.execute(73L, spec, "SELECT 1 / (5000 - x) v FROM generate_series(1, 9000) x; SELECT 1");
        final Intent.SqlCompleted done = sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 73L, WAIT);

        assertThat(done.truncated()).isTrue();
        assertThat(done.rows()).isEqualTo(1_000);
    }

    /// The connection is saved for another database while its first login is under way: what comes next runs in that
    /// database, and the server's session in the old one ends.
    @Test
    void aStatementAfterAnEditWhileConnectingRunsInTheNewDatabase() throws Exception {
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(0, 1_000, 500, 60, 1_000L), s -> {
            connecting.countDown();
            await("the edit").atMost(WAIT).until(() -> go.getCount() == 0);
            return s;
        });
        final CompletableFuture<QueryPort.Rows> first = db.query(spec, "SELECT pg_backend_pid()", 1);
        assertThat(connecting.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        final CompletableFuture<QueryPort.Rows> next = db.query(edited(), "SELECT current_database()", 1);
        go.countDown();

        assertMoved(cell(first), next);
    }

    /// The same edit while the connection is idle.
    @Test
    void aStatementAfterAnEditWhileIdleRunsInTheNewDatabase() throws Exception {
        final String session = backend();

        assertMoved(session, db.query(edited(), "SELECT current_database()", 1));
    }

    /// The connection is saved for another database while a transaction is open: the server rolls it back, and the user
    /// is told.
    @Test
    void anEditDuringATransactionRollsItBackAndSaysSo() throws Exception {
        elsewhere("CREATE TABLE moved (id int)");
        db.execute(80L, spec, "BEGIN");
        db.execute(81L, spec, "INSERT INTO moved VALUES (1)");
        cell(db.query(edited(), "SELECT 1", 1));

        assertThat(sink.of(Intent.Notify.class)).singleElement()
                .satisfies(n -> assertThat(n.text()).contains("pg", "transaction"));
        assertThat(elsewhere("SELECT count(*) FROM moved")).isEqualTo("0");
    }

    /// The user quits while a statement runs and a write waits behind it: the running one is cancelled, both are told
    /// cancelled, and the write never reaches the table.
    @Test
    void aWriteWaitingWhenTheAdapterClosesNeverRuns() throws Exception {
        final String slow = "SELECT pg_sleep(29)";
        elsewhere("CREATE TABLE refused (id int)");
        db.execute(90L, spec, slow);
        db.execute(91L, spec, "INSERT INTO refused VALUES (1)");
        await("the statement running on the server").atMost(WAIT).until(() -> running(slow));
        db.close();

        assertThat(sink.of(Intent.SqlCancelled.class)).extracting(Intent.SqlCancelled::requestId)
                .containsExactly(90L, 91L);
        assertThat(elsewhere("SELECT count(*) FROM refused")).isEqualTo("0");
    }

    /// The user quits while an agent's query runs: the server stops it at once.
    @Test
    void aQuitStopsAnAgentsQueryOnTheServer() {
        final String slow = "SELECT pg_sleep(28)";
        final CompletableFuture<QueryPort.Rows> out = db.query(spec, slow, 1);
        await("the statement running on the server").atMost(WAIT).until(() -> running(slow));
        db.close();

        assertThat(out).isCompletedExceptionally();
        await("the statement stopped").atMost(Duration.ofSeconds(10)).until(() -> !running(slow));
    }

    /// The server ends the session of a SELECT that streams, so its rollback fails: the connection is told lost once,
    /// and the next write runs on a new one and is committed.
    @Test
    void aRollbackThatFailsLosesTheConnectionAndTheNextWriteIsCommitted() throws Exception {
        final String slow = "SELECT x, pg_sleep(0.006) FROM generate_series(1, 100000) x";
        elsewhere("CREATE TABLE after_loss (id int)");
        final String session = backend();
        db.execute(110L, spec, slow);
        await("the first rows").atMost(WAIT)
                .until(() -> results.get(110L) != null && results.get(110L).rowCount() == 500);
        elsewhere("SELECT pg_terminate_backend(" + session + ")");
        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 110L, WAIT);
        db.query(spec, "INSERT INTO after_loss VALUES (1)", 1).get(WAIT.toSeconds(), TimeUnit.SECONDS);

        assertThat(sink.of(Intent.ConnectionLost.class)).hasSize(1);
        assertThat(elsewhere("SELECT count(*) FROM after_loss")).isEqualTo("1");
    }

    /// [DbAdapter#query] leaves an insert unexecuted when its future is cancelled behind a one-second running query.
    @Test
    void aStatementWithdrawnWhileQueuedNeverRuns() throws Exception {
        db.query(spec, "CREATE TABLE IF NOT EXISTS withdrawn (id int)", 1).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        db.execute(3L, spec, "SELECT pg_sleep(1)");
        sink.await(Intent.SqlStarted.class, c -> c.requestId() == 3L, WAIT);
        final CompletableFuture<QueryPort.Rows> queued = db.query(spec, "INSERT INTO withdrawn VALUES (1)", 1);
        assertThat(queued.cancel(false)).isTrue(); // the tool's timeout gives up while it waits behind the user's run
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 3L, WAIT);
        final QueryPort.Rows count = db.query(spec, "SELECT count(*) FROM withdrawn", 1)
                .get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(count.rows().getFirst().getFirst()).isEqualTo("0");
    }

    /// An active write gets a server cancellation, preserves the user's transaction and publishes the real failure.
    @Test
    void cancellingAnActiveAgentWritePreservesTheUsersTransaction() throws Exception {
        elsewhere("CREATE TABLE direct_cancel (id int)");
        db.execute(93L, spec, "BEGIN; INSERT INTO direct_cancel VALUES (1)");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 93L, WAIT);
        final String sql = "INSERT INTO direct_cancel SELECT 2 FROM pg_sleep(30)";
        final CompletableFuture<QueryPort.Rows> out = db.query(spec, sql, 1);
        await("the write running on the server").atMost(WAIT).until(() -> running(sql));

        assertThat(out.cancel(false)).isFalse();
        assertThatThrownBy(() -> out.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        cancelled -> assertThat(cancelled.getSQLState()).isEqualTo("57014"));
        db.execute(94L, spec, "COMMIT");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 94L, WAIT);
        assertThat(elsewhere("SELECT array_agg(id) FROM direct_cancel")).isEqualTo("{1}");
    }

    /// Dropping the explicit stop leaves the execution deadline armed and the user's transaction usable.
    @Test
    void aDroppedDirectCancelLeavesTheStatementTimeoutArmed() throws Exception {
        elsewhere("CREATE TABLE dropped_cancel (id int)");
        final ScheduledExecutorService timer = Threads.timedStrand("test-db-timer");
        final ExecutorService cancellers = Threads.perTask("test-db-cancel");
        final Requests requests = new Requests(results);
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ZERO, true);
             final Lane lane = new Lane("pg", sink, requests, DbSettings.DEFAULTS, timer, cancellers,
                     _ -> {}, UnaryOperator.identity(), 4, 4)) {
            final ConnectionSpec via = via(proxy);
            requests.queue(1L);
            lane.execute(1L, via, "BEGIN; INSERT INTO dropped_cancel VALUES (1)");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
            final String sql = "INSERT INTO dropped_cancel SELECT 2 FROM pg_sleep(30)";
            final QueryFuture out = new QueryFuture();
            assertThat(lane.query(via, sql, 1, out, null)).isTrue();
            await("the write running on the server").atMost(WAIT).until(() -> running(sql));

            assertThat(out.cancel(false)).isFalse();
            assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                    .rootCause().isInstanceOfSatisfying(SQLException.class,
                            cancelled -> assertThat(cancelled.getSQLState()).isEqualTo("57014"));
            requests.queue(2L);
            lane.execute(2L, via, "COMMIT");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
            assertThat(elsewhere("SELECT array_agg(id) FROM dropped_cancel")).isEqualTo("{1}");
            assertThat(proxy.cancels()).isEqualTo(2);
            assertThat(sink.of(Intent.ConnectionLost.class)).isEmpty();
        } finally {
            timer.shutdownNow();
            cancellers.shutdownNow();
        }
    }

    /// An explicit or deadline cancel delayed beyond two seconds spares the user's next statement and commit.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDelayedDirectCancelCannotReachTheUsersNextStatement(final boolean deadline) throws Exception {
        final String table = deadline ? "late_deadline_cancel" : "late_direct_cancel";
        elsewhere("CREATE TABLE " + table + " (id int)");
        final ScheduledExecutorService timer = Threads.timedStrand("test-db-timer");
        final ExecutorService cancellers = Threads.perTask("test-db-cancel");
        final Requests requests = new Requests(results);
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(4));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement();
             final Lane lane = new Lane("pg", sink, requests, DbSettings.DEFAULTS, timer, cancellers,
                     _ -> {}, UnaryOperator.identity(), deadline ? 2 : Lane.QUERY_SECONDS, Lane.DESCRIBE_SECONDS)) {
            final ConnectionSpec via = via(proxy);
            requests.queue(1L);
            lane.execute(1L, via, "BEGIN; INSERT INTO " + table + " VALUES (1)");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("SELECT pg_advisory_xact_lock(177)");
            final String sql = "INSERT INTO " + table + " SELECT 2 FROM pg_advisory_xact_lock(177)";
            final QueryFuture out = new QueryFuture();
            assertThat(lane.query(via, sql, 1, out, null)).isTrue();

            if (!deadline) {
                await("the write waiting on the lock").atMost(WAIT).until(() -> running(sql));
                assertThat(out.cancel(false)).isFalse();
            }
            await("the cancel held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            lock.commit();
            requests.queue(2L);
            lane.execute(2L, via, "DO $$ BEGIN PERFORM pg_sleep(4); END $$");
            requests.queue(3L);
            lane.execute(3L, via, "COMMIT");
            assertThat(out.get(WAIT.toSeconds(), TimeUnit.SECONDS).updateCount()).isOne();
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 3L, WAIT);
            assertThat(elsewhere("SELECT array_agg(id ORDER BY id) FROM " + table)).isEqualTo("{1,2}");
        } finally {
            timer.shutdownNow();
            cancellers.shutdownNow();
        }
    }

    /// A delayed timeout of the information-schema load spares the panel's next statement and open transaction.
    @Test
    void aLateCatalogueTimeoutSparesTheUsersTransaction() throws Exception {
        elsewhere("CREATE TABLE catalogue_cancel (id int)");
        final ScheduledExecutorService timer = Threads.timedStrand("test-db-timer");
        final ExecutorService cancellers = Threads.perTask("test-db-cancel");
        final Requests requests = new Requests(results);
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(4));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement();
             final Lane lane = new Lane("pg", sink, requests, DbSettings.DEFAULTS, timer, cancellers,
                     _ -> {}, UnaryOperator.identity(), 2, Lane.DESCRIBE_SECONDS)) {
            final ConnectionSpec via = via(proxy);
            requests.queue(1L);
            lane.execute(1L, via, "BEGIN; INSERT INTO catalogue_cancel VALUES (1)");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("LOCK TABLE ONLY information_schema.columns IN ACCESS EXCLUSIVE MODE");
            final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
            final Lane.Load load = new Lane.Load(1L, () -> true, false);
            assertThat(lane.query(via, DbAdapter.COLUMNS_SQL, DbAdapter.MAX_SCHEMA_ROWS, out, load)).isTrue();

            await("the catalogue's cancel held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            requests.queue(2L);
            lane.execute(2L, via, "INSERT INTO catalogue_cancel SELECT 2 FROM pg_sleep(4)");
            requests.queue(3L);
            lane.execute(3L, via, "COMMIT");
            final QueryFuture after = new QueryFuture();
            assertThat(lane.query(via, "SELECT 1", 1, after, null)).isTrue();
            lock.commit();

            final Schema schema = DbAdapter.fromColumns(out.get(WAIT.toSeconds(), TimeUnit.SECONDS));
            assertThat(schema.tables()).extracting(Schema.Table::name).contains("catalogue_cancel");
            assertThat(cell(after)).isEqualTo("1");
            assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
            assertThat(sink.of(Intent.SqlCompleted.class)).extracting(Intent.SqlCompleted::requestId)
                    .contains(2L, 3L);
            assertThat(elsewhere("SELECT array_agg(id ORDER BY id) FROM catalogue_cancel")).isEqualTo("{1,2}");
        } finally {
            timer.shutdownNow();
            cancellers.shutdownNow();
        }
    }

    /// A configured panel timeout can arrive after its write returns. The lane keeps the next write and the commit.
    @Test
    void aLatePanelTimeoutSparesTheNextWrite() throws Exception {
        elsewhere("CREATE TABLE panel_deadline (id int)");
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(2, 1_000, 500, 60, 1_000L));
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(4));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement()) {
            final ConnectionSpec via = via(proxy);
            db.execute(1L, via, "BEGIN; INSERT INTO panel_deadline VALUES (1)");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("SELECT pg_advisory_xact_lock(179)");
            db.execute(2L, via, "INSERT INTO panel_deadline SELECT 2 FROM pg_advisory_xact_lock(179)");

            await("the panel timeout held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            final CompletableFuture<QueryPort.Rows> next = db.query(via,
                    "INSERT INTO panel_deadline SELECT 3 FROM pg_sleep(4)", 1);
            db.execute(3L, via, "COMMIT");
            lock.commit();

            assertThat(next.get(WAIT.toSeconds(), TimeUnit.SECONDS).updateCount()).isOne();
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 3L, WAIT);
            assertThat(elsewhere("SELECT array_agg(id ORDER BY id) FROM panel_deadline")).isEqualTo("{1,2,3}");
        }
    }

    /// An unconfirmed timeout keeps a committed write's outcome and retires the backend.
    @ParameterizedTest
    @ValueSource(strings = {"", " RETURNING id", " RETURNING id; COMMIT; BEGIN"})
    void anUnconfirmedPanelTimeoutKeepsTheCommittedAnswer(final String suffix) throws Exception {
        final String table = switch (suffix) {
            case "" -> "panel_deadline_retired";
            case " RETURNING id" -> "panel_deadline_returning";
            default -> "panel_deadline_began";
        };
        elsewhere("CREATE TABLE " + table + " (id int)");
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(2, 1_000, 500, 60, 1_000L));
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(8));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement()) {
            final ConnectionSpec via = via(proxy);
            final String pid = cell(db.query(via, "SELECT pg_backend_pid()", 1));
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("SELECT pg_advisory_xact_lock(180)");
            db.execute(1L, via, "INSERT INTO " + table + " SELECT 1 FROM pg_advisory_xact_lock(180)" + suffix);

            await("the panel timeout held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            lock.commit();
            sink.await(Intent.ConnectionLost.class, WAIT);
            final Intent.SqlCompleted done = sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
            if (suffix.isEmpty()) {
                assertThat(done.updateCount()).isOne();
            } else if (suffix.endsWith("BEGIN")) {
                assertThat(done.truncated()).isFalse();
                assertThat(sink.await(Intent.SqlWarning.class, w -> w.requestId() == 1L, WAIT).text())
                        .contains("The statement completed, but its result could not be read");
            } else {
                assertThat(done.rows()).isOne();
                assertThat(results.get(1L).getLong(0, 0)).isOne();
            }
            assertThat(elsewhere("SELECT array_agg(id) FROM " + table)).isEqualTo("{1}");
            assertThat(cell(db.query(via, "SELECT pg_backend_pid()", 1))).isNotEqualTo(pid);
        }
    }

    /// An unconfirmed cancel reaching metadata lookup warns about missing rows and keeps the write's outcome.
    @Test
    void aTimeoutDuringReturningMetadataStillReportsTheWrite() throws Exception {
        elsewhere("CREATE TABLE returning_deadline (id int)");
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(2, 1_000, 500, 60, 1_000L));
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(8));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Connection catalogue = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement();
             final Statement holdMetadata = catalogue.createStatement()) {
            final ConnectionSpec via = via(proxy);
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            catalogue.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            catalogue.setAutoCommit(false);
            hold.execute("SELECT pg_advisory_xact_lock(182)");
            db.execute(1L, via, "INSERT INTO returning_deadline SELECT 1 FROM pg_advisory_xact_lock(182) RETURNING id");
            await("the timeout held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            holdMetadata.execute("LOCK TABLE ONLY pg_catalog.pg_attrdef IN ACCESS EXCLUSIVE MODE");
            lock.commit();

            assertThat(sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT).truncated()).isFalse();
            assertThat(sink.await(Intent.SqlWarning.class, w -> w.requestId() == 1L, WAIT).text())
                    .contains("The statement completed, but its result could not be read");
            catalogue.rollback();
            assertThat(cell(db.query(via, "SELECT 1", 1))).isEqualTo("1");
            assertThat(elsewhere("SELECT array_agg(id) FROM returning_deadline")).isEqualTo("{1}");
        }
    }

    /// A panel stop while only a timeout receipt is pending cannot abort a write that already finished executing.
    @Test
    void aPanelStopWhileWaitingForTheReceiptKeepsTheTransaction() throws Exception {
        elsewhere("CREATE TABLE panel_receipt (id int)");
        db.close();
        db = new DbAdapter(sink, results, schemas, new DbSettings(2, 1_000, 500, 60, 1_000L));
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(4));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement()) {
            final ConnectionSpec via = via(proxy);
            final String pid = cell(db.query(via, "SELECT pg_backend_pid()", 1));
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("SELECT pg_advisory_xact_lock(181)");
            db.execute(1L, via, "BEGIN; INSERT INTO panel_receipt SELECT 1 FROM pg_advisory_xact_lock(181)");

            await("the panel timeout held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            lock.commit();
            await("the write has finished on the server").atMost(WAIT).until(() -> "idle in transaction".equals(
                    elsewhere("SELECT state FROM pg_stat_activity WHERE pid = " + pid)));
            db.cancel(1L);
            db.execute(2L, via, "COMMIT");

            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
            assertThat(elsewhere("SELECT array_agg(id) FROM panel_receipt")).isEqualTo("{1}");
            assertThat(sink.of(Intent.ConnectionLost.class)).isEmpty();
        }
    }

    /// A deadline during the metadata fallback retains the cancellation and leaves the caller's transaction usable.
    @Test
    void aDescriptionReportsCancellationOfItsMetadataQuery() throws Exception {
        elsewhere("CREATE TABLE description_deadline (id int)");
        final ScheduledExecutorService timer = Threads.timedStrand("test-db-timer");
        final ExecutorService cancellers = Threads.perTask("test-db-cancel");
        final Requests requests = new Requests(results);
        try (final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement();
             final Lane lane = new Lane("pg", sink, requests, DbSettings.DEFAULTS, timer, cancellers,
                     _ -> {}, UnaryOperator.identity(), Lane.QUERY_SECONDS, 2)) {
            requests.queue(1L);
            lane.execute(1L, spec, "BEGIN; INSERT INTO description_deadline VALUES (1)");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("LOCK TABLE ONLY pg_catalog.pg_description IN ACCESS EXCLUSIVE MODE");
            final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
            assertThat(lane.describe(spec, "description_deadline", out, null)).isTrue();

            assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS)).rootCause()
                    .isInstanceOfSatisfying(SQLException.class,
                            cancelled -> assertThat(cancelled.getSQLState()).isEqualTo("57014"));
            lock.rollback();
            requests.queue(2L);
            lane.execute(2L, spec, "COMMIT");
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
            assertThat(elsewhere("SELECT array_agg(id) FROM description_deadline")).isEqualTo("{1}");
        } finally {
            timer.shutdownNow();
            cancellers.shutdownNow();
        }
    }

    /// An unanswered cancel retires the backend, while the result of a write that already committed stays successful.
    @Test
    void anUnconfirmedDirectCancelKeepsTheCommittedAnswerAndRetiresTheBackend() throws Exception {
        elsewhere("CREATE TABLE unconfirmed_cancel (id int)");
        try (final SlowCancelProxy proxy = new SlowCancelProxy(spec.port(), Duration.ofSeconds(8));
             final Connection lock = DriverManager.getConnection(spec.jdbcUrl(), Lane.driverProperties(spec));
             final Statement hold = lock.createStatement()) {
            final ConnectionSpec via = via(proxy);
            final String pid = db.query(via, "SELECT pg_backend_pid()", 1)
                    .get(WAIT.toSeconds(), TimeUnit.SECONDS).rows().getFirst().getFirst();
            lock.setNetworkTimeout(Runnable::run, Math.toIntExact(WAIT.toMillis()));
            lock.setAutoCommit(false);
            hold.execute("SELECT pg_advisory_xact_lock(178)");
            final String sql = "INSERT INTO unconfirmed_cancel SELECT 1 FROM pg_advisory_xact_lock(178)";
            final CompletableFuture<QueryPort.Rows> out = db.query(via, sql, 1);
            await("the write waiting on the lock").atMost(WAIT).until(() -> running(sql));

            assertThat(out.cancel(false)).isFalse();
            await("the cancel held by the proxy").atMost(WAIT).until(() -> proxy.cancels() == 1);
            lock.commit();
            assertThat(out.get(WAIT.toSeconds(), TimeUnit.SECONDS).updateCount()).isOne();
            sink.await(Intent.ConnectionLost.class, WAIT);
            assertThat(out.cancel(false)).isFalse();
            assertThat(elsewhere("SELECT array_agg(id) FROM unconfirmed_cancel")).isEqualTo("{1}");
            assertThat(db.query(via, "SELECT pg_backend_pid()", 1)
                    .get(WAIT.toSeconds(), TimeUnit.SECONDS).rows().getFirst().getFirst()).isNotEqualTo(pid);
        }
    }

    /// [DbAdapter#loadSchema] discovers a created PostgreSQL table through `information_schema` with its columns in
    /// declared order and the driver's `double precision` type name.
    @Test
    void schemaComesFromTheInformationSchema() throws Exception {
        db.query(spec, "CREATE TABLE IF NOT EXISTS trades (ts timestamptz, symbol text, price double precision)", 1)
                .get(WAIT.toSeconds(), TimeUnit.SECONDS);
        db.loadSchema(spec, false);
        await("the schema").atMost(Duration.ofSeconds(10)).until(() -> !schemas.of("pg").tables().isEmpty());
        final Schema.Table trades = schemas.of("pg").tables().stream()
                .filter(t -> t.name().equals("trades")).findFirst().orElseThrow();
        assertThat(trades.columns()).extracting(Schema.Column::name).containsExactly("ts", "symbol", "price");
        assertThat(trades.columns().get(2).type()).isEqualTo("double precision");
    }

    /// [DbAdapter#describe] returns column names from PostgreSQL driver metadata for a created table.
    @Test
    void describeFallsBackToDriverMetadata() throws Exception {
        db.query(spec, "CREATE TABLE IF NOT EXISTS described (id bigint, name text)", 1)
                .get(WAIT.toSeconds(), TimeUnit.SECONDS);
        final QueryPort.Rows rows = db.describe(spec, "described").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(rows.rows()).extracting(r -> r.getFirst()).containsExactly("id", "name");
    }

    /// A table is described inside a transaction the user began, once for a table the server has and once for one it
    /// has not: the first answers its columns, the second fails, and the user's insert is there after COMMIT. A
    /// savepoint the user set before the descriptions still works after them.
    @Test
    void aDescriptionInsideTheUsersTransactionKeepsItsWrites() throws Exception {
        elsewhere("CREATE TABLE kept (id int)");
        db.execute(120L, spec, "BEGIN");
        db.execute(121L, spec, "INSERT INTO kept VALUES (1)");
        db.execute(122L, spec, "SAVEPOINT mine");
        db.execute(123L, spec, "INSERT INTO kept VALUES (2)");
        final CompletableFuture<QueryPort.Rows> known = db.describe(spec, "kept");
        final CompletableFuture<QueryPort.Rows> unknown = db.describe(spec, "never_made");
        db.execute(124L, spec, "ROLLBACK TO SAVEPOINT mine");
        db.execute(125L, spec, "COMMIT");

        assertThat(known.get(WAIT.toSeconds(), TimeUnit.SECONDS).rows()).extracting(List::getFirst)
                .containsExactly("id");
        assertThatThrownBy(() -> unknown.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class);
        assertCompleted(125L);
        assertThat(elsewhere("SELECT string_agg(id::text, ',') FROM kept")).isEqualTo("1");
    }

    /// The schema is loaded inside a transaction the user began, as it is after each statement that changes it: the
    /// load finds the table the transaction made, and the table and its row are there after COMMIT.
    @Test
    void aSchemaLoadInsideTheUsersTransactionKeepsItsWrites() throws Exception {
        db.execute(130L, spec, "BEGIN");
        db.execute(131L, spec, "CREATE TABLE made (id int)");
        db.loadSchema(spec, false);
        await("the schema told").atMost(WAIT).until(() -> !schemas.of("pg").tables().isEmpty()
                || !sink.of(Intent.Notify.class).isEmpty());
        db.execute(132L, spec, "INSERT INTO made VALUES (1)");
        db.execute(133L, spec, "COMMIT");

        assertCompleted(133L);
        assertThat(sink.of(Intent.Notify.class)).isEmpty();
        assertThat(schemas.of("pg").tables()).extracting(Schema.Table::name).contains("made");
        assertThat(elsewhere("SELECT count(*) FROM made")).isEqualTo("1");
    }

    /// An agent's SELECT that fails inside a transaction the user began does not cost the user the transaction.
    @Test
    void anAgentsFailedSelectInsideTheUsersTransactionKeepsItsWrites() throws Exception {
        elsewhere("CREATE TABLE beside (id int)");
        db.execute(135L, spec, "BEGIN");
        db.execute(136L, spec, "INSERT INTO beside VALUES (1)");
        final CompletableFuture<QueryPort.Rows> failed = db.query(spec, "SELECT * FROM never_made", 1);
        db.execute(137L, spec, "COMMIT");

        assertCompleted(137L);
        assertThat(failed).isCompletedExceptionally();
        assertThat(elsewhere("SELECT count(*) FROM beside")).isEqualTo("1");
    }

    /// An agent's statement of any other kind that fails inside a transaction the user began does not cost the user the
    /// transaction either; one of two statements undoes its first.
    @ParameterizedTest
    @ValueSource(strings = {"EXPLAIN SELECT * FROM never_made", "SHOW never_made", "DESCRIBE never_made",
            "INSERT INTO never_made VALUES (1)", "INSERT INTO besides VALUES (2); SELECT * FROM never_made",
            "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE", "VACUUM"})
    void anAgentsFailedStatementInsideTheUsersTransactionKeepsItsWrites(final String sql) throws Exception {
        elsewhere("DROP TABLE IF EXISTS besides");
        elsewhere("CREATE TABLE besides (id int)");
        db.execute(240L, spec, "BEGIN");
        db.execute(241L, spec, "INSERT INTO besides VALUES (1)");
        final CompletableFuture<QueryPort.Rows> failed = db.query(spec, sql, 1);
        db.execute(242L, spec, "COMMIT");

        assertCompleted(242L);
        assertThat(failed).isCompletedExceptionally();
        assertThat(elsewhere("SELECT string_agg(id::text, ',') FROM besides")).isEqualTo("1");
    }

    /// An agent's text that would end the user's transaction, or change its savepoints, is refused with the reason and
    /// none of it runs: the user's ROLLBACK to their savepoint and their commit do what they say.
    @ParameterizedTest
    @ValueSource(strings = {"COMMIT", "/* done */ end", "ROLLBACK", "ABORT", "ROLLBACK TO SAVEPOINT never_set",
            "RELEASE SAVEPOINT mine", "BEGIN", "INSERT INTO theirs VALUES (3); COMMIT", "PREPARE TRANSACTION 'theirs'"})
    void anAgentCannotEndTheUsersTransaction(final String sql) throws Exception {
        elsewhere("DROP TABLE IF EXISTS theirs");
        elsewhere("CREATE TABLE theirs (id int)");
        db.execute(245L, spec, "BEGIN; INSERT INTO theirs VALUES (1); SAVEPOINT mine; INSERT INTO theirs VALUES (2)");
        final CompletableFuture<QueryPort.Rows> refused = db.query(spec, sql, 1);
        db.execute(246L, spec, "ROLLBACK TO SAVEPOINT mine");
        db.execute(247L, spec, "COMMIT");

        assertThatThrownBy(() -> refused.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .hasMessageContaining("transaction open");
        assertCompleted(246L);
        assertCompleted(247L);
        assertThat(elsewhere("SELECT string_agg(id::text, ',') FROM theirs")).isEqualTo("1");
    }

    /// A transaction an agent began is the agent's to end.
    @Test
    void anAgentEndsItsOwnTransaction() throws Exception {
        elsewhere("CREATE TABLE its_own (id int)");
        for (final String sql : List.of("BEGIN", "INSERT INTO its_own VALUES (1)", "SAVEPOINT s",
                "INSERT INTO its_own VALUES (2)", "ROLLBACK TO SAVEPOINT s", "COMMIT")) {
            db.query(spec, sql, 1).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }

        assertThat(elsewhere("SELECT string_agg(id::text, ',') FROM its_own")).isEqualTo("1");
    }

    /// An agent's query that wrote no row, as the first one in the user's transaction, keeps what else it did: the lock
    /// it took and the setting it made are there for the user, also after a description.
    @Test
    void whatAnAgentsFirstQueryDidInsideTheUsersTransactionIsKept() throws Exception {
        db.execute(250L, spec, "BEGIN");
        cell(db.query(spec, "SELECT set_config('application_name', 'theirs', true)", 1));
        cell(db.query(spec, "SELECT pg_advisory_xact_lock(4711) IS NULL", 1));
        db.describe(spec, "pg_class").get(WAIT.toSeconds(), TimeUnit.SECONDS);

        assertThat(cell(db.query(spec, "SELECT current_setting('application_name')", 1))).isEqualTo("theirs");
        assertThat(elsewhere("SELECT pg_try_advisory_xact_lock(4711)")).as("free elsewhere").isEqualTo("f");
        db.execute(251L, spec, "COMMIT");
        assertCompleted(251L);
    }

    /// An agent's query that succeeded between the user's BEGIN and their SET TRANSACTION is the transaction's first
    /// query, and is kept: the server refuses the level, and the user is told so.
    @Test
    void aTransactionsLevelIsRefusedAfterAnAgentsQuery() throws Exception {
        db.execute(255L, spec, "BEGIN");
        cell(db.query(spec, "SELECT 1", 1));
        db.execute(256L, spec, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE");

        assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == 256L, WAIT).message())
                .contains("before any query");
        db.execute(257L, spec, "ROLLBACK");
        assertCompleted(257L);
    }

    /// The server ends the session while an agent's query runs inside the user's transaction: the connection is told
    /// lost, and the end of the transaction that was on it is told as failed. The next transaction is told as it goes.
    @ParameterizedTest
    @ValueSource(strings = {"COMMIT", "ROLLBACK"})
    void theEndOfATransactionLostWithItsConnectionIsNotToldAsCompleted(final String end) throws Exception {
        final String slow = "SELECT pg_sleep(27)";
        elsewhere("CREATE TABLE IF NOT EXISTS gone (id int)");
        final String session = backend();
        db.execute(260L, spec, "BEGIN");
        db.execute(261L, spec, "INSERT INTO gone VALUES (1)");
        final CompletableFuture<QueryPort.Rows> running = db.query(spec, slow, 1);
        await("the statement running on the server").atMost(WAIT).until(() -> running(slow));
        elsewhere("SELECT pg_terminate_backend(" + session + ")");
        sink.await(Intent.ConnectionLost.class, l -> l.name().equals("pg"), WAIT);
        db.execute(262L, spec, end);

        assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == 262L, WAIT).message())
                .contains("connection was lost", "was not committed");
        assertThat(running).isCompletedExceptionally();
        assertThat(elsewhere("SELECT count(*) FROM gone")).isEqualTo("0");
        db.execute(263L, spec, "BEGIN");
        db.execute(264L, spec, "COMMIT");
        assertCompleted(264L);
        assertThat(sink.of(Intent.ConnectionLost.class)).hasSize(1);
    }

    /// The server ends the session while it commits: whether it kept the writes is not known, and a second COMMIT says
    /// so rather than that they are lost.
    @Test
    void aCommitLostOnItsWayIsNotToldAsUndone() throws Exception {
        elsewhere("CREATE TABLE unsure (id int)");
        elsewhere("CREATE FUNCTION slow_check() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN PERFORM pg_sleep(26); RETURN NULL; END $$");
        elsewhere("CREATE CONSTRAINT TRIGGER slow AFTER INSERT ON unsure DEFERRABLE INITIALLY DEFERRED "
                + "FOR EACH ROW EXECUTE FUNCTION slow_check()");
        final String session = backend();
        db.execute(270L, spec, "BEGIN");
        db.execute(271L, spec, "INSERT INTO unsure VALUES (1)");
        db.execute(272L, spec, "COMMIT");
        await("the commit running on the server").atMost(WAIT).until(() -> running("COMMIT"));
        elsewhere("SELECT pg_terminate_backend(" + session + ")");
        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 272L, WAIT);
        db.execute(273L, spec, "COMMIT");

        assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == 273L, WAIT).message())
                .contains("connection was lost", "did not say whether");
    }

    /// The user takes the snapshot of a session that has ended since, with a comment in the statement: a description
    /// neither names it again nor costs the user the connection, and the transaction still sees that snapshot.
    @Test
    void aQuestionKeepsTheSnapshotTheUserNamed() throws Exception {
        elsewhere("CREATE TABLE exported (id int)");
        db.execute(280L, spec, "BEGIN ISOLATION LEVEL REPEATABLE READ");
        try (final Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             final Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            try (final ResultSet r = s.executeQuery("SELECT pg_export_snapshot()")) {
                r.next();
                db.execute(281L, spec, "SET /* theirs */ TRANSACTION -- x\n SNAPSHOT '" + r.getString(1) + "'");
                sink.await(Intent.SqlCompleted.class, d -> d.requestId() == 281L, WAIT);
            }
        }
        elsewhere("INSERT INTO exported VALUES (1)");
        db.describe(spec, "exported").get(WAIT.toSeconds(), TimeUnit.SECONDS);

        assertThat(cell(db.query(spec, "SELECT count(*) FROM exported", 1))).isEqualTo("0");
        db.execute(282L, spec, "COMMIT");
        assertCompleted(282L);
        assertThat(sink.of(Intent.ConnectionLost.class)).isEmpty();
    }

    /// An agent's query that fails, a description or a schema load comes between the user's BEGIN and their SET
    /// TRANSACTION, which the server takes only before the first query: the level is set, and what the user set before
    /// it is kept.
    @ParameterizedTest
    @ValueSource(strings = {"failed query", "failed write", "description", "schema load"})
    void aTransactionsLevelIsSetAfterAQuestion(final String question) throws Exception {
        elsewhere("CREATE TABLE IF NOT EXISTS levels (id int)");
        db.execute(210L, spec, "BEGIN");
        db.execute(211L, spec, "SET LOCAL application_name = 'mine'");
        switch (question) {
            case "failed write" -> db.query(spec,
                    "WITH w AS (INSERT INTO levels VALUES (0) RETURNING id) SELECT 1 / id FROM w", 1);
            case "failed query" -> db.query(spec, "SELECT * FROM never_made", 1);
            case "description" -> db.describe(spec, "levels");
            default -> db.loadSchema(spec, false);
        }
        db.execute(212L, spec, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE");
        final CompletableFuture<QueryPort.Rows> level = db.query(spec,
                "SELECT current_setting('transaction_isolation') || ' ' || current_setting('application_name')", 1);
        db.execute(213L, spec, "COMMIT");

        assertCompleted(212L);
        assertThat(cell(level)).isEqualTo("serializable mine");
        assertCompleted(213L);
    }

    /// A description asked right after the user's BEGIN does not fix what a REPEATABLE READ transaction sees: a row
    /// committed before the user's own first query is there.
    @Test
    void aQuestionDoesNotFixTheUsersSnapshot() throws Exception {
        elsewhere("CREATE TABLE seen (id int)");
        db.execute(215L, spec, "BEGIN ISOLATION LEVEL REPEATABLE READ");
        db.describe(spec, "seen").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        elsewhere("INSERT INTO seen VALUES (1)");

        assertThat(cell(db.query(spec, "SELECT count(*) FROM seen", 1))).isEqualTo("1");
        db.execute(216L, spec, "ROLLBACK");
        assertCompleted(216L);
    }

    /// A description and a schema load come between the user's chained end of a transaction and their SET TRANSACTION
    /// in the next one: the level is set, what the user set before it is kept, and so is what the chained end did.
    @ParameterizedTest
    @ValueSource(strings = {"COMMIT AND CHAIN", "ROLLBACK AND CHAIN", "END AND CHAIN"})
    void aChainedTransactionsLevelIsSetAfterAQuestion(final String end) throws Exception {
        elsewhere("DROP TABLE IF EXISTS chained");
        elsewhere("CREATE TABLE chained (id int)");
        db.execute(300L, spec, "BEGIN");
        db.execute(301L, spec, "INSERT INTO chained VALUES (1)");
        db.execute(302L, spec, end);
        db.execute(303L, spec, "SET LOCAL application_name = 'mine'");
        db.describe(spec, "chained");
        db.loadSchema(spec, false);
        db.execute(304L, spec, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE");
        final CompletableFuture<QueryPort.Rows> level = db.query(spec,
                "SELECT current_setting('transaction_isolation') || ' ' || current_setting('application_name')", 1);
        db.execute(305L, spec, "COMMIT");

        assertCompleted(304L);
        assertThat(cell(level)).isEqualTo("serializable mine");
        assertCompleted(305L);
        assertThat(elsewhere("SELECT count(*) FROM chained")).isEqualTo(end.startsWith("ROLLBACK") ? "0" : "1");
    }

    /// The same when the end of the transaction is one of several statements of a text that leaves the next one only
    /// begun: what the text wrote before the end is kept.
    @ParameterizedTest
    @ValueSource(strings = {"INSERT INTO texted VALUES (1); COMMIT AND CHAIN",
            "INSERT INTO texted VALUES (1); COMMIT AND CHAIN; SET LOCAL work_mem = '1MB'",
            "INSERT INTO texted VALUES (1); COMMIT AND CHAIN; ROLLBACK AND CHAIN",
            "INSERT INTO texted VALUES (1); COMMIT; BEGIN"})
    void aTextThatLeavesATransactionOnlyBegunLetsTheLevelBeSet(final String text) throws Exception {
        elsewhere("DROP TABLE IF EXISTS texted");
        elsewhere("CREATE TABLE texted (id int)");
        db.execute(350L, spec, "BEGIN");
        db.execute(351L, spec, text);
        db.describe(spec, "texted");
        db.execute(352L, spec, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE");
        db.execute(353L, spec, "COMMIT");

        assertCompleted(352L);
        assertCompleted(353L);
        assertThat(elsewhere("SELECT count(*) FROM texted")).isEqualTo("1");
    }

    /// A text that writes after the end of a transaction leaves the next one with that write in it, which a description
    /// keeps; so does a BEGIN inside a transaction, which begins none.
    @ParameterizedTest
    @ValueSource(strings = {"COMMIT AND CHAIN; INSERT INTO rewritten VALUES (1)",
            "COMMIT; BEGIN; INSERT INTO rewritten VALUES (1)", "INSERT INTO rewritten VALUES (1); BEGIN",
            "COMMIT AND CHAIN; INSERT INTO rewritten VALUES (1); BEGIN; SET LOCAL work_mem = '1MB'"})
    void aTextThatWritesInTheTransactionItLeavesOpenKeepsTheWrite(final String text) throws Exception {
        elsewhere("DROP TABLE IF EXISTS rewritten");
        elsewhere("CREATE TABLE rewritten (id int)");
        db.execute(360L, spec, "BEGIN");
        db.execute(361L, spec, text);
        db.describe(spec, "rewritten");
        db.execute(362L, spec, "COMMIT");

        assertCompleted(362L);
        assertThat(elsewhere("SELECT count(*) FROM rewritten")).isEqualTo("1");
    }

    /// A description asked in a chained REPEATABLE READ transaction leaves it at that level, and does not fix what it
    /// sees: a row committed before the user's own first query is there.
    @Test
    void aQuestionDoesNotFixTheSnapshotOfAChainedTransaction() throws Exception {
        elsewhere("CREATE TABLE chained_seen (id int)");
        db.execute(310L, spec, "BEGIN ISOLATION LEVEL REPEATABLE READ");
        db.execute(311L, spec, "SELECT count(*) FROM chained_seen");
        db.execute(312L, spec, "COMMIT AND CHAIN");
        db.describe(spec, "chained_seen").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        elsewhere("INSERT INTO chained_seen VALUES (1)");

        assertThat(cell(db.query(spec,
                "SELECT current_setting('transaction_isolation') || ' ' || count(*) FROM chained_seen", 1)))
                .isEqualTo("repeatable read 1");
        db.execute(313L, spec, "COMMIT");
        assertCompleted(313L);
    }

    /// What the user wrote in a chained transaction before a description is committed with it.
    @Test
    void aQuestionKeepsWhatTheUserWroteInAChainedTransaction() throws Exception {
        elsewhere("CREATE TABLE chained_written (id int)");
        db.execute(320L, spec, "BEGIN");
        db.execute(321L, spec, "COMMIT AND CHAIN");
        db.execute(322L, spec, "INSERT INTO chained_written VALUES (1)");
        db.describe(spec, "chained_written");
        db.execute(323L, spec, "COMMIT");

        assertCompleted(323L);
        assertThat(elsewhere("SELECT count(*) FROM chained_written")).isEqualTo("1");
    }

    /// A commit that says it chains no transaction leaves none open: after a description, the user's next write is
    /// committed on its own.
    @Test
    void aQuestionAfterACommitWithoutAChainBeginsNoTransaction() throws Exception {
        elsewhere("CREATE TABLE unchained (id int)");
        db.execute(330L, spec, "BEGIN");
        db.execute(331L, spec, "INSERT INTO unchained VALUES (1)");
        db.execute(332L, spec, "COMMIT AND NO CHAIN");
        db.describe(spec, "unchained");
        db.execute(333L, spec, "INSERT INTO unchained VALUES (2)");

        assertCompleted(333L);
        assertThat(elsewhere("SELECT count(*) FROM unchained")).isEqualTo("2");
    }

    /// A chained end the driver refuses before the server sees it ends nothing: what the user wrote stays through a
    /// description, and is committed.
    @Test
    void aQuestionKeepsWhatAChainThatNeverRanLeftOpen() throws Exception {
        elsewhere("CREATE TABLE refused_chain (id int)");
        db.execute(340L, spec, "BEGIN");
        db.execute(341L, spec, "INSERT INTO refused_chain VALUES (1)");
        db.execute(342L, spec, "COMMIT AND CHAIN 'now");
        db.describe(spec, "refused_chain");
        db.execute(343L, spec, "COMMIT");

        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 342L, WAIT);
        assertCompleted(343L);
        assertThat(elsewhere("SELECT count(*) FROM refused_chain")).isEqualTo("1");
    }

    /// Where a backslash escapes in every literal, the end of a transaction written inside one ends nothing: what the
    /// user wrote stays through a description, and is committed.
    @Test
    void aQuestionKeepsWhatWasWrittenBesideAnEndInsideALiteral() throws Exception {
        elsewhere("CREATE TABLE literal_end (id int)");
        db.execute(370L, spec, "SET standard_conforming_strings = off");
        db.execute(371L, spec, "BEGIN");
        db.execute(372L, spec, "INSERT INTO literal_end VALUES (1)");
        db.execute(373L, spec, "INSERT INTO literal_end SELECT length('a\\'; COMMIT; BEGIN; --')");
        db.describe(spec, "literal_end");
        db.execute(374L, spec, "COMMIT");

        assertCompleted(373L);
        assertCompleted(374L);
        assertThat(elsewhere("SELECT count(*) FROM literal_end")).isEqualTo("2");
    }

    /// An agent's query that writes, as the first one in the user's transaction, is committed with it.
    @Test
    void anAgentsWriteInsideTheUsersTransactionIsKept() throws Exception {
        elsewhere("CREATE TABLE agents (id int)");
        db.execute(220L, spec, "BEGIN");
        final CompletableFuture<QueryPort.Rows> written = db.query(spec,
                "WITH w AS (INSERT INTO agents VALUES (1) RETURNING id) SELECT id FROM w", 1);
        db.execute(221L, spec, "COMMIT");

        assertThat(cell(written)).isEqualTo("1");
        assertCompleted(221L);
        assertThat(elsewhere("SELECT count(*) FROM agents")).isEqualTo("1");
    }

    /// A question asked after the user's own first query leaves the transaction as it is: it goes on without the row
    /// committed since that query.
    @Test
    void aQuestionKeepsTheSnapshotOfTheUsersQuery() throws Exception {
        elsewhere("CREATE TABLE later (id int)");
        db.execute(225L, spec, "BEGIN ISOLATION LEVEL REPEATABLE READ");
        db.execute(226L, spec, "SELECT count(*) FROM later");
        assertCompleted(226L);
        elsewhere("INSERT INTO later VALUES (1)");
        db.describe(spec, "later");

        assertThat(cell(db.query(spec, "SELECT count(*) FROM later", 1))).isEqualTo("0");
        db.execute(227L, spec, "COMMIT");
        assertCompleted(227L);
    }

    /// The transaction a question was asked in cannot be begun again as it was, its role being gone: the connection is
    /// told as lost, and none is kept on which the user's next write would commit alone.
    @Test
    void aTransactionThatCannotBeBegunAgainLosesTheConnection() throws Exception {
        elsewhere("CREATE ROLE passing");
        final String session = backend();
        db.execute(230L, spec, "BEGIN");
        db.execute(231L, spec, "SET ROLE passing");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 231L, WAIT); // a query would end what is begun
        elsewhere("DROP ROLE passing");
        db.describe(spec, "pg_class");

        sink.await(Intent.ConnectionLost.class, l -> l.name().equals("pg"), WAIT);
        await("the session ended").atMost(WAIT).until(() -> "0".equals(
                elsewhere("SELECT count(*) FROM pg_stat_activity WHERE pid = " + session)));
    }

    /// The user commits a transaction one of whose statements failed, which the server answers by rolling it back: the
    /// commit is told as failed, with what became of the writes, in every way of writing it. A ROLLBACK of such a
    /// transaction, and a commit after a rollback to a savepoint, are told as completed.
    @Test
    void aCommitTheServerRollsBackIsNotToldAsCompleted() throws Exception {
        elsewhere("CREATE TABLE undone (id int)");
        long id = 140L;
        for (final String end : List.of("COMMIT", "end", "/* done */ COMMIT WORK;", "COMMIT AND CHAIN",
                "PREPARE TRANSACTION 'undone'", ";COMMIT", " ; ; /* done */ COMMIT")) {
            failTransaction(id);
            final long commit = id + 3;
            db.execute(commit, spec, end);
            assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == commit, WAIT).message()).as(end)
                    .contains("rolled back");
            db.execute(id + 4, spec, "ROLLBACK"); // of the transaction a chain began; no more than a warning elsewhere
            id += 5;
        }
        failTransaction(id);
        final CompletableFuture<QueryPort.Rows> agents = db.query(spec, "COMMIT", 1);
        assertThatThrownBy(() -> agents.get(WAIT.toSeconds(), TimeUnit.SECONDS)).hasMessageContaining("rolled back");
        assertThat(elsewhere("SELECT count(*) FROM undone")).isEqualTo("0");

        failTransaction(id + 5);
        db.execute(id + 8, spec, "ROLLBACK");
        assertCompleted(id + 8);
        db.execute(id + 9, spec, "BEGIN; INSERT INTO undone VALUES (2); SAVEPOINT mine");
        db.execute(id + 10, spec, "SELECT * FROM never_made");
        db.execute(id + 11, spec, "ROLLBACK TO SAVEPOINT mine");
        db.execute(id + 12, spec, "COMMIT");
        assertCompleted(id + 12);
        assertThat(elsewhere("SELECT count(*) FROM undone")).isEqualTo("1");
    }

    /// An agent's text goes on after the commit of a failed transaction: the server rolls that back and keeps what the
    /// next statement wrote, so the agent is told how many statements ran after the commit. A comment is none.
    @Test
    void anAgentIsToldWhatRanAfterACommitTheServerRolledBack() throws Exception {
        elsewhere("CREATE TABLE undone_then (id int)");
        db.execute(290L, spec, "BEGIN");
        db.execute(291L, spec, "INSERT INTO undone_then VALUES (1)");
        db.execute(292L, spec, "SELECT * FROM never_made");
        final CompletableFuture<QueryPort.Rows> commit = db.query(spec,
                "COMMIT; INSERT INTO undone_then VALUES (2); -- done", 1);

        assertThatThrownBy(() -> commit.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .hasMessageContaining("rolled back")
                .hasMessageEndingWith("Statements of the text that ran after the commit: 1");
        assertThat(elsewhere("SELECT string_agg(id::text, ',') FROM undone_then")).isEqualTo("2");
    }

    /// A cancel sent to the server before the statement it is for, which the server drops, is sent again: the statement
    /// ends as cancelled with its connection kept, whether its rows stream or not.
    @Test
    void aCancelAheadOfItsStatementStillStopsIt() throws Exception {
        db.close();
        final AtomicReference<DbAdapter> adapter = new AtomicReference<>();
        final CountDownLatch cancelled = new CountDownLatch(2);
        final IntentSink cancelling = i -> {
            sink.dispatch(i);
            if (i instanceof final Intent.SqlStarted started) {
                adapter.get().cancel(started.requestId()); // on the lane's thread, before the statement is sent
                cancelled.countDown();
            }
        };
        db = new DbAdapter(cancelling, results, schemas, new DbSettings(0, 1_000, 500, 60, 25_000L));
        adapter.set(db);
        final String session = backend();
        db.execute(200L, spec, "SELECT pg_sleep(20)");
        db.execute(201L, spec, "DO $$ BEGIN PERFORM pg_sleep(20); END $$");
        for (final long id : new long[]{200L, 201L}) {
            sink.await(Intent.SqlCancelled.class, c -> c.requestId() == id, Duration.ofSeconds(15));
        }

        assertThat(cancelled.getCount()).isZero();
        assertThat(backend()).isEqualTo(session);
    }

    private static ConnectionSpec via(final SlowCancelProxy proxy) {
        return new ConnectionSpec("pg", "127.0.0.1", proxy.port(), spec.database(), spec.user(), spec.password(), false,
                "disable");
    }

    /// Whether a session of the container's server runs `sql` now, read on a connection of its own.
    private static boolean running(final String sql) throws SQLException {
        final String count = "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND query = ?";
        try (final Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             final PreparedStatement s = c.prepareStatement(count)) {
            s.setString(1, sql);
            try (final ResultSet r = s.executeQuery()) {
                return r.next() && r.getLong(1) > 0;
            }
        }
    }

    /// The connection saved for another database of the same server.
    private static ConnectionSpec edited() {
        return new ConnectionSpec("pg", spec.host(), spec.port(), "postgres", spec.user(), spec.password(), false,
                "disable");
    }

    /// The first cell of the rows, which arrive within the bound.
    private static String cell(final CompletableFuture<QueryPort.Rows> rows) throws Exception {
        return rows.get(WAIT.toSeconds(), TimeUnit.SECONDS).rows().getFirst().getFirst();
    }

    /// Runs `sql` in a session of its own; the first cell of its result, or null for none.
    private static String elsewhere(final String sql) throws SQLException {
        try (final Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             final Statement s = c.createStatement()) {
            if (!s.execute(sql)) {
                return null;
            }
            try (final ResultSet r = s.getResultSet()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    /// The statement after the edit ran in the new database, and the old session `session` ended.
    private static void assertMoved(final String session, final CompletableFuture<QueryPort.Rows> next)
            throws Exception {
        assertThat(cell(next)).isEqualTo("postgres");
        await("the old session ended").atMost(WAIT).until(() -> "0".equals(
                elsewhere("SELECT count(*) FROM pg_stat_activity WHERE pid = " + session)));
    }

    /// Begins a transaction with an insert and a statement that fails, as three runs from `id` on.
    private void failTransaction(final long id) {
        db.execute(id, spec, "BEGIN");
        db.execute(id + 1, spec, "INSERT INTO undone VALUES (1)");
        db.execute(id + 2, spec, "SELECT * FROM never_made");
        sink.await(Intent.SqlFailed.class, f -> f.requestId() == id + 2, WAIT);
    }

    /// The run ends as completed, and no other way.
    private void assertCompleted(final long requestId) throws Exception {
        db.query(spec, "SELECT 1", 1).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind the run
        assertThat(sink.of(Intent.SqlFailed.class)).noneMatch(f -> f.requestId() == requestId);
        assertThat(sink.of(Intent.SqlCompleted.class)).anyMatch(c -> c.requestId() == requestId);
    }

    /// The server's session behind the connection.
    private String backend() throws Exception {
        return db.query(spec, "SELECT pg_backend_pid()", 1).get(30, TimeUnit.SECONDS).rows().getFirst().getFirst();
    }
}
