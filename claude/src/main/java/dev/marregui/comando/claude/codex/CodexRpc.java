package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.claude.ChildLines;
import dev.marregui.comando.claude.ChildStderr;
import dev.marregui.comando.claude.ChildStdin;
import dev.marregui.comando.claude.ChildTree;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Errands;

/**
 * One {@code codex app-server} process and its JSON-RPC over stdio: one message per line, without the {@code jsonrpc}
 * field (ADR 0197). A request's response is matched by its id; an error response completes the request's future
 * exceptionally with a {@link Failure}. Notifications and the server's own requests (a message with both an id and a
 * method) go to the {@link Listener} on the reader, one at a time, in the order the server wrote them; a server request
 * is answered with what the listener returns, or with {@code {"decision":"decline"}}. The process's exit reaches the
 * listener once, after the lines it wrote before it, or from {@link #close}.
 */
public final class CodexRpc implements AutoCloseable {

    /**
     * How long {@link #close} waits for the server to exit on its closed input, and again for what is left of its
     * process tree to end on the SIGTERM after it, before it kills the tree; a choice.
     */
    static final long CLOSE_WAIT_MILLIS = 2_000;
    private static final System.Logger LOG = System.getLogger(CodexRpc.class.getName());
    /** How long the exit waits for the rest of stdout after the process exited, as the Claude process waits. */
    private static final long DRAIN_MILLIS = 2_000;
    /**
     * How often {@link #close} looks at what the server has started while it waits for its exit: a choice, short, as a
     * child started since the last look when the server exits is not found any more.
     */
    private static final long LOOK_MILLIS = 20;

    private final String name;
    private final Process process;
    private final Function<Process, Stream<ProcessHandle>> descendants;
    /** Whether a signal reaches a process ({@link ChildTree#ANY}). */
    private final Predicate<ProcessHandle> reaches;
    private final Path stderrFile;
    private final Listener listener;
    private final Errands errands;
    /** The server's stdin, written by an errand of its own: a server that stops reading holds no caller. */
    private final ChildStdin stdin;
    private final AtomicLong ids = new AtomicLong();
    /** Requests sent and not answered yet, by id; any thread adds, the reader and the exit remove. */
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean exitReported = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    /**
     * The server and what it started, as {@link #close} left them, all of them asked to end or killed; null until
     * then. Written by the closing thread; read by the strand of a session that waits for them ({@link #ended}).
     */
    private volatile List<ProcessHandle> left;

    private CodexRpc(
            final String name,
            final Process process,
            final Path stderrFile,
            final Listener listener,
            final Function<Process, Stream<ProcessHandle>> descendants,
            final Predicate<ProcessHandle> reaches
    ) {
        this.name = name;
        this.process = process;
        this.descendants = descendants;
        this.reaches = reaches;
        this.stderrFile = stderrFile;
        this.listener = listener;
        this.errands = new Errands("codex-rpc-" + name);
        this.stdin = new ChildStdin("codex-stdin-" + name, process.getOutputStream());
    }

    /**
     * Starts {@code argv} in {@code workDir}; its stdin writer, stdout reader and exit waiter run as errands of their
     * own, closed by {@link #close}. Throws when the process cannot start.
     */
    public static CodexRpc start(
            final String name,
            final List<String> argv,
            final Path workDir,
            final Listener listener
    ) throws IOException {
        return start(name, argv, workDir, listener, Process::descendants, ChildTree.ANY);
    }

    /** Sends {@code method}; the future completes with the response's result, or with a {@link Failure}. */
    public CompletableFuture<ObjectNode> request(final String method, final ObjectNode params) {
        return request(method, params, null);
    }

    /** Sends the notification {@code method}; {@code params} may be null. False when the server's input has ended. */
    public boolean notify(final String method, final ObjectNode params) {
        final ObjectNode message = Json.object();
        message.put("method", method);
        if (params != null) {
            message.set("params", params);
        }
        return write(message);
    }

    public boolean isAlive() {
        return !closed.get() && process.isAlive();
    }

    public long pid() {
        return process.pid();
    }

    /** Whether {@link #close} has ended the server and every process known as started by it. */
    public boolean ended() {
        final List<ProcessHandle> tree = left;
        return tree != null && tree.stream().noneMatch(ProcessHandle::isAlive);
    }

    /**
     * Closes the server's input and waits up to {@link #CLOSE_WAIT_MILLIS} for it to exit; sends SIGTERM to what is
     * left of its process tree, a child that outlived it included, and waits as long again, also for what those start
     * meanwhile; then kills what is still left. What a process of the tree started less than {@link #LOOK_MILLIS} and
     * the time of a look before its own exit can be missed. Reports the exit when the exit waiter has not. Blocks up to
     * a few seconds; not to be called from the listener. Idempotent.
     */
    @Override
    public void close() {
        close(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * CLOSE_WAIT_MILLIS));
    }

    /**
     * As {@link #start(String, List, Path, Listener)}, the server's descendants found by {@code descendants}, and
     * the server and what it starts signalled where {@code reaches} says so.
     */
    static CodexRpc start(
            final String name,
            final List<String> argv,
            final Path workDir,
            final Listener listener,
            final Function<Process, Stream<ProcessHandle>> descendants,
            final Predicate<ProcessHandle> reaches
    ) throws IOException {
        final Path stderrFile = OwnerOnly.tempFile("comando-codex-", ".stderr");
        final Process process;
        try {
            process = new ProcessBuilder(argv).directory(workDir.toFile()).redirectError(stderrFile.toFile())
                    .start();
        } catch (final IOException | RuntimeException e) {
            Files.deleteIfExists(stderrFile);
            throw e;
        }
        final CodexRpc rpc = new CodexRpc(name, process, stderrFile, listener, descendants, reaches);
        final Thread writer = rpc.errands.start("codex-in-" + name, rpc::writeStdin);
        final Thread reader = rpc.errands.start("codex-out-" + name, rpc::readStdout);
        if (writer == null || reader == null
                || rpc.errands.start("codex-exit-" + name, () -> rpc.awaitExit(reader)) == null) {
            if (writer == null) {
                rpc.stdin.abandon();
            }
            rpc.kill();
            rpc.close();
            throw new IOException("cannot start the errands of 'codex app-server' [session=" + name + ']');
        }
        return rpc;
    }

    /**
     * As {@link #close()}, what is left killed at {@code killDeadlineNanos} (a {@link System#nanoTime} value), so
     * servers closed together share one grace period: its first half is for the closed input, its second for the
     * SIGTERM. Interrupted, it kills the tree at once and returns with the interrupt status set.
     */
    void close(final long killDeadlineNanos) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // before the input closes: once the server has exited its children are no longer its descendants
        final List<ProcessHandle> tree = new ArrayList<>();
        boolean listed = addDescendants(tree);
        // queued, not closed here: a close would wait for a write that a server not reading its input holds
        stdin.end();
        boolean interrupted = false;
        try {
            final long startNanos = System.nanoTime();
            final long graceNanos = Math.max(0L, killDeadlineNanos - startNanos) / 2;
            long leftNanos = graceNanos;
            while (leftNanos > 0 && !process.waitFor(
                    Math.min(leftNanos, TimeUnit.MILLISECONDS.toNanos(LOOK_MILLIS)), TimeUnit.NANOSECONDS)) {
                // what it started since: known by its handle once the server exits; after a failed look only the
                // last one, below, is made
                listed = listed && addDescendants(tree);
                leftNanos = graceNanos - (System.nanoTime() - startNanos);
            }
            addDescendants(tree);
            ChildTree.addStarted(tree);
            // the handle's destroy: the process's own also closes its streams, which a write in progress can hold
            tree.add(process.toHandle());
            tree.forEach(h -> signal(h, ProcessHandle::destroy));
            ChildTree.awaitEnd(() -> {
                ChildTree.addStarted(tree);
                return tree;
            }, killDeadlineNanos);
        } catch (final InterruptedException _) {
            interrupted = true;
        }
        if (!tree.contains(process.toHandle())) {
            tree.add(process.toHandle());
        }
        ChildTree.addStarted(tree);
        for (final ProcessHandle h : tree) {
            signal(h, ProcessHandle::destroyForcibly);
        }
        left = List.copyOf(tree);
        if (process.isAlive()) {
            kill();
            // an interrupted close does not wait for the killed process: the caller asked to return at once
            if (!interrupted) {
                try {
                    process.waitFor(CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException _) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            // the waits below return at once with the status set, instead of each taking its full time
            Thread.currentThread().interrupt();
        }
        try {
            errands.close();
        } finally {
            try {
                reportExit(process.isAlive() ? -1 : process.exitValue());
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    ProcessHandle handle() {
        return process.toHandle();
    }

    /** Whether the server's process runs, after {@link #close} as well. */
    boolean serverAlive() {
        return process.isAlive();
    }

    /** The server and what it started that {@link #close} left and that still run; none before it. */
    List<ProcessHandle> living() {
        final List<ProcessHandle> tree = left;
        return tree == null ? List.of() : tree.stream().filter(ProcessHandle::isAlive).toList();
    }

    /** Drops the matching pending entry when the caller's lifetime ends, including on timeout. */
    CompletableFuture<ObjectNode> request(
            final String method,
            final ObjectNode params,
            final CompletableFuture<?> lifetime
    ) {
        final CompletableFuture<ObjectNode> future = new CompletableFuture<>();
        if (closed.get() || exitReported.get()) {
            future.completeExceptionally(new Failure(method, -1, "codex app-server is not running"));
            return future;
        }
        final long id = ids.incrementAndGet();
        final Pending entry = new Pending(method, future);
        pending.put(id, entry);
        if (lifetime != null) {
            lifetime.whenComplete((_, _) -> {
                pending.remove(id, entry);
                future.cancel(false);
            });
            if (future.isCancelled()) {
                return future;
            }
        }
        // an exit reported between the check and the put has already failed what was pending: this one too
        if (exitReported.get() && pending.remove(id) != null) {
            future.completeExceptionally(new Failure(method, -1, "codex app-server exited"));
            return future;
        }
        final ObjectNode message = Json.object();
        message.put("id", id);
        message.put("method", method);
        if (params != null) {
            message.set("params", params);
        }
        if (!write(message) && pending.remove(id) != null) {
            future.completeExceptionally(new Failure(method, -1, "cannot write to codex app-server"));
        }
        return future;
    }

    @TestOnly
    int pendingRequests() {
        return pending.size();
    }

    private static ObjectNode params(final ObjectNode message) {
        return message.path("params") instanceof ObjectNode p ? p : Json.object();
    }

    /** Adds to {@code tree} what the server has started, read only while it lives; false when that cannot be listed. */
    private boolean addDescendants(final List<ProcessHandle> tree) {
        if (process.isAlive()) {
            try (final Stream<ProcessHandle> children = descendants.apply(process)) {
                children.filter(h -> !tree.contains(h)).forEach(tree::add);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot inspect codex descendants [session=" + name + ']', e);
                return false;
            }
        }
        return true;
    }

    /** Ends {@code h} by {@code how}, {@link ProcessHandle#destroy} or its forcible form; a failure is logged. */
    private void signal(final ProcessHandle h, final Predicate<ProcessHandle> how) {
        try {
            if (h.isAlive() && !(reaches.test(h) && how.test(h)) && h.isAlive()) {
                LOG.log(System.Logger.Level.WARNING,
                        "cannot terminate codex process [session=" + name + ", pid=" + h.pid() + ']');
            }
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "cannot terminate codex process [session=" + name + ", pid=" + h.pid() + ']', e);
        }
    }

    /** Queues {@code message}; the errand that writes it fails the requests pending when the pipe closes under it. */
    private boolean write(final ObjectNode message) {
        return stdin.send(message.toString());
    }

    private void writeStdin() {
        if (!stdin.writeAll()) {
            // from here on send refuses, so a request put before its refusal is failed here or by its caller
            failPending("cannot write to codex app-server");
        }
    }

    /** On anything thrown, an error included, the server ends: nobody would read it, and its exit tells the session. */
    private void readStdout() {
        try (final ChildLines in = new ChildLines("codex-" + name, process.getInputStream())) {
            String line;
            while ((line = in.next()) != null) {
                accept(line);
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "codex stdout closed [session=" + name + ", cause=" + e.getMessage()
                    + ']', e);
            kill();
        } catch (final Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "reading codex failed, ending it [session=" + name + ']', e);
            kill();
        }
    }

    private void kill() {
        final List<ProcessHandle> tree = new ArrayList<>();
        addDescendants(tree);
        tree.forEach(h -> signal(h, ProcessHandle::destroyForcibly));
        try {
            if (reaches.test(process.toHandle())) {
                process.destroyForcibly();
            }
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot terminate codex server [session=" + name + ']', e);
        }
    }

    private void accept(final String line) {
        if (!(Json.tryReadTree(line) instanceof ObjectNode message)) {
            LOG.log(System.Logger.Level.WARNING, "not a JSON-RPC message, skipped [session=" + name
                    + ", chars=" + line.length() + ']');
            return;
        }
        final JsonNode id = message.path("id");
        final String method = message.path("method").asString("");
        final boolean hasId = !id.isMissingNode() && !id.isNull();
        try {
            if (!method.isEmpty() && hasId) {
                answer(id, method, params(message));
            } else if (!method.isEmpty()) {
                listener.notification(method, params(message));
            } else if (id.isIntegralNumber()) {
                respond(id.asLong(), message);
            }
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "codex message handling failed [session=" + name + ", method=" + method
                    + ']', e);
        }
    }

    private void answer(final JsonNode id, final String method, final ObjectNode params) {
        ObjectNode result = listener.request(method, params);
        if (result == null) {
            result = Json.object().put("decision", "decline");
        }
        final ObjectNode response = Json.object();
        response.set("id", id);
        response.set("result", result);
        write(response);
    }

    private void respond(final long id, final ObjectNode message) {
        final Pending p = pending.remove(id);
        if (p == null) {
            LOG.log(System.Logger.Level.DEBUG, "response to no pending request [session=" + name + ", id=" + id + ']');
            return;
        }
        final JsonNode error = message.path("error");
        if (!error.isMissingNode() && !error.isNull()) {
            p.future().completeExceptionally(new Failure(p.method(), error.path("code").asInt(0),
                    error.path("message").asString("error")));
            return;
        }
        p.future().complete(message.path("result") instanceof ObjectNode r ? r : Json.object());
    }

    private void awaitExit(final Thread reader) {
        try {
            final int code = process.waitFor();
            // the lines written before the exit reach the listener before the exit does
            reader.join(Duration.ofMillis(DRAIN_MILLIS));
            reportExit(code);
        } catch (final InterruptedException _) {
            // close interrupted the wait: it reports the exit itself
            Thread.currentThread().interrupt();
        }
    }

    private void reportExit(final int code) {
        if (!exitReported.compareAndSet(false, true)) {
            return;
        }
        failPending("codex app-server exited");
        final String error = ChildStderr.take(stderrFile);
        try {
            listener.exited(code, error);
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "codex exit handling failed [session=" + name + ']', e);
        }
    }

    private void failPending(final String why) {
        for (final Long id : List.copyOf(pending.keySet())) {
            final Pending p = pending.remove(id);
            if (p != null) {
                p.future().completeExceptionally(new Failure(p.method(), -1, why));
            }
        }
    }

    /** What the server sends that is not a response, and its exit. Called on the reader, one call at a time. */
    public interface Listener {

        void notification(String method, ObjectNode params);

        /** The server asks {@code method}; the result to answer with, or null to decline. */
        ObjectNode request(String method, ObjectNode params);

        /** The process ended with {@code code} (-1 when unknown); {@code error} is its stderr's last lines. */
        void exited(int code, String error);
    }

    /** An error response, or a request that the server can no longer answer. */
    public static final class Failure extends RuntimeException {

        private final int code;

        Failure(final String method, final int code, final String message) {
            super(message + " [method=" + method + ", code=" + code + ']');
            this.code = code;
        }

        /** The JSON-RPC error code; -1 when the server did not answer. */
        public int code() {
            return code;
        }
    }

    private record Pending(String method, CompletableFuture<ObjectNode> future) {
    }
}
