package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.loop.Processes;

/**
 * One headless {@code claude -p} process: stdout lines go to {@code onLine}, stdin lines come from a queue, stderr goes
 * to a file whose last lines are kept for the error message. {@code onExit} runs after the last stdout line was handed
 * over, or {@link #DRAIN_MILLIS} after the process exited when a child of it still holds stdout open; lines after that
 * are dropped.
 *
 * <p>Threads: stdout is read on a platform thread, the one operating-system thread a session costs: a read of a process
 * pipe holds its thread even from a virtual thread (measured on JDK 25). The stdin writer waits on its queue and the
 * exit on the process, both errands of the owner's {@link Errands} (virtual threads, which hold no operating-system
 * thread while they wait), so the owner's close interrupts and collects them. stderr needs no thread: the file is read
 * once, at the exit, and deleted.</p>
 */
final class ClaudeProcess {

    /** How long the exit waits for the rest of stdout after the process exited. */
    static final long DRAIN_MILLIS = 2_000;
    private static final System.Logger LOG = System.getLogger(ClaudeProcess.class.getName());

    private final Process process;
    private final ChildStdin stdin;
    /** Where stderr goes while the process runs; read and deleted at the exit. */
    private final Path stderrFile;
    /** Set when the exit stopped waiting for stdout: a line read later is not handed over. */
    private final AtomicBoolean drained = new AtomicBoolean();
    /**
     * Lines being handed over now: raised before the reader looks at {@link #drained}, so the exit, which sets it
     * first, waits for a hand-over already past the look and no line is handed over after the exit; no lock is held
     * while the caller's {@code onLine} runs.
     */
    private final AtomicInteger handing = new AtomicInteger();
    /** Guards {@link #tree}: the stopping thread records it, the timer's thread signals it. */
    private final Object treeLock = new Object();
    /** The last lines of stderr ({@link ChildStderr}). Written at the exit by its waiter; read by the callers. */
    private volatile String stderrTail = "";
    /**
     * The descendants recorded while Claude Code lived ({@link #recordTree}, {@link #terminate}), kept for
     * {@link #terminate} and {@link #kill}: once Claude Code exits they are no longer its descendants, and one that
     * ignored the SIGTERM would outlive comando. Guarded by {@link #treeLock}.
     */
    private List<ProcessHandle> tree = List.of();

    private ClaudeProcess(final Process process, final Path stderrFile, final String name) {
        this.process = process;
        this.stderrFile = stderrFile;
        this.stdin = new ChildStdin("claude-stdin-" + name, process.getOutputStream());
    }

    /**
     * Starts the process; its stdin writer and its exit waiter run as {@code helpers}' errands. Throws when the process
     * cannot start, or when {@code helpers} has closed, the process then ended at once.
     */
    static ClaudeProcess start(final String name, final List<String> argv, final Path workDir, final RootLaunch launch,
                               final Errands helpers, final Consumer<String> onLine, final IntConsumer onExit)
                               throws IOException {
        return start(name, argv, workDir, launch, helpers, onLine, onExit, Duration.ofMillis(DRAIN_MILLIS));
    }

    /**
     * As {@link #start(String, List, Path, RootLaunch, Errands, Consumer, IntConsumer)}, with {@code drain} in place of
     * {@link #DRAIN_MILLIS}: how long after the exit a child of the process may hold its stdout open.
     */
    static ClaudeProcess start(final String name, final List<String> argv, final Path workDir, final RootLaunch launch,
                               final Errands helpers, final Consumer<String> onLine, final IntConsumer onExit,
                               final Duration drain) throws IOException {
        return start(name, argv, workDir, launch, helpers, helpers, OwnerOnly.tempFile("comando-claude-", ".stderr"),
                onLine, onExit, drain);
    }

    /**
     * As {@link #start(String, List, Path, RootLaunch, Errands, Consumer, IntConsumer, Duration)}, the stdin writer
     * run on {@code writers}, the exit waiter on {@code waiters}, stderr going to {@code stderrFile}, which the start
     * takes over: it is deleted at the exit, or when the start fails.
     */
    static ClaudeProcess start(final String name,
                               final List<String> argv,
                               final Path workDir,
                               final RootLaunch launch,
                               final Errands writers,
                               final Errands waiters,
                               final Path stderrFile,
                               final Consumer<String> onLine,
                               final IntConsumer onExit,
                               final Duration drain) throws IOException {
        Process process;
        try {
            final ProcessBuilder pb = new ProcessBuilder(argv).directory(workDir.toFile())
                    .redirectError(stderrFile.toFile());
            launch.environment(pb.environment());
            process = pb.start();
        } catch (final IOException | RuntimeException e) {
            Files.deleteIfExists(stderrFile);
            throw e;
        }
        final ClaudeProcess p = new ClaudeProcess(process, stderrFile, name);
        if (writers.start("claude-in-" + name, p.stdin::writeAll) == null) {
            p.kill();
            p.stdin.abandon();
            ChildStderr.drop(p.stderrFile);
            throw new IOException("comando is closing");
        }
        final Thread reader = Thread.ofPlatform().name("claude-out-" + name).daemon(true)
                .start(() -> p.readStdout(name, onLine));
        final Thread exit = waiters.start("claude-exit-" + name, () -> {
            int code;
            try {
                code = p.process.waitFor();
                if (!reader.join(drain)) {
                    p.drained.set(true);
                    // a line already past its look at drained is handed over first, and none follows the exit
                    while (p.handing.get() > 0) {
                        Thread.sleep(1);
                    }
                    LOG.log(System.Logger.Level.WARNING,
                            "claude exited but a child still holds its output open; stopped reading it [session="
                            + name + ", exit=" + code + ']');
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                ChildStderr.drop(p.stderrFile);
                return;
            }
            p.stderrTail = ChildStderr.take(p.stderrFile);
            onExit.accept(code);
        });
        if (exit == null) {
            // closed between the two errands: nothing will wait for the exit, so the process ends now
            p.kill();
            p.closeInput();
            ChildStderr.drop(p.stderrFile);
            throw new IOException("comando is closing");
        }
        return p;
    }

    /** Queues {@code line} for the process's stdin; false, the line dropped, once its input has ended. */
    boolean send(final String line) {
        return stdin.send(line);
    }

    /** Ends input: Claude Code finishes the turn in progress and exits. */
    void closeInput() {
        stdin.end();
    }

    boolean isAlive() {
        return process.isAlive();
    }

    long pid() {
        return process.pid();
    }

    ProcessHandle handle() {
        return process.toHandle();
    }

    /**
     * SIGTERM to every process Claude Code started (MCP servers, a running command), children first, then to Claude
     * Code itself, which stops the turn, runs SessionEnd hooks and exits.
     */
    void terminate() {
        for (final ProcessHandle h : recordTree()) {
            if (h.isAlive()) {
                h.destroy();
            }
        }
        process.destroy();
    }

    /**
     * Adds every process Claude Code has started by now to the recorded tree and returns the tree; called before
     * Claude Code is asked to exit, as afterwards its children are no longer its descendants. Reads nothing once Claude
     * Code has ended: the JDK finds descendants by pid, and an ended process's pid may already be another's.
     */
    List<ProcessHandle> recordTree() {
        synchronized (treeLock) {
            if (process.isAlive()) {
                final List<ProcessHandle> now = new ArrayList<>(tree);
                Processes.descendants(process.toHandle()).stream().filter(h -> !now.contains(h)).forEach(now::add);
                tree = List.copyOf(now);
            }
            return tree;
        }
    }

    /**
     * SIGKILL to what is left of the recorded tree, to every descendant now, then to Claude Code. Safe after Claude
     * Code has exited: the recorded handles carry their start time, and the descendants are read only while Claude
     * Code is alive, since the JDK reads them by pid and an ended process's pid may already belong to another process.
     */
    void kill() {
        for (final ProcessHandle h : recordTree()) {
            if (h.isAlive()) {
                h.destroyForcibly();
            }
        }
        if (process.isAlive()) {
            Processes.descendants(process.toHandle()).forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    /** Waits up to {@code millis} for the process to exit; true when it has. */
    boolean awaitExit(final long millis) {
        try {
            return process.waitFor(millis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return !process.isAlive();
        }
    }

    /** Where stderr goes while the process runs. */
    @TestOnly
    Path stderrFile() {
        return stderrFile;
    }

    /** The last lines of stderr; empty until the process has exited. */
    String stderrTail() {
        return stderrTail;
    }

    /** On anything thrown, an error included, the process ends: nobody would read it; its exit tells the session. */
    private void readStdout(final String name, final Consumer<String> onLine) {
        try (final ChildLines in = new ChildLines("claude-" + name, process.getInputStream())) {
            String line;
            while ((line = in.next()) != null) {
                handing.incrementAndGet();
                try {
                    if (drained.get()) {
                        return;
                    }
                    onLine.accept(line);
                } finally {
                    handing.decrementAndGet();
                }
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "stdout closed [session=" + name + ", cause=" + e.getMessage() + ']');
            kill();
        } catch (final Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "reading claude failed, ending it [session=" + name + ']', e);
            kill();
        }
    }
}
