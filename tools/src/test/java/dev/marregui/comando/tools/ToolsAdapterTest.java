package dev.marregui.comando.tools;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.result.Formats;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// [ToolsAdapter] runs Gradle with its console, reads the watched folders' trees, and moves entries to the Trash.
/// - Gradle runs in the build root and reports failed tests with their place; a run after close starts nothing.
/// - Arguments split like a shell; a missing build is reported.
/// - Cancel stops the whole process tree, even one that ignores SIGTERM; a child holding the output open does not keep
///   the run going. A cancel that comes after the end, twice, or as the run ends leaves nothing behind.
/// - Every run is told as finished once, one that ends in an `Error` too, whose process is stopped.
/// - Each run reads the settings again; a console closed during its run is released when the run ends.
/// - Folder trees are sent when read and when changed, ordered (the index first, folders, day folders by date, files),
///   without hidden, build and excluded entries; a watched folder is read only as deep as the folder tabs (Kit, Brain,
///   Scratchpad) show it.
/// - An unreadable folder or subfolder says so in its tree; a large, deep or linked folder is bounded and says so.
/// - Entries go to the Trash and leave their lines in the nearest listing; nothing goes without a Trash or outside the
///   folder.
class ToolsAdapterTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final String REPORT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="dev.x.LaneTest" tests="2" skipped="0" failures="1" errors="0" time="0.5">
              <testcase name="cancelReturnsFast()" classname="dev.x.LaneTest" time="0.4">
                <failure message="expected: 1 but was: 2" type="org.opentest4j.AssertionFailedError">\
            org.opentest4j.AssertionFailedError: expected: 1 but was: 2
            \tat dev.x.LaneTest.cancelReturnsFast(LaneTest.java:42)
            </failure>
              </testcase>
              <testcase name="opens()" classname="dev.x.LaneTest" time="0.1"/>
            </testsuite>
            """;

    private final RecordingSink sink = new RecordingSink();
    private final ConsoleRegistry consoles = new ConsoleRegistry();

    /// A run asked for after the adapter closed ends at once with `Not started: comando is closing` and no command
    /// line.
    @Test
    void aRunAskedForAfterCloseStartsNoProcess(@TempDir final Path dir) throws Exception {
        fakeBuild(dir);
        final ToolsAdapter tools = adapter();
        tools.close();
        tools.runGradle(8L, dir.toString(), "test");
        final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
        assertThat(end.runId()).isEqualTo(8L);
        assertThat(consoles.of(8L).text(0)).contains("Not started: comando is closing").doesNotContain("args:");
    }

    /// A Gradle run with one failing test of two ends with exit code 1, `1 of 2 tests failed`, a suite tree whose
    /// failed test carries its message and a link to its source line, and the quoted `--tests` argument passed without
    /// its quotes.
    @Test
    void gradleRunsInTheBuildRootAndReportsFailedTests(@TempDir final Path dir) throws Exception {
        fakeBuild(dir);
        adapter().runGradle(7L, dir.resolve("db/sub").toString(), ":db:test --tests 'Lane*'");
        final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
        assertThat(end.runId()).isEqualTo(7L);
        assertThat(end.exitCode()).isEqualTo(1);
        assertThat(end.tests().label()).isEqualTo("1 of 2 tests failed");
        final ViewSpec.TreeNode suite = end.tests().children().getFirst();
        assertThat(suite.label()).isEqualTo("LaneTest");
        assertThat(suite.children().getFirst().label()).isEqualTo("✗ cancelReturnsFast()");
        assertThat(suite.children().getFirst().detail()).isEqualTo("expected: 1 but was: 2");
        assertThat(suite.children().getFirst().link()).endsWith("db/src/test/java/dev/x/LaneTest.java#42");
        assertThat(end.failures()).containsKey("LaneTest.cancelReturnsFast()");
        // the quotes group the argument as a shell would and do not reach Gradle
        assertThat(consoles.of(7L).text(0)).contains("--console=plain :db:test --tests Lane*")
                .contains("args: --console=plain :db:test --tests Lane*").contains("Exit code 1");
    }

    /// A build folder the run cannot read does not stop it: the run ends and the readable reports still count.
    @Test
    void anUnreadableDirectoryInTheBuildStillEndsTheRun(@TempDir final Path dir) throws Exception {
        fakeBuild(dir);
        final Path locked = Files.createDirectories(dir.resolve("db/build/test-results/locked"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            adapter().runGradle(4L, dir.toString(), "test");
            final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
            assertThat(end.runId()).isEqualTo(4L);
            assertThat(end.tests().label()).as("the readable reports still count").isEqualTo("1 of 2 tests failed");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /// [Args#split] honours single and double quotes and backslash escapes, keeps an empty quoted argument, gives
    /// nothing for blanks, and refuses an unclosed quote.
    @Test
    void argumentsSplitLikeAShell() {
        assertThat(Args.split("stalls --thread 'event-loop-*'")).containsExactly("stalls", "--thread", "event-loop-*");
        assertThat(Args.split("--thread \"C2 CompilerThread*\" x\\ y"))
                .containsExactly("--thread", "C2 CompilerThread*", "x y");
        assertThat(Args.split("  ")).isEmpty();
        assertThat(Args.split("a '' b")).containsExactly("a", "", "b");
        Assertions.assertThatThrownBy(() -> Args.split("a 'b")).isInstanceOf(IllegalArgumentException.class);
    }

    /// A Gradle run in a folder with no `gradlew` above it ends with exit code 2 and says `No gradlew`.
    @Test
    void noBuildAboveTheDirectoryIsReported(@TempDir final Path dir) throws Exception {
        adapter().runGradle(3L, dir.toString(), "build");
        assertThat(sink.await(Intent.CommandFinished.class, WAIT).exitCode()).isEqualTo(2);
        assertThat(consoles.of(3L).text(0)).contains("No gradlew");
    }

    /// Cancelling a run whose script started a child ends it cancelled within 5 s, and that child, `sleep`, is stopped.
    @Test
    void cancelStopsTheProcessTree(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\nsleep 30 &\necho $! > pid\necho started\nwait\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        final ToolsAdapter tools = adapter();
        tools.runGradle(5L, dir.toString(), "build");
        Await.until("the script\'s first line", () -> consoles.of(5L).text(0).contains("started"));
        final ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(dir.resolve("pid")).strip()))
                .orElseThrow(() -> new AssertionError("the script's child is gone before the cancel"));
        final long startNanos = System.nanoTime();
        tools.cancelRun(5L);
        final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
        assertThat(end.cancelled()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofSeconds(5));
        assertThat(child.onExit()).as("the child the script started").succeedsWithin(Duration.ofSeconds(5));
    }

    /// A run that ends in an `Error` still sends one `CommandFinished`, with exit code -1, says why in its console, and
    /// ends its thread with that error. A run after it goes on as usual.
    @Test
    void aRunThatEndsInAnErrorIsToldAsFinished(@TempDir final Path dir) throws Exception {
        final AtomicBoolean fail = new AtomicBoolean(true);
        try (final ToolsAdapter tools = new ToolsAdapter(sink, consoles, () -> {
            if (fail.getAndSet(false)) {
                throw new StackOverflowError("a run's error");
            }
            return new ToolSettings(Optional.empty(), System.getProperty("java.home"));
        })) {
            tools.runGradle(1L, dir.toString(), "build");
            final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
            assertThat(end.runId()).isEqualTo(1L);
            assertThat(end.exitCode()).isEqualTo(-1);
            assertThat(consoles.of(1L).text(0)).contains("a run's error");
            tools.runGradle(2L, dir.toString(), "build");
            sink.await(Intent.CommandFinished.class, e -> e.runId() == 2L, WAIT);
            assertThat(sink.of(Intent.CommandFinished.class)).as("each run is told once")
                    .extracting(Intent.CommandFinished::runId).containsExactly(1L, 2L);
        }
    }

    /// A run that ends in an `Error` right after its process started, before it waits for it, stops that process and is
    /// told as finished with exit code -1.
    @Test
    void anErrorOnceTheProcessStartedStopsTheProcess(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\nsleep 30\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        final AtomicReference<Process> started = new AtomicReference<>();
        final Map<Long, Process> failing = new ConcurrentHashMap<>() {
            @Override
            public Process put(final Long run, final Process process) {
                started.set(process);
                throw new StackOverflowError("a run's error");
            }
        };
        try (final ToolsAdapter tools = adapter(failing, ConcurrentHashMap.newKeySet())) {
            tools.runGradle(1L, dir.toString(), "build");
            assertThat(sink.await(Intent.CommandFinished.class, WAIT).exitCode()).isEqualTo(-1);
            assertThat(started.get().onExit()).as("the run's process").succeedsWithin(Duration.ofSeconds(5));
        } finally {
            if (started.get() != null) {
                started.get().destroyForcibly();
            }
        }
    }

    /// A run that ends in an unchecked exception, here from who shows its console, shows no more of its output: what
    /// its reader has read by then, from a child the run left, does not follow the line that says the reading stopped.
    @Test
    void aRunThatFailsShowsNoMoreOutput(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        // the child holds the output past the script's end; told to go, it writes, and says so well after
        Files.writeString(gradlew, """
                #!/bin/sh
                echo first
                (while [ ! -f go ]; do sleep 0.05; done; echo late; sleep 0.5; : > written) &
                sleep 0.5
                exit 0
                """);
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        final Path go = dir.resolve("go");
        final AtomicReference<Thread> reader = new AtomicReference<>();
        final AtomicBoolean thrown = new AtomicBoolean();
        consoles.of(1L).addListener(() -> {
            final String text = consoles.of(1L).text(0);
            if (text.contains("still holds the output") && !thrown.get()) {
                // the run's thread holds the output here: the reader gets the child's line and waits with it
                touch(go);
                Await.until("the child has written", () -> Files.exists(dir.resolve("written")));
                thrown.set(true);
                throw new IllegalStateException("cannot show the console");
            }
            if (text.contains("first")) {
                reader.compareAndSet(null, Thread.currentThread());
            }
        });
        try (final ToolsAdapter tools = adapter()) {
            tools.runGradle(1L, dir.toString(), "build");
            assertThat(sink.await(Intent.CommandFinished.class, WAIT).exitCode()).isEqualTo(-1);
            assertThat(thrown).as("the run failed while its child held the output").isTrue();
            assertThat(reader.get().join(WAIT)).as("the reader ended").isTrue();

            assertThat(consoles.of(1L).text(0)).doesNotContain("late");
        } finally {
            touch(go);
        }
    }

    /// After close a run goes on the caller's thread: one that ends in an `Error` is told as finished once, and the
    /// error reaches the caller.
    @Test
    void anErrorOfARunAfterCloseReachesTheCaller(@TempDir final Path dir) {
        final ToolsAdapter tools = new ToolsAdapter(sink, consoles, () -> {
            throw new StackOverflowError("a run's error");
        });
        tools.close();
        Assertions.assertThatThrownBy(() -> tools.runGradle(1L, dir.toString(), "build"))
                .isInstanceOf(StackOverflowError.class);
        assertThat(sink.of(Intent.CommandFinished.class)).singleElement()
                .extracting(Intent.CommandFinished::exitCode).isEqualTo(-1);
    }

    /// Cancelling a run after it finished, once or twice, holds nothing: the same id run again is not cancelled.
    @Test
    void cancellingAFinishedRunLeavesNothingBehind(@TempDir final Path dir) throws Exception {
        fakeBuild(dir);
        try (final ToolsAdapter tools = adapter()) {
            tools.runGradle(5L, dir.toString(), "test");
            sink.await(Intent.CommandFinished.class, WAIT);
            tools.cancelRun(5L);
            assertThat(tools.cancelsHeld()).as("after a cancel").isZero();
            tools.cancelRun(5L);
            assertThat(tools.cancelsHeld()).as("after a second cancel").isZero();
            sink.clear();
            tools.runGradle(5L, dir.toString(), "test");
            assertThat(sink.await(Intent.CommandFinished.class, WAIT).cancelled()).isFalse();
        }
    }

    /// Cancelling a run twice while it goes ends it cancelled, and holds nothing once it has ended.
    @Test
    void cancellingARunTwiceLeavesNothingBehind(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\necho started\nsleep 30\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        try (final ToolsAdapter tools = adapter()) {
            tools.runGradle(5L, dir.toString(), "build");
            Await.until("the script's first line", () -> consoles.of(5L).text(0).contains("started"));
            tools.cancelRun(5L);
            tools.cancelRun(5L);
            assertThat(sink.await(Intent.CommandFinished.class, WAIT).cancelled()).isTrue();
            assertThat(tools.cancelsHeld()).isZero();
            tools.cancelRun(5L);
            assertThat(tools.cancelsHeld()).as("after a cancel that came late").isZero();
        }
    }

    /// A cancel that comes as the run ends, while the run still counts as under way, leaves nothing behind: the end
    /// takes the run out of those under way first, then lets go of its cancel.
    @Test
    void aCancelJustBeforeTheRunIsTakenOutLeavesNothingBehind(@TempDir final Path dir) throws Exception {
        final AtomicReference<ToolsAdapter> adapter = new AtomicReference<>();
        final Set<Long> cancelling = new CopyOnWriteArraySet<>() {
            @Override
            public boolean remove(final Object run) {
                adapter.get().cancelRun((Long) run);
                return super.remove(run);
            }
        };
        try (final ToolsAdapter tools = adapter(new ConcurrentHashMap<>(), cancelling)) {
            adapter.set(tools);
            tools.runGradle(1L, dir.toString(), "build");
            sink.await(Intent.CommandFinished.class, WAIT);
            assertThat(tools.cancelsHeld()).isZero();
        }
    }

    /// A cancel racing the end of its run holds nothing once both are over, whichever comes first: 5,000 short runs,
    /// each cancelled as it ends.
    @Test
    void aCancelRacingTheEndOfItsRunLeavesNothingBehind(@TempDir final Path dir) throws Exception {
        final CyclicBarrier ending = new CyclicBarrier(2);
        final Semaphore finished = new Semaphore(0);
        final IntentSink counting = intent -> {
            if (intent instanceof Intent.CommandFinished) {
                finished.release();
            }
        };
        try (final ToolsAdapter tools = new ToolsAdapter(counting, consoles, () -> {
            try {
                ending.await(WAIT.toSeconds(), TimeUnit.SECONDS);
            } catch (final Exception e) {
                throw new IllegalStateException("the cancel did not come", e);
            }
            return new ToolSettings(Optional.empty(), System.getProperty("java.home"));
        })) {
            for (long run = 0; run < 5_000; run++) {
                tools.runGradle(run, dir.toString(), "build");
                ending.await(WAIT.toSeconds(), TimeUnit.SECONDS);
                tools.cancelRun(run);
                assertThat(finished.tryAcquire(WAIT.toSeconds(), TimeUnit.SECONDS)).as("run %d ended", run).isTrue();
                assertThat(tools.cancelsHeld()).as("after run %d", run).isZero();
            }
        }
    }

    /// Forgetting a run while it goes keeps its console until the run ends, then releases it.
    @Test
    void aConsoleClosedWhileItsRunGoesIsReleasedWhenTheRunEnds(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\necho started\nsleep 1\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        final ToolsAdapter tools = adapter();
        tools.runGradle(3L, dir.toString(), "build");
        Await.until("the script\'s first line", () -> consoles.of(3L).text(0).contains("started"));
        tools.forgetRun(3L); // the view closed; the run goes on
        assertThat(consoles.size()).isEqualTo(1);
        sink.await(Intent.CommandFinished.class, WAIT);
        assertThat(consoles.size()).isZero();
    }

    /// A process that traps SIGTERM is killed after the grace period, and the run ends cancelled.
    @Test
    void cancelKillsAProcessThatIgnoresSigterm(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\ntrap '' TERM\necho started\nsleep 30\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        final ToolsAdapter tools = adapter();
        tools.runGradle(6L, dir.toString(), "build");
        Await.until("the script\'s first line", () -> consoles.of(6L).text(0).contains("started"));
        final long startNanos = System.nanoTime();
        tools.cancelRun(6L);
        final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
        assertThat(end.cancelled()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - startNanos))
                .isGreaterThanOrEqualTo(Duration.ofMillis(ToolsAdapter.KILL_AFTER_MILLIS - 100))
                .isLessThan(Duration.ofSeconds(6));
    }

    /// A script that exits while its child keeps the output open for 8 s ends with exit code 0 in under 6 s, its output
    /// and exit code in the console.
    @Test
    void aChildHoldingTheOutputOpenDoesNotKeepTheRunGoing(@TempDir final Path dir) throws Exception {
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\necho done\nsleep 8 &\nexit 0\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        final long startNanos = System.nanoTime();
        adapter().runGradle(8L, dir.toString(), "build");
        final Intent.CommandFinished end = sink.await(Intent.CommandFinished.class, WAIT);
        assertThat(end.exitCode()).isZero();
        assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).as("not the child's 8 s")
                .isLessThan(Duration.ofSeconds(6));
        // the notice shows when the reader is still waiting on the pipe; at the exit the JDK's process reaper drains
        // and closes the pipe (on Linux and macOS alike) unless the reader is inside a read then, so which one happens
        // is a matter of thread timing, and in the drained case the reader ends with nothing to report
        assertThat(consoles.of(8L).text(0)).contains("done", "Exit code 0");
    }

    /// Each run reads the settings anew: a wrapper script that appears between two runs is used by the second.
    @Test
    void eachRunReadsTheSettings(@TempDir final Path dir) throws Exception {
        fakeBuild(dir);
        final Path serial = dir.resolve("serial");
        Files.writeString(serial, "#!/bin/sh\necho \"serial $*\"\n");
        Files.setPosixFilePermissions(serial, PosixFilePermissions.fromString("rwxr-xr-x"));
        final List<ToolSettings> settings = new ArrayList<>(List.of(
                new ToolSettings(Optional.empty(), System.getProperty("java.home")),
                new ToolSettings(Optional.of(serial), System.getProperty("java.home"))));
        final ToolsAdapter tools = new ToolsAdapter(sink, consoles, settings::removeFirst);

        tools.runGradle(1L, dir.toString(), "build");
        sink.await(Intent.CommandFinished.class, e -> e.runId() == 1L, WAIT);
        tools.runGradle(2L, dir.toString(), "build");
        sink.await(Intent.CommandFinished.class, e -> e.runId() == 2L, WAIT);

        assertThat(consoles.of(1L).text(0)).startsWith("$ " + dir.resolve("gradlew"));
        assertThat(consoles.of(2L).text(0)).as("the wrapper appeared between runs")
                .startsWith("$ " + serial + " " + dir + " build").contains("serial " + dir + " build");
    }

    /// A read sends every tree, unchanged ones too; a newly watched folder is read at once; unchanged polls send
    /// nothing and an unwatched folder is not read; a folder watched with new settings is read with them at once.
    @Test
    void aReadSendsEveryTreeAndAWatchSendsAnOpenFolderOnlyWhenItChanged(@TempDir final Path dir) throws Exception {
        final FolderRoot a = folder("A", Files.createDirectories(dir.resolve("a")));
        final FolderRoot b = folder("B", Files.createDirectories(dir.resolve("b")));
        Files.writeString(dir.resolve("a").resolve("PLAN.md"), "# plan");
        try (final ToolsAdapter tools = adapter()) {
            tools.readFolders(List.of(a, b));
            sink.await(Intent.FolderLoaded.class, l -> l.folder().name().equals("B"), WAIT);
            sink.await(Intent.FolderLoaded.class, l -> l.folder().name().equals("A"), WAIT);
            tools.readFolders(List.of(a));
            sink.await(Intent.FolderLoaded.class,
                    l -> l.folder().name().equals("A") && sink.of(Intent.FolderLoaded.class).size() == 3, WAIT);
            assertThat(sink.of(Intent.FolderLoaded.class)).as("a read sends even an unchanged tree").hasSize(3);
        }
        // a fresh adapter: on the one above, the watch would forget what was sent of B, and a read's second pass still
        // running would send B again; here only the watch's own reads and the polls reach the sink
        sink.clear();
        try (final ToolsAdapter tools = adapter()) {
            tools.watchFolders(List.of(a));
            final Intent.FolderLoaded first = sink.await(Intent.FolderLoaded.class, l -> l.folder().equals(a), WAIT);
            assertThat(first.folder()).as("a folder newly watched is read at once").isEqualTo(a);
            tools.pollFolders(Duration.ofMillis(20));
            Files.createDirectory(dir.resolve("b").resolve("unwatched"));
            Files.createDirectory(dir.resolve("a").resolve("changed"));
            sink.await(Intent.FolderLoaded.class, l -> l.tree().children().size() == 2, WAIT);
            assertThat(sink.of(Intent.FolderLoaded.class))
                    .as("unchanged polls send nothing; a folder not watched is not read")
                    .extracting(l -> l.folder().name()).containsExactly("A", "A");

            sink.clear();
            tools.watchFolders(List.of(folder("A", dir.resolve("a"), "changed")));
            final Intent.FolderLoaded edited = sink.await(Intent.FolderLoaded.class, WAIT);
            assertThat(edited.tree().children()).as("a folder watched with new settings is read with them at once")
                    .extracting(ViewSpec.TreeNode::label).containsExactly("PLAN.md");
        }
    }

    /// A poll that ends in a `RuntimeException` is followed by the next: a folder changed after it is still sent.
    @Test
    void anExceptionDuringAPollDoesNotEndThePolling(@TempDir final Path dir) throws Exception {
        final FolderRoot a = folder("A", Files.createDirectories(dir.resolve("a")));
        final AtomicBoolean fail = new AtomicBoolean();
        final CountDownLatch failed = new CountDownLatch(1);
        final IntentSink failing = intent -> {
            if (intent instanceof Intent.FolderLoaded && fail.compareAndSet(true, false)) {
                failed.countDown();
                throw new IllegalStateException("a poll's failure");
            }
            sink.dispatch(intent);
        };
        try (final ToolsAdapter tools = new ToolsAdapter(failing, consoles,
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")))) {
            tools.watchFolders(List.of(a));
            sink.await(Intent.FolderLoaded.class, WAIT);
            tools.pollFolders(Duration.ofMillis(20));
            fail.set(true);
            Files.writeString(dir.resolve("a").resolve("one.md"), "1");
            assertThat(failed.await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("a poll failed").isTrue();
            Files.writeString(dir.resolve("a").resolve("two.md"), "2");
            sink.await(Intent.FolderLoaded.class, l -> l.tree().children().size() == 2, WAIT);
        }
    }

    /// A poll that ends in an `Error` is the last: a folder changed after it is not sent within 25 polls' time.
    @Test
    void anErrorDuringAPollEndsThePolling(@TempDir final Path dir) throws Exception {
        final FolderRoot a = folder("A", Files.createDirectories(dir.resolve("a")));
        final CountDownLatch failed = new CountDownLatch(1);
        final AtomicBoolean polledAgain = new AtomicBoolean();
        final IntentSink failing = intent -> {
            // the read that watching a folder starts sends too, from its own thread
            if (intent instanceof Intent.FolderLoaded && Thread.currentThread().getName().contains("folder-poll")) {
                if (failed.getCount() == 0) {
                    polledAgain.set(true);
                }
                failed.countDown();
                throw new StackOverflowError("a poll's error");
            }
            sink.dispatch(intent);
        };
        try (final ToolsAdapter tools = new ToolsAdapter(failing, consoles,
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")))) {
            tools.watchFolders(List.of(a));
            sink.await(Intent.FolderLoaded.class, WAIT);
            tools.pollFolders(Duration.ofMillis(20));
            // the first change may be sent by the read that watching started: a later one is the poll's
            for (int i = 0; i < 50 && failed.getCount() > 0; i++) {
                Files.writeString(dir.resolve("a").resolve("change" + i + ".md"), "1");
                failed.await(200, TimeUnit.MILLISECONDS);
            }
            assertThat(failed.getCount()).as("polls left to fail").isZero();
            Files.writeString(dir.resolve("a").resolve("after.md"), "2");
            // nothing orders the absence, the polling being over: 500 ms is 25 polls, and one would send the change
            final long changedNanos = System.nanoTime();
            Await.until("25 polls' time", () -> System.nanoTime() - changedNanos >= 500_000_000L);
            assertThat(polledAgain).isFalse();
        }
    }

    /// A folder read as deep as the folder tabs show lists the top folder and each subfolder that shows, inside the top
    /// folder or an open one, and nothing inside a subfolder that is closed: that subfolder holds one entry saying so.
    @Test
    void aFolderReadAsDeepAsItShowsListsNothingInsideAClosedSubfolder(@TempDir final Path dir) throws Exception {
        Files.createDirectories(dir.resolve("open").resolve("inner").resolve("deep"));
        Files.createDirectories(dir.resolve("closed").resolve("inner"));
        Files.writeString(dir.resolve("closed").resolve("inner").resolve("x.md"), "x");
        final List<Path> listed = new CopyOnWriteArrayList<>();
        final Set<String> open = Set.of(dir.resolve("open").toString());

        final ViewSpec.TreeNode tree = FolderTree.tree(folder("A", dir), d -> {
            listed.add(d);
            return Files.list(d);
        }, _ -> false, d -> open.contains(d.toString()));

        assertThat(listed).as("the top folder, the subfolders it shows, and those the open one shows")
                .containsExactlyInAnyOrder(dir, dir.resolve("open"), dir.resolve("open").resolve("inner"),
                        dir.resolve("closed"));
        final ViewSpec.TreeNode notRead = new ViewSpec.TreeNode(ViewSpec.TreeNode.MORE, ViewSpec.TreeNode.NOT_READ,
                List.of());
        assertThat(child(tree, "closed", "inner").children()).containsExactly(notRead);
        assertThat(child(tree, "open", "inner", "deep").children()).containsExactly(notRead);
        assertThat(FolderTree.tree(folder("A", dir), Files::list, _ -> false, FolderTree.WHOLE))
                .as("read whole, every level")
                .satisfies(t -> assertThat(child(t, "closed", "inner").children()).extracting(ViewSpec.TreeNode::label)
                        .containsExactly("x.md"));
    }

    /// A folder watched as deep as the tab shows is polled that deep: a file written inside a subfolder of a closed one
    /// is not read, while one written at the top is.
    @Test
    void aPollReadsNothingInsideASubfolderOfAClosedOne(@TempDir final Path dir) throws Exception {
        final Path inner = Files.createDirectories(dir.resolve("a").resolve("closed").resolve("inner"));
        final FolderRoot a = folder("A", dir.resolve("a"));
        try (final ToolsAdapter tools = adapter()) {
            tools.watchFolders(List.of(a), Map.of("A", List.of()));
            sink.await(Intent.FolderLoaded.class, WAIT);
            tools.pollFolders(Duration.ofMillis(20));
            Files.writeString(inner.resolve("x.md"), "x");
            Files.writeString(dir.resolve("a").resolve("top.md"), "top");
            final Intent.FolderLoaded polled = sink.await(Intent.FolderLoaded.class,
                    l -> l.tree().children().size() == 2, WAIT);
            assertThat(child(polled.tree(), "closed", "inner").children())
                    .as("nothing inside the closed subfolder is read")
                    .extracting(ViewSpec.TreeNode::detail).containsExactly(ViewSpec.TreeNode.NOT_READ);
        }
    }

    /// Opening a subfolder of a watched folder reads the folder at once, the subfolder with one level inside it.
    @Test
    void openingASubfolderReadsItAtOnce(@TempDir final Path dir) throws Exception {
        final Path inner = Files.createDirectories(dir.resolve("a").resolve("closed").resolve("inner"));
        Files.writeString(inner.resolve("x.md"), "x");
        final FolderRoot a = folder("A", dir.resolve("a"));
        try (final ToolsAdapter tools = adapter()) {
            tools.watchFolders(List.of(a), Map.of("A", List.of()));
            sink.await(Intent.FolderLoaded.class, WAIT);
            sink.clear();
            tools.watchFolders(List.of(a), Map.of("A", List.of(dir.resolve("a").resolve("closed").toString())));
            final Intent.FolderLoaded opened = sink.await(Intent.FolderLoaded.class, WAIT);
            assertThat(child(opened.tree(), "closed", "inner").children())
                    .as("the subfolder opened is read at once, one level inside it")
                    .extracting(ViewSpec.TreeNode::label).containsExactly("x.md");
        }
    }

    /// A missing folder's tree holds one `✗ cannot be read: no such folder` node, reads as unreadable, and raises no
    /// notice.
    @Test
    void aFolderThatCannotBeReadSaysSoInItsTreeWithoutANotice(@TempDir final Path dir) throws Exception {
        adapter().readFolders(List.of(folder("Gone", dir.resolve("missing"))));
        final ViewSpec.TreeNode tree = sink.await(Intent.FolderLoaded.class, WAIT).tree();
        assertThat(tree.label()).isEqualTo("Gone");
        assertThat(tree.children()).singleElement().extracting(ViewSpec.TreeNode::label)
                .isEqualTo("✗ cannot be read: no such folder");
        assertThat(FolderTree.isUnreadable(tree)).isTrue();
        assertThat(sink.of(Intent.Notify.class)).as("no notice at every refresh").isEmpty();
    }

    /// A scratchpad tree lists folders before files, day folders in date order, every level, files with a link to line
    /// 0 and folders without one, and leaves out hidden, build and excluded entries.
    @Test
    void aFolderTreeOrdersDaysAndDocumentsAndLeavesOutHiddenBuildAndExcludedEntries(@TempDir final Path dir)
            throws Exception {
        Files.writeString(dir.resolve("PLAN.md"), "# plan");
        Files.createDirectories(dir.resolve("notes"));
        for (final String left : List.of(".git", "build", "node_modules", "Tools")) {
            Files.createDirectories(dir.resolve(left));
        }
        Files.writeString(dir.resolve(".DS_Store"), "x");
        for (final String day : List.of("2026-10-11", "2026-10-12")) {
            final Path d = Files.createDirectories(dir.resolve(day));
            Files.writeString(d.resolve("ALPHA.md"), "a");
            Files.writeString(d.resolve("READ-01-X.md"), "r");
            Files.createDirectories(d.resolve("work")).resolve("spec.md").toFile().createNewFile();
            Files.writeString(Files.createDirectories(d.resolve("work").resolve("deep")).resolve("deeper.md"), "d");
        }
        adapter().readFolders(List.of(folder("Scratchpad", dir, "tools")));
        final ViewSpec.TreeNode root = sink.await(Intent.FolderLoaded.class, WAIT).tree();
        assertThat(root.label()).isEqualTo("Scratchpad");
        assertThat(root.children()).extracting(ViewSpec.TreeNode::label)
                .containsExactly("notes", "2026-10-11", "2026-10-12", "PLAN.md");
        assertThat(root.children().get(2).children()).as("folders first, then files by name")
                .extracting(ViewSpec.TreeNode::label).containsExactly("work", "ALPHA.md", "READ-01-X.md");
        assertThat(root.children().get(2).children().getFirst().children()).as("every level, not three")
                .extracting(ViewSpec.TreeNode::label).containsExactly("deep", "spec.md");
        assertThat(root.children().get(2).children().getFirst().children().getFirst().children())
                .extracting(ViewSpec.TreeNode::label).containsExactly("deeper.md");
        assertThat(root.children().getLast().link()).isEqualTo("comando-file:" + dir.resolve("PLAN.md") + "#0");
        assertThat(root.children().getFirst().link()).as("a folder has no link").isEmpty();
    }

    /// Moving a file and then a folder to the Trash removes their lines from the nearest listing file, says how many
    /// lines went, and leaves no temporary file beside the listing.
    @Test
    void entriesGoToTheTrashAndLeaveTheirOwnLinesInTheNearestListingAndTheOpenFoldersShowIt(@TempDir final Path dir,
            @TempDir final Path bin) throws Exception {
        final Path day = Files.createDirectories(dir.resolve("2026-10-18"));
        final Path work = Files.createDirectories(day.resolve("work"));
        final Path read = Files.writeString(day.resolve("READ-01-X-OCT-18.md"), "# x");
        final Path mine = Files.writeString(work.resolve("mine.py"), "print()");
        Files.writeString(day.resolve("ALPHA.md"), """
                ## To read

                1. `READ-01-X-OCT-18.md`: the result.

                | Artefact | Holds |
                |---|---|
                | `work/` | `mine.py` |
                | READ-01-X-OCT-18.md | the result |
                """);
        final FolderRoot pad = new FolderRoot("Scratchpad", dir.toString(), "", List.of(), "scratchpad", true,
                "ALPHA.md");
        final List<Path> trashed = new CopyOnWriteArrayList<>();
        final ToolsAdapter tools = withTrash(bin, trashed);
        tools.watchFolders(List.of(pad));
        sink.await(Intent.FolderLoaded.class, WAIT);

        tools.deleteFiles(pad, List.of(read.toString()));
        final Intent.Notify done = sink.await(Intent.Notify.class, n -> n.text().startsWith("Moved"), WAIT);
        assertThat(done.level()).isEqualTo(Notice.Level.INFO);
        assertThat(done.text()).isEqualTo("Moved READ-01-X-OCT-18.md to the Trash; 2 lines out of 2026-10-18/ALPHA.md");
        assertThat(trashed).containsExactly(read);
        assertThat(day.resolve("ALPHA.md")).content().doesNotContain("READ-01").contains("| `work/` |");
        sink.await(Intent.FolderLoaded.class, l -> l.tree().children().getFirst().children().stream()
                .noneMatch(c -> c.label().startsWith("READ")), WAIT);

        tools.deleteFiles(pad, List.of(mine.toString(), work.toString()));
        final Intent.Notify folder = sink.await(Intent.Notify.class, n -> n.text().startsWith("Moved work"), WAIT);
        assertThat(folder.text()).as("a file inside a folder asked for goes with it")
                .isEqualTo("Moved work to the Trash; 1 line out of 2026-10-18/ALPHA.md");
        assertThat(trashed).containsExactly(read, work);
        assertThat(day.resolve("ALPHA.md")).content().doesNotContain("work/");
        try (final var left = Files.list(day)) {
            assertThat(left.map(p -> p.getFileName().toString())).as("no temporary file left")
                    .containsExactly("ALPHA.md");
        }
    }

    /// Without a Trash nothing is moved and nothing deleted; a missing entry, a path outside the folder, and an entry
    /// of a folder not marked deletable are refused.
    @Test
    void nothingGoesWithoutATrashAndNeitherTheFolderNorAnythingOutsideItEverGoes(@TempDir final Path dir,
            @TempDir final Path bin) throws Exception {
        final Path a = Files.writeString(dir.resolve("a.md"), "a");
        final Path outside = Files.writeString(bin.resolve("outside.md"), "o");
        final FolderRoot pad = new FolderRoot("Scratchpad", dir.toString(), "", List.of(), FolderRoot.FOLDER, true, "");
        adapter().deleteFiles(pad, List.of(a.toString()));
        final Intent.Notify none = sink.await(Intent.Notify.class, n -> n.level() == Notice.Level.ERROR, WAIT);
        assertThat(none.text()).isEqualTo("Nothing moved to the Trash; cannot move a.md: this desktop has no Trash");
        assertThat(a).as("a Trash missing: never deleted for good instead").exists();

        final List<Path> trashed = new CopyOnWriteArrayList<>();
        final ToolsAdapter tools = withTrash(Files.createDirectories(bin.resolve("bin")), trashed);
        tools.deleteFiles(pad, List.of(dir.toString(), outside.toString(), dir.resolve("gone.md").toString()));
        final Intent.Notify refused = sink.await(Intent.Notify.class,
                n -> n.level() == Notice.Level.ERROR && n.text().contains("outside.md"), WAIT);
        assertThat(refused.text()).startsWith("Nothing moved to the Trash; cannot move ")
                .contains("gone.md: no such file or folder");
        assertThat(trashed).isEmpty();
        assertThat(outside).exists();

        tools.deleteFiles(new FolderRoot("KB", dir.toString(), "", List.of()), List.of(a.toString()));
        sink.await(Intent.Notify.class, n -> n.text().contains("a.md: not an entry of folder KB"), WAIT);
        assertThat(a).as("a folder not marked deletable").exists();
    }

    /// When a day's listing goes to the Trash with its entries, the listing above is left as it was, and an entry the
    /// Trash refuses is named while the others still go.
    @Test
    void aListingThatGoesWithItsEntriesIsNotReplacedByOneAboveAndARefusedEntryDoesNotStopTheRest(
            @TempDir final Path dir, @TempDir final Path bin) throws Exception {
        final Path day = Files.createDirectories(dir.resolve("2026-10-18"));
        final Path alpha = Files.writeString(day.resolve("ALPHA.md"), "- `x.md`: x\n");
        final Path x = Files.writeString(day.resolve("x.md"), "x");
        final Path locked = Files.writeString(day.resolve("locked.md"), "l");
        Files.writeString(dir.resolve("ALPHA.md"), "- `2026-10-18/x.md`: listed above too\n");
        final FolderRoot pad = new FolderRoot("Scratchpad", dir.toString(), "", List.of(), FolderRoot.FOLDER, true,
                "ALPHA.md");
        final List<Path> trashed = new CopyOnWriteArrayList<>();
        final ToolsAdapter tools = new ToolsAdapter(sink, consoles,
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")), file -> {
            if (file.equals(locked)) {
                throw new IOException("the Trash refused it");
            }
            Files.move(file, bin.resolve(file.getFileName()));
            trashed.add(file);
            return true;
        });
        tools.deleteFiles(pad, List.of(alpha.toString(), locked.toString(), x.toString()));
        final Intent.Notify n = sink.await(Intent.Notify.class, WAIT);
        assertThat(n.text()).isEqualTo("Moved 2 entries to the Trash; cannot move locked.md: the Trash refused it");
        assertThat(trashed).containsExactly(alpha, x);
        assertThat(dir.resolve("ALPHA.md")).as("the day's listing went too: the one above is not the day's")
                .hasContent("- `2026-10-18/x.md`: listed above too\n");
    }

    /// The folder's index file comes first at the top level only, then folders, then files; without an index, folders
    /// first.
    @Test
    void theIndexFileLeadsItsFolderThenFoldersThenFiles(@TempDir final Path dir) throws Exception {
        Files.writeString(dir.resolve("feedback.md"), "f");
        Files.writeString(dir.resolve("MEMORY.md"), "m");
        Files.writeString(dir.resolve("agent.md"), "a");
        Files.createDirectories(dir.resolve("archive")).resolve("MEMORY.md").toFile().createNewFile();
        Files.writeString(dir.resolve("archive").resolve("a.md"), "a");
        final ViewSpec.TreeNode root = FolderTree.tree(new FolderRoot("Memory", dir.toString(), "MEMORY.md",
                List.of()));
        assertThat(root.children()).extracting(ViewSpec.TreeNode::label)
                .containsExactly("MEMORY.md", "archive", "agent.md", "feedback.md");
        assertThat(root.children().get(1).children()).as("a file named as the index deeper down is any file")
                .extracting(ViewSpec.TreeNode::label).containsExactly("a.md", "MEMORY.md");
        assertThat(FolderTree.tree(folder("Memory", dir)).children()).as("no index set: folders first")
                .extracting(ViewSpec.TreeNode::label).containsExactly("archive", "agent.md", "feedback.md",
                        "MEMORY.md");
    }

    /// A folder with more than [FolderTree#MAX_ENTRIES] entries lists that many and ends with the more marker.
    @Test
    void aLargeFolderIsReadUpToTheBoundAndEndsSayingSo(@TempDir final Path dir) throws Exception {
        for (int i = 0; i < FolderTree.MAX_ENTRIES + 10; i++) {
            Files.createFile(dir.resolve("f" + i + ".md"));
        }
        Files.createDirectories(dir.resolve("sub")).resolve("x.md").toFile().createNewFile();
        final ViewSpec.TreeNode tree = FolderTree.tree(folder("Big", dir));
        assertThat(tree.children()).hasSize(FolderTree.MAX_ENTRIES + 1);
        assertThat(tree.children().getLast().label()).isEqualTo(ViewSpec.TreeNode.MORE);
    }

    /// A folder of very many names, shown or hidden, is listed only one past [FolderTree#MAX_LISTED] and ends with the
    /// more marker.
    @Test
    void aFolderOfAMillionNamesIsListedOnlyUpToTheBoundShownOrHidden(@TempDir final Path dir) throws Exception {
        for (final String prefix : List.of("note", ".hidden")) {
            final AtomicInteger pulled = new AtomicInteger();
            final FolderTree.Lister million = d -> IntStream.range(0, 1_000_000).mapToObj(i -> d.resolve(prefix + i))
                    .peek(_ -> pulled.incrementAndGet());
            final ViewSpec.TreeNode tree = FolderTree.tree(folder("Big", dir), million);
            assertThat(pulled.get()).as(prefix + ": one past the bound is listed, to know there are more")
                    .isEqualTo(FolderTree.MAX_LISTED + 1);
            assertThat(tree.children().getLast().label()).isEqualTo(ViewSpec.TreeNode.MORE);
            assertThat(tree.children()).hasSize(prefix.startsWith(".") ? 1 : FolderTree.MAX_ENTRIES + 1);
        }
    }

    /// Once one folder spends the listing bound, no later folder is listed: it shows only the more marker.
    @Test
    void onceTheBoundIsSpentNoFurtherFolderIsListed(@TempDir final Path dir) throws Exception {
        for (int i = 0; i < 50; i++) {
            Files.createDirectories(dir.resolve(String.format("d%02d", i)));
        }
        final AtomicInteger listedAfter = new AtomicInteger();
        final FolderTree.Lister lister = d -> {
            if (d.equals(dir)) {
                return Files.list(d);
            }
            if (d.getFileName().toString().equals("d00")) {
                return IntStream.range(0, 1_000_000).mapToObj(i -> d.resolve(".hidden" + i));
            }
            listedAfter.incrementAndGet();
            return Files.list(d);
        };
        final ViewSpec.TreeNode tree = FolderTree.tree(folder("Many", dir), lister);
        assertThat(listedAfter).as("the first folder spent the bound: none after it is listed").hasValue(0);
        assertThat(tree.children().get(1).children()).singleElement().extracting(ViewSpec.TreeNode::label)
                .isEqualTo(ViewSpec.TreeNode.MORE);
    }

    /// A subfolder without read permission shows `cannot be read` with a `permission denied` child, its siblings stand,
    /// and the tree as a whole is not unreadable.
    @Test
    void aSubfolderThatCannotBeReadSaysSoAndTheRestStands(@TempDir final Path dir) throws Exception {
        Files.writeString(dir.resolve("README.md"), "r");
        final Path locked = Files.createDirectories(dir.resolve("locked"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            final ViewSpec.TreeNode tree = FolderTree.tree(folder("Notes", dir));
            assertThat(tree.children()).extracting(ViewSpec.TreeNode::label).containsExactly("locked", "README.md");
            final ViewSpec.TreeNode lockedNode = tree.children().getFirst();
            assertThat(lockedNode.detail()).isEqualTo("cannot be read");
            assertThat(lockedNode.children()).singleElement().extracting(ViewSpec.TreeNode::label)
                    .isEqualTo("✗ cannot be read: permission denied");
            assertThat(FolderTree.isUnreadable(tree)).isFalse();
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    /// The folder at [FolderTree#MAX_DEPTH] is listed with the detail `not read: N levels deep` and only the more
    /// marker.
    @Test
    void aFolderPastTheDepthBoundIsListedAndSaysItWasNotRead(@TempDir final Path dir) throws Exception {
        Path deep = dir;
        for (int i = 0; i < FolderTree.MAX_DEPTH + 1; i++) {
            deep = Files.createDirectories(deep.resolve("d" + i));
        }
        Files.writeString(deep.resolve("deep.md"), "d");
        ViewSpec.TreeNode node = FolderTree.tree(folder("Deep", dir));
        for (int i = 0; i < FolderTree.MAX_DEPTH; i++) {
            node = node.children().getFirst();
        }
        assertThat(node.label()).isEqualTo("d" + (FolderTree.MAX_DEPTH - 1));
        assertThat(node.detail()).isEqualTo("not read: " + FolderTree.MAX_DEPTH + " levels deep");
        assertThat(node.children()).singleElement().extracting(ViewSpec.TreeNode::label)
                .isEqualTo(ViewSpec.TreeNode.MORE);
    }

    /// A symbolic link to a folder is listed under its name with no file link, no children, and the detail `link to a
    /// folder, not followed`.
    @Test
    void aLinkToAFolderIsListedAsAFolderAndNotFollowed(@TempDir final Path dir) throws Exception {
        final Path target = Files.createDirectories(dir.resolve("target"));
        Files.writeString(target.resolve("inside.md"), "i");
        final Path root = Files.createDirectories(dir.resolve("root"));
        Files.createSymbolicLink(root.resolve("docs"), target);
        final ViewSpec.TreeNode docs = FolderTree.tree(folder("Root", root)).children().getFirst();
        assertThat(docs.label()).isEqualTo("docs");
        assertThat(docs.link()).as("not offered as a file").isEmpty();
        assertThat(docs.children()).as("not followed").isEmpty();
        assertThat(docs.detail()).isEqualTo("link to a folder, not followed");
    }

    /// A file's detail is its size; a symbolic link to a file shows the size of the file it leads to, and a link that
    /// leads nowhere is a file of no known size.
    @Test
    void aFileShowsItsSizeAndALinkToAFileTheSizeOfItsTarget(@TempDir final Path dir) throws Exception {
        Files.writeString(dir.resolve("a.md"), "x".repeat(2_048));
        Files.createSymbolicLink(dir.resolve("b.md"), dir.resolve("a.md"));
        Files.createSymbolicLink(dir.resolve("c.md"), dir.resolve("gone.md"));
        final List<ViewSpec.TreeNode> files = FolderTree.tree(folder("Root", dir)).children();
        assertThat(files).extracting(ViewSpec.TreeNode::label).containsExactly("a.md", "b.md", "c.md");
        assertThat(files).extracting(ViewSpec.TreeNode::detail)
                .containsExactly(Formats.bytes(2_048), Formats.bytes(2_048), "");
    }

    private static void touch(final Path file) {
        try {
            Files.writeString(file, "");
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static FolderRoot folder(final String name, final Path path, final String... excludes) {
        return new FolderRoot(name, path.toString(), "", List.of(excludes));
    }

    /** A project whose gradlew prints its arguments and writes one JUnit report with a failure. */
    private static Path fakeBuild(final Path dir) throws Exception {
        final Path src = dir.resolve("db/src/test/java/dev/x");
        Files.createDirectories(src);
        Files.writeString(src.resolve("LaneTest.java"), "class LaneTest {}\n");
        final Path report = dir.resolve("db/build/test-results/test");
        Files.createDirectories(report);
        Files.writeString(dir.resolve("report.xml"), REPORT);
        final Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew,
                "#!/bin/sh\necho \"args: $*\"\n"
                        + "cp report.xml db/build/test-results/test/TEST-dev.x.LaneTest.xml\nexit 1\n");
        Files.setPosixFilePermissions(gradlew, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createDirectories(dir.resolve("db/sub"));
        return dir;
    }

    /** The node at {@code labels} below {@code tree}, one label per level. */
    private static ViewSpec.TreeNode child(final ViewSpec.TreeNode tree, final String... labels) {
        ViewSpec.TreeNode at = tree;
        for (final String label : labels) {
            at = at.children().stream().filter(c -> c.label().equals(label)).findFirst()
                    .orElseThrow(() -> new AssertionError("no such node [label=" + label + ']'));
        }
        return at;
    }

    /** An adapter with what holds its runs under way. */
    private ToolsAdapter adapter(final Map<Long, Process> running, final Set<Long> active) {
        return new ToolsAdapter(sink, consoles,
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")), ToolsAdapter.Trash.NONE,
                new Git(), running, active);
    }

    private ToolsAdapter adapter() {
        return new ToolsAdapter(sink, consoles,
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")));
    }

    /** A Trash that moves each entry into {@code bin}, as the desktop's would, and records it. */
    private ToolsAdapter withTrash(final Path bin, final List<Path> trashed) {
        return new ToolsAdapter(sink, consoles,
                () -> new ToolSettings(Optional.empty(), System.getProperty("java.home")), file -> {
            Files.move(file, bin.resolve(file.getFileName() + "-" + trashed.size()));
            trashed.add(file);
            return true;
        });
    }
}
