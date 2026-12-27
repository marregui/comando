package dev.marregui.comando.app.cdb;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.app.JsonFile;
import dev.marregui.comando.app.cdb.MachineCdb.Entry;
import dev.marregui.comando.app.cdb.MachineCdb.Ports;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.model.AtomicFiles;

/**
 * The machine's cdb as a process: started, stopped and moved to another jar under {@code start.lock}, and named by the
 * registry {@code server.json}, whose reader and only writer in comando this is. It tells nobody and restarts nothing
 * of itself: {@link MachineCdb} decides when, and says what came of it.
 */
final class CdbProcess {

    /**
     * The registry's schema version this comando reads and writes; a later one's server is used, never managed. 2 since
     * the server is cdb (record 180), so a comando of version 1 never starts QuestDB on the old {@code root/}; 3 since
     * the names are cdb's (record 181): its {@code jar} key, its folder and its token table {@code cdb_server}.
     */
    static final int REGISTRY_VERSION = 3;
    /**
     * One holder of each machine folder's {@code start.lock} at a time in this JVM: a POSIX lock is the process's, and
     * closing any channel on the file drops it, also while another thread of this JVM still works under it.
     */
    private static final ConcurrentHashMap<Path, ReentrantLock> IN_PROCESS = new ConcurrentHashMap<>();
    /**
     * After SIGKILL, how long the process is given to be gone; kept from the gateway comando once ran, not
     * measured.
     */
    private static final Duration KILL_WAIT = Duration.ofSeconds(5);
    /**
     * How long a start waits for another writer to release {@code start.lock}, then refuses: past the slowest hold, a
     * move to another cdb that goes back (record 203): 75 s to stop, 70 s for a start that exits, 190 s for the former.
     */
    private static final Duration LOCK_WITHIN = Duration.ofSeconds(360);
    private static final System.Logger LOG = System.getLogger(CdbProcess.class.getName());
    /** How often a start asks the new server whether it is up, and retries a held lock (record 146). */
    private static final Duration POLL_EVERY = Duration.ofMillis(100);
    private static final SecureRandom RANDOM = new SecureRandom();
    /** {@code start.sh} prints the pid and exits; the kit gives it the same 10 s (record 146). */
    private static final Duration SCRIPT_WITHIN = Duration.ofSeconds(10);
    /**
     * How long a stop waits for the server after SIGTERM before it kills it (record 146): cdb gives its own close up
     * to 65 s, so past that it hangs.
     */
    private static final Duration STOP_WAIT = Duration.ofSeconds(70);
    /** How long a start waits for the new server's {@code /exec}, then refuses and leaves it (record 146). */
    private static final Duration UP_WITHIN = Duration.ofSeconds(60);

    private final Path folder;
    private final CdbHttp http;
    private final String name;
    private final String owner;
    private final Ports ports;
    private final Path registry;
    private final CdbScripts scripts;
    /**
     * The copy in {@code lib} this comando's starts run since its own cdb did not start, null while they run its own:
     * a later restart does not try the one that failed again; written and read under {@code start.lock}, and read by
     * the live checks' errands.
     */
    private volatile String formerJar;
    /**
     * The server this instance launched that is not in {@code server.json} yet, null when there is none: the next start
     * goes on with it while it lives; written and read under {@code start.lock}, by any errand that starts.
     */
    private volatile Launched launching;
    /**
     * The pid {@code start.sh} printed at this instance's last launch, 0 before one; written by a start's errand, read
     * by tests.
     */
    private volatile long launchedPid;

    /** The server of {@code folder} on {@code ports}, for the instance {@code name} on the data root {@code owner}. */
    CdbProcess(
            final Path folder,
            final String owner,
            final String name,
            final Ports ports,
            final CdbHttp http
    ) {
        this.folder = folder;
        this.http = http;
        this.name = name;
        this.owner = owner;
        this.ports = ports;
        this.registry = folder.resolve("server.json");
        this.scripts = new CdbScripts(folder, ports);
    }

    /**
     * The pid {@code start.sh} printed at this instance's last launch, 0 before one: the process a test that started it
     * ends.
     */
    @TestOnly
    long launchedPid() {
        return launchedPid;
    }

    /** {@code e} is this instance's to stop: of this comando's schema and started by its data root. */
    boolean mine(final Entry e) {
        return e.version() <= REGISTRY_VERSION && owner.equals(e.owner());
    }

    /**
     * The move itself, the stop and the start under one hold of {@code start.lock}, so no other instance's watchdog
     * starts its own cdb in between. Refused, the server left as it is, when it does not answer its token or does not
     * stop. When this comando's cdb exits before it is up, the former copy is started again.
     */
    Outcome moveLocked(final Entry former) {
        try {
            return underLock(() -> {
                final Entry now = read();
                if (now == null || now.pid() != former.pid()) {
                    return Outcome.refused("another server took its place");
                }
                final Optional<ProcessHandle> h = http.live(now);
                if (h.isEmpty()) {
                    return Outcome.refused("the running cdb [pid=" + now.pid() + "] does not answer");
                }
                final Outcome stopped = stop(now, h.get());
                if (stopped.entry() == null) {
                    return stopped;
                }
                final Outcome started = startedElseRefused();
                final Launched begun = launching;
                if (started.entry() != null || Thread.currentThread().isInterrupted()
                        || begun != null && begun.process().isAlive()) {
                    return started;
                }
                LOG.log(System.Logger.Level.WARNING, "this comando's cdb did not start; going back to the former"
                        + " [jar=" + former.jar() + ", why=" + started.refusal() + ']');
                formerJar = former.jar();
                return startedElseRefused();
            });
        } catch (final IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "cannot move the machine's cdb [pid=" + former.pid() + ']', ex);
            return Outcome.refused("cannot move it: " + ex.getMessage());
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return Outcome.refused("its move was interrupted");
        }
    }

    /**
     * {@code e}'s server is this instance's and runs another copy of cdb's jar than this comando's starts run; false
     * when the registry's {@code jar} is no name {@link CdbScripts#jarName} gives, or comando's own jar cannot be read.
     */
    boolean outdated(final Entry e) {
        if (!mine(e) || e.jar() == null || !CdbScripts.COPY_NAME.matcher(e.jar()).matches()) {
            return false;
        }
        try {
            final String former = formerJar;
            return !e.jar().equals(former == null ? CdbScripts.jarName(CdbScripts.cdbJar()) : former);
        } catch (final IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "cannot compare the running cdb with comando's; leaving it [jar="
                    + e.jar() + ']', ex);
            return false;
        }
    }

    /** The registry's entry, or null when there is none or it does not read; one that does not read is logged. */
    Entry readQuietly() {
        try {
            return read();
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read the machine's cdb registry [file=" + registry + ']',
                    e);
            return null;
        }
    }

    /** Why this instance may not stop {@code e}'s server (record 146). */
    static String refusal(final Entry e) {
        return e.version() > REGISTRY_VERSION
                ? "its server.json is of version " + e.version() + ", which this comando uses and does not manage"
                : startedBy(e) + "; only it stops it";
    }

    /**
     * Record 146's start under {@code start.lock}; refused when it fails or is interrupted. Blocks for this JVM's
     * hold of the folder and then {@code start.lock} ({@link #LOCK_WITHIN} each), the live check, the jar's copy
     * when it is missing, {@code start.sh} ({@link #SCRIPT_WITHIN}), the wait for the server ({@link #UP_WITHIN}) and
     * its two statements ({@link #UP_WITHIN} each).
     */
    Outcome start() {
        try {
            return underLock(this::startLocked);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot start the machine's cdb [folder=" + folder + ']', e);
            return Outcome.refused("cannot start it: " + e.getMessage());
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return Outcome.refused("its start was interrupted");
        }
    }

    static String startedBy(final Entry e) {
        return "started by " + e.name() + " (" + e.owner() + ")";
    }

    /** {@link #stop} under {@code start.lock}: a writer that finds the server gone waits until it has left the root. */
    Outcome stopLocked(final Entry e, final ProcessHandle h) throws IOException, InterruptedException {
        return underLock(() -> stop(e, h));
    }

    /**
     * As {@link #stopLocked}, before a restart: a registry that names another process meanwhile stops nothing; refused
     * when it fails or is interrupted.
     */
    Outcome stopStale(final Entry e, final ProcessHandle h) {
        try {
            return underLock(() -> {
                final Entry now = read();
                return now == null || now.pid() != e.pid() ? Outcome.of(e) : stop(e, h);
            });
        } catch (final IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "cannot stop the machine's cdb to restart it [pid=" + e.pid()
                    + ']', ex);
            return Outcome.refused("cannot stop it: " + ex.getMessage());
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return Outcome.refused("its restart was interrupted");
        }
    }

    /**
     * SIGTERM to the server, then up to {@link #STOP_WAIT} for it to exit, then SIGKILL; true once it is gone. The
     * handle keeps its process's start time, so no other process on a reused pid is signalled.
     */
    private static boolean terminate(final ProcessHandle h) {
        h.destroy();
        try {
            h.onExit().get(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (final TimeoutException _) {
            LOG.log(System.Logger.Level.WARNING, "cdb did not stop in time; killing it [pid=" + h.pid()
                    + ", waitSeconds=" + STOP_WAIT.toSeconds() + ']');
            h.destroyForcibly();
            try {
                h.onExit().get(KILL_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (final TimeoutException | ExecutionException _) {
                return !h.isAlive();
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return !h.isAlive();
            }
        } catch (final ExecutionException _) {
            return !h.isAlive();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return !h.isAlive();
        }
    }

    /** 16 random bytes in hex: the token the server answers (record 146). */
    private static String token() {
        final byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * Asks the new server {@code SELECT 1} every {@link #POLL_EVERY} until it answers 200: empty then, else why the
     * start failed. Past {@link #UP_WITHIN} the server is left running, and this instance's next start goes on waiting
     * for it; one that exited is reported at once.
     */
    private String awaitUp(final long pid) throws InterruptedException {
        final long deadlineNanos = System.nanoTime() + UP_WITHIN.toNanos();
        while (deadlineNanos - System.nanoTime() > 0) {
            if (http.exec(ports.http(), "SELECT 1", CdbHttp.LIVE_WITHIN) != null) {
                return "";
            }
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return "cdb [pid=" + pid + "] exited before it was up; see " + scripts.stdout();
            }
            Thread.sleep(POLL_EVERY);
        }
        return "cdb [pid=" + pid + "] was not up within " + UP_WITHIN.toSeconds() + " s and is left running; see "
                + scripts.stdout();
    }

    /** Runs {@code start.sh} through {@link Processes} and returns the pid it printed. */
    private long launch(final Path script) throws IOException, InterruptedException {
        final Processes.Result r = Processes.run(List.of("/bin/bash", script.toString()), null, folder, null,
                SCRIPT_WITHIN, 64);
        final String printed = r.out().strip();
        if (r.timedOut() || r.exitCode() != 0 || !printed.matches("\\d{1,10}")) {
            throw new IOException("start.sh did not print a pid [exit=" + r.exitCode() + ", timedOut=" + r.timedOut()
                    + ", stdout=" + scripts.stdout() + ']');
        }
        return Long.parseLong(printed);
    }

    /**
     * The lock on {@code channel}, polled every {@link #POLL_EVERY} until {@link #LOCK_WITHIN}; null when it stays
     * held. Another process's lock answers null; one of this JVM's (another instance, or a second caller here) throws,
     * and is waited for the same way.
     */
    private FileLock lock(final FileChannel channel) throws IOException, InterruptedException {
        final long deadlineNanos = System.nanoTime() + LOCK_WITHIN.toNanos();
        while (true) {
            try {
                final FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (final OverlappingFileLockException _) {
                // held in this JVM: waited for as another process's lock is
            }
            if (deadlineNanos - System.nanoTime() <= 0) {
                return null;
            }
            Thread.sleep(POLL_EVERY);
        }
    }

    /** Why no server can start on the HTTP port, held by another process, {@code e} the registry's entry; else null. */
    private Outcome portHeld(final Entry e) {
        if (CdbHttp.answers(ports.http())) {
            // the registry's own server, alive on this port but not answering its token, is no stranger
            return Outcome.refused(e != null && e.pid() > 0 && e.ports().http() == ports.http()
                    && ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false)
                    ? "port " + ports.http() + " is held by cdb [pid=" + e.pid() + "], which server.json names and"
                            + " which does not answer its token"
                    : "port " + ports.http() + " is held by a process that is not this machine's comando cdb");
        }
        return null;
    }

    /**
     * The registry's entry, or null when there is none, or it is not JSON, or it is of this schema and lacks a field:
     * no server is known then, and a start finds one that runs by its port. An entry of a later schema is returned when
     * it reads, else throws: its server is used if live, never started, stopped or rewritten.
     */
    private Entry read() throws IOException {
        if (!Files.isRegularFile(registry)) {
            return null;
        }
        final JsonNode tree;
        try {
            tree = Mapped.read(registry, m -> Json.readFirst(m.stream()));
        } catch (final JsonException e) {
            LOG.log(System.Logger.Level.WARNING, "the machine's cdb registry is not JSON; no server is known [file="
                    + registry + ']', e);
            return null;
        }
        final int version = tree.path("version").asInt(REGISTRY_VERSION);
        final Entry e;
        try {
            e = JsonFile.BINDER.fromTree(tree, Entry.class);
        } catch (final JsonException ex) {
            if (version > REGISTRY_VERSION) {
                throw new IOException("the registry was written by a later comando or kit [version=" + version
                        + ", file=" + registry + ']', ex);
            }
            LOG.log(System.Logger.Level.WARNING, "the machine's cdb registry does not read; no server is known"
                    + " [file=" + registry + ']', ex);
            return null;
        }
        return e == null || e.ports() == null || e.token() == null || e.owner() == null ? null : e;
    }

    /** Waits for {@code begun} to be up, gives it its token and writes {@code server.json}: record 146's last steps. */
    private Outcome register(final Launched begun) throws IOException, InterruptedException {
        final long pid = begun.process().pid();
        final String failure = awaitUp(pid);
        if (!failure.isEmpty()) {
            return Outcome.refused(failure);
        }
        final String token = token();
        // the token is in this INSERT and in server.json only: neither the statement nor its failure is logged
        if (http.exec(ports.http(), "CREATE TABLE IF NOT EXISTS cdb_server"
                + " (ts TIMESTAMP, token VARCHAR, pid LONG, owner VARCHAR) TIMESTAMP(ts) PARTITION BY NONE BYPASS WAL",
                UP_WITHIN) == null
                || http.exec(ports.http(), "INSERT INTO cdb_server VALUES (now(), '" + token + "', " + pid + ", '"
                        + owner.replace("'", "''") + "')", UP_WITHIN) == null) {
            return Outcome.refused("cdb [pid=" + pid
                    + "] did not record its token in cdb_server and is left running; see " + scripts.stdout());
        }
        final Entry entry = new Entry(REGISTRY_VERSION, pid, owner, name,
                Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), ports, token, begun.jar());
        AtomicFiles.write(registry, JsonFile.pretty(JsonFile.BINDER.toTree(entry)));
        OwnerOnly.narrow(registry);
        launching = null;
        LOG.log(System.Logger.Level.INFO, "cdb up [pid=" + pid + ", ports=" + ports + ", owner=" + owner + ']');
        return Outcome.of(entry);
    }

    /**
     * Record 146's steps 2 to 6, the lock held, on comando's own jar, or on {@link #formerJar} once that one did not
     * start. A server this instance launched before that still lives is gone on with, not launched again. One
     * whose start is cut off by comando's close is stopped: no registry names it, so no later start could use it.
     */
    private Outcome startLocked() throws IOException, InterruptedException {
        final Entry e = read();
        if (e != null && http.live(e).isPresent()) {
            return Outcome.of(e);
        }
        if (e != null && e.version() > REGISTRY_VERSION) {
            return Outcome.refused(refusal(e) + "; its server is not live, and only a later comando or kit starts it");
        }
        Launched begun = launching;
        if (begun == null || !begun.process().isAlive()) {
            final Outcome refused = portHeld(e);
            if (refused != null) {
                return refused;
            }
            final String former = formerJar;
            final CdbScripts.Prepared prepared = former == null ? scripts.prepare() : scripts.onCopy(former);
            final long pid = launch(prepared.script());
            launchedPid = pid;
            LOG.log(System.Logger.Level.INFO, "cdb starting [pid=" + pid + ", folder=" + folder + ']');
            final Optional<ProcessHandle> process = ProcessHandle.of(pid);
            if (process.isEmpty()) {
                return Outcome.refused("cdb [pid=" + pid + "] exited before it was up; see " + scripts.stdout());
            }
            begun = new Launched(process.get(), prepared.jar());
            launching = begun;
        }
        boolean cut = true;
        try {
            final Outcome o = register(begun);
            cut = o.entry() == null && Thread.currentThread().isInterrupted();
            return o;
        } finally {
            if (cut) {
                begun.process().destroy();
            }
        }
    }

    /** {@link #startLocked}, a failure to prepare or launch (a full disk) refused: the former server is stopped. */
    private Outcome startedElseRefused() throws InterruptedException {
        try {
            return startLocked();
        } catch (final IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "cannot start the machine's cdb [folder=" + folder + ']', ex);
            return Outcome.refused("cannot start it: " + ex.getMessage());
        }
    }

    /**
     * Record 146's stop of this instance's server, then its entry removed while it still names that process; refused
     * while the server has not stopped. It tells nothing: its caller holds the start locks.
     */
    private Outcome stop(final Entry e, final ProcessHandle h) {
        if (!terminate(h)) {
            return Outcome.refused("the server [pid=" + e.pid() + "] has not stopped yet");
        }
        try {
            final Entry now = read();
            if (now != null && now.pid() == e.pid()) {
                Files.deleteIfExists(registry);
            }
        } catch (final IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "cannot remove the machine's cdb registry [file=" + registry
                    + ']', ex);
        }
        LOG.log(System.Logger.Level.INFO, "cdb stopped [pid=" + e.pid() + ']');
        return Outcome.of(e);
    }

    /**
     * Takes this JVM's hold of the folder, then {@code start.lock}, each at most {@link #LOCK_WITHIN}, and runs
     * {@code action} under both: a start, or a stop, so that no start begins while a stopping server still holds the
     * root.
     */
    private Outcome underLock(final Locked action) throws IOException, InterruptedException {
        final ReentrantLock here = IN_PROCESS.computeIfAbsent(folder.toAbsolutePath().normalize(),
                _ -> new ReentrantLock());
        final Path lockFile = folder.resolve("start.lock");
        if (!here.tryLock(LOCK_WITHIN.toMillis(), TimeUnit.MILLISECONDS)) {
            return Outcome.refused(lockFile + " is held by another start in this comando for over "
                    + LOCK_WITHIN.toSeconds() + " s");
        }
        try {
            OwnerOnly.folder(folder);
            CdbScripts.ownerOnlyFile(lockFile);
            try (final FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
                final FileLock lock = lock(channel);
                if (lock == null) {
                    return Outcome.refused(lockFile + " is held by another start for over " + LOCK_WITHIN.toSeconds()
                            + " s");
                }
                try {
                    return action.run();
                } finally {
                    lock.release();
                }
            }
        } finally {
            here.unlock();
        }
    }

    /** Work done under {@code start.lock}. */
    @FunctionalInterface
    private interface Locked {
        Outcome run() throws IOException, InterruptedException;
    }

    /** A server launched and not yet in {@code server.json}: its process and the name of the cdb jar it runs. */
    private record Launched(ProcessHandle process, String jar) {
    }

    /** A start's outcome: the live entry, or why there is none. */
    record Outcome(Entry entry, String refusal) {

        static Outcome of(final Entry e) {
            return new Outcome(e, "");
        }

        static Outcome refused(final String why) {
            return new Outcome(null, why);
        }
    }
}
