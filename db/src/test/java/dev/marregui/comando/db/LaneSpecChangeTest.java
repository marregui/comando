package dev.marregui.comando.db;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.reduce.Transition;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.RecordingSink;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [Lane] when the connection it is named for changes: a statement runs on the server its own spec names, never on the
/// one an earlier spec opened.
///
/// - the change may come while the lane connects, is idle or runs a statement, or as a removal and a new save
/// - the old connection is closed, and one login at a time is made to the new server
/// - a change that leaves the login where it was keeps the connection
/// - a cancel, a close and a failure during the reconnect end as they do during a first connect
/// - a cancel, a close of the lane and a disconnect end the login they meet: the next statement does not wait for it
class LaneSpecChangeTest {

    /// The bound on each wait, which a passing test ends early; a choice, generous for a loaded CI runner.
    private static final Duration WAIT = Duration.ofSeconds(20);
    /// The bound on what the stub server holds, past any wait of a test, which it must not end by giving up.
    private static final Duration HOLD = WAIT.multipliedBy(3);
    /// Makes the driver's own bounds on a login ten minutes, far past every wait here: what the tests see end was
    /// ended. A setting in the URL wins over the lane's.
    private static final String PATIENT = "?loginTimeout=600&connectTimeout=600&sslResponseTimeout=600000";
    /// How many logins are cancelled as they end; a choice, a few seconds in all.
    private static final int RACES = 200;

    private final RecordingSink sink = new RecordingSink();
    private final Requests requests = new Requests(new ResultRegistry());
    private final Reducer reducer = new Reducer(new FakeClock());
    private ScheduledExecutorService timer;
    private ExecutorService cancellers;
    private Lane lane;
    private Server old;
    private Server fresh;

    @BeforeEach
    void setUp() throws IOException {
        old = new Server();
        fresh = new Server();
        timer = Threads.timedStrand("lane-change-timer");
        cancellers = Threads.strand("lane-change-cancel");
        lane = new Lane("c", sink, requests, new DbSettings(0, 1_000, 500, 60, 1_000L), timer, cancellers, _ -> {
        }, UnaryOperator.identity());
    }

    @AfterEach
    void tearDown() throws IOException {
        old.close();
        fresh.close();
        lane.close();
        timer.shutdownNow();
        cancellers.shutdownNow();
    }

    /// The connection is saved for a test server while a read still connects to production: the write an agent was
    /// allowed for the test server runs there and nowhere else, and the connection to production is closed.
    @Test
    void aWriteAfterAnEditWhileConnectingRunsOnTheNewServerOnly() throws Exception {
        old.holdLogins();
        final ConnectionSpec test = fresh.spec();
        final AppState closed = bound(old.spec());
        final CompletableFuture<QueryPort.Rows> read = read(old.spec(), "SELECT 1");
        old.awaitLogin();
        final Transition saved = reducer.apply(closed, new Intent.SaveConnection("c", test));
        assertThat(saved.effects()).as("a connection not known as open is not closed")
                .noneMatch(Effect.CloseDb.class::isInstance);
        old.releaseLogins();
        read.get(WAIT.toSeconds(), TimeUnit.SECONDS);

        writeAsAgent(reducer.apply(saved.state(), sink.await(Intent.ConnectionOpened.class, WAIT)).state(), test);

        assertThat(old.sql()).containsExactly("SELECT 1");
        assertThat(fresh.sql()).containsExactly("DELETE FROM t");
        assertMovedOnce();
    }

    /// The same edit once the read is done and the lane is idle, its opening not yet applied to the state.
    @Test
    void aWriteAfterAnEditWhileIdleRunsOnTheNewServerOnly() throws Exception {
        final AppState closed = bound(old.spec());
        read(old.spec(), "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        final AppState saved = reducer.apply(closed, new Intent.SaveConnection("c", fresh.spec())).state();

        writeAsAgent(saved, fresh.spec());

        assertThat(old.sql()).containsExactly("SELECT 1");
        assertThat(fresh.sql()).containsExactly("DELETE FROM t");
        assertMovedOnce();
    }

    /// A connection removed and saved again under its name for another server, while the lane of that name is open.
    @Test
    void aWriteAfterARemovalAndANewSaveOfTheNameRunsOnTheNewServerOnly() throws Exception {
        final AppState closed = bound(old.spec());
        read(old.spec(), "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        final AppState removed = reducer.apply(closed, new Intent.RemoveConnection("c")).state();
        final AppState saved = reducer.apply(removed, new Intent.SaveConnection("", fresh.spec())).state();

        writeAsAgent(reducer.apply(saved, new Intent.BindConnection(States.P2, "c")).state(), fresh.spec());

        assertThat(old.sql()).containsExactly("SELECT 1");
        assertThat(fresh.sql()).containsExactly("DELETE FROM t");
        assertMovedOnce();
    }

    /// An edit while a statement runs: that statement ends on the server it was sent to, the next runs on the new one.
    @Test
    void aStatementRunningDuringAnEditEndsWhereItBeganAndTheNextRunsOnTheNewServer() throws Exception {
        old.holdStatements();
        execute(1L, old.spec(), "UPDATE a SET x = 1");
        old.awaitStatement();
        execute(2L, fresh.spec(), "UPDATE b SET x = 1");
        old.releaseStatements();

        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT);
        assertThat(old.sql()).containsExactly("UPDATE a SET x = 1");
        assertThat(fresh.sql()).containsExactly("UPDATE b SET x = 1");
        assertMovedOnce();
    }

    /// Another password or production flag logs in to the same place, so the connection stays; another user or TLS
    /// mode makes a new one.
    @Test
    void onlyAChangeOfTheLoginOrItsTlsReconnects() throws Exception {
        final ConnectionSpec spec = old.spec();
        final int port = spec.port();
        read(spec, "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        read(spec.withPassword("other"), "SELECT 2").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        read(new ConnectionSpec("c", "127.0.0.1", port, "db", "u", "", true, "disable"), "SELECT 3")
                .get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(old.logins()).isEqualTo(1);

        read(new ConnectionSpec("c", "127.0.0.1", port, "db", "u", "", false, "allow"), "SELECT 4")
                .get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(old.logins()).isEqualTo(2);

        read(new ConnectionSpec("c", "127.0.0.1", port, "db", "v", "", false, "allow"), "SELECT 5")
                .get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(old.logins()).isEqualTo(3);
        Await.until("both replaced connections closed", WAIT, () -> old.ended() == 2);
    }

    /// A cancel while the lane logs in to the new server: the statement is told as cancelled and never sent, its login
    /// ends, and the lane takes the next one on a new connection.
    @Test
    void aStatementCancelledDuringTheReconnectIsNeverSent() throws Exception {
        read(old.spec(), "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        fresh.holdLogins();
        execute(1L, fresh.spec(), "DELETE FROM t");
        fresh.awaitLogin();
        final CompletableFuture<QueryPort.Rows> next = read(fresh.spec(), "SELECT 2");
        requests.cancel(1L);
        sink.await(Intent.SqlCancelled.class, c -> c.requestId() == 1L, WAIT);
        fresh.releaseLogins();

        next.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(fresh.sql()).containsExactly("SELECT 2");
        assertThat(fresh.logins()).isEqualTo(2);
        Await.until("the cancelled login's connection closed", WAIT, () -> fresh.ended() == 1);
        Await.until("the old connection closed", WAIT, () -> old.ended() == 1);
    }

    /// The server takes the connection and never answers the login: a cancel ends the login, a second one does nothing
    /// more, and the statement queued behind runs without waiting for the login's own end.
    @Test
    void aCancelEndsALoginTheServerNeverAnswers() {
        fresh.holdLogins();
        assertCancelFreesTheLane(fresh.patient("disable"), fresh::awaitLogin);

        fresh.releaseLogins(); // the stub reads again, and finds the connection closed
        Await.until("the connection closed", WAIT, () -> fresh.ended() == 1);
        assertThat(fresh.sql()).isEmpty();
    }

    /// The same when the server never answers whether it speaks TLS.
    @Test
    void aCancelEndsALoginWhoseTlsRequestIsNeverAnswered() {
        fresh.holdTls("");
        assertCancelFreesTheLane(fresh.patient("require"), fresh::awaitLogin);
        Await.until("the connection closed", WAIT, () -> fresh.ended() == 1);
    }

    /// The same when it says it does and never answers the handshake.
    @Test
    void aCancelEndsALoginWhoseTlsHandshakeIsNeverAnswered() {
        fresh.holdTls("S");
        assertCancelFreesTheLane(fresh.patient("require"), fresh::awaitLogin);
        Await.until("the connection closed", WAIT, () -> fresh.ended() == 1);
    }

    /// The same when the TLS mode has a second attempt without TLS: the cancel ends both.
    @Test
    void aCancelLeavesNoSecondAttemptWithoutTls() {
        fresh.holdTls("S");
        assertCancelFreesTheLane(fresh.patient("prefer"), fresh::awaitLogin);
        Await.until("the connection closed", WAIT, () -> fresh.ended() == 1);
        assertThat(fresh.logins()).isEqualTo(1);
    }

    /// A cancel that comes as the login ends, a little later each round: the statement has one end, the next one runs,
    /// and no connection is left beside the lane's own.
    @Test
    void aCancelAsTheLoginEndsLosesNoStatementAndNoConnection() {
        for (int round = 0; round < RACES; round++) {
            final long first = 2L * round;
            final long next = first + 1;
            final ConnectionSpec spec = round % 2 == 0 ? fresh.spec() : old.spec(); // each round logs in anew
            execute(first, spec, "UPDATE a SET x = 1");
            execute(next, spec, "UPDATE b SET x = 1");
            LockSupport.parkNanos(round * 50_000L); // up to 10 ms, past a login here
            requests.cancel(first);
            sink.await(Intent.SqlCompleted.class, c -> c.requestId() == next, WAIT);
            assertThat(ends(first)).as("ends told of the cancelled statement, round " + round).isEqualTo(1);
        }
        assertThat(sink.of(Intent.ConnectionFailed.class)).isEmpty();
        assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
        assertNoLoginLeft();
        lane.close();
        Await.until("every connection closed", WAIT,
                () -> old.ended() == old.logins() && fresh.ended() == fresh.logins());
    }

    /// A login the server refuses is told as before, with the server's reason: the connection and the statement failed.
    @Test
    void aRefusedPasswordIsToldAsAFailure() {
        fresh.refuseLogins();
        execute(1L, fresh.spec(), "UPDATE a SET x = 1");

        assertThat(sink.await(Intent.SqlFailed.class, WAIT).message()).contains("password authentication failed");
        assertThat(sink.of(Intent.ConnectionFailed.class)).hasSize(1);
        assertNoLoginLeft();
    }

    /// The user's Disconnect ends the login their Connect waits for, and is told closed, not failed.
    @Test
    void aDisconnectEndsTheLoginOfAnOpen() {
        fresh.holdLogins();
        assertThat(lane.open(fresh.patient("disable"))).isTrue();
        fresh.awaitLogin();
        assertThat(lane.disconnect()).isTrue();

        sink.await(Intent.ConnectionClosed.class, WAIT);
        assertThat(sink.of(Intent.ConnectionFailed.class)).isEmpty();
        assertNoLoginLeft();
        fresh.releaseLogins();
        Await.until("the connection closed", WAIT, () -> fresh.ended() == 1);
    }

    /// A Disconnect during the login of a statement leaves that login, and the statement runs: only its cancel ends it.
    @Test
    void aDisconnectLeavesTheLoginOfAStatement() {
        fresh.holdLogins();
        execute(1L, fresh.spec(), "UPDATE a SET x = 1");
        fresh.awaitLogin();
        assertThat(lane.disconnect()).isTrue();
        fresh.releaseLogins();

        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 1L, WAIT);
        sink.await(Intent.ConnectionClosed.class, WAIT);
        assertThat(fresh.logins()).isEqualTo(1);
    }

    /// A close of the lane ends the login it meets, so the user's quit does not wait for it.
    @Test
    void aCloseEndsTheLoginItMeets() {
        fresh.holdLogins();
        execute(1L, fresh.patient("disable"), "UPDATE a SET x = 1");
        fresh.awaitLogin();
        lane.beginClose();
        assertNoLoginLeft(); // before finishClose, whose bound ends what is left
        lane.finishClose(System.nanoTime() + WAIT.toNanos());

        assertThat(sink.of(Intent.ConnectionFailed.class)).isEmpty();
        assertThat(sink.of(Intent.SqlCancelled.class)).hasSize(1);
    }

    /// A close while the lane logs in to the new server closes that connection too, and the lane's thread ends.
    @Test
    void aCloseDuringTheReconnectEndsTheLaneAndBothConnections() throws Exception {
        read(old.spec(), "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        fresh.holdLogins();
        final CompletableFuture<QueryPort.Rows> _ = read(fresh.spec(), "SELECT 2");
        fresh.awaitLogin();
        lane.beginClose();
        fresh.releaseLogins();
        final long deadlineNanos = System.nanoTime() + WAIT.toNanos();
        lane.finishClose(deadlineNanos);
        assertThat(deadlineNanos - System.nanoTime()).as("nanoseconds left when the lane ended").isPositive();

        assertMovedOnce();
        Await.until("the new connection closed", WAIT, () -> fresh.ended() == 1);
        // the close returns when the executor has terminated, which its thread announces just before it ends
        Await.until("the lane's thread ended", WAIT, () -> Threads.alive("db-c").isEmpty());
    }

    /// A read that cannot reach the new server leaves the old connection closed and tells it, so the connection is not
    /// shown as open.
    @Test
    void aReconnectThatFailsTellsTheOldConnectionClosed() throws Exception {
        read(old.spec(), "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        final ConnectionSpec unreachable = fresh.spec();
        fresh.close();

        final CompletableFuture<QueryPort.Rows> read = read(unreachable, "SELECT 2");
        assertThatThrownBy(() -> read.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);

        assertThat(sink.await(Intent.ConnectionClosed.class, WAIT).name()).isEqualTo("c");
        Await.until("the old connection closed", WAIT, () -> old.ended() == 1);
    }

    /// A connection the server ended is told as lost by the read that finds it so, once: it was the last one known as
    /// open, and no reopening has to fail first.
    @Test
    void aConnectionTheServerEndedIsToldLostByTheNextRead() throws Exception {
        final ConnectionSpec spec = old.spec();
        read(spec, "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);
        old.close();

        final CompletableFuture<QueryPort.Rows> read = read(spec, "SELECT 2");
        assertThatThrownBy(() -> read.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);

        assertThat(sink.await(Intent.ConnectionLost.class, WAIT).name()).isEqualTo("c");
        lane.close();
        assertThat(sink.of(Intent.ConnectionLost.class)).hasSize(1);
    }

    /// The user quits while a write waits for the lane's first login: the write is told as cancelled and never sent.
    @Test
    void aWriteWaitingForItsLoginWhenTheLaneClosesIsNeverSent() {
        closeDuringLogin(() -> execute(1L, fresh.spec(), "DELETE FROM t"));

        assertThat(sink.of(Intent.SqlCancelled.class)).extracting(Intent.SqlCancelled::requestId).containsExactly(1L);
    }

    /// The same while the write waits for the login to another server.
    @Test
    void aWriteWaitingForItsReconnectWhenTheLaneClosesIsNeverSent() throws Exception {
        read(old.spec(), "SELECT 1").get(WAIT.toSeconds(), TimeUnit.SECONDS);

        closeDuringLogin(() -> execute(1L, fresh.spec(), "DELETE FROM t"));

        assertThat(sink.of(Intent.SqlCancelled.class)).extracting(Intent.SqlCancelled::requestId).containsExactly(1L);
        assertMovedOnce();
    }

    /// An agent's query that waits for a login when the lane closes is never sent, and its caller is told so.
    @Test
    void anAgentsQueryWaitingForItsLoginWhenTheLaneClosesIsNeverSent() {
        final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
        closeDuringLogin(() -> lane.query(fresh.spec(), "DELETE FROM t", 10, out, null));

        assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .hasMessageContaining("the statement did not run");
    }

    /// The same for its description of a table.
    @Test
    void aDescriptionWaitingForItsLoginWhenTheLaneClosesIsNeverSent() {
        final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
        closeDuringLogin(() -> lane.describe(fresh.spec(), "t", out, null));

        assertThatThrownBy(() -> out.get(WAIT.toSeconds(), TimeUnit.SECONDS))
                .hasMessageContaining("the statement did not run");
    }

    private static void assertNoLoginLeft() {
        Await.until("the logins' threads ended", WAIT, () -> loginThreads() == 0);
    }

    /// The threads that log in, comando's and the driver's own.
    private static long loginThreads() {
        return Threads.alive("db-login").size() + Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("PostgreSQL JDBC driver connection")).count();
    }

    /// Runs a statement whose login to `spec` is not answered and one behind it, cancels the first twice once `begun`
    /// returned, and checks that the second did not wait for the login's own end and that nothing of it is left.
    private void assertCancelFreesTheLane(final ConnectionSpec spec, final Runnable begun) {
        execute(1L, spec, "DELETE FROM t");
        begun.run();
        execute(2L, old.spec(), "UPDATE b SET x = 1");
        requests.cancel(1L);
        requests.cancel(1L);

        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == 2L, WAIT); // not the login's own end
        assertThat(sink.of(Intent.ConnectionFailed.class)).isEmpty();
        assertThat(sink.of(Intent.SqlFailed.class)).isEmpty();
        assertThat(sink.of(Intent.SqlCancelled.class)).extracting(Intent.SqlCancelled::requestId).containsExactly(1L);
        assertThat(old.sql()).containsExactly("UPDATE b SET x = 1");
        assertNoLoginLeft();
    }

    /// How many ends the statement was told.
    private long ends(final long requestId) {
        return sink.of(Intent.SqlCancelled.class).stream().filter(c -> c.requestId() == requestId).count()
                + sink.of(Intent.SqlCompleted.class).stream().filter(c -> c.requestId() == requestId).count()
                + sink.of(Intent.SqlFailed.class).stream().filter(c -> c.requestId() == requestId).count();
    }

    /// Closes the lane while `statement` waits for the login to the new server, which the server then answers: no
    /// statement reaches that server.
    private void closeDuringLogin(final Runnable statement) {
        fresh.holdLogins();
        statement.run();
        fresh.awaitLogin();
        lane.beginClose();
        fresh.releaseLogins();
        lane.finishClose(System.nanoTime() + WAIT.toNanos());

        Await.until("the connection closed", WAIT, () -> fresh.ended() == 1);
        assertThat(fresh.sql()).as("statements the server received").isEmpty();
    }

    /// Two panels, the second on connection `c`, which the state holds as closed.
    private AppState bound(final ConnectionSpec spec) {
        final AppState s = States.twoPanels().withConnections(List.of(ConnectionState.closed(spec)));
        return reducer.apply(s, new Intent.BindConnection(States.P2, "c")).state();
    }

    private CompletableFuture<QueryPort.Rows> read(final ConnectionSpec spec, final String sql) {
        final CompletableFuture<QueryPort.Rows> out = new CompletableFuture<>();
        assertThat(lane.query(spec, sql, 10, out, null)).isTrue();
        return out;
    }

    private void execute(final long requestId, final ConnectionSpec spec, final String sql) {
        requests.queue(requestId);
        assertThat(lane.execute(requestId, spec, sql)).isTrue();
    }

    /// Runs a write judged for `judged` as the reducer has it run in state `s`, and waits for its end.
    private void writeAsAgent(final AppState s, final ConnectionSpec judged) {
        final List<Effect.ExecuteSql> runs = reducer.apply(s, new Intent.RunText(States.P2, "DELETE FROM t",
                        Target.SQL, "foreman", Optional.of(judged))).effects().stream()
                .filter(Effect.ExecuteSql.class::isInstance).map(Effect.ExecuteSql.class::cast).toList();
        assertThat(runs).hasSize(1);
        final Effect.ExecuteSql run = runs.getFirst();
        execute(run.requestId(), run.spec(), run.sql());
        sink.await(Intent.SqlCompleted.class, c -> c.requestId() == run.requestId(), WAIT);
    }

    /// One login to each server, and the one to the old server ended.
    private void assertMovedOnce() {
        Await.until("the old connection closed", WAIT, () -> old.ended() == 1);
        assertThat(old.logins()).isEqualTo(1);
        assertThat(fresh.logins()).isEqualTo(1);
    }

    /**
     * A PostgreSQL server on the wire protocol that answers every statement with no rows. It holds a login, or a
     * statement, until told to answer.
     */
    private static final class Server implements AutoCloseable {

        private static final int SSL_REQUEST = 80877103;
        private static final int GSS_REQUEST = 80877104;
        private static final int CANCEL_REQUEST = 80877102;

        private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final int port = socket.getLocalPort();
        private final AtomicInteger logins = new AtomicInteger();
        private final AtomicInteger ended = new AtomicInteger();
        private final List<String> sql = new CopyOnWriteArrayList<>();
        private final List<Socket> accepted = new CopyOnWriteArrayList<>();
        private final CountDownLatch loginGo = new CountDownLatch(1);
        private final CountDownLatch statementGo = new CountDownLatch(1);
        private final Thread acceptor;
        /** Written by the test before the lane connects; read by the connections' threads. */
        private volatile boolean loginsHeld;
        /** Written by the test before the lane connects; read by the connections' threads. */
        private volatile boolean statementsHeld;
        /** Written by the test before the lane connects; read by the connections' threads. */
        private volatile boolean loginsRefused;
        /**
         * What a request for TLS gets before the server falls silent; null for a no, and the login goes on. Written by
         * the test before the lane connects; read by the connections' threads.
         */
        private volatile String tlsAnswer;

        Server() throws IOException {
            acceptor = Threads.fork("lane-change-server", this::accept);
        }

        /**
         * Closes the server and its connections. The thread in accept may take one more login after the socket's close
         * returned, until it wakes; once it has ended, a login is refused.
         */
        @Override
        public void close() throws IOException {
            socket.close();
            Await.until("the server's accepting thread ended", WAIT, () -> !acceptor.isAlive());
            for (final Socket s : accepted) {
                s.close();
            }
        }

        ConnectionSpec spec() {
            return new ConnectionSpec("c", "127.0.0.1", port, "db", "u", "", false, "disable");
        }

        /** The server for a login that only its caller ends. */
        ConnectionSpec patient(final String sslMode) {
            return new ConnectionSpec("c", "127.0.0.1", port, "db" + PATIENT, "u", "", false, sslMode);
        }

        void refuseLogins() {
            loginsRefused = true;
        }

        void holdTls(final String answer) {
            tlsAnswer = answer;
        }

        void holdLogins() {
            loginsHeld = true;
        }

        void holdStatements() {
            statementsHeld = true;
        }

        void releaseLogins() {
            loginGo.countDown();
        }

        void releaseStatements() {
            statementGo.countDown();
        }

        void awaitLogin() {
            Await.until("a login", WAIT, () -> logins() == 1);
        }

        void awaitStatement() {
            Await.until("a statement", WAIT, () -> !sql.isEmpty());
        }

        int logins() {
            return logins.get();
        }

        /** The logged-in connections that ended. */
        int ended() {
            return ended.get();
        }

        List<String> sql() {
            return sql;
        }

        private static void message(final DataOutputStream out, final char type, final byte[] body)
                throws IOException {
            out.writeByte(type);
            out.writeInt(4 + body.length);
            out.write(body);
        }

        private static byte[] text(final String s) {
            return s.getBytes(StandardCharsets.UTF_8);
        }

        private static void await(final CountDownLatch go) throws IOException, InterruptedException {
            if (!go.await(HOLD.toSeconds(), TimeUnit.SECONDS)) {
                throw new IOException("the test did not release the server [waitSeconds=" + HOLD.toSeconds() + ']');
            }
        }

        private void accept() {
            while (!socket.isClosed()) {
                try {
                    final Socket s = socket.accept();
                    accepted.add(s);
                    Threads.fork("lane-change-conn", () -> serve(s));
                } catch (final IOException _) {
                    return; // closed
                }
            }
        }

        private void serve(final Socket s) {
            try (s) {
                final DataInputStream in = new DataInputStream(s.getInputStream());
                final DataOutputStream out = new DataOutputStream(s.getOutputStream());
                int len = in.readInt();
                int code = in.readInt();
                while (code == SSL_REQUEST || code == GSS_REQUEST) {
                    in.readNBytes(len - 8);
                    if (code == SSL_REQUEST && tlsAnswer != null) {
                        fallSilent(in, out);
                        return;
                    }
                    out.writeByte('N');
                    out.flush();
                    len = in.readInt();
                    code = in.readInt();
                }
                in.readNBytes(len - 8);
                if (code == CANCEL_REQUEST) {
                    return;
                }
                logins.incrementAndGet();
                try {
                    login(out);
                    answer(in, out);
                } finally {
                    ended.incrementAndGet();
                }
            } catch (final IOException _) {
                // the client went
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }

        /** Answers the request for TLS, or not, and nothing after it, until the client ends the connection. */
        private void fallSilent(final DataInputStream in, final DataOutputStream out) throws IOException {
            logins.incrementAndGet();
            try {
                out.writeBytes(tlsAnswer);
                out.flush();
                in.readAllBytes();
            } finally {
                ended.incrementAndGet();
            }
        }

        private void login(final DataOutputStream out) throws IOException, InterruptedException {
            if (loginsHeld) {
                await(loginGo);
            }
            if (loginsRefused) {
                message(out, 'E', text("SFATAL\000C28P01\000Mpassword authentication failed\000\000"));
                out.flush();
                return;
            }
            message(out, 'R', new byte[4]);
            for (final String parameter : List.of("server_version\00016.0\000", "client_encoding\000UTF8\000",
                    "DateStyle\000ISO, MDY\000", "integer_datetimes\000on\000",
                    "standard_conforming_strings\000on\000")) {
                message(out, 'S', text(parameter));
            }
            message(out, 'K', new byte[8]);
            message(out, 'Z', text("I"));
            out.flush();
        }

        /** Answers messages until the client ends the connection. */
        private void answer(final DataInputStream in, final DataOutputStream out)
                throws IOException, InterruptedException {
            for (int type = in.read(); type >= 0; type = in.read()) {
                final byte[] body = in.readNBytes(in.readInt() - 4);
                switch (type) {
                    case 'Q' -> { // a setup statement during connect
                        message(out, 'C', text("SET\000"));
                        message(out, 'Z', text("I"));
                    }
                    case 'P' -> {
                        sql.add(new String(body, StandardCharsets.UTF_8).split("\000", -1)[1]);
                        if (statementsHeld) {
                            await(statementGo);
                        }
                        message(out, '1', new byte[0]);
                    }
                    case 'B' -> message(out, '2', new byte[0]);
                    case 'C' -> message(out, '3', new byte[0]);
                    case 'D' -> {
                        if (body.length > 0 && body[0] == 'S') {
                            message(out, 't', new byte[2]);
                        }
                        message(out, 'n', new byte[0]);
                    }
                    case 'E' -> message(out, 'C', text("SET\000"));
                    case 'S' -> message(out, 'Z', text("I"));
                    default -> {
                        // Flush and the rest need no answer
                    }
                }
                out.flush();
            }
        }
    }
}
