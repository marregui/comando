package dev.marregui.comando.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.AtomicFiles;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.testkit.FakeClaude;

import static dev.marregui.comando.testkit.FakeClaude.init;
import static dev.marregui.comando.testkit.FakeClaude.result;
import static org.assertj.core.api.Assertions.assertThat;

/// comando's own platform threads stay within their budget. Opens the real window, so this runs in
/// `./gradlew :app:uiTest`.
/// - the reducer, the watchdog and, while files are written, the disk thread, plus one reader per running session,
///   since a process pipe keeps an operating-system thread even when read from a virtual thread
/// - strands, errands and timers add none, and no thread the thread kit made is alive once comando has closed
/// - files forced to the disk by many virtual threads at once add none either
/// - the JVM's, the toolkit's, the libraries' and the JDK's process reapers are not comando's and are left out by name
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class ThreadBudgetTest {

    static final Set<String> SINGLETONS = Set.of("comando-reducer", "watchdog", "disk-force");
    static final String SESSION_READER = "claude-out-";
    /**
     * More sessions than cores: were a session's reader a virtual thread, its pipe read would add a carrier past them.
     */
    static final int SESSIONS = Runtime.getRuntime().availableProcessors() + 4;
    /** How long after an executor says it has terminated its thread may still be ending; unmeasured, a margin. */
    private static final Duration STRAND_EXIT = Duration.ofMillis(500);
    /** The JDK ends a carrier it added after 30 s without work; ten more for a slow machine. */
    private static final Duration CARRIER_EXIT = Duration.ofSeconds(40);

    /** Threads that are not comando's: the JVM's, the toolkit's, the libraries' and the test runner's. */
    private static final List<String> NOT_COMANDO = List.of("Reference Handler", "Finalizer", "Signal Dispatcher",
            "Notification Thread",
            "Attach Listener", "Common-Cleaner", "DestroyJavaVM", "AWT-", "AppKit", "Java2D", "TimerQueue", "Image ",
            "process reaper",
            "ForkJoinPool", "VirtualThread-unblocker", "idle-timeout-task", "JNA Cleaner", "Timer-",
            "Test worker", "/127.0.0.1", "surefire", "junit", "awaitility");
    /**
     * The JDK HTTP server's dispatcher, the MCP server's: a platform thread while comando runs, outside the budget
     * since the JDK makes it; the MCP server's close stops it, so after close it counts as comando's.
     */
    private static final String MCP_DISPATCHER = "HTTP-Dispatcher";

    @TempDir
    Path home;

    /// With the window open and sessions running, comando's platform threads number at most the reducer, the watchdog,
    /// the disk thread and one pipe reader per session, the virtual threads' carriers stay bounded while the sessions
    /// idle, and neither a strand of comando's nor one of its platform threads is left after the window closes.
    @Test
    void comandosOwnThreadsAreTheReducerTheWatchdogAndOneReaderPerRunningSession() throws Exception {
        final Path claude = FakeClaude.at(home.resolve("fake-claude.sh"))
                .onAnyPrompt(init("fake-1"), result(""))
                .write();
        final Set<Long> before = platformThreads().keySet();
        final Set<Thread> madeBefore = Set.copyOf(Threads.alive());
        try (final App app = new App(new AppConfig(home.resolve("data"), claude.toString(), home.resolve("projects"),
                false), "budget", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(() -> !comandos(before).isEmpty());
            for (int i = 0; i < SESSIONS; i++) {
                loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("s" + i, home.toString())));
                loop.dispatch(new Intent.StartSession("s" + i));
            }
            Awaitility.await("every session running").atMost(Duration.ofSeconds(30))
                    .until(() -> loop.state().sessions().stream().filter(x -> x.status() == Status.OPEN).count()
                            == SESSIONS);
            // the start-up errands, the first ticks and the first reads run meanwhile
            Awaitility.await().pollDelay(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(4)).until(() -> true);

            final TreeMap<String, Integer> running = comandos(before);
            running.remove(MCP_DISPATCHER);
            assertThat(running.keySet()).as("comando's platform threads with %d sessions: %s", SESSIONS, running)
                    .allMatch(name -> SINGLETONS.contains(name) || name.startsWith(SESSION_READER));
            assertThat(running.values().stream().mapToInt(Integer::intValue).sum()).as("%s", running)
                    .isLessThanOrEqualTo(SINGLETONS.size() + SESSIONS);
            assertThat(carriers()).as("the virtual threads' carriers with %d sessions idle", SESSIONS)
                    .isLessThanOrEqualTo(Runtime.getRuntime().availableProcessors());

            for (int i = 0; i < SESSIONS; i++) {
                loop.dispatch(new Intent.StopSession("s" + i));
            }
            Awaitility.await("the sessions' readers gone").atMost(Duration.ofSeconds(20))
                    .until(() -> comandos(before).keySet().stream().noneMatch(n -> n.startsWith(SESSION_READER)));
        }
        // each owner waits for its strands in close, so they are gone when it returns; the bound covers only a
        // strand's thread ending just after its executor says it has terminated
        Awaitility.await("no strand of comando's left after close").atMost(STRAND_EXIT)
                .untilAsserted(() -> assertThat(made(madeBefore))
                        .as("comando's strands, forks and errands alive after close").isEmpty());
        // the stacks, and the native view a thread without Java frames adds, are read once, after the wait has failed
        try {
            Awaitility.await("nothing of comando's left after close").atMost(Duration.ofSeconds(20))
                    .until(() -> comandos(before).isEmpty());
        } catch (final ConditionTimeoutException _) {
            assertThat(comandos(before)).as(() -> "comando's platform threads after close, "
                    + "each with where it stands, to name the code that started it:\n" + stacks(before)).isEmpty();
        }
    }

    /// Four times as many virtual threads as cores write files at once, each write forced to the disk, and the virtual
    /// threads' carriers never number more than the cores: the forces are on the disk thread, and the writers park.
    @Test
    void manyForcedWritesAtOnceAddNoCarrier() throws Exception {
        final int cores = Runtime.getRuntime().availableProcessors();
        Awaitility.await("the carriers other tests added have ended").atMost(CARRIER_EXIT)
                .until(() -> carriers() <= cores);
        final int writers = 4 * cores;
        final CyclicBarrier together = new CyclicBarrier(writers + 1);
        final CountDownLatch left = new CountDownLatch(writers);
        final List<Exception> failures = new CopyOnWriteArrayList<>();
        for (int i = 0; i < writers; i++) {
            final Path file = home.resolve("w" + i + ".json");
            Thread.ofVirtual().name("test-writer").start(() -> {
                try {
                    together.await(20, TimeUnit.SECONDS);
                    for (int n = 0; n < 10; n++) {
                        AtomicFiles.writeString(file, "{\"n\":" + n + '}');
                    }
                } catch (final Exception e) {
                    failures.add(e);
                } finally {
                    left.countDown();
                }
            });
        }
        together.await(20, TimeUnit.SECONDS);
        assertThat(left.await(60, TimeUnit.SECONDS)).as("every writer ended").isTrue();
        assertThat(failures).isEmpty();
        // an added carrier idles for 30 s before it ends, so those the writes added are still there
        assertThat(carriers()).as("the virtual threads' carriers after %d writers' forced writes", writers)
                .isLessThanOrEqualTo(cores);
    }

    /**
     * The threads the thread kit made since {@code before} that are still alive, by name: every strand, timed strand,
     * fork and errand of comando's, virtual ones included, which the JDK does not list.
     */
    private static List<String> made(final Set<Thread> before) {
        return Threads.alive().stream().filter(t -> !before.contains(t)).map(Thread::getName).sorted().toList();
    }

    /** The virtual threads' scheduler's carriers: one per core at most while none is held in file or pipe I/O. */
    private static long carriers() {
        return platformThreads().values().stream().filter(n -> n.matches("ForkJoinPool-\\d+-worker-\\d+")).count();
    }

    /** comando's platform threads started since {@code before}, by name, with how many share it. */
    private static TreeMap<String, Integer> comandos(final Set<Long> before) {
        final TreeMap<String, Integer> out = new TreeMap<>();
        platformThreads().forEach((id, name) -> {
            if (!before.contains(id) && NOT_COMANDO.stream().noneMatch(name::startsWith)) {
                out.merge(name, 1, Integer::sum);
            }
        });
        return out;
    }

    /**
     * Each thread {@link #comandos} counts: its class, whether a daemon, its state and its top frames. A thread named
     * by the JDK's default ({@code Thread-5}) says nothing of its owner; its frames do. A thread with no Java frame was
     * started by native code and attached to the JVM, so the native view of the process follows, which names its
     * library ({@link NativeThreads}).
     */
    private static String stacks(final Set<Long> before) {
        final StringBuilder out = new StringBuilder();
        final boolean[] frameless = {false};
        Thread.getAllStackTraces().forEach((t, frames) -> {
            if (t.isAlive() && !t.isVirtual() && !before.contains(t.threadId())
                    && NOT_COMANDO.stream().noneMatch(t.getName()::startsWith)) {
                out.append(t.getName()).append(" (").append(t.getClass().getName())
                        .append(t.isDaemon() ? ", daemon, " : ", ")
                        .append(t.getState()).append(")\n");
                for (int i = 0; i < Math.min(12, frames.length); i++) {
                    out.append("    at ").append(frames[i]).append('\n');
                }
                frameless[0] |= frames.length == 0;
            }
        });
        if (frameless[0]) {
            out.append(NativeThreads.describe());
        }
        return out.toString();
    }

    /** Every live platform thread by id; virtual threads are not listed by the JDK. */
    private static TreeMap<Long, String> platformThreads() {
        final TreeMap<Long, String> out = new TreeMap<>();
        for (final Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && !t.isVirtual()) {
                out.put(t.threadId(), t.getName());
            }
        }
        return out;
    }
}
