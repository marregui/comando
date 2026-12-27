package dev.marregui.comando.db;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What [DbAdapter] and its [Lane] do when the driver, or the code that fills the credentials in, fails in a way no
/// server can be made to show; a driver of the test's own stands in for the server's.
/// - Every call is answered when the failure is an unchecked exception or an error, not only an [SQLException].
/// - A run asks the driver for no more rows than it keeps and one, and a released run's result is not kept.
/// - A refused network timeout and a failed validity check leave a warning in the log.
class LaneFailuresTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    /// The database name [FakeDriver] answers for; the PostgreSQL driver is asked first and is refused the port.
    private static final String DATABASE = "lane-failures";
    private static final int MAX_ROWS = 1_000;

    private final RecordingSink sink = new RecordingSink();
    private final ResultRegistry results = new ResultRegistry();
    private final FakeDriver driver = new FakeDriver();
    private final Log log = new Log();
    private final Logger logger = Logger.getLogger(Lane.class.getName());
    private ConnectionSpec spec;
    private DbAdapter db;

    @BeforeEach
    void setUp() throws Exception {
        final int refused;
        try (final ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            refused = socket.getLocalPort();
        }
        spec = new ConnectionSpec("local", "127.0.0.1", refused, DATABASE, "u", "p", false, "disable");
        DriverManager.registerDriver(driver);
        logger.addHandler(log);
        db = adapter(MAX_ROWS, 60, UnaryOperator.identity());
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
        logger.removeHandler(log);
        DriverManager.deregisterDriver(driver);
    }

    /// Credentials that fail with an unchecked exception (a keychain that refuses) answer each call: Connect and the
    /// run fail, the test says unreachable, Claude's query and description fail their futures.
    @Test
    void anUncheckedExceptionWhileConnectingAnswersEveryCall() {
        assertEveryCallIsAnswered(new IllegalStateException("the keychain refused"));
    }

    /// Credentials that fail with an error answer each call the same way.
    @Test
    void anErrorWhileConnectingAnswersEveryCall() {
        assertEveryCallIsAnswered(new StackOverflowError("credentials"));
    }

    /// An error inside a statement ends the run as failed and drops the connection, whose protocol it left at an
    /// unknown point; the next run opens a new connection and completes.
    @Test
    void anErrorInsideARunFailsItAndDropsTheConnection() {
        driver.execute = () -> {
            throw new OutOfMemoryError("test");
        };
        db.execute(1L, spec, "SELECT 1");

        assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == 1L, WAIT).message()).isEqualTo("test");
        sink.await(Intent.ConnectionLost.class, l -> l.name().equals("local"), WAIT);

        driver.execute = () -> true;
        db.execute(2L, spec, "SELECT 1");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
        assertThat(sink.of(Intent.ConnectionOpened.class)).hasSize(2);
        assertThat(driver.closed).hasSize(1);
    }

    /// An error inside Claude's query fails its future.
    @Test
    void anErrorInsideAQueryFailsItsFuture() {
        driver.execute = () -> {
            throw new OutOfMemoryError("test");
        };

        assertFails(db.query(spec, "SELECT 1", 10));
    }

    /// An error from the close of a connection that another login replaces fails the query that asked for it, and the
    /// connection is told as closed, not left shown as open.
    @Test
    void anErrorFromTheCloseOfAReplacedConnectionTellsItClosed() throws Exception {
        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        driver.close = () -> {
            throw new StackOverflowError("test");
        };

        assertFails(db.query(new ConnectionSpec("local", spec.host(), spec.port(), DATABASE, "other", "p", false,
                "disable"), "SELECT 2", 10));

        assertThat(sink.await(Intent.ConnectionClosed.class, WAIT).name()).isEqualTo("local");
    }

    /// An error from the close the user asked for still tells the connection closed, not left shown as closing.
    @Test
    void anErrorFromTheUsersCloseTellsTheConnectionClosed() throws Exception {
        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        driver.close = () -> {
            throw new StackOverflowError("test");
        };

        db.close("local");

        assertThat(sink.await(Intent.ConnectionClosed.class, WAIT).name()).isEqualTo("local");
    }

    /// An error from the close of a connection a run has lost still tells it lost, not left shown as open.
    @Test
    void anErrorFromTheCloseOfALostConnectionTellsItLost() {
        driver.execute = () -> {
            throw new SQLException("server gone", "08006");
        };
        driver.close = () -> {
            throw new StackOverflowError("test");
        };

        db.execute(1L, spec, "SELECT 1");

        final Intent.ConnectionLost lost = sink.await(Intent.ConnectionLost.class, WAIT);
        assertThat(lost.name()).isEqualTo("local");
        assertThat(lost.error()).isEqualTo("server gone");
    }

    /// A login that replaces a connection fails half way, and closing what it opened throws an error: the connection
    /// is told as closed, and the error still reaches the query that asked.
    @Test
    void anErrorFromTheCloseOfAHalfMadeLoginTellsTheConnectionClosed() throws Exception {
        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        driver.autoCommit = () -> {
            throw new SQLException("refused");
        };
        final Error error = new StackOverflowError("test");
        driver.close = () -> {
            if (driver.closed.size() == 1) {
                return true; // the replaced connection's close
            }
            throw error;
        };

        final CompletableFuture<QueryPort.Rows> out = db.query(new ConnectionSpec("local", spec.host(), spec.port(),
                DATABASE, "other", "p", false, "disable"), "SELECT 2", 10);

        assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS)).hasCause(error);
        assertThat(sink.await(Intent.ConnectionClosed.class, WAIT).name()).isEqualTo("local");
        assertThat(driver.closed).hasSize(2);
    }

    /// An error from the rollback that ends a streamed run drops the connection, which it left with autocommit off, and
    /// tells it lost once; the write that comes next runs on a new connection, in autocommit as each new one is.
    @Test
    void anErrorFromTheRollbackOfAStreamedRunKeepsNoConnectionForTheNextWrite() throws Exception {
        driver.postgres = true;
        driver.rollback = () -> {
            throw new StackOverflowError("test");
        };

        db.execute(1L, spec, "SELECT 1");
        db.query(spec, "DELETE FROM t", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);

        assertThat(driver.autoCommits).as("autocommit at the run, then at the write").containsExactly(false, true);
        assertThat(driver.closed).hasSize(1);
        assertThat(sink.of(Intent.ConnectionOpened.class)).hasSize(2);
        assertThat(sink.of(Intent.ConnectionLost.class)).singleElement() // told before the write ran
                .satisfies(l -> assertThat(l.name()).isEqualTo("local"));
    }

    /// A streamed run whose rollback is refused, and whose connection then throws an error from its close, is over all
    /// the same: the query waiting behind it opens a new connection, and a health check tells when that one dies.
    @Test
    void anErrorFromTheCloseAfterARefusedRollbackKeepsTheHealthChecks() throws Exception {
        db.close();
        db = adapter(MAX_ROWS, 1, UnaryOperator.identity());
        driver.postgres = true;
        driver.rollback = () -> {
            throw new SQLException("refused");
        };
        driver.close = () -> {
            if (driver.closed.size() == 1) {
                throw new StackOverflowError("test");
            }
            return true; // the new connection's close
        };
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        driver.execute = () -> {
            running.countDown();
            return await(go);
        };
        db.execute(1L, spec, "SELECT 1");
        assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        final CompletableFuture<QueryPort.Rows> behind = db.query(spec, "SELECT 2", 10);
        go.countDown();
        behind.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(sink.of(Intent.ConnectionLost.class)).hasSize(1);

        sink.clear();
        driver.valid = () -> false;

        assertThat(sink.await(Intent.ConnectionLost.class, WAIT).name()).isEqualTo("local");
    }

    /// A run asks the driver for one row past the rows it keeps, which is how it tells a truncated result; at the
    /// largest cap there is no such row to ask for.
    @Test
    void aRunAsksTheDriverForOneRowPastTheRowsItKeeps() {
        db.execute(1L, spec, "SELECT 1");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
        db.close();
        db = adapter(Integer.MAX_VALUE, 60, UnaryOperator.identity());
        db.execute(2L, spec, "SELECT 1");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);

        assertThat(driver.rowLimits).containsExactly(MAX_ROWS + 1, Integer.MAX_VALUE);
    }

    /// A request cancelled and released while its statement runs (its panel closed) leaves no result behind, even when
    /// the statement ends well.
    @Test
    void aResultReleasedWhileItsStatementRunsIsNotKept() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        driver.execute = () -> {
            running.countDown();
            return await(go);
        };
        db.execute(1L, spec, "SELECT 1");
        assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        db.cancel(1L);
        db.release(1L);
        go.countDown();
        db.execute(2L, spec, "SELECT 2");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);

        assertThat(results.get(1L)).isNull();
        assertThat(results.get(2L)).isNotNull();
    }

    /// A driver that takes no network timeout leaves queries unbounded: the log says so once per connection, with the
    /// driver's reason, and the queries run.
    @Test
    void aRefusedNetworkTimeoutIsLoggedOncePerConnection() throws Exception {
        final SQLException refusal = new SQLFeatureNotSupportedException("no network timeout");
        driver.networkTimeout = () -> {
            throw refusal;
        };

        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        db.query(spec, "SELECT 2", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);

        assertThat(log.warnings()).singleElement().satisfies(r -> {
            assertThat(r.getThrown()).isSameAs(refusal);
            assertThat(r.getMessage()).contains("connection=local");
        });
    }

    /// A validity check that throws loses the connection, and the log keeps what it threw, unchecked or not.
    @Test
    void aValidityCheckThatThrowsLosesTheConnectionAndLogsItsCause() {
        db.close();
        db = adapter(MAX_ROWS, 1, UnaryOperator.identity());
        final RuntimeException cause = new IllegalStateException("socket gone");
        driver.valid = () -> {
            throw cause;
        };
        db.open(spec);

        sink.await(Intent.ConnectionLost.class, l -> l.name().equals("local"), WAIT);

        assertThat(log.warnings()).extracting(LogRecord::getThrown).containsExactly(cause);
    }

    private static void assertFails(final CompletableFuture<QueryPort.Rows> out) {
        assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
    }

    /** True once {@code latch} opens; fails past {@link #WAIT}. */
    private static boolean await(final CountDownLatch latch) {
        try {
            if (latch.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                return true;
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        throw new IllegalStateException("the test did not let the statement go on");
    }

    /** {@code failure} itself, thrown as the unchecked type the caller names. */
    @SuppressWarnings("unchecked") // erased: the throwable is thrown as it is, whatever its type
    private static <T extends Throwable> T sneaky(final Throwable failure) throws T {
        throw (T) failure;
    }

    private void assertEveryCallIsAnswered(final Throwable failure) {
        db.close();
        db = adapter(MAX_ROWS, 60, _ -> {
            throw LaneFailuresTest.<RuntimeException>sneaky(failure);
        });

        db.open(spec.withName("opened"));
        db.execute(1L, spec.withName("run"), "SELECT 1");
        db.test(spec.withName("tested"));
        final CompletableFuture<QueryPort.Rows> rows = db.query(spec.withName("queried"), "SELECT 1", 10);
        final CompletableFuture<QueryPort.Rows> columns = db.describe(spec.withName("described"), "t");

        final String message = failure.getMessage();
        assertThat(sink.await(Intent.ConnectionFailed.class, f -> f.name().equals("opened"), WAIT).error())
                .isEqualTo(message);
        assertThat(sink.await(Intent.SqlFailed.class, f -> f.requestId() == 1L, WAIT).message()).isEqualTo(message);
        assertThat(sink.await(Intent.ConnectionTested.class, t -> t.name().equals("tested"), WAIT).ok()).isFalse();
        assertFails(rows);
        assertFails(columns);
    }

    private DbAdapter adapter(final int maxRows, final int healthSeconds,
                              final UnaryOperator<ConnectionSpec> credentials) {
        return new DbAdapter(sink, results, new SchemaRegistry(),
                new DbSettings(0, maxRows, 500, healthSeconds, 60_000L), credentials);
    }

    /** One answer of the driver, which may fail instead. */
    @FunctionalInterface
    private interface Answer {
        boolean get() throws SQLException;
    }

    /** The records a logger published. */
    private static final class Log extends Handler {

        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        @Override
        public void publish(final LogRecord r) {
            records.add(r);
        }

        @Override
        public void flush() {
            // nothing is buffered
        }

        @Override
        public void close() {
            // nothing is open
        }

        List<LogRecord> warnings() {
            return records.stream().filter(r -> r.getLevel().equals(Level.WARNING)).toList();
        }
    }

    /**
     * A driver whose connections run no SQL: a statement answers an empty result with no columns. The test sets the
     * answers (volatile: the test's thread writes them, the lane's thread reads them) before the call that asks.
     */
    private static final class FakeDriver implements Driver {

        private final List<Connection> closed = new CopyOnWriteArrayList<>();
        private final List<Integer> rowLimits = new CopyOnWriteArrayList<>();
        /** Whether the connection was in autocommit, for each statement executed. */
        private final List<Boolean> autoCommits = new CopyOnWriteArrayList<>();
        private volatile Answer execute = () -> true;
        private volatile Answer networkTimeout = () -> true;
        private volatile Answer valid = () -> true;
        private volatile Answer autoCommit = () -> true;
        private volatile Answer close = () -> true;
        private volatile Answer rollback = () -> true;
        /** Whether the connections pass for the PostgreSQL driver's, on which a SELECT is streamed. */
        private volatile boolean postgres;

        @Override
        public Connection connect(final String url, final Properties info) {
            return acceptsURL(url) ? connection() : null;
        }

        @Override
        public boolean acceptsURL(final String url) {
            return url.endsWith('/' + DATABASE);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(final String url, final Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("no parent logger");
        }

        private static ResultSet resultSet() {
            return proxy(ResultSet.class, (_, method, _) -> switch (method.getName()) {
                case "getMetaData" -> proxy(ResultSetMetaData.class, (_, _, _) -> 0); // asked for the column count
                case "next" -> false;
                case "close" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        private static <T> T proxy(final Class<T> type, final InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(LaneFailuresTest.class.getClassLoader(), new Class<?>[]{type},
                    handler));
        }

        private Connection connection() {
            final AtomicBoolean auto = new AtomicBoolean(true);
            return proxy(Connection.class, (self, method, args) -> switch (method.getName()) {
                case "isClosed" -> closed.stream().anyMatch(c -> c == self);
                case "close" -> {
                    closed.add((Connection) self);
                    close.get();
                    yield null;
                }
                case "isValid" -> valid.get();
                case "setNetworkTimeout" -> {
                    networkTimeout.get();
                    yield null;
                }
                case "createStatement" -> statement(auto);
                case "getAutoCommit" -> auto.get();
                case "isWrapperFor" -> postgres;
                case "unwrap" -> proxy(BaseConnection.class, (_, _, _) -> TransactionState.IDLE); // asked for no more
                case "commit" -> null;
                case "rollback" -> {
                    rollback.get();
                    yield null;
                }
                case "setAutoCommit" -> {
                    autoCommit.get();
                    auto.set((Boolean) args[0]);
                    yield null;
                }
                case "abort" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        private Statement statement(final AtomicBoolean auto) {
            return proxy(Statement.class, (_, method, args) -> switch (method.getName()) {
                case "execute" -> {
                    autoCommits.add(auto.get());
                    yield execute.get();
                }
                case "setMaxRows" -> {
                    rowLimits.add((Integer) args[0]);
                    yield null;
                }
                case "getResultSet" -> resultSet();
                case "getMoreResults" -> false;
                case "getLargeUpdateCount" -> -1L;
                case "setQueryTimeout", "setFetchSize", "cancel", "close" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }
    }
}
