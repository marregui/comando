package dev.marregui.comando.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultView;
import dev.marregui.comando.core.schema.Schema;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [DbAdapter] against PostgreSQL 16 in a container; skipped without Docker.
///
/// - Integer, float, boolean, text, timestamp and null values take their result column kinds.
/// - A cancel returns at once and ends a running statement.
/// - One SELECT streams its rows, and leaves a transaction the user began alone.
/// - A cancel stops a SELECT between its first row and its last, and no statement after it.
/// - A result stops at its bound in bytes as at its bound in rows.
/// - A query withdrawn while it waits on the lane never runs.
/// - The schema comes from the information schema, a table's columns from the driver's metadata.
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
            db.execute(101L, held, "WITH s AS (SELECT pg_sleep(1)) SELECT * FROM s");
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

    /// The server's session behind the connection.
    private String backend() throws Exception {
        return db.query(spec, "SELECT pg_backend_pid()", 1).get(30, TimeUnit.SECONDS).rows().getFirst().getFirst();
    }
}
