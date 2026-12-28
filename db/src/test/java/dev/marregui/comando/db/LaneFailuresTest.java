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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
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
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.RecordingSink;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What [DbAdapter] and its [Lane] do when the driver, or the code that fills the credentials in, fails in a way no
/// server can be made to show; a driver of the test's own stands in for the server's.
/// - Every call is answered when the failure is an unchecked exception or an error, not only an [SQLException].
/// - A run asks the driver for no more rows than it keeps and one, and a released run's result is not kept.
/// - A refused network timeout and a failed validity check leave a warning in the log.
/// - Of two errors in a row the first is thrown on, and the second attached to it and logged.
/// - A close waits for the lane's thread, stops a statement about to start or running, and leaves no late login open.
/// - A cancel before a run starts is told at once, and a close that ends an open transaction leaves a notice.
/// - A close that gives up on a login answers the schema load that waits, and a load takes the place of one that waits.
/// - A run has one end, whatever fails after it, and a cancel the driver drops is sent again.
class LaneFailuresTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    /// The database name [FakeDriver] answers for; the PostgreSQL driver is asked first and is refused the port.
    private static final String DATABASE = "lane-failures";
    private static final int MAX_ROWS = 1_000;
    /// How often a close meets the end of a login: without the lane's lock 2 to 5 of them
    /// failed, in three runs.
    private static final int CLOSE_ROUNDS = 200;
    /// How long a close spins for the lane's thread before it parks. A choice: a login ends well within it.
    private static final long SPIN_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private final RecordingSink sink = new RecordingSink();
    private final ResultRegistry results = new ResultRegistry();
    private final Requests requests = new Requests(results);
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

    /// A validity check that ends in an error loses the connection and tells it lost, not left shown as open.
    @Test
    void anErrorFromAValidityCheckLosesTheConnection() {
        db.close();
        db = adapter(MAX_ROWS, 1, UnaryOperator.identity());
        driver.valid = () -> {
            throw new OutOfMemoryError("test");
        };
        db.open(spec);

        assertThat(sink.await(Intent.ConnectionLost.class, WAIT).name()).isEqualTo("local");
        assertThat(driver.closed).hasSize(1);
    }

    /// An error from the network timeout, set before a query or a description or lifted after it, answers the caller
    /// and drops the connection, whose protocol it left at an unknown point.
    @Test
    void anErrorFromTheNetworkTimeoutAnswersTheCallerAndDropsTheConnection() throws Exception {
        driver.networkTimeout = () -> {
            throw new OutOfMemoryError("test");
        };
        assertFails(db.query(spec, "SELECT 1", 10));
        assertFails(db.describe(spec, "t"));
        // each caller is answered before its connection is closed
        Await.until("both connections closed", WAIT, () -> driver.closed.size() == 2);

        final AtomicInteger calls = new AtomicInteger();
        driver.networkTimeout = () -> {
            if (calls.incrementAndGet() == 2) {
                throw new OutOfMemoryError("test"); // the reset
            }
            return true;
        };
        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        db.query(spec, "SELECT 2", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(driver.closed).hasSize(3);
    }

    /// An error from asking whether the connection is still open answers the query, closes the connection and tells it
    /// closed.
    @Test
    void anErrorFromAskingWhetherTheConnectionIsOpenClosesIt() throws Exception {
        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        driver.isClosed = () -> {
            throw new OutOfMemoryError("test");
        };

        assertFails(db.query(spec, "SELECT 2", 10));

        assertThat(sink.await(Intent.ConnectionClosed.class, WAIT).name()).isEqualTo("local");
        assertThat(driver.closed).hasSize(1);
    }

    /// A statement ends in an error and so does its own close: the first error is the one thrown on, with the second
    /// attached to it, and the second is in the log.
    @Test
    void theErrorOfAStatementIsKeptWhenItsCloseFailsToo() {
        final Error first = new OutOfMemoryError("statement");
        final Error second = new StackOverflowError("close");
        driver.execute = () -> {
            throw first;
        };
        driver.statementClose = () -> {
            throw second;
        };

        assertThat(thrownByARun()).isSameAs(first);
        assertThat(first.getSuppressed()).containsExactly(second);
        assertThat(log.warnings()).extracting(LogRecord::getThrown).contains(second);
    }

    /// The rollback of a streamed run ends in an error and so does the close of the connection it lost: the first is
    /// thrown on, with the second attached to it.
    @Test
    void theErrorOfARollbackIsKeptWhenTheCloseFailsToo() {
        final Error first = new OutOfMemoryError("rollback");
        final Error second = new StackOverflowError("close");
        driver.postgres = true;
        driver.rollback = () -> {
            throw first;
        };
        driver.close = () -> {
            throw second;
        };

        assertThat(thrownByARun()).isSameAs(first);
        assertThat(first.getSuppressed()).containsExactly(second);
        assertThat(sink.of(Intent.ConnectionLost.class)).hasSize(1);
    }

    /// The close returns once the lane's thread has ended: a connection whose own close takes a while is closed by
    /// then. The driver's close goes on when the closing thread waits, or returned without waiting.
    @Test
    void theCloseWaitsForTheLanesThread() throws Exception {
        final AtomicBoolean returned = new AtomicBoolean();
        final AtomicBoolean waited = new AtomicBoolean();
        final AtomicReference<Thread> closer = new AtomicReference<>();
        withLane(lane -> {
            query(lane, spec).get(WAIT.toSeconds(), TimeUnit.SECONDS);
            driver.close = () -> {
                Await.until("the closing thread waits, or is back", WAIT, () -> returned.get()
                        || closer.get() != null && closer.get().getState() == Thread.State.TIMED_WAITING);
                waited.set(!returned.get());
                return true;
            };
            final Thread thread = Threads.fork("lane-failures-closer", () -> {
                lane.finishClose(System.nanoTime() + WAIT.toNanos());
                returned.set(true);
            });
            closer.set(thread);
            assertThat(thread.join(WAIT)).isTrue();
            Await.until("the connection closed", WAIT, () -> Threads.alive("db-local").isEmpty());
        });

        assertThat(waited).as("the close waited for the connection's").isTrue();
    }

    /// The user quits just before a query or a description starts its statement: it is not sent, and its caller is told
    /// so.
    @Test
    void aQuitJustBeforeAStatementStartsKeepsItFromTheServer() throws Exception {
        for (final boolean describe : List.of(false, true)) {
            // asked first: a close that comes before the caller has queued the question is told in other words
            final CountDownLatch asked = new CountDownLatch(1);
            withLane(lane -> {
                driver.createStatement = () -> {
                    await(asked);
                    lane.beginClose();
                    return true;
                };
                final CompletableFuture<QueryPort.Rows> out = describe ? describe(lane) : query(lane, spec);
                asked.countDown();

                assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .hasMessageContaining("the statement did not run");
            });
        }
        assertThat(driver.autoCommits).as("statements executed").isEmpty();
    }

    /// The user quits while a query or a description runs: its statement is cancelled at once, not left to its timeout.
    @Test
    void aQuitCancelsTheStatementOfAQueryThatRuns() throws Exception {
        for (final boolean describe : List.of(false, true)) {
            final CountDownLatch running = new CountDownLatch(1);
            final CountDownLatch cancelled = new CountDownLatch(1);
            driver.execute = () -> {
                running.countDown();
                await(cancelled);
                throw new SQLException("cancelled", "57014");
            };
            driver.cancel = () -> {
                cancelled.countDown();
                return true;
            };
            withLane(lane -> {
                final CompletableFuture<QueryPort.Rows> out = describe ? describe(lane) : query(lane, spec);
                assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                lane.beginClose();

                assertThat(cancelled.await(WAIT.toSeconds() / 2, TimeUnit.SECONDS)).as("cancel sent").isTrue();
                assertFails(out);
            });
        }
    }

    /// A run that meets the lane's close is told cancelled once and its request ends, whichever comes first: a closed
    /// lane sends nothing to the server, and a statement that runs is cancelled.
    @Test
    void aRunThatMeetsTheCloseIsToldCancelledWhicheverComesFirst() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);
        driver.execute = () -> {
            running.countDown();
            await(cancelled);
            throw new SQLException("cancelled", "57014");
        };
        driver.cancel = () -> {
            cancelled.countDown();
            return true;
        };
        for (final boolean closeFirst : List.of(true, false)) {
            sink.clear();
            withLane(lane -> {
                if (closeFirst) {
                    lane.beginClose();
                }
                requests.queue(1L);
                assertThat(lane.execute(1L, spec, "SELECT 1")).isTrue();
                if (!closeFirst) {
                    assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                }
                lane.close(); // the lane's thread has ended

                assertThat(sink.of(Intent.SqlCancelled.class)).as("told, close first: " + closeFirst).hasSize(1);
                assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
                requests.cancel(1L);
                assertThat(requests.isCancelled(1L)).as("still live, close first: " + closeFirst).isFalse();
                assertThat(driver.statements).hasSize(closeFirst ? 0 : 1);
            });
        }
    }

    /// A login that outlasts the close's wait and then succeeds leaves no connection open: the lane's thread closes it.
    @Test
    void aLoginThatEndsAfterTheCloseGaveUpIsClosed() throws Exception {
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        driver.connect = () -> {
            connecting.countDown();
            return awaitThroughInterrupts(go);
        };
        withLane(lane -> {
            final CompletableFuture<QueryPort.Rows> out = query(lane, spec);
            assertThat(connecting.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            lane.finishClose(System.nanoTime()); // no time left: it gives up on the login
            assertThat(driver.closed).isEmpty();
            go.countDown();

            Await.until("the late connection closed", WAIT, () -> driver.closed.size() == 1);
            assertFails(out);
        });
    }

    /// A close gives up on a login while a schema load waits for the end of a QuestDB transaction, and the login ends
    /// as the closing thread runs the tasks left: both threads then answer what waits. Neither fails, every question is
    /// answered and both connections are closed. The two are let go together, right before they take what waits, the
    /// closing thread a little later each round; the many questions make the taking long enough for them to meet.
    @Test
    void aCloseThatGivesUpAsTheLoginEndsAnswersTheLoadThatWaits() throws Exception {
        driver.postgres = true;
        driver.reported = Map.of("questdb_version", "10.4.0");
        final List<Throwable> thrown = new CopyOnWriteArrayList<>();
        final Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((_, e) -> thrown.add(e)); // what the lane's thread throws
        try {
            for (int round = 0; round < CLOSE_ROUNDS; round++) {
                final long laterNanos = round * 100L;
                withLane(lane -> closeAsTheLoginEnds(lane, laterNanos, thrown));
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before);
        }
        assertThat(thrown).as(thrown.size() + " failures in " + CLOSE_ROUNDS + " rounds").isEmpty();
    }

    /// A run cancelled while the lane logs in for it is told cancelled at once, before the login ends, and once.
    @Test
    void aCancelDuringALoginIsToldBeforeTheLoginEnds() throws Exception {
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        driver.connect = () -> {
            connecting.countDown();
            return await(go);
        };
        db.execute(1L, spec, "SELECT 1");
        assertThat(connecting.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        db.cancel(1L);

        assertToldCancelledBefore(go, 1L);
    }

    /// A run cancelled while it waits behind another is told cancelled at once, before the other ends, and once.
    @Test
    void aCancelOfAQueuedRunIsToldBeforeItsTurn() throws Exception {
        final CountDownLatch running = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        driver.execute = () -> {
            running.countDown();
            return await(go);
        };
        db.execute(1L, spec, "SELECT 1");
        assertThat(running.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        db.execute(2L, spec, "SELECT 2");
        db.cancel(2L);

        assertToldCancelledBefore(go, 2L);
    }

    /// A run cancelled during a login that then fails is told cancelled, and neither it nor the connection as failed.
    @Test
    void aCancelDuringALoginThatFailsIsTheOnlyEndTold() throws Exception {
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        driver.connect = () -> {
            connecting.countDown();
            awaitThroughInterrupts(go);
            throw new SQLException("refused", "28P01");
        };
        db.execute(1L, spec, "SELECT 1");
        assertThat(connecting.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        db.cancel(1L);
        go.countDown();
        db.close(); // the lane's thread has ended

        assertThat(sink.of(Intent.SqlCancelled.class)).hasSize(1);
        assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
        assertThat(sink.of(Intent.ConnectionFailed.class)).isEmpty();
    }

    /// A login that succeeds in spite of its cancel's interrupt keeps its connection, and the interrupt stays in the
    /// login: what the lane does with the connection next is not interrupted.
    @Test
    void theInterruptOfALoginDoesNotOutlastIt() throws Exception {
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        driver.connect = () -> {
            connecting.countDown();
            return awaitThroughInterrupts(go); // returns with the thread interrupted
        };
        driver.autoCommit = () -> interrupted.complete(Thread.currentThread().isInterrupted());
        db.execute(1L, spec, "SELECT 1");
        assertThat(connecting.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        db.cancel(1L);
        go.countDown();

        assertThat(interrupted.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isFalse();
    }

    /// A cancel that comes late stops the release of an agent's savepoint in the user's transaction: the transaction
    /// goes on without what the agent did, and the agent is told that it failed.
    @Test
    void aCancelThatComesLateCostsTheAgentsStatementAndNotTheUsersTransaction() throws Exception {
        driver.postgres = true;
        driver.reported = Map.of("IntervalStyle", "postgres");
        final AtomicBoolean cancelled = new AtomicBoolean();
        driver.execute = () -> {
            final String sql = driver.statements.getLast();
            if (sql.equals("BEGIN") || sql.startsWith("ROLLBACK TO SAVEPOINT")) {
                driver.transaction = TransactionState.OPEN;
            } else if (sql.startsWith("RELEASE") && cancelled.compareAndSet(false, true)) {
                driver.transaction = TransactionState.FAILED;
                throw new SQLException("cancelled", "57014");
            }
            return true;
        };
        db.execute(1L, spec, "BEGIN");
        db.execute(2L, spec, "DELETE FROM t");
        final CompletableFuture<QueryPort.Rows> agents = db.query(spec, "DELETE FROM u", 10);

        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind it
        assertThat(cancelled).isTrue();
        assertThat(driver.transaction).isEqualTo(TransactionState.OPEN);
        assertFails(agents);
    }

    /// Another user saved for the connection while a transaction is open on it: the old connection's close ends the
    /// transaction, and the notice that says so is still shown once the new connection is open.
    @Test
    void anEditThatEndsAnOpenTransactionIsTold() throws Exception {
        driver.postgres = true;
        db.query(spec, "BEGIN", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        driver.transaction = TransactionState.OPEN;
        final ConnectionSpec edited = new ConnectionSpec("local", spec.host(), spec.port(), DATABASE, "other", "p",
                false, "disable");
        db.query(edited, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);

        final Reducer reducer = new Reducer(new FakeClock());
        AppState s = States.twoPanels().withConnections(List.of(ConnectionState.closed(edited)));
        for (final Intent i : sink.intents()) {
            s = reducer.apply(s, i).state();
        }
        assertThat(s.notice().text()).contains("local", "transaction");
        assertThat(sink.of(Intent.Notify.class)).hasSize(1);
    }

    /// Closing a connection with a transaction open, as an edit of an open connection does, is told too; closing one
    /// with none is not.
    @Test
    void aCloseThatEndsAnOpenTransactionIsTold() throws Exception {
        driver.postgres = true;
        db.query(spec, "SELECT 1", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        db.close("local");
        sink.await(Intent.ConnectionClosed.class, WAIT);
        assertThat(sink.of(Intent.Notify.class)).isEmpty();
        sink.clear();

        db.query(spec, "BEGIN", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        driver.transaction = TransactionState.FAILED;
        db.close("local");
        sink.await(Intent.ConnectionClosed.class, WAIT);
        assertThat(sink.of(Intent.Notify.class)).singleElement()
                .satisfies(n -> assertThat(n.level()).isEqualTo(Notice.Level.WARN));
    }

    /// An error or an unchecked exception while the driver is asked for a second result, after the run was told
    /// completed, tells no second end; an error still costs the connection.
    @Test
    void aFailureAfterARunCompletedTellsNoSecondEnd() throws Exception {
        long id = 0L;
        for (final Throwable failure : List.of(new StackOverflowError("more"), new IllegalStateException("more"))) {
            driver.more = () -> {
                throw LaneFailuresTest.<RuntimeException>sneaky(failure);
            };
            db.execute(++id, spec, "SELECT 1; SELECT 2");
            final long run = id;
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == run, WAIT);
            db.query(spec, "SELECT 3", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind the run
        }

        assertThat(sink.of(Intent.SqlCompleted.class)).hasSize(2);
        assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
        assertThat(sink.of(Intent.ConnectionLost.class)).hasSize(1);
    }

    /// A result whose close fails after its run was told completed tells no second end.
    @Test
    void aResultWhoseCloseFailsTellsNoSecondEnd() throws Exception {
        final CountDownLatch closing = new CountDownLatch(1);
        driver.resultClose = () -> {
            closing.countDown();
            throw new SQLException("close", "22000");
        };
        db.execute(1L, spec, "SELECT 1");
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
        await(closing); // the run is told completed before its result is closed
        driver.resultClose = () -> true;
        db.query(spec, "SELECT 2", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind the run

        assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
    }

    /// A run cancelled after it is told started and before the driver has its statement, whose cancel the driver drops
    /// as nothing runs yet, is cancelled again once it runs: it ends well before the abort, and keeps its connection.
    @Test
    void aCancelBeforeTheDriverRunsTheStatementIsSentAgain() throws Exception {
        final CountDownLatch dropped = new CountDownLatch(1);
        final CountDownLatch reached = new CountDownLatch(1);
        final AtomicBoolean executing = new AtomicBoolean();
        driver.cancel = () -> {
            (executing.get() ? reached : dropped).countDown();
            return true;
        };
        driver.execute = () -> {
            db.cancel(1L);
            await(dropped);
            executing.set(true);
            await(reached);
            throw new SQLException("cancelled", "57014");
        };
        db.execute(1L, spec, "SELECT 1");

        sink.await(Intent.SqlCancelled.class, c -> c.requestId() == 1L, WAIT.plus(WAIT));
        assertThat(reached.getCount()).as("a cancel reached the running statement").isZero();
        driver.execute = () -> true;
        db.query(spec, "SELECT 2", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind the run, whose end is over
        assertThat(sink.of(Intent.ConnectionLost.class)).isEmpty();
    }

    /// Schema loads asked one after the other while the user has a transaction open on QuestDB: the last takes the
    /// place of those before it, so one load runs once the transaction ends, and it shows the tree the first was
    /// asked to show.
    @Test
    void aSchemaLoadTakesThePlaceOfTheOneThatWaits() throws Exception {
        final String tables = "SELECT table_name FROM tables() ORDER BY table_name";
        driver.postgres = true;
        driver.reported = Map.of("questdb_version", "10.4.0");
        driver.execute = () -> {
            driver.transaction = TransactionState.OPEN;
            return true;
        };
        db.execute(1L, spec, "BEGIN");
        db.loadSchema(spec, true);
        db.loadSchema(spec, false);
        db.loadSchema(spec, false);
        assertFails(db.query(spec, "SELECT 1", 10)); // behind them, and refused in the user's transaction
        assertThat(driver.statements).as("nothing loads in the transaction").doesNotContain(tables);

        driver.execute = () -> {
            driver.transaction = TransactionState.IDLE;
            return true;
        };
        db.execute(2L, spec, "COMMIT");
        db.query(spec, "SELECT 2", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind what waited for the commit

        assertThat(driver.statements).filteredOn(tables::equals).hasSize(1);
        assertThat(sink.of(Intent.ShowView.class)).hasSize(1);
        assertThat(sink.of(Intent.Notify.class)).isEmpty();
    }

    /// Of the descriptions two schema loads ask in a transaction, all the newer load's wait for its end and are
    /// answered then; the older load's end as overtaken, whether they came before the newer's or after.
    @Test
    void theDescriptionsOfTheNewestLoadWaitTogether() throws Exception {
        driver.postgres = true;
        driver.reported = Map.of("questdb_version", "10.4.0");
        driver.execute = () -> {
            driver.transaction = TransactionState.OPEN;
            return true;
        };
        withLane(lane -> {
            query(lane, spec).get(WAIT.toSeconds(), TimeUnit.SECONDS); // leaves a transaction open
            final Lane.Load older = new Lane.Load(1L, () -> true, false);
            final Lane.Load newer = new Lane.Load(2L, () -> true, false);
            final CompletableFuture<QueryPort.Rows> before = describe(lane, older);
            final CompletableFuture<QueryPort.Rows> first = describe(lane, newer);
            final CompletableFuture<QueryPort.Rows> second = describe(lane, newer);
            final CompletableFuture<QueryPort.Rows> after = describe(lane, older);
            for (final CompletableFuture<QueryPort.Rows> overtaken : List.of(before, after)) {
                assertThatThrownBy(() -> overtaken.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .hasCauseInstanceOf(Lane.Overtaken.class);
            }
            assertThat(List.of(first, second)).noneMatch(CompletableFuture::isDone);

            driver.execute = () -> {
                driver.transaction = TransactionState.IDLE;
                return true;
            };
            query(lane, spec).get(WAIT.toSeconds(), TimeUnit.SECONDS); // ends the transaction
            first.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            second.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        });
    }

    /// A query behind an empty statement streams its rows as any query does: it runs out of autocommit.
    @Test
    void aQueryBehindAnEmptyStatementStreams() {
        driver.postgres = true;
        db.execute(1L, spec, "; /* first */ ;SELECT 1");

        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
        assertThat(driver.autoCommits).containsExactly(false);
    }

    /** True once {@code latch} opens, as a login does that an interrupt does not end; fails past {@link #WAIT}. */
    private static boolean awaitThroughInterrupts(final CountDownLatch latch) {
        final long deadlineNanos = System.nanoTime() + WAIT.toNanos();
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (latch.await(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                    throw new IllegalStateException("the test did not let the login go on");
                } catch (final InterruptedException _) {
                    interrupted = true; // the login under test goes on
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Spins until {@code met}, for {@code nanos} at most. */
    private static void spin(final long nanos, final BooleanSupplier met) {
        final long startNanos = System.nanoTime();
        while (!met.getAsBoolean() && System.nanoTime() - startNanos < nanos) {
            Thread.onSpinWait();
        }
    }

    private static CompletableFuture<QueryPort.Rows> query(final Lane lane, final ConnectionSpec spec) {
        final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
        assertThat(lane.query(spec, "SELECT 1", 10, out, null)).isTrue();
        return out;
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

    private CompletableFuture<QueryPort.Rows> describe(final Lane lane) {
        return describe(lane, null);
    }

    private CompletableFuture<QueryPort.Rows> describe(final Lane lane, final Lane.Load load) {
        final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
        assertThat(lane.describe(spec, "t", out, load)).isTrue();
        return out;
    }

    /**
     * One round of a close that gives up on a login: the closing thread and the lane's thread wait for each other at
     * the last call each makes before it takes the questions that wait; the closing thread goes on {@code laterNanos}
     * after they met. What the close throws is added to {@code thrown}.
     */
    private void closeAsTheLoginEnds(final Lane lane, final long laterNanos, final List<Throwable> thrown)
            throws Exception {
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final CountDownLatch laneThere = new CountDownLatch(1);
        final CountDownLatch closerThere = new CountDownLatch(1);
        driver.closed.clear();
        driver.connect = () -> true;
        driver.networkTimeout = () -> true;
        driver.transaction = TransactionState.IDLE;
        driver.execute = () -> {
            driver.transaction = TransactionState.OPEN;
            return true;
        };
        query(lane, spec).get(WAIT.toSeconds(), TimeUnit.SECONDS); // leaves a transaction open
        driver.connect = () -> {
            connecting.countDown();
            return awaitThroughInterrupts(go);
        };
        final Lane.Load load = new Lane.Load(1L, () -> true, false);
        final List<CompletableFuture<QueryPort.Rows>> waiting = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
            assertThat(lane.query(spec, "SELECT 1", 10, out, load)).isTrue();
            waiting.add(out);
        }
        final ConnectionSpec other = new ConnectionSpec("local", spec.host(), spec.port(), DATABASE, "other", "p",
                false, "disable");
        final CompletableFuture<QueryPort.Rows> login = query(lane, other);
        assertThat(connecting.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        driver.networkTimeout = () -> {
            if (login.isDone()) { // the timeout lifted after the answer: the lane's last call of the driver
                laneThere.countDown();
                awaitThroughInterrupts(closerThere);
            }
            return true;
        };
        query(lane, other).whenComplete((_, _) -> { // answered by the closing thread
            go.countDown();
            closerThere.countDown();
            // spinning, as a parked thread wakes later than the lane's takes what waits; on the test's platform thread
            spin(SPIN_NANOS, () -> laneThere.getCount() == 0);
            awaitThroughInterrupts(laneThere);
            spin(laterNanos, () -> false);
        });
        try {
            lane.finishClose(System.nanoTime()); // no time left: it gives up on the login
        } catch (final RuntimeException e) {
            thrown.add(e);
            return;
        }

        Await.until("both connections closed", WAIT, () -> driver.closed.size() == 2);
        assertThat(waiting).allMatch(CompletableFuture::isCompletedExceptionally);
    }

    /** What a run throws on to its thread, whose end closes the adapter waits for. */
    private Throwable thrownByARun() {
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((_, e) -> thrown.set(e));
        try {
            db.execute(1L, spec, "SELECT 1");
            Await.until("the run threw", WAIT, () -> thrown.get() != null);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before);
        }
        return thrown.get();
    }

    /** The request is told cancelled while {@code go} is shut, and nothing more is told of it after. */
    private void assertToldCancelledBefore(final CountDownLatch go, final long requestId) throws Exception {
        try {
            sink.await(Intent.SqlCancelled.class, c -> c.requestId() == requestId, WAIT.dividedBy(2));
        } finally {
            go.countDown();
        }
        db.query(spec, "SELECT 3", 10).get(WAIT.toSeconds(), TimeUnit.SECONDS); // behind the cancelled run
        assertThat(sink.of(Intent.SqlCancelled.class)).hasSize(1);
        assertThat(sink.of(Intent.SqlStarted.class)).noneMatch(i -> i.requestId() == requestId);
    }

    /** Runs {@code body} with a lane of its own named as the connection, closed after. */
    private void withLane(final LaneBody body) throws Exception {
        final ScheduledExecutorService timer = Threads.timedStrand("lane-failures-timer");
        final ExecutorService cancellers = Threads.strand("lane-failures-cancel");
        final Lane lane = new Lane("local", sink, requests, new DbSettings(0, MAX_ROWS, 500, 60, 60_000L),
                timer, cancellers, _ -> {
                }, UnaryOperator.identity());
        try {
            body.run(lane);
        } finally {
            lane.close();
            timer.shutdownNow();
            cancellers.shutdownNow();
        }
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

    /** What a test does with a lane of its own. */
    @FunctionalInterface
    private interface LaneBody {
        void run(Lane lane) throws Exception;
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
        private final List<String> statements = new CopyOnWriteArrayList<>();
        /** Whether the connection was in autocommit, for each statement executed. */
        private final List<Boolean> autoCommits = new CopyOnWriteArrayList<>();
        private volatile Answer connect = () -> true;
        private volatile Answer createStatement = () -> true;
        private volatile Answer execute = () -> true;
        private volatile Answer cancel = () -> true;
        private volatile Answer statementClose = () -> true;
        private volatile Answer isClosed = () -> true;
        private volatile Answer more = () -> false;
        private volatile Answer resultClose = () -> true;
        private volatile Answer networkTimeout = () -> true;
        private volatile Answer valid = () -> true;
        private volatile Answer autoCommit = () -> true;
        private volatile Answer close = () -> true;
        private volatile Answer rollback = () -> true;
        /** Whether the connections pass for the PostgreSQL driver's, on which a SELECT is streamed. */
        private volatile boolean postgres;
        private volatile TransactionState transaction = TransactionState.IDLE;
        /** What the server says of itself at login. */
        private volatile Map<String, String> reported = Map.of();

        @Override
        public Connection connect(final String url, final Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            connect.get();
            return connection();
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

        private static <T> T proxy(final Class<T> type, final InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(LaneFailuresTest.class.getClassLoader(), new Class<?>[]{type},
                    handler));
        }

        private ResultSet resultSet() {
            return proxy(ResultSet.class, (_, method, _) -> switch (method.getName()) {
                case "getMetaData" -> proxy(ResultSetMetaData.class, (_, _, _) -> 0); // asked for the column count
                case "next" -> false;
                case "close" -> {
                    resultClose.get();
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        private Connection connection() {
            final AtomicBoolean auto = new AtomicBoolean(true);
            return proxy(Connection.class, (self, method, args) -> switch (method.getName()) {
                case "isClosed" -> {
                    isClosed.get();
                    yield closed.stream().anyMatch(c -> c == self);
                }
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
                case "createStatement" -> {
                    createStatement.get();
                    yield statement(auto);
                }
                case "getAutoCommit" -> auto.get();
                case "isWrapperFor" -> postgres;
                case "unwrap" -> proxy(BaseConnection.class, (_, asked, _) -> // asked for no more
                        asked.getName().equals("getParameterStatuses") ? reported : transaction);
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
                    statements.add((String) args[0]);
                    autoCommits.add(auto.get());
                    yield execute.get();
                }
                case "executeQuery" -> {
                    statements.add((String) args[0]);
                    autoCommits.add(auto.get());
                    execute.get();
                    yield resultSet();
                }
                case "cancel" -> {
                    cancel.get();
                    yield null;
                }
                case "close" -> {
                    statementClose.get();
                    yield null;
                }
                case "setMaxRows" -> {
                    rowLimits.add((Integer) args[0]);
                    yield null;
                }
                case "getResultSet" -> resultSet();
                case "getMoreResults" -> more.get();
                case "getLargeUpdateCount" -> -1L;
                case "setQueryTimeout", "setFetchSize" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }
    }
}
