package dev.marregui.comando.db;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ColumnKind;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultStats;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [CdbAdapter] without the engine: which connections are cdb ones, where their database lives, how cdb types read,
/// and how open, test, run, close and the adapter's own close answer when the database cannot be opened.
/// - A host of `cdb` or `cdb:<folder>` is a cdb connection; the folder resolves under the default root, `~` under the
///   user's home.
/// - SYMBOL, VARCHAR, JSON, UUID, BINARY and the arrays read as text; the other types as their own kind.
/// - A folder that cannot hold a database fails the open, the run and Claude's query, and the test says so.
/// - A connection closed, or the adapter closed, leaves no strand; work after the adapter's close is refused.
/// - Each run gets a [CdbCancel] of its own, and the adapter's cancel of a running request cancels it.
class CdbAdapterTest {

    /** The bound on each wait, which a passing test ends early; a choice, generous for a loaded CI runner. */
    private static final Duration WAIT = Duration.ofSeconds(30);

    private final RecordingSink sink = new RecordingSink();

    @TempDir
    Path home;
    private CdbAdapter cdb;

    @BeforeEach
    void setUp() {
        cdb = new CdbAdapter(sink, new ResultRegistry(), new SchemaRegistry(), DbSettings.DEFAULTS,
                home.resolve("cdb"));
    }

    @AfterEach
    void tearDown() {
        cdb.close();
    }

    /// `cdb` alone, padded, or with a folder after `:` is a cdb host; a JDBC host, or one that only starts with the
    /// letters, is not.
    @Test
    void aHostOfCdbAloneOrWithAFolderIsACdbConnection() {
        assertThat(CdbAdapter.handles(spec("cdb"))).isTrue();
        assertThat(CdbAdapter.handles(spec(" cdb "))).isTrue();
        assertThat(CdbAdapter.handles(spec("cdb:/var/data"))).isTrue();
        assertThat(CdbAdapter.handles(spec("127.0.0.1"))).isFalse();
        assertThat(CdbAdapter.handles(spec("cdbhost"))).isFalse();
    }

    /// No folder, or an empty one, is the default root; a relative folder resolves under it, an absolute one is kept,
    /// `~` and `~/x` are the user's home and a folder in it; a JDBC connection has no root.
    @Test
    void theRootIsTheHostsFolderOrTheDefaultRoot() {
        final Path root = home.resolve("cdb");
        final Path userHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();

        assertThat(CdbAdapter.root(spec("cdb"), root)).isEqualTo(root);
        assertThat(CdbAdapter.root(spec("cdb:"), root)).isEqualTo(root);
        assertThat(CdbAdapter.root(spec("cdb:metrics"), root)).isEqualTo(root.resolve("metrics"));
        final Path elsewhere = home.resolve("elsewhere");
        assertThat(CdbAdapter.root(spec("cdb:" + elsewhere), root)).isEqualTo(elsewhere);
        assertThat(CdbAdapter.root(spec("cdb:~"), root)).isEqualTo(userHome);
        assertThat(CdbAdapter.root(spec("cdb:~/db"), root)).isEqualTo(userHome.resolve("db"));
        assertThatThrownBy(() -> CdbAdapter.root(spec("127.0.0.1"), root))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /// SYMBOL, VARCHAR, JSON, UUID, BINARY and the arrays are text; BOOLEAN, LONG, DOUBLE and TIMESTAMP keep their own
    /// kind, and TIMESTAMP_NS reads as a timestamp.
    @Test
    void eachCdbTypeReadsAsItsKind() {
        assertThat(CdbResultView.kindOf(CdbType.BOOLEAN)).isEqualTo(ColumnKind.BOOLEAN);
        assertThat(CdbResultView.kindOf(CdbType.LONG)).isEqualTo(ColumnKind.LONG);
        assertThat(CdbResultView.kindOf(CdbType.DOUBLE)).isEqualTo(ColumnKind.DOUBLE);
        assertThat(CdbResultView.kindOf(CdbType.TIMESTAMP)).isEqualTo(ColumnKind.TIMESTAMP);
        assertThat(CdbResultView.kindOf(CdbType.TIMESTAMP_NS)).isEqualTo(ColumnKind.TIMESTAMP);
        assertThat(CdbResultView.kindOf(CdbType.SYMBOL)).isEqualTo(ColumnKind.TEXT);
        assertThat(CdbResultView.kindOf(CdbType.VARCHAR)).isEqualTo(ColumnKind.TEXT);
        assertThat(CdbResultView.kindOf(CdbType.JSON)).isEqualTo(ColumnKind.TEXT);
        assertThat(CdbResultView.kindOf(CdbType.UUID)).isEqualTo(ColumnKind.TEXT);
        assertThat(CdbResultView.kindOf(CdbType.BINARY)).isEqualTo(ColumnKind.TEXT);
        assertThat(CdbResultView.kindOf(CdbType.DOUBLE_ARRAY)).isEqualTo(ColumnKind.TEXT);
        assertThat(CdbResultView.kindOf(CdbType.LONG_ARRAY)).isEqualTo(ColumnKind.TEXT);
    }

    /// A UUID, an array and bytes show the text the PG wire gives for the same statement, a NULL element as `NULL`, an
    /// empty array as `{}` and no bytes as `\x`; a NULL of any of them stays NULL.
    @Test
    void aUuidAnArrayAndBytesShowTheTextThePgWireGives() throws Exception {
        final String sql = "select '0F8FAD5B-d9cb-469f-a165-70867728950e'::uuid id, ARRAY[1.5, null, -2.0] doubles,"
                + " ARRAY[1, null, -3] longs, ARRAY[]::long[] empty, '\\x01FF00'::binary bytes, '\\x'::binary no_byte,"
                + " null::uuid no_id, null::double[] no_doubles, null::binary no_bytes";
        final List<String> texts = List.of("0f8fad5b-d9cb-469f-a165-70867728950e", "{1.5,NULL,-2.0}", "{1,NULL,-3}",
                "{}", "\\x01ff00", "\\x");

        try (final Cdb db = Cdb.open(home.resolve("rich"))) {
            final CdbResultView view = new CdbResultView(1L, db.run(sql, 10));
            for (int c = 0; c < texts.size(); c++) {
                assertThat(view.kind(c)).isEqualTo(ColumnKind.TEXT);
                assertThat(view.getText(0, c)).isEqualTo(texts.get(c));
            }
            for (int c = texts.size(); c < view.columnCount(); c++) {
                assertThat(view.isNull(0, c)).isTrue();
                assertThat(view.getText(0, c)).isNull();
            }
        }
        try (final EmbeddedCdb server = new EmbeddedCdb(home.resolve("wire"));
             final Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:"
                     + server.pgPort() + "/cdb", "cdb", server.password());
             final Statement statement = connection.createStatement();
             final ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            for (int c = 0; c < texts.size(); c++) {
                assertThat(rs.getString(c + 1)).isEqualTo(texts.get(c));
            }
        }
    }

    /// A TIMESTAMP_NS value reads in microseconds, floored before the epoch too, so plots treat it as any timestamp,
    /// and shows all nine digits of its fraction; NULL stays NULL.
    @Test
    void aNanosecondTimestampReadsInMicrosAndShowsItsNanoseconds() {
        try (final Cdb db = Cdb.open(home.resolve("ns"))) {
            final CdbResultView view = new CdbResultView(1L, db.run("select"
                    + " '1969-12-31T23:59:59.999999999Z'::timestamp_ns before,"
                    + " '2026-01-02T03:04:05.123456789Z'::timestamp_ns after,"
                    + " null::timestamp_ns none from long_sequence(1)", 10));

            assertThat(view.kind(0)).isEqualTo(ColumnKind.TIMESTAMP);
            assertThat(view.getMicros(0, 0)).isEqualTo(-1L);
            assertThat(view.getText(0, 0)).isEqualTo("1969-12-31T23:59:59.999999999Z");
            assertThat(view.getMicros(0, 1)).isEqualTo(1_767_323_045_123_456L);
            assertThat(view.getText(0, 1)).isEqualTo("2026-01-02T03:04:05.123456789Z");
            assertThat(view.numeric(0, 1)).isEqualTo(1_767_323_045_123.456);
            assertThat(view.isNull(0, 2)).isTrue();
            assertThat(view.getMicros(0, 2)).isEqualTo(Long.MIN_VALUE);
            assertThat(view.getText(0, 2)).isEqualTo("null");
        }
    }

    /// Statistics over TIMESTAMP_NS order and count by nanosecond: two values within one microsecond are two distinct
    /// values, the smaller the minimum.
    @Test
    void statisticsTellNanosecondsApart() {
        try (final Cdb db = Cdb.open(home.resolve("ns-stats"))) {
            final CdbResultView view = new CdbResultView(1L, db.run("select"
                    + " cast(x as timestamp_ns) t from long_sequence(2) order by t desc", 10));

            final ResultStats.Column stats =
                    ResultStats.of(view, 2, new int[] {0}, System.nanoTime()).columns().getFirst();

            assertThat(stats.distinct()).isEqualTo(2);
            assertThat(stats.min()).isEqualTo("1970-01-01T00:00:00.000000001Z");
            assertThat(stats.max()).isEqualTo("1970-01-01T00:00:00.000000002Z");
        }
    }

    /// A folder that is a regular file opens no database: Connect fails, a run fails after the connection does, and
    /// Claude's query fails its future; nothing says the connection opened or the run started.
    @Test
    void aFolderThatIsAFileFailsTheOpenTheRunAndTheQuery() throws Exception {
        final Path file = Files.writeString(home.resolve("plain"), "not a database");
        final ConnectionSpec spec = spec("cdb:" + file);

        cdb.open(spec);
        sink.await(Intent.ConnectionFailed.class, f -> f.name().equals("local"), WAIT);
        cdb.execute(1L, spec, "SELECT 1");
        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 1L, WAIT);
        final CompletableFuture<QueryPort.Rows> rows = cdb.query(spec, "SELECT 1", 10);

        assertThatThrownBy(() -> rows.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(sink.of(Intent.ConnectionOpened.class)).isEmpty();
        assertThat(sink.of(Intent.SqlStarted.class)).isEmpty();
    }

    /// A folder not there yet under one comando can write in is reachable, and so is a folder; a regular file is not.
    @Test
    void aTestSaysWhetherTheFolderCanHoldADatabase() throws Exception {
        final Path file = Files.writeString(home.resolve("plain"), "not a database");

        cdb.test(spec("fresh", "cdb:" + home.resolve("new/db")));
        cdb.test(spec("folder", "cdb:" + home));
        cdb.test(spec("file", "cdb:" + file));

        assertThat(sink.await(Intent.ConnectionTested.class, t -> t.name().equals("fresh"), WAIT).ok()).isTrue();
        assertThat(sink.await(Intent.ConnectionTested.class, t -> t.name().equals("folder"), WAIT).ok()).isTrue();
        assertThat(sink.await(Intent.ConnectionTested.class, t -> t.name().equals("file"), WAIT).ok()).isFalse();
    }

    /// Closing a connection that never opened still says closed, and its strand leaves with it.
    @Test
    void closingAConnectionLeavesNoStrand() {
        cdb.test(spec("cdb"));
        sink.await(Intent.ConnectionTested.class, WAIT);

        cdb.close("local");

        sink.await(Intent.ConnectionClosed.class, c -> c.name().equals("local"), WAIT);
        assertThat(cdb.strandCount()).isZero();
    }

    /// After the adapter's close a run ends cancelled, Claude's query fails, a test says unreachable, no strand is
    /// made, no connection is told closed, and a second close does nothing.
    @Test
    void workAfterTheAdaptersCloseIsRefused() {
        cdb.test(spec("cdb"));
        sink.await(Intent.ConnectionTested.class, WAIT);
        cdb.close();
        sink.clear();

        cdb.execute(7L, spec("cdb"), "SELECT 1");
        cdb.test(spec("cdb"));
        final CompletableFuture<QueryPort.Rows> rows = cdb.query(spec("cdb"), "SELECT 1", 10);
        cdb.close();

        assertThat(sink.of(Intent.SqlCancelled.class)).extracting(Intent.SqlCancelled::requestId).containsExactly(7L);
        assertThat(sink.of(Intent.ConnectionTested.class)).singleElement()
                .satisfies(t -> assertThat(t.ok()).isFalse());
        assertThat(rows).isCompletedExceptionally();
        assertThat(sink.of(Intent.ConnectionClosed.class)).isEmpty();
        assertThat(cdb.strandCount()).isZero();
    }

    /// The adapter's cancel of a request whose query is running cancels the [CdbCancel] the query was given; the
    /// query's failure then ends the request as cancelled, not failed.
    @Test
    void aCancelOfARunningRequestCancelsItsQuery() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicReference<CdbCancel> seen = new AtomicReference<>();
        final CdbAdapter.Runner runner = (_, _, _, cancel) -> {
            seen.set(cancel);
            running.countDown();
            await(go);
            throw new CdbException("query cancelled [cancelled=" + cancel.cancelled() + ']', -1);
        };
        try (final CdbAdapter own = new CdbAdapter(sink, new ResultRegistry(), new SchemaRegistry(),
                DbSettings.DEFAULTS, home.resolve("own"), runner)) {
            own.execute(1L, spec("cdb"), "SELECT 1");
            assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(seen.get().cancelled()).isFalse();

            own.cancel(1L);

            assertThat(seen.get().cancelled()).isTrue();
            go.countDown();
            sink.await(Intent.SqlCancelled.class, c -> c.requestId() == 1L, WAIT);
            assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
        }
    }

    /// A request cancelled and then released while it waits (its panel closed) never runs, and says it was cancelled.
    @Test
    void aQueuedRequestCancelledAndReleasedNeverRuns() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final List<String> ran = new CopyOnWriteArrayList<>();
        final CdbAdapter.Runner runner = (db, sql, maxRows, _) -> {
            ran.add(sql);
            running.countDown();
            await(go);
            return db.run(sql, maxRows);
        };
        try (final CdbAdapter own = new CdbAdapter(sink, new ResultRegistry(), new SchemaRegistry(),
                DbSettings.DEFAULTS, home.resolve("own"), runner)) {
            own.execute(1L, spec("cdb"), "SELECT 1");
            assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            own.execute(2L, spec("cdb"), "SELECT 2");
            own.cancel(2L);
            own.release(2L);
            own.execute(3L, spec("cdb"), "SELECT 3");
            go.countDown();

            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 3L, WAIT);
            assertThat(ran).containsExactly("SELECT 1", "SELECT 3");
            assertThat(sink.of(Intent.SqlCancelled.class)).extracting(Intent.SqlCancelled::requestId)
                    .containsExactly(2L);
        }
    }

    /// The result of a request released while its query runs is not kept: nobody is left to release it.
    @Test
    void aResultReleasedWhileItsQueryRunsIsNotKept() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final ResultRegistry results = new ResultRegistry();
        final CdbAdapter.Runner runner = (db, sql, maxRows, _) -> {
            running.countDown();
            await(go);
            return db.run(sql, maxRows);
        };
        try (final CdbAdapter own = new CdbAdapter(sink, results, new SchemaRegistry(), DbSettings.DEFAULTS,
                home.resolve("own"), runner)) {
            own.execute(1L, spec("cdb"), "SELECT 1");
            assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

            own.release(1L);
            go.countDown();
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);

            assertThat(results.size()).isZero();
        }
    }

    /// A query that ends in an error, not an exception, still ends its request, as failed.
    @Test
    void anErrorInsideARunFailsIt() {
        final CdbAdapter.Runner runner = (_, _, _, _) -> {
            throw new OutOfMemoryError("test");
        };
        try (final CdbAdapter own = new CdbAdapter(sink, new ResultRegistry(), new SchemaRegistry(),
                DbSettings.DEFAULTS, home.resolve("own"), runner)) {
            own.execute(1L, spec("cdb"), "SELECT 1");

            assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == 1L, WAIT).message()).isEqualTo("test");
        }
    }

    /// A connection pointed at another folder while its database is open runs its next statement on the new folder's
    /// database: a table made in the first one is not there.
    @Test
    void aStatementAfterAChangeOfFolderRunsOnTheNewFoldersDatabase() {
        cdb.execute(1L, spec("cdb:first"), "CREATE TABLE t (x LONG)");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);

        cdb.execute(2L, spec("cdb:second"), "SELECT x FROM t");

        sink.await(Intent.SqlFailed.class, f -> f.requestId() == 2L, WAIT);
        cdb.execute(3L, spec("cdb:first"), "SELECT x FROM t");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 3L, WAIT);
    }

    /// Each run is given a [CdbCancel] of its own that is not cancelled; a cancel of a request that has ended
    /// reaches nothing.
    @Test
    void eachRunGetsItsOwnCancelAndAnEndedRunKeepsNone() {
        final List<CdbCancel> seen = new CopyOnWriteArrayList<>();
        final CdbAdapter.Runner runner = (_, sql, _, cancel) -> {
            seen.add(cancel);
            throw new CdbException("not run [sql=" + sql + ']', -1);
        };
        try (final CdbAdapter own = new CdbAdapter(sink, new ResultRegistry(), new SchemaRegistry(),
                DbSettings.DEFAULTS, home.resolve("own"), runner)) {
            own.execute(1L, spec("cdb"), "SELECT 1");
            sink.await(Intent.SqlFailed.class, f -> f.requestId() == 1L, WAIT);
            own.execute(2L, spec("cdb"), "SELECT 2");
            sink.await(Intent.SqlFailed.class, f -> f.requestId() == 2L, WAIT);

            own.cancel(1L);

            assertThat(new ArrayList<>(seen)).hasSize(2).doesNotHaveDuplicates()
                    .allSatisfy(c -> assertThat(c.cancelled()).isFalse());
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "the test did not release the run [waitSeconds=" + WAIT.toSeconds() + ']');
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while the run waited");
        }
    }

    private static ConnectionSpec spec(final String host) {
        return spec("local", host);
    }

    private static ConnectionSpec spec(final String name, final String host) {
        return new ConnectionSpec(name, host, ConnectionSpec.DEFAULT_PORT, "", "", "", false);
    }
}
