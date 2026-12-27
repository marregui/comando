package dev.marregui.comando.app.cdb;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.app.cdb.CdbProcess.Outcome;
import dev.marregui.comando.app.cdb.CdbState.Armed;
import dev.marregui.comando.app.cdb.CdbState.Busy;
import dev.marregui.comando.app.cdb.CdbState.Idle;
import dev.marregui.comando.claude.MetricsEndpoint;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.InstanceName;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.ServerSwitch;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.ui.shell.ServerToggle;

/**
 * The machine's one database server (record 146), cdb since record 180, QuestDB before: a process of its own, started
 * from {@code bin/start.sh} in the machine folder ({@code ~/.comando-cdb}) by whichever writer finds none up, a
 * comando instance or the kit, and outliving it. The registry {@code server.json} names its process, its owner (the
 * data root of the comando that started it, or {@code kit:<kit root>}), its ports and a random token the server keeps
 * in its {@code cdb_server} table: the server is live when its process lives and it answers that token, so a pid
 * another process reused never passes for it. Only its owner stops it; quitting comando leaves it running. Its HTTP and
 * PG wire listeners bind {@code 127.0.0.1}, cdb's default; its data is the machine folder's {@code cdb/}.
 * <p>
 * The server asks for a secret (record 182): it makes {@code secret} and {@code secret.readonly} in the machine
 * folder at its first start, and every request this class makes, the live check's included, carries the owner
 * {@code secret} as {@code Authorization: Bearer}; never logged.
 * <p>
 * Starts are serialised across processes by a POSIX lock on {@code start.lock}, which the kit takes too: two writers
 * that find none up start one server.
 * <p>
 * A watchdog keeps it available (Miguel, 2026-12-11: the scratchpad's index lives there): once an instance has seen the
 * server live, a live check that finds it gone starts it again through the same start, unless this JVM stopped it on
 * purpose, and one of its own that lives but does not answer three checks in a row is stopped and started again; a
 * live server whose {@code wal_tables()} names a suspended table, which only a restart brings back, is restarted by its
 * owner, once per table: still suspended after it, the table is told as a warning and left. One restart at a time,
 * after a backoff that doubles per failure; the first failure is told as a warning, and the recovery after it. A stop
 * on purpose holds until a start is asked for: {@link #ensureUp} starts nothing meanwhile.
 * <p>
 * The server outlives comando, so a comando built with another cdb finds the former one running (record 203): the
 * watchdog stops a live server of its own that runs another copy of the jar and starts this comando's, so restarting
 * comando is all an upgrade takes. A move refused before the stop is tried again; a cdb that exits at its start is
 * replaced by the former copy, with a warning. Another owner's server is left on its version.
 */
public final class MachineCdb implements ServerToggle, ServerSwitch, MetricsEndpoint, AutoCloseable {

    /**
     * How long {@link #isRunning} trusts its last live check: each costs an HTTP request; the window asks every second.
     */
    private static final Duration CHECK_EVERY = Duration.ofSeconds(2);
    /**
     * Live checks in a row that this instance's server, alive, does not answer before the watchdog stops and starts it:
     * 6 s, past a long GC pause (Miguel, 2026-12-11).
     */
    private static final int HUNG_AFTER = 3;
    private static final System.Logger LOG = System.getLogger(MachineCdb.class.getName());
    /** QuestDB's default password, which {@code ConnectionSpec.questDbDefaults} gives a new connection. */
    private static final String QUESTDB_PASSWORD = "quest";
    /**
     * The machine folders whose server an instance of this JVM stopped on purpose, each with the pid it stopped, until
     * a start is asked for or a live check finds another server up: the watchdog restarts no server stopped so, and
     * {@link #ensureUp} starts none; one the kit or another process stopped, the watchdog restarts. A check answered by
     * the stopped pid while it shuts down keeps the mark.
     */
    private static final ConcurrentHashMap<Path, Long> STOPPED = new ConcurrentHashMap<>();
    /** How often the watchdog asks a live server for suspended tables, at most (Miguel, 2026-12-11). */
    private static final Duration WAL_EVERY = Duration.ofSeconds(60);

    private final AtomicBoolean checking = new AtomicBoolean();
    /**
     * The starts, stops and live checks under way, each on a virtual thread; closed with comando, the server left up.
     */
    private final Errands errands = new Errands("machine-cdb");
    private final Path folder;
    private final CdbHttp http;
    private final IntentSink intents;
    private final Ports ports;
    private final CdbProcess process;
    /** When this instance was made, by {@link System#nanoTime}: the watchdog's first tries are due from then. */
    private final long startedNanos = System.nanoTime();
    /**
     * All this instance knows of the server and does with it; replaced by the live checks and by a start's, a stop's
     * and a restart's errand, and by {@link #ensureUp}'s callers, read by them and by the EDT.
     */
    private final AtomicReference<CdbState> state = new AtomicReference<>(
            CdbState.initial(startedNanos - CHECK_EVERY.toNanos()));
    /** How often the watchdog asks a live server for suspended tables, at most: {@link #WAL_EVERY} but in tests. */
    private final Duration walEvery;
    /** The watchdog runs: on in comando, off where a test does not ask for it. */
    private final boolean watchdog;

    /**
     * The machine's cdb in {@code machineFolder} on the standard ports, for the instance on {@code dataRoot}, its
     * watchdog on.
     */
    public MachineCdb(
            final Path machineFolder,
            final Path dataRoot,
            final String instanceName,
            final IntentSink intents
    ) {
        this(machineFolder, dataRoot, instanceName, intents, Ports.DEFAULT, true, WAL_EVERY);
    }

    /** As above, on {@code ports}, the watchdog off; for tests, which never bind the standard ones. */
    MachineCdb(
            final Path machineFolder,
            final Path dataRoot,
            final String instanceName,
            final IntentSink intents,
            final Ports ports
    ) {
        this(machineFolder, dataRoot, instanceName, intents, ports, false, WAL_EVERY);
    }

    /** As above, the watchdog on, asking for suspended tables every {@code walEvery} at most; for tests. */
    MachineCdb(
            final Path machineFolder,
            final Path dataRoot,
            final String instanceName,
            final IntentSink intents,
            final Ports ports,
            final Duration walEvery
    ) {
        this(machineFolder, dataRoot, instanceName, intents, ports, true, walEvery);
    }

    private MachineCdb(
            final Path machineFolder,
            final Path dataRoot,
            final String instanceName,
            final IntentSink intents,
            final Ports ports,
            final boolean watchdog,
            final Duration walEvery
    ) {
        this.walEvery = walEvery;
        this.watchdog = watchdog;
        this.folder = machineFolder.toAbsolutePath().normalize();
        this.http = new CdbHttp(folder);
        this.intents = intents;
        this.ports = ports;
        this.process = new CdbProcess(folder, dataRoot.toAbsolutePath().normalize().toString(),
                InstanceName.display(instanceName), ports, http);
    }

    @Override
    public boolean busy() {
        return state.get() instanceof Busy;
    }

    /**
     * Stops this instance's errands, waiting a bounded time, then its HTTP client; never the server, which outlives
     * comando. No server counts as live to this instance after. Idempotent.
     */
    @Override
    public void close() {
        try {
            errands.close();
        } finally {
            http.close();
        }
    }

    /**
     * Runs record 146's start: the live server's endpoint, else one started now under {@code start.lock}, with this
     * instance as its owner; empty with the refusal logged. Blocks for the live checks ({@link CdbHttp#LIVE_WITHIN}
     * each) and for {@link CdbProcess#start}: minutes, never on the EDT. While this JVM has the server stopped on
     * purpose, it starts nothing: the live server's endpoint, else empty, logged.
     */
    @Override
    public Optional<URI> ensureUp() {
        if (STOPPED.containsKey(folder)) {
            final Entry live = liveEntry();
            if (live != null) {
                unmarkIfAnother(live);
                return Optional.of(uri(live));
            }
            LOG.log(System.Logger.Level.INFO, "the machine's cdb was stopped on purpose; not starting it [folder="
                    + folder + ']');
            return Optional.empty();
        }
        final Outcome o = up();
        if (o.entry() == null) {
            LOG.log(System.Logger.Level.WARNING, "cannot have the machine's cdb [folder=" + folder + ", why="
                    + o.refusal() + ']');
            return Optional.empty();
        }
        return Optional.of(uri(o.entry()));
    }

    /**
     * Whether the registry names a live server, whichever writer started it. Returns at once: the window asks every
     * second, and a check older than {@link #CHECK_EVERY} is redone on a virtual thread, so the answer may be late by
     * that much. The watchdog acts on that check, on its thread.
     */
    @Override
    public boolean isRunning() {
        if (System.nanoTime() - state.get().seen().atNanos() >= CHECK_EVERY.toNanos()
                && checking.compareAndSet(false, true)) {
            final Thread t = errands.start("machine-cdb-check", () -> {
                try {
                    watch(liveEntry());
                } finally {
                    checking.set(false);
                }
            });
            if (t == null) {
                checking.set(false);
            }
        }
        return running();
    }

    /** The live server's endpoint, checked now (its token, at most 2 s), starting nothing. */
    @Override
    public Optional<URI> live() {
        final Entry e = liveEntry();
        return e == null ? Optional.empty() : Optional.of(uri(e));
    }

    /** {@code stdout.log} in the machine folder: cdb writes its log there. */
    @Override
    public Path log() {
        return folder.resolve("stdout.log");
    }

    @Override
    public String name() {
        return "cdb";
    }

    /** The owner secret in the machine folder, read now; empty when the server has made none yet. */
    @Override
    public Optional<String> secret() {
        return http.secret();
    }

    /** The start or stop under way, else who started the server when this instance did not; as last checked. */
    @Override
    public String status() {
        final CdbState now = state.get();
        return switch (now) {
            case Busy _ -> doingNow(now);
            case Idle(final CdbState.Seen seen, _) -> seen.live() != null && !process.mine(seen.live())
                    ? CdbProcess.refusal(seen.live()) : "";
        };
    }

    /**
     * Starts the server when none is live, stops it when this instance started it, and says who did otherwise; on a
     * virtual thread. While one start or stop is under way, a second toggle changes nothing and says what is happening.
     */
    @Override
    public void toggle() {
        if (!claim()) {
            intents.dispatch(new Intent.Notify(Notice.Level.INFO,
                    doingNow(state.get()) + "; wait for it", false));
            return;
        }
        final Thread t = errands.start("machine-cdb-toggle", () -> flipThenTell(null));
        if (t == null) {
            release();
        }
    }

    /**
     * An agent's start or stop (record 121): answers at once from the registry and its process, without a network
     * call; the start or stop re-checks the server's token on its own thread, so a change meanwhile turns it into
     * nothing.
     */
    @Override
    public String want(final boolean up) {
        if (!up && busy()) {
            // a restart or a move has no registry for a while: the stop is not answered as if cdb were down
            return busyNow();
        }
        final Entry e = process.readQuietly();
        final boolean alive = e != null && ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false);
        if (up && alive && running()) {
            return "cdb is up already: " + where(e) + (process.mine(e) ? "" : ", " + CdbProcess.startedBy(e));
        }
        if (!up && !alive) {
            if (e != null && process.mine(e)) {
                // a stop asked of this instance's server that died: the watchdog leaves it down, as after a stop
                STOPPED.put(folder, e.pid());
            }
            return "cdb is not running";
        }
        if (!up && !process.mine(e)) {
            return "refused: " + CdbProcess.refusal(e);
        }
        if (!claim()) {
            return busyNow();
        }
        final Thread t = errands.start(up ? "machine-cdb-start" : "machine-cdb-stop", () -> flipThenTell(up));
        if (t == null) {
            release();
            return "refused: comando is closing";
        }
        return (up ? "starting" : "stopping")
                + " cdb; the outcome comes as a notice, and ui_get_state's servers show it";
    }

    /**
     * {@code spec} with the owner secret as its password when it names this server's PG wire, {@code localhost} or
     * {@code 127.0.0.1} on its port, with an empty password or QuestDB's default {@code quest} (what a new connection
     * and the first {@code local cdb} carry); else {@code spec}, also when there is no secret. Reads the secret file,
     * so it runs where a connect runs, never on the EDT; what it returns serves one connect and is not kept, so the
     * secret never reaches the saved connections.
     */
    public ConnectionSpec withSecret(final ConnectionSpec spec) {
        if (!(spec.password().isEmpty() || QUESTDB_PASSWORD.equals(spec.password())) || spec.port() != ports.pg()
                || !("localhost".equalsIgnoreCase(spec.host()) || "127.0.0.1".equals(spec.host()))) {
            return spec;
        }
        return secret().map(spec::withPassword).orElse(spec);
    }

    /**
     * The pid {@code start.sh} printed at this instance's last launch, 0 before one: the process a test that started it
     * ends.
     */
    @TestOnly
    long launchedPid() {
        return process.launchedPid();
    }

    /** The watchdog's restarts and moves tried so far, failed or not. */
    @TestOnly
    int restarts() {
        return state.get().watch().armed(startedNanos).restarts();
    }

    /** What the start, stop, restart or move under way in {@code s} does. */
    private static String doingNow(final CdbState s) {
        return "cdb is " + (s instanceof Busy(final String doing, _, _) && !doing.isEmpty() ? doing : "busy");
    }

    private static URI uri(final Entry e) {
        try {
            return new URI("http", null, "127.0.0.1", e.ports().http(), null, null, null);
        } catch (final URISyntaxException ex) {
            throw new IllegalStateException("a loopback URI with a port is always valid [port=" + e.ports().http()
                    + ']', ex);
        }
    }

    private static String where(final Entry e) {
        return "PG wire on 127.0.0.1:" + e.ports().pg() + ", HTTP on http://localhost:" + e.ports().http();
    }

    /** The answer to an agent's start or stop while another, a restart or a move is under way. */
    private String busyNow() {
        return doingNow(state.get()) + "; try again when that ends";
    }

    /** Takes the switch when it is free: true when this caller then holds it, and gives it back. */
    private boolean claim() {
        CdbState now = state.get();
        while (now instanceof Idle) {
            if (state.compareAndSet(now, now.busy(""))) {
                return true;
            }
            // replaced meanwhile, by a live check or another caller: looked at again
            now = state.get();
        }
        return false;
    }

    /** What the start or stop under way does; its caller holds the switch. */
    private void doing(final String what) {
        state.updateAndGet(s -> s.busy(what));
    }

    /**
     * {@link #flip}, then the switch released, then its outcome told: whoever acts on the notice finds the switch
     * free and the server's state read again.
     */
    private void flipThenTell(final Boolean want) {
        final Intent.Notify outcome;
        try {
            outcome = flip(want);
        } finally {
            release();
        }
        tell(outcome);
    }

    /**
     * Dispatches an errand's outcome, null for none; called once the switch is released. Nothing is told when the
     * errand was interrupted, as comando is closing.
     */
    private void tell(final Intent.Notify outcome) {
        if (outcome != null && !Thread.currentThread().isInterrupted()) {
            intents.dispatch(outcome);
        }
    }

    /**
     * Starts or stops as the registry finds it; {@code want}, when given, is the only direction it may go. One at a
     * time: its callers hold the switch, so no monitor is held while it waits. Returns the outcome to tell once
     * the switch is released, null for none.
     */
    private Intent.Notify flip(final Boolean want) {
        final Entry e = process.readQuietly();
        final Optional<ProcessHandle> h = e == null ? Optional.empty() : http.live(e);
        final Intent.Notify outcome;
        if (want != null && want == h.isPresent()) {
            outcome = alreadyThere(want, e);
            liveEntry();
            return outcome;
        }
        try {
            if (h.isEmpty()) {
                doing("starting");
                intents.dispatch(new Intent.Notify(Notice.Level.INFO, "Starting cdb…", false));
                // a start asked for ends a stop on purpose
                STOPPED.remove(folder);
                final Outcome o = up();
                outcome = o.entry() != null
                        ? new Intent.Notify(Notice.Level.INFO, "cdb is up: " + where(o.entry()), false)
                        : Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot start cdb: " + o.refusal(), null);
            } else if (!process.mine(e)) {
                // the user asked for a stop this comando may not do: say why, where the eye is, and in the log
                outcome = Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot stop cdb: " + CdbProcess.refusal(e),
                        null);
            } else {
                doing("stopping");
                // a stop asked for: the watchdog of any instance in this JVM leaves it down
                STOPPED.put(folder, e.pid());
                outcome = stopLocked(e, h.get());
            }
        } finally {
            doing("");
        }
        liveEntry();
        return outcome;
    }

    /**
     * The outcome {@link #want} promised when {@link #flip} finds nothing to change: {@code want}'s check reads a
     * pid's liveness, {@code flip}'s also asks the token. A stop asked of this instance's server that no longer answers
     * is still done through the handle that answered last in this JVM, as the watchdog's restart of a hung server is; a
     * process never seen answering is not signalled, as its pid may name another process. A stop asked holds against
     * the watchdog either way. Null when the errand was interrupted, as comando is closing.
     */
    private Intent.Notify alreadyThere(final boolean want, final Entry e) {
        if (Thread.currentThread().isInterrupted()) {
            return null;
        }
        if (want) {
            return new Intent.Notify(Notice.Level.INFO, "cdb is up already: " + where(e)
                    + (process.mine(e) ? "" : ", " + CdbProcess.startedBy(e)), false);
        }
        if (e == null) {
            return new Intent.Notify(Notice.Level.INFO, "cdb is not running", false);
        }
        STOPPED.put(folder, e.pid());
        final ProcessHandle last = state.get().seen().answered();
        if (last != null && last.pid() == e.pid() && last.isAlive() && process.mine(e)) {
            doing("stopping");
            try {
                return stopLocked(e, last);
            } finally {
                doing("");
            }
        }
        if (ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false)) {
            return Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot stop cdb: the process the registry"
                    + " names does not answer as cdb, so it is left running [pid=" + e.pid() + ", registry="
                    + folder.resolve("server.json") + ']', null);
        }
        return new Intent.Notify(Notice.Level.INFO, "cdb is not running", false);
    }

    /** The registry's live entry, checked now, else null; the cache {@link #isRunning} reads is set from it. */
    private Entry liveEntry() {
        final Entry e = process.readQuietly();
        final Optional<ProcessHandle> h = e == null ? Optional.empty() : http.live(e);
        final Entry live = h.isPresent() ? e : null;
        final long nowNanos = System.nanoTime();
        state.updateAndGet(s -> s.with(s.seen().checked(live, h, nowNanos), s.watch()));
        return live;
    }

    /**
     * Moves {@code former}'s server to this comando's cdb on an errand of its own, holding the switch; nothing when a
     * start or stop is under way, so that a later live check tries again.
     */
    private void move(final Entry former) {
        if (!claim()) {
            return;
        }
        final Thread t = errands.start("machine-cdb-move", () -> {
            final Intent.Notify outcome;
            try {
                if (STOPPED.containsKey(folder)) {
                    return;
                }
                doing("updating");
                outcome = moved(former, process.moveLocked(former));
            } finally {
                release();
            }
            tell(outcome);
        });
        if (t == null) {
            release();
        }
    }

    /**
     * The bookkeeping after a move: one that ended on a live server is told and not tried again, as a warning when that
     * server is the former copy; a refused one is logged and tried again after {@link #walEvery}. Where it left no
     * server, the watchdog's next check starts one. A move cut off by comando's close is neither. Returns the notice to
     * tell, null for none.
     */
    private Intent.Notify moved(final Entry former, final Outcome o) {
        if (Thread.currentThread().isInterrupted()) {
            return null;
        }
        if (o.entry() == null) {
            final long againNanos = System.nanoTime() + walEvery.toNanos();
            watched(a -> a.moveRefused(againNanos));
            LOG.log(System.Logger.Level.WARNING, "cdb was not moved to this comando's version; trying again [why="
                    + o.refusal() + ']');
            return null;
        }
        watched(Armed::moved);
        if (former.jar().equals(o.entry().jar())) {
            return Intent.Notify.logged(LOG, Notice.Level.WARN, "This comando's cdb did not start, so the"
                    + " former one runs again; see " + log(), null);
        }
        return new Intent.Notify(Notice.Level.INFO, "cdb restarted on this comando's version: " + where(o.entry()),
                false);
    }

    /** The registry names a live server, as last checked. */
    private boolean running() {
        return state.get().seen().live() != null;
    }

    private void release() {
        state.updateAndGet(CdbState::idle);
    }

    /**
     * {@link CdbProcess#stopLocked}, a failure told as a warning. Returns
     * the outcome to tell, null when the errand was interrupted.
     */
    private Intent.Notify stopLocked(final Entry e, final ProcessHandle h) {
        try {
            final Outcome o = process.stopLocked(e, h);
            return o.entry() == null
                    ? Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot stop cdb: " + o.refusal(), null)
                    : new Intent.Notify(Notice.Level.INFO, "cdb is down", false);
        } catch (final IOException ex) {
            return Intent.Notify.logged(LOG, Notice.Level.WARN,
                    "Cannot stop cdb [pid=" + e.pid() + "]: " + ex.getMessage(), ex);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** This folder's stop on purpose ended when {@code live} is another server than the one it stopped. */
    private void unmarkIfAnother(final Entry live) {
        final Long stopped = STOPPED.get(folder);
        if (stopped != null && stopped != live.pid()) {
            STOPPED.remove(folder, stopped);
        }
    }

    /** Record 146's start; the outcome refreshes the cache {@link #isRunning} reads. */
    private Outcome up() {
        final Entry first = liveEntry();
        if (first != null) {
            watched(UnaryOperator.identity());
            return Outcome.of(first);
        }
        final Outcome o = process.start();
        if (o.entry() != null) {
            watched(UnaryOperator.identity());
            final long nowNanos = System.nanoTime();
            state.updateAndGet(s -> s.with(s.seen().checked(o.entry(), Optional.empty(), nowNanos), s.watch()));
        }
        return o;
    }

    /**
     * The watchdog's restart on an errand of its own, holding the switch; nothing when a start or stop is under way.
     * With {@code stale}, this instance's server is stopped first: the live one whose table {@code table} is suspended,
     * or, with no table, {@code hung}, the process that answered before and lives but does not answer now; without,
     * the gone server is started.
     */
    private void restart(final Entry stale, final ProcessHandle hung, final String table) {
        if (!claim()) {
            return;
        }
        final String told = stale == null ? "cdb was down and is up again: "
                : table.isEmpty() ? "cdb did not answer and is up again: "
                : "cdb restarted to resume table " + table + ": ";
        final Thread t = errands.start("machine-cdb-restart", () -> {
            final Intent.Notify outcome;
            try {
                if (STOPPED.containsKey(folder)) {
                    // stopped on purpose since the check that asked for this restart
                    return;
                }
                doing("restarting");
                outcome = restarted(stale == null ? up() : stopThenUp(stale, hung), table, told);
            } finally {
                release();
            }
            tell(outcome);
        });
        if (t == null) {
            release();
        }
    }

    /**
     * The watchdog's bookkeeping after a restart: a success resets the backoff and is told, as a recovery when a
     * failure was told before it; a failure doubles the backoff and is told only when it is the first since a success.
     * A success is told as {@code told} and the server's endpoint, and a table restarted for is not restarted for
     * again. A restart cut off by comando's close is neither. Returns the notice to tell, null for none.
     */
    private Intent.Notify restarted(final Outcome o, final String table, final String told) {
        if (Thread.currentThread().isInterrupted()) {
            return null;
        }
        final long nowNanos = System.nanoTime();
        if (o.entry() != null) {
            watched(a -> a.restarted(nowNanos, nowNanos + walEvery.toNanos(), table));
            return new Intent.Notify(Notice.Level.INFO, told + where(o.entry()), false);
        }
        final int failures = watched(a -> a.restartFailed(nowNanos)).failures() + 1;
        if (failures == 1) {
            return Intent.Notify.logged(LOG, Notice.Level.WARN,
                    "cdb is down and does not restart: " + o.refusal() + "; comando keeps trying", null);
        }
        LOG.log(System.Logger.Level.WARNING, "cdb did not restart; trying again [failures=" + failures
                + ", waitSeconds=" + CdbState.backoff(failures).toSeconds() + ", why=" + o.refusal() + ']');
        return null;
    }

    /**
     * {@code e}'s server stopped under {@code start.lock}, then started again: a suspended table's only cure, and a
     * hung server's. A live one is stopped when it answers its token; a hung one, {@code hung} not null, only while
     * that handle's process lives: the process the watchdog saw answer, never another on its pid since. Under the
     * lock, a registry that names another process meanwhile stops nothing.
     */
    private Outcome stopThenUp(final Entry e, final ProcessHandle hung) {
        final Optional<ProcessHandle> h = hung != null ? Optional.of(hung).filter(ProcessHandle::isAlive)
                : http.live(e);
        if (h.isPresent()) {
            final Outcome stopped = process.stopStale(e, h.get());
            if (stopped.entry() == null) {
                return stopped;
            }
        }
        return up();
    }

    /**
     * The watchdog's step after a live check, on that check's errand; nothing while a start, stop or restart is under
     * way. A server seen live once that is gone, and not stopped on purpose in this JVM, is started again after the
     * backoff, and this instance's, alive but unanswered {@link #HUNG_AFTER} checks in a row, is stopped and started; a
     * live one is moved to this comando's cdb when it is {@link CdbProcess#outdated}, and asked for suspended
     * tables at most every {@link #walEvery}.
     */
    private void watch(final Entry live) {
        if (!watchdog || busy()) {
            return;
        }
        final long nowNanos = System.nanoTime();
        if (live != null) {
            final Armed before = watched(Armed::live);
            unmarkIfAnother(live);
            if (before.failures() > 0) {
                // started by someone else while the restarts failed
                intents.dispatch(new Intent.Notify(Notice.Level.INFO, "cdb is up again: " + where(live), false));
            }
            if (!before.jarSettled() && nowNanos - before.moveDueNanos() >= 0 && !STOPPED.containsKey(folder)) {
                if (process.outdated(live)) {
                    move(live);
                    return;
                }
                watched(Armed::settled);
            }
            if (nowNanos - before.tablesDueNanos() >= 0) {
                watched(a -> a.tablesAsked(nowNanos + walEvery.toNanos()));
                watchTables(live);
            }
            return;
        }
        if (!(state.get().watch() instanceof final Armed armed) || STOPPED.containsKey(folder)
                || nowNanos - armed.restartDueNanos() < 0) {
            return;
        }
        final Entry e = process.readQuietly();
        if (e != null && e.version() > CdbProcess.REGISTRY_VERSION) {
            return;
        }
        final ProcessHandle last = state.get().seen().answered();
        if (e != null && e.pid() > 0 && last != null && last.pid() == e.pid() && process.mine(e)) {
            // the handle's own liveness, not the pid's: a process that got the pid since is never signalled
            if (last.isAlive()) {
                final int unanswered = watched(Armed::unansweredOnce).unanswered() + 1;
                if (unanswered >= HUNG_AFTER) {
                    LOG.log(System.Logger.Level.WARNING, "cdb is alive and does not answer; restarting it [pid="
                            + e.pid() + ", checks=" + unanswered + ']');
                    watched(Armed::uncounted);
                    restart(e, last, "");
                }
                return;
            }
            if (ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                LOG.log(System.Logger.Level.WARNING, "cdb's pid now names another process; not stopping it [pid="
                        + e.pid() + ']');
            }
        }
        watched(Armed::uncounted);
        LOG.log(System.Logger.Level.WARNING, "cdb is not live; restarting it [folder=" + folder + ", failures="
                + armed.failures() + ']');
        restart(null, null, "");
    }

    /** Arms the watchdog when it is not, and takes {@code step}; returns what it was before the step. */
    private Armed watched(final UnaryOperator<Armed> step) {
        final CdbState before = state.getAndUpdate(s -> s.with(s.seen(), step.apply(s.watch().armed(startedNanos))));
        return before.watch().armed(startedNanos);
    }

    /**
     * The watchdog's look at {@code live}'s suspended tables: this instance's server is restarted for a table once;
     * still suspended after that, the table is told once as a warning and left until a check finds none suspended.
     * Another instance's server is only logged: its owner alone stops it.
     */
    private void watchTables(final Entry live) {
        final String table = http.suspended(live);
        if (table == null) {
            return;
        }
        final Armed watch = state.get().watch().armed(startedNanos);
        if (table.isEmpty()) {
            watched(Armed::noneSuspended);
        } else if (!process.mine(live)) {
            LOG.log(System.Logger.Level.WARNING, "cdb has a suspended table its owner must restart for [table="
                    + table + ", owner=" + live.owner() + ']');
        } else if (!table.equals(watch.resumedTable())) {
            LOG.log(System.Logger.Level.WARNING, "cdb has a suspended table; restarting it [table=" + table
                    + ", pid=" + live.pid() + ']');
            restart(live, null, table);
        } else if (!watch.stuckTold()) {
            watched(Armed::toldStuck);
            intents.dispatch(Intent.Notify.logged(LOG, Notice.Level.WARN, "cdb table " + table
                    + " is still suspended after a restart; see " + log(), null));
        }
    }

    /**
     * The machine server's ports, QuestDB's defaults kept for every client that names them; {@code server.json} names
     * them. cdb listens on HTTP and PG wire only: {@code httpMin} and {@code ilp} stay in the registry for its readers.
     */
    public record Ports(int http, int httpMin, int pg, int ilp) {

        static final Ports DEFAULT = new Ports(9000, 9003, 8812, 9009);
    }

    /**
     * {@code server.json}, version 3 (records 146, 180, 181): the server's process, its owner and instance name, when
     * it started, its ports, the token it answers and, in {@code jar}, the copy of cdb's jar it runs.
     */
    public record Entry(
            int version,
            long pid,
            String owner,
            String name,
            String started,
            Ports ports,
            String token,
            String jar
    ) {

        public Entry {
            // a registry without a version is one of the first schema, which every comando before record 180 wrote
            version = version <= 0 ? 1 : version;
        }
    }
}
