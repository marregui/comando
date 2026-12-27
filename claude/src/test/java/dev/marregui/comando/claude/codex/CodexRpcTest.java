package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.claude.ChildTree;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Errands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [CodexRpc] speaks newline JSON-RPC with `fake-codex.sh` standing in for `codex app-server`.
///
/// - Matches responses to requests by id; an error response fails the request with its code.
/// - Delivers notifications and the server's requests to the listener, answering a request with its result.
/// - Reports the exit once, failing what is pending, whether the server dies or is closed.
class CodexRpcTest {

    private static final Duration WAIT = Duration.ofSeconds(15);

    private final Recorder listener = new Recorder();
    @TempDir
    Path tmp;
    private Path fake;
    private Path log;

    @BeforeEach
    void setUp() throws IOException {
        fake = tmp.resolve("fake-codex.sh");
        try (final InputStream in = getClass().getResourceAsStream("/fake-codex.sh")) {
            Files.write(fake, in.readAllBytes());
        }
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        log = tmp.resolve("received.jsonl");
    }

    /// A response completes its own request; an error response fails it with the server's code.
    @Test
    void responsesMatchTheirRequests() throws Exception {
        try (final CodexRpc rpc = start("error")) {
            final CompletableFuture<ObjectNode> init = rpc.request("initialize", Json.object());
            final CompletableFuture<ObjectNode> thread = rpc.request("thread/start", Json.object().put("cwd", "/"));

            assertThat(get(init).path("userAgent").asString()).startsWith("comando/0.172.0");
            assertThatThrownBy(() -> get(thread)).isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOfSatisfying(CodexRpc.Failure.class, f -> assertThat(f.code()).isEqualTo(-32600));
        }
    }

    /// Notifications reach the listener in order; a server request is answered with what the listener returns, and
    /// the message carries no `jsonrpc` field.
    @Test
    void theServerIsHeardAndAnswered() throws Exception {
        listener.answer = Json.object().put("decision", "accept");
        try (final CodexRpc rpc = start("request")) {
            get(rpc.request("initialize", Json.object()));
            assertThat(rpc.notify("initialized", null)).isTrue();
            get(rpc.request("turn/start", Json.object().put("threadId", "thr-1")));

            Awaitility.await().atMost(WAIT).until(() -> listener.calls.contains("notification turn/completed"));
            assertThat(listener.calls).containsSubsequence("notification turn/started",
                    "request item/commandExecution/requestApproval", "notification turn/completed");
            final List<String> lines = Mapped.lines(log);
            assertThat(lines).contains("{\"method\":\"initialized\"}");
            assertThat(lines).contains("{\"id\":\"srv-1\",\"result\":{\"decision\":\"accept\"}}");
            assertThat(lines).noneMatch(l -> l.contains("jsonrpc"));
        }
    }

    /// Repeated expired promotions reclaim their pending slots while the peer is still alive and dropping replies.
    @Test
    void promotionTimeoutsDropPendingRequests() throws Exception {
        try (final CodexRpc rpc = start("crash");
                final TurnEffortEndpoint endpoint = new TurnEffortEndpoint(Duration.ofMillis(500))) {
            get(rpc.request("initialize", Json.object()));
            try (final TurnEffortEndpoint.Registration run = endpoint.register(Runnable::run, (turn, result) ->
                    rpc.request("turn/settings/update", Json.object().put("threadId", turn.threadId())
                            .put("turnId", turn.turnId()).put("effort", "high"), result))) {
                run.publish(new TurnEffortEndpoint.Turn("thr-1", "turn-1"));
                for (int attempt = 0; attempt < 3; attempt++) {
                    assertThat(TurnEffortEndpointTest.runCommand(run.command())).isEqualTo(1);
                    assertThat(rpc.isAlive()).isTrue();
                    assertThat(rpc.pendingRequests()).isZero();
                }
            }
            assertThat(Mapped.lines(log).stream().map(Json::tryReadTree)
                    .filter(line -> "turn/settings/update".equals(line.path("method").asString("")))
                    .map(line -> line.path("params").path("turnId").asString("")))
                    .containsExactly("turn-1", "turn-1", "turn-1");
            assertThatThrownBy(() -> get(rpc.request("turn/start", Json.object())))
                    .hasCauseInstanceOf(CodexRpc.Failure.class);
        }
    }

    /// A server that dies fails what is pending and reports its code and stderr once, a later close included; a
    /// request after the exit fails at once.
    @Test
    void anExitIsReportedOnce() throws Exception {
        final CodexRpc rpc = start("crash");
        get(rpc.request("initialize", Json.object()));
        final CompletableFuture<ObjectNode> turn = rpc.request("turn/start", Json.object());

        assertThatThrownBy(() -> get(turn)).cause().isInstanceOfSatisfying(CodexRpc.Failure.class,
                f -> assertThat(f.code()).isEqualTo(-1));
        Awaitility.await().atMost(WAIT).until(() -> listener.calls.size() >= 1 && !rpc.isAlive());
        rpc.close();
        assertThat(listener.calls).containsExactly("exited 3 fake codex crashed");
        assertThat(rpc.request("initialize", Json.object())).isCompletedExceptionally();
    }

    /// Close ends a server that is waiting for input, reports its exit once, and leaves its input closed.
    @Test
    void closeEndsTheServer() throws Exception {
        final CodexRpc rpc = start("");
        get(rpc.request("initialize", Json.object()));
        final long pid = rpc.pid();

        rpc.close();
        rpc.close();
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        assertThat(rpc.isAlive()).isFalse();
        assertThat(rpc.notify("initialized", null)).isFalse();
        assertThat(listener.calls).containsExactly("exited 0 ");
    }

    /// An interrupted close cuts its grace period short: it kills the server at once and returns with the interrupt
    /// status set, though a child that escaped the kill still holds the server's output.
    @Test
    void anInterruptedCloseReturnsAtOnce() throws Exception {
        final CodexRpc rpc = start("escaped");
        get(rpc.request("initialize", Json.object()));
        final long pid = rpc.pid();
        final AtomicBoolean stillInterrupted = new AtomicBoolean();
        final long tookMillis;
        try (final Errands closing = new Errands("test-rpc-close")) {
            // a grace period past the test's wait: only the interrupt ends it
            final long graceDeadlineNanos = System.nanoTime() + WAIT.toNanos();
            final Thread closer = closing.start("test-rpc-close-s", () -> {
                rpc.close(graceDeadlineNanos);
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            });
            // the server execs its last sleep only once the child that holds its output has left its tree
            Awaitility.await().atMost(WAIT).until(() -> closer.getState() == Thread.State.TIMED_WAITING
                    && ProcessHandle.of(pid).flatMap(h -> h.info().command()).orElse("").endsWith("sleep"));
            final long interruptedNanos = System.nanoTime();
            closer.interrupt();
            closer.join(WAIT);
            tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptedNanos);
            assertThat(closer.isAlive()).isFalse();
        }

        assertThat(tookMillis).isLessThan(CodexRpc.CLOSE_WAIT_MILLIS / 2);
        assertThat(stillInterrupted).isTrue();
        // killed, not awaited: the system may take a moment to end it after the close has returned
        Awaitility.await("the killed server's end").atMost(WAIT)
                .until(() -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    /// Both failed walks still allow forced termination of a reader holding an outstanding history request.
    @Test
    void failedDescendantDiscoveryStillClosesTheServer() throws Exception {
        final List<String> argv = List.of("/usr/bin/env", "FAKE_CODEX_MODE=stuck-history", "FAKE_CODEX_LOG=" + log,
                fake.toString(), "app-server");
        final AtomicReference<Process> child = new AtomicReference<>();
        final AtomicInteger walks = new AtomicInteger();
        try (final CodexRpc rpc = CodexRpc.start("history", argv, tmp, listener, process -> {
            child.set(process);
            walks.incrementAndGet();
            throw new IllegalStateException("descendants unavailable");
        }, ChildTree.ANY)) {
            get(rpc.request("initialize", Json.object()));
            final long pid = rpc.pid();
            final CompletableFuture<ObjectNode> page = rpc.request("thread/turns/list", Json.object());
            try {
                Awaitility.await().atMost(WAIT).until(() -> rpc.pendingRequests() == 1
                        && Mapped.lines(log).stream().map(Json::tryReadTree)
                                .anyMatch(line -> "thread/turns/list".equals(line.path("method").asString(""))));
                assertThatCode(rpc::close).doesNotThrowAnyException();
                assertThat(walks).hasValue(2);
                assertThatThrownBy(() -> get(page)).hasCauseInstanceOf(CodexRpc.Failure.class);
                assertThat(rpc.pendingRequests()).isZero();
                assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
                Awaitility.await().atMost(WAIT).until(() -> !listener.calls.isEmpty());
                assertThat(listener.calls).singleElement().satisfies(exit -> assertThat(exit).startsWith("exited ")
                        .isNotEqualTo("exited 0 "));
            } finally {
                // Reap the owned stand-in even if the close under test failed before destroying it.
                if (child.get() != null && child.get().isAlive()) {
                    child.get().destroyForcibly();
                    child.get().waitFor(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                }
            }
        }
    }

    /// A server that never reads its input cannot hold the close: a message larger than the pipe waits to be written,
    /// and the close still ends the server within its grace period and the wait after the kill.
    @Test
    void closeEndsAServerThatDoesNotReadItsInput() throws Exception {
        final CodexRpc rpc = CodexRpc.start("deaf", List.of("/bin/sleep", "20"), tmp, listener);
        final long tookMillis;
        try (final Errands sending = new Errands("test-rpc-send")) {
            final Thread sender = sending.start("test-rpc-send-s",
                    () -> rpc.notify("big", Json.object().put("text", "x".repeat(1 << 20))));
            // the sender has either handed the message over, or has had time to fill the pipe and be held by it
            sender.join(Duration.ofMillis(500));
            final long startNanos = System.nanoTime();
            rpc.close();
            tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        }

        assertThat(tookMillis).isLessThan(3 * CodexRpc.CLOSE_WAIT_MILLIS);
        assertThat(listener.calls).singleElement().satisfies(exit -> assertThat(exit).startsWith("exited "));
    }

    /// A server that works on after its input closed is asked to end with SIGTERM, and gets the time to clean up: it
    /// writes `cleaned` half a second after the signal, and its own exit code is the one reported.
    @Test
    void aServerThatIgnoresItsClosedInputEndsOnTheTerminate() throws Exception {
        final Path rungs = tmp.resolve("rungs");
        final CodexRpc rpc = startScript("trap 'echo term >> rungs; sleep 0.5; echo cleaned >> rungs; exit 7' TERM; "
                + ": > ready; cat > /dev/null; echo eof >> rungs; while :; do sleep 0.05; done");

        rpc.close();

        assertThat(Mapped.lines(rungs)).containsExactly("eof", "term", "cleaned");
        // the shell may add a line of its own about the child that the signal ended too
        assertThat(listener.calls).singleElement().satisfies(exit -> assertThat(exit).startsWith("exited 7 "));
    }

    /// A server that ignores its closed input and the SIGTERM after it is killed.
    @Test
    void aServerThatIgnoresTheTerminateIsKilled() throws Exception {
        final Path rungs = tmp.resolve("rungs");
        final CodexRpc rpc = startScript("trap 'echo term >> rungs' TERM; : > ready; cat > /dev/null; "
                + "echo eof >> rungs; while :; do sleep 0.05; done");
        final ProcessHandle server = rpc.handle();
        try {
            rpc.close();

            assertThat(Mapped.lines(rungs)).containsExactly("eof", "term");
            assertThat(server.isAlive()).isFalse();
        } finally {
            server.destroyForcibly();
        }
    }

    /// What a server started and left behind by exiting on its closed input is asked to end first, and killed when it
    /// ignores that: the child is found although it is no longer the server's.
    @Test
    void aChildThatOutlivesItsServerIsAskedToEndThenKilled() throws Exception {
        final Path rungs = tmp.resolve("rungs");
        final CloseNotes notes = new CloseNotes();
        final CodexRpc rpc = startScript("(trap 'echo term >> rungs' TERM; : > ready; while :; do sleep 0.05; done) & "
                + "echo $! > child.pid; cat > /dev/null; exit 0", notes::descendants);
        final ProcessHandle child = ProcessHandle.of(Long.parseLong(Mapped.lines(tmp.resolve("child.pid")).getFirst()))
                .orElseThrow();
        try {
            notes.close(rpc);

            final Supplier<String> closing = () -> notes.describe(child, listener.calls);
            assertThat(rungs).as(closing).exists();
            assertThat(Mapped.lines(rungs)).as(closing).containsExactly("term");
            Awaitility.await("the killed child's end").atMost(WAIT).until(() -> !child.isAlive());
            // the shell may add a line of its own about the child's sleep, which the signal ended too
            assertThat(listener.calls).singleElement()
                    .satisfies(exit -> assertThat(exit).as(closing).startsWith("exited 0 "));
        } finally {
            child.destroyForcibly();
        }
    }

    /// What the server starts once its input has closed is ended with it, although the server, having exited, is no
    /// longer its parent when the SIGTERM goes out.
    @Test
    void aChildStartedDuringTheCloseEndsWithTheServer() throws Exception {
        final CodexRpc rpc = startScript(
                ": > ready; cat > /dev/null; sleep 61 & echo $! > late.pid; sleep 0.5; exit 0");

        rpc.close();

        assertEnds(Long.parseLong(Mapped.lines(tmp.resolve("late.pid")).getFirst()));
    }

    /// What a child of the server starts after the server has exited, here on the SIGTERM the child ignores, is killed
    /// with that child.
    @Test
    void whatAChildStartsAfterItsServerExitedEndsWithTheChild() throws Exception {
        final CodexRpc rpc = startScript("(trap '[ -f late.pid ] || { sleep 61 & echo $! > late.pid; }' TERM; "
                + ": > ready; while :; do sleep 0.05; done) & echo $! > child.pid; cat > /dev/null; exit 0");
        final long child = Long.parseLong(Mapped.lines(tmp.resolve("child.pid")).getFirst());

        rpc.close();

        assertEnds(child);
        assertEnds(Long.parseLong(Mapped.lines(tmp.resolve("late.pid")).getFirst()));
    }

    /// An error thrown while a message is handled ends the server, so the exit is reported and what is pending fails;
    /// the server is not left running with nobody reading it.
    @Test
    void anErrorInTheReaderEndsTheServer() throws Exception {
        final List<String> argv = List.of("/bin/sh", "-c", "echo '{\"method\":\"boom\"}'; exec sleep 20");
        final CompletableFuture<Integer> exit = new CompletableFuture<>();
        try (final CodexRpc rpc = CodexRpc.start("error", argv, tmp, new CodexRpc.Listener() {
            @Override
            public void notification(final String method, final ObjectNode params) {
                throw new AssertionError("thrown by the test");
            }

            @Override
            public ObjectNode request(final String method, final ObjectNode params) {
                return null;
            }

            @Override
            public void exited(final int code, final String error) {
                exit.complete(code);
            }
        })) {
            // well under the 20 s the server would live on its own
            assertThat(exit.get(10, TimeUnit.SECONDS)).isNotZero();
            assertThat(rpc.isAlive()).isFalse();
        }
    }

    /// A line that is no JSON is skipped with a warning, which shows in a log kept at its default level; the message
    /// after it still arrives.
    @Test
    void aLineThatIsNoJsonIsSkippedWithAWarning() throws Exception {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
                // nothing is held back
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        final Logger logger = Logger.getLogger(CodexRpc.class.getName());
        logger.addHandler(handler);
        final List<String> argv = List.of("/bin/sh", "-c",
                "echo 'not json'; echo '{\"method\":\"after\"}'; exec sleep 20");
        try (final CodexRpc _ = CodexRpc.start("noise", argv, tmp, listener)) {
            Awaitility.await().atMost(WAIT).until(() -> listener.calls.contains("notification after"));
            assertThat(records).extracting(LogRecord::getLevel).contains(Level.WARNING);
        } finally {
            logger.removeHandler(handler);
        }
    }

    /// Process `pid`, signalled by a close, ends within [#WAIT]; it is killed when it does not.
    private static void assertEnds(final long pid) {
        try {
            Awaitility.await("the end of process " + pid).atMost(WAIT)
                    .until(() -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        } finally {
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    private static ObjectNode get(final CompletableFuture<ObjectNode> future)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
    }

    private CodexRpc start(final String mode) throws IOException {
        return CodexRpc.start("s", List.of("/usr/bin/env", "FAKE_CODEX_MODE=" + mode, "FAKE_CODEX_LOG=" + log,
                fake.toString(), "app-server"), tmp, listener);
    }

    /// A server that is `script`, run by the shell in [#tmp], once it has created `ready` there.
    private CodexRpc startScript(final String script) throws IOException {
        return startScript(script, Process::descendants);
    }

    /// As [#startScript(String)], the server's descendants found by `descendants`.
    private CodexRpc startScript(final String script, final Function<Process, Stream<ProcessHandle>> descendants)
            throws IOException {
        final CodexRpc rpc = CodexRpc.start("s", List.of("/bin/sh", "-c", script), tmp, listener, descendants,
                ChildTree.ANY);
        Awaitility.await("the script is ready").atMost(WAIT).until(() -> Files.exists(tmp.resolve("ready"))
                && (!script.contains("child.pid") || Files.size(tmp.resolve("child.pid")) > 0));
        return rpc;
    }

    /// What one close did to the server's descendants and when, for the message of an assertion that fails after it.
    /// The close walks and signals on the test's thread, so nothing here is shared.
    private static final class CloseNotes {
        private final List<String> steps = new ArrayList<>();
        // one stand-in per process: the close looks a process up among those it has already found
        private final Map<ProcessHandle, ProcessHandle> standIns = new HashMap<>();
        private long startNanos;
        private long tookMillis;

        void close(final CodexRpc rpc) {
            startNanos = System.nanoTime();
            rpc.close();
            tookMillis = sinceStartMillis();
        }

        String describe(final ProcessHandle child, final List<String> exits) {
            return "close took " + tookMillis + " ms; child " + child.pid() + " alive now: " + child.isAlive()
                    + "; close did " + steps + "; listener got " + exits;
        }

        Stream<ProcessHandle> descendants(final Process server) {
            final List<ProcessHandle> found = server.descendants().toList();
            steps.add("walk found " + found.stream().map(ProcessHandle::pid).toList() + " at " + sinceStartMillis()
                    + " ms");
            return found.stream().map(h -> standIns.computeIfAbsent(h, this::standIn));
        }

        private long sinceStartMillis() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        }

        /// `handle` itself in all it does, with each `destroy` (SIGTERM) and `destroyForcibly` (SIGKILL) noted.
        private ProcessHandle standIn(final ProcessHandle handle) {
            return (ProcessHandle) Proxy.newProxyInstance(CodexRpcTest.class.getClassLoader(),
                    new Class<?>[]{ProcessHandle.class}, (self, method, args) -> {
                        if ("equals".equals(method.getName())) {
                            return self == args[0];
                        }
                        final long atMillis = sinceStartMillis();
                        final Object result;
                        try {
                            result = method.invoke(handle, args);
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                        if (method.getName().startsWith("destroy")) {
                            steps.add(method.getName() + ' ' + handle.pid() + " at " + atMillis + " ms: " + result);
                        }
                        return result;
                    });
        }
    }

    /// What the server sent the listener, one line each; answers a request with {@link #answer}.
    private static final class Recorder implements CodexRpc.Listener {
        private final List<String> calls = new CopyOnWriteArrayList<>();
        // written by the test thread before the server starts; read by the reader
        private volatile ObjectNode answer;

        @Override
        public void notification(final String method, final ObjectNode params) {
            calls.add("notification " + method);
        }

        @Override
        public ObjectNode request(final String method, final ObjectNode params) {
            calls.add("request " + method);
            return answer;
        }

        @Override
        public void exited(final int code, final String error) {
            calls.add("exited " + code + ' ' + error);
        }
    }
}
