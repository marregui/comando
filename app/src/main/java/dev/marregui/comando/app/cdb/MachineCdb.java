package dev.marregui.comando.app.cdb;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.app.JsonFile;
import dev.marregui.comando.claude.MetricsEndpoint;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.model.AtomicFiles;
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

    /** cdb's server class, started by {@code start.sh} from the copied jar. */
    static final String CDB_SERVE = "dev.marregui.cdb.CdbServe";
    /**
     * The registry's schema version this comando reads and writes; a later one's server is used, never managed. 2 since
     * the server is cdb (record 180), so a comando of version 1 never starts QuestDB on the old {@code root/}; 3 since
     * the names are cdb's (record 181): its {@code jar} key, its folder and its token table {@code cdb_server}.
     */
    static final int REGISTRY_VERSION = 3;
    /**
     * The launcher, written whole at each start this comando makes: the machine folder, the HTTP and PG wire ports, the
     * Java home and the copied cdb jar's name filled in; the machine folder is the server's auth folder too. Its server
     * runs in a process group of its own ({@code set -m}), immune to the launcher's hang-up ({@code nohup}), so it
     * outlives the launcher and whoever ran it.
     * <p>
     * The 1 GiB heap cap gives concurrent sorts headroom after heap exhaustion at 256 MiB. Native access is granted
     * because the Hadoop libraries cdb uses for Parquet load native code (cdb 1.3.0); without it the JVM warns at the
     * first conversion and a later JDK refuses the call.
     * {@code stdout.log}, cdb's only log, is appended to at every start and rotated past 10 MiB.
     */
    static final String SCRIPT = """
            #!/bin/bash
            # Written by comando at each start of the machine's database, cdb (record 146). Prints the server's pid.
            set -m
            cd "%1$s" || exit 1
            # stdout.log gains every start's output: past 10 MiB it becomes stdout.log.1, the one copy kept
            if [ -f "%1$s/stdout.log" ] && [ "$(wc -c < "%1$s/stdout.log")" -gt 10485760 ]; then
              mv -f "%1$s/stdout.log" "%1$s/stdout.log.1"
            fi
            (umask 077 && : >> "%1$s/stdout.log")
            nohup "%4$s/bin/java" -XX:+UseG1GC -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 \\
              -XX:G1PeriodicGCInterval=10000 -XX:+UseCompactObjectHeaders -Xms16m -Xmx1g \\
              -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 --enable-native-access=ALL-UNNAMED \\
              -cp "%1$s/lib/%5$s" dev.marregui.cdb.CdbServe "%1$s/cdb" %2$d --pg-port %3$d \\
              --bind 127.0.0.1 --auth-dir "%1$s" >> "%1$s/stdout.log" 2>&1 < /dev/null &
            echo $!
            """;

    /** The watchdog's wait after its first failed restart, doubled per failure since (Miguel, 2026-12-11). */
    private static final Duration BACKOFF_FIRST = Duration.ofSeconds(1);
    /** The watchdog's longest wait between two restarts (Miguel, 2026-12-11). */
    private static final Duration BACKOFF_MAX = Duration.ofSeconds(60);
    /**
     * How long {@link #isRunning} trusts its last live check: each costs an HTTP request; the window asks every second.
     */
    private static final Duration CHECK_EVERY = Duration.ofSeconds(2);
    /** A name {@link #jarName} gives: the registry's {@code jar} then tells one build of cdb from another. */
    private static final Pattern COPY_NAME = Pattern.compile("cdb-[0-9a-f]{12}\\.jar");
    /**
     * Live checks in a row that this instance's server, alive, does not answer before the watchdog stops and starts it:
     * 6 s, past a long GC pause (Miguel, 2026-12-11).
     */
    private static final int HUNG_AFTER = 3;
    /**
     * After SIGKILL, how long the process is given to be gone; kept from the gateway comando once ran, not
     * measured.
     */
    private static final Duration KILL_WAIT = Duration.ofSeconds(5);
    /** The token's answer counts only within this (record 146, liveness). */
    private static final Duration LIVE_WITHIN = Duration.ofSeconds(2);
    /**
     * How long a start waits for another writer to release {@code start.lock}, then refuses: past the slowest hold, a
     * move to another cdb that goes back (record 203): 75 s to stop, 70 s for a start that exits, 190 s for the former.
     */
    private static final Duration LOCK_WITHIN = Duration.ofSeconds(360);
    /**
     * One holder of each machine folder's {@code start.lock} at a time in this JVM: a POSIX lock is the process's, and
     * closing any channel on the file drops it, also while another thread of this JVM still works under it.
     */
    private static final ConcurrentHashMap<Path, ReentrantLock> IN_PROCESS = new ConcurrentHashMap<>();
    private static final System.Logger LOG = System.getLogger(MachineCdb.class.getName());
    /** How often a start asks the new server whether it is up, and retries a held lock (record 146). */
    private static final Duration POLL_EVERY = Duration.ofMillis(100);
    /** A connect to the HTTP port that succeeds within this means another process holds it (record 146). */
    private static final Duration PORT_PROBE = Duration.ofMillis(500);
    /** QuestDB's default password, which {@code ConnectionSpec.questDbDefaults} gives a new connection. */
    private static final String QUESTDB_PASSWORD = "quest";
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The owner secret's length in characters: 32 random bytes in lowercase hex (record 182). */
    private static final int SECRET_LENGTH = 64;
    /** {@code start.sh} prints the pid and exits; the kit gives it the same 10 s (record 146). */
    private static final Duration SCRIPT_WITHIN = Duration.ofSeconds(10);
    /**
     * How long a stop waits for the server after SIGTERM before it kills it (record 146): cdb gives its own close up
     * to 65 s, so past that it hangs.
     */
    private static final Duration STOP_WAIT = Duration.ofSeconds(70);
    /**
     * The machine folders whose server an instance of this JVM stopped on purpose, each with the pid it stopped, until
     * a start is asked for or a live check finds another server up: the watchdog restarts no server stopped so, and
     * {@link #ensureUp} starts none; one the kit or another process stopped, the watchdog restarts. A check answered by
     * the stopped pid while it shuts down keeps the mark.
     */
    private static final ConcurrentHashMap<Path, Long> STOPPED = new ConcurrentHashMap<>();
    private static final String TOKEN_QUERY = "SELECT token FROM cdb_server ORDER BY ts DESC LIMIT 1";
    /** How long a start waits for the new server's {@code /exec}, then refuses and leaves it (record 146). */
    private static final Duration UP_WITHIN = Duration.ofSeconds(60);
    /** How often the watchdog asks a live server for suspended tables, at most (Miguel, 2026-12-11). */
    private static final Duration WAL_EVERY = Duration.ofSeconds(60);
    private static final String WAL_QUERY = "SELECT name, suspended FROM wal_tables()";

    /** A start or stop is under way; a toggle meanwhile does nothing but say so. */
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicBoolean checking = new AtomicBoolean();
    /**
     * The starts, stops and live checks under way, each on a virtual thread; closed with comando, the server left up.
     */
    private final Errands errands = new Errands("machine-cdb");
    private final Path folder;
    private final IntentSink intents;
    private final String name;
    private final String owner;
    private final Ports ports;
    private final Path registry;
    private final Path root;
    /** How often the watchdog asks a live server for suspended tables, at most: {@link #WAL_EVERY} but in tests. */
    private final Duration walEvery;
    /** The watchdog runs: on in comando, off where a test does not ask for it. */
    private final boolean watchdog;
    /**
     * The process that last answered this instance's live check, its handle taken before the token was asked, null
     * before one: the only process the watchdog stops for not answering, and only while that same process lives, never
     * another that got its pid; written by every live check, on any errand, read by the live checks'.
     */
    private volatile ProcessHandle answered;
    /**
     * This instance has seen the server live once, or had it, so its watchdog restarts a server that goes; written by
     * the live checks' errands and every start's, read by the live checks'.
     */
    private volatile boolean armed;
    /** Written by the live checks, on any thread; read by {@link #isRunning} on the EDT, which never waits for one. */
    private volatile long checkedAtNanos = System.nanoTime() - CHECK_EVERY.toNanos();
    /** What a start or stop under way does; written by its errand, read by the EDT's {@link #status}. */
    private volatile String doing = "";
    /**
     * The watchdog's failed restarts since its last success: they set its backoff; written by the restart's errand and
     * the live checks', one at a time under {@link #busy}, read by both.
     */
    private volatile int failures;
    /**
     * The copy in {@code lib} this comando's starts run since its own cdb did not start, null while they run its own:
     * a later restart does not try the one that failed again; written and read under {@code start.lock}, and read by
     * the live checks' errands.
     */
    private volatile String formerJar;
    /**
     * The watchdog need not compare the live server's jar with this comando's again: they are the same, or a move ended
     * on either; written by the live checks' errands and the move's, read by the live checks'.
     */
    private volatile boolean jarSettled;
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
    /**
     * When the watchdog may next try a move to this comando's cdb, by {@link System#nanoTime}; written by the move's
     * errand, read by the live checks'.
     */
    private volatile long nextMoveNanos = System.nanoTime();
    /** When the watchdog may next try a restart, by {@link System#nanoTime}; written and read as {@link #failures}. */
    private volatile long nextRestartNanos = System.nanoTime();
    /** The watchdog's restarts and moves tried, failed or not; written by their errands, read by tests. */
    private volatile int restarts;
    /**
     * The table the watchdog last restarted the server for, empty once a check finds none suspended: it is not
     * restarted for again; written by the restart's errand and the live checks', one at a time under {@link #busy}.
     */
    private volatile String resumedTable = "";
    /** The registry names a live server, as last checked; written by the live checks, read by the EDT. */
    private volatile boolean running;
    /** The live entry at the last check, or null: whose server the button stands for; written and read as above. */
    private volatile Entry seen;
    /** {@link #resumedTable} is still suspended and told as a warning; written and read as that field. */
    private volatile boolean stuckTold;
    /**
     * The live checks in a row that found this instance's server alive and not answering; written and read by the
     * live checks' errands, one at a time.
     */
    private volatile int unanswered;
    /** When the watchdog next asks for suspended tables, by {@link System#nanoTime}; written and read as above. */
    private volatile long walDueNanos = System.nanoTime();
    /**
     * A failed restart has been told as a warning and no recovery since: later failures are only logged; written and
     * read as {@link #failures}.
     */
    private volatile boolean warned;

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
        this.owner = dataRoot.toAbsolutePath().normalize().toString();
        this.name = InstanceName.display(instanceName);
        this.intents = intents;
        this.ports = ports;
        this.registry = folder.resolve("server.json");
        this.root = folder.resolve("cdb");
    }

    @Override
    public boolean busy() {
        return busy.get();
    }

    /** Stops this instance's errands, waiting a bounded time; never the server, which outlives comando. Idempotent. */
    @Override
    public void close() {
        errands.close();
    }

    /**
     * Runs record 146's start: the live server's endpoint, else one started now under {@code start.lock}, with this
     * instance as its owner; empty with the refusal logged. Blocks for the live checks ({@link #LIVE_WITHIN} each),
     * this JVM's hold of the folder and then {@code start.lock} ({@link #LOCK_WITHIN} each), the jar's copy when it is
     * missing, {@code start.sh} ({@link #SCRIPT_WITHIN}), the wait for the server ({@link #UP_WITHIN}) and its two
     * statements ({@link #UP_WITHIN} each): minutes, never on the EDT. While this JVM has the server stopped
     * on purpose, it starts nothing: the live server's endpoint, else empty, logged.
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
        if (System.nanoTime() - checkedAtNanos >= CHECK_EVERY.toNanos() && checking.compareAndSet(false, true)) {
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
        return running;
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
        return stdout();
    }

    @Override
    public String name() {
        return "cdb";
    }

    /** The owner secret in the machine folder, read now; empty when the server has made none yet. */
    @Override
    public Optional<String> secret() {
        return secretIn(folder);
    }

    /** The start or stop under way, else who started the server when this instance did not; as last checked. */
    @Override
    public String status() {
        if (busy.get()) {
            return "cdb is " + (doing.isEmpty() ? "busy" : doing);
        }
        final Entry e = seen;
        return e != null && !mine(e) ? refusal(e) : "";
    }

    /**
     * Starts the server when none is live, stops it when this instance started it, and says who did otherwise; on a
     * virtual thread. While one start or stop is under way, a second toggle changes nothing and says what is happening.
     */
    @Override
    public void toggle() {
        if (!busy.compareAndSet(false, true)) {
            intents.dispatch(new Intent.Notify(Notice.Level.INFO,
                    "cdb is " + (doing.isEmpty() ? "busy" : doing) + "; wait for it", false));
            return;
        }
        final Thread t = errands.start("machine-cdb-toggle", () -> flipThenTell(null));
        if (t == null) {
            busy.set(false);
        }
    }

    /**
     * An agent's start or stop (record 121): answers at once from the registry and its process, without a network
     * call; the start or stop re-checks the server's token on its own thread, so a change meanwhile turns it into
     * nothing.
     */
    @Override
    public String want(final boolean up) {
        if (!up && busy.get()) {
            // a restart or a move has no registry for a while: the stop is not answered as if cdb were down
            return busyNow();
        }
        final Entry e = readQuietly();
        final boolean alive = e != null && ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false);
        if (up && alive && running) {
            return "cdb is up already: " + where(e) + (mine(e) ? "" : ", " + startedBy(e));
        }
        if (!up && !alive) {
            if (e != null && mine(e)) {
                // a stop asked of this instance's server that died: the watchdog leaves it down, as after a stop
                STOPPED.put(folder, e.pid());
            }
            return "cdb is not running";
        }
        if (!up && !mine(e)) {
            return "refused: " + refusal(e);
        }
        if (!busy.compareAndSet(false, true)) {
            return busyNow();
        }
        final Thread t = errands.start(up ? "machine-cdb-start" : "machine-cdb-stop", () -> flipThenTell(up));
        if (t == null) {
            busy.set(false);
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
        return launchedPid;
    }

    /** The watchdog's restarts and moves tried so far, failed or not. */
    @TestOnly
    int restarts() {
        return restarts;
    }

    /**
     * {@link #SCRIPT} for {@code folder}; refused when a path holds a character the double-quoted shell words would
     * read ({@code "}, {@code $}, {@code `}, {@code \}).
     */
    static String script(
            final Path folder,
            final Ports ports,
            final Path javaHome,
            final String jar
    ) throws IOException {
        for (final String s : List.of(folder.toString(), javaHome.toString(), jar)) {
            if (s.chars().anyMatch(c -> c == '"' || c == '$' || c == '`' || c == '\\')) {
                throw new IOException("a path start.sh cannot quote [path=" + s + ']');
            }
        }
        return SCRIPT.formatted(folder, ports.http(), ports.pg(), javaHome, jar);
    }

    /**
     * The owner secret in {@code folder}'s {@code secret}: one line of {@value #SECRET_LENGTH} lowercase hex
     * characters. Empty when the file is missing, unreadable or holds anything else: the server, which refuses to start
     * on such a file, then answers 401 and the request counts as unanswered. Never logged.
     */
    static Optional<String> secretIn(final Path folder) {
        final Path file = folder.resolve("secret");
        try {
            // the secret and its line end; one byte more says a larger file, which is not one
            final byte[] head = Mapped.head(file, SECRET_LENGTH + 2L);
            if (head.length > SECRET_LENGTH + 1) {
                return Optional.empty();
            }
            final String text = new String(head, StandardCharsets.US_ASCII);
            final String secret = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
            return secret.length() == SECRET_LENGTH
                    && secret.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f')
                    ? Optional.of(secret) : Optional.empty();
        } catch (final IOException _) {
            return Optional.empty();
        }
    }

    /**
     * The jar cdb's server class is loaded from: a runtime dependency of comando, found by name, as {@code app} does
     * not compile against {@code cdb}.
     */
    static Path cdbJar() throws IOException {
        final Path source;
        try {
            source = Path.of(Class.forName(CDB_SERVE).getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (final ClassNotFoundException | URISyntaxException | RuntimeException e) {
            throw new IOException("cannot locate cdb's jar [class=" + CDB_SERVE + ']', e);
        }
        if (!Files.isRegularFile(source)) {
            throw new IOException("cdb is not loaded from a jar [source=" + source + ']');
        }
        return source;
    }

    /**
     * The copy's name, {@code cdb-<12 hex>.jar} after the first bytes of the jar's SHA-256: a new build gets a new
     * copy, while a build or {@code :app:run} that deletes the jar comando runs from leaves the server its copy.
     */
    static String jarName(final Path source) throws IOException {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(Mapped.bytes(source));
            return "cdb-" + HexFormat.of().formatHex(digest, 0, 6) + ".jar";
        } catch (final NoSuchAlgorithmException e) {
            throw new IOException("no SHA-256 in this runtime", e);
        }
    }

    /**
     * {@link #prepare} when comando's own jar is gone (an install a {@code clean} removed): the newest copy in
     * {@code lib}, else {@code why}.
     */
    Prepared fromCopy(final Path lib, final IOException why) throws IOException {
        final Path newest;
        try (final DirectoryStream<Path> copies = Files.newDirectoryStream(lib, "cdb-*.jar")) {
            Path best = null;
            for (final Path p : copies) {
                if (best == null || Files.getLastModifiedTime(p).compareTo(Files.getLastModifiedTime(best)) > 0) {
                    best = p;
                }
            }
            newest = best;
        }
        if (newest == null) {
            throw why;
        }
        final Prepared prepared = onCopy(newest.getFileName().toString());
        LOG.log(System.Logger.Level.WARNING, "cdb's jar is gone; the server starts from its copy [copy=" + newest
                + ']', why);
        return prepared;
    }

    /** A process answers a TCP connect on {@code port} on loopback within {@link #PORT_PROBE}. */
    private static boolean answers(final int port) {
        try (final Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), (int) PORT_PROBE.toMillis());
            return true;
        } catch (final IOException _) {
            return false;
        }
    }

    /** The watchdog's wait after {@code failures} failed restarts: {@link #BACKOFF_FIRST} doubled, at most the cap. */
    private static Duration backoff(final int failures) {
        final Duration wait = BACKOFF_FIRST.multipliedBy(1L << Math.min(Math.max(failures - 1, 0), 16));
        return wait.compareTo(BACKOFF_MAX) > 0 ? BACKOFF_MAX : wait;
    }

    /**
     * {@code sql} through {@code /exec} on {@code port}, with {@code secret} as its bearer when there is one: its JSON
     * answer when the status is 200, else null, and null when the server does not answer within {@code within}
     * (connect and read, half each).
     */
    private static JsonNode exec(
            final int port,
            final String sql,
            final Duration within,
            final Optional<String> secret
    ) {
        final String query = URLEncoder.encode(sql, StandardCharsets.UTF_8).replace("+", "%20");
        try {
            final HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/exec?query="
                    + query).toURL().openConnection();
            secret.ifPresent(s -> c.setRequestProperty("Authorization", "Bearer " + s));
            final int halfMillis = (int) Math.max(1, within.toMillis() / 2);
            c.setConnectTimeout(halfMillis);
            c.setReadTimeout(halfMillis);
            try {
                if (c.getResponseCode() != 200) {
                    return null;
                }
                try (final InputStream in = c.getInputStream()) {
                    return Json.readFirst(in);
                }
            } finally {
                c.disconnect();
            }
        } catch (final IOException | JsonException _) {
            return null;
        }
    }

    /** {@code file} created owner-only when it is missing, narrowed to its owner when it is there. */
    private static void ownerOnlyFile(final Path file) throws IOException {
        if (!Files.exists(file)) {
            try {
                OwnerOnly.file(file);
                return;
            } catch (final FileAlreadyExistsException _) {
                // another writer made it in between: narrowed below
            }
        }
        OwnerOnly.narrow(file);
    }

    /** Why this instance may not stop {@code e}'s server (record 146). */
    private static String refusal(final Entry e) {
        return e.version() > REGISTRY_VERSION
                ? "its server.json is of version " + e.version() + ", which this comando uses and does not manage"
                : startedBy(e) + "; only it stops it";
    }

    private static String startedBy(final Entry e) {
        return "started by " + e.name() + " (" + e.owner() + ")";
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
            LOG.log(System.Logger.Level.WARNING, "cdb did not stop within " + STOP_WAIT.toSeconds()
                    + " s; killing it [pid=" + h.pid() + ']');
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

    /**
     * Asks the new server {@code SELECT 1} every {@link #POLL_EVERY} until it answers 200: empty then, else why the
     * start failed. Past {@link #UP_WITHIN} the server is left running, and this instance's next start goes on waiting
     * for it; one that exited is reported at once.
     */
    private String awaitUp(final long pid) throws InterruptedException {
        final long deadlineNanos = System.nanoTime() + UP_WITHIN.toNanos();
        while (deadlineNanos - System.nanoTime() > 0) {
            if (exec(ports.http(), "SELECT 1", LIVE_WITHIN, secret()) != null) {
                return "";
            }
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return "cdb [pid=" + pid + "] exited before it was up; see " + stdout();
            }
            Thread.sleep(POLL_EVERY);
        }
        return "cdb [pid=" + pid + "] was not up within " + UP_WITHIN.toSeconds() + " s and is left running; see "
                + stdout();
    }

    /** The answer to an agent's start or stop while another, a restart or a move is under way. */
    private String busyNow() {
        return "cdb is " + (doing.isEmpty() ? "busy" : doing) + "; try again when that ends";
    }

    /** {@code source}, cdb's jar, copied to {@code jar}: beside it first, then moved into place. */
    private void copyJar(final Path source, final Path jar) throws IOException {
        final Path tmp = Files.createTempFile(jar.getParent(), "." + jar.getFileName() + ".", ".tmp");
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            AtomicFiles.move(tmp, jar);
        } catch (final IOException | RuntimeException e) {
            AtomicFiles.deleteAfter(e, tmp);
            throw e;
        }
        OwnerOnly.narrow(jar);
        LOG.log(System.Logger.Level.INFO, "cdb jar copied to the machine folder [from=" + source + ", to=" + jar
                + ']');
    }

    /**
     * {@link #flip}, then {@link #busy} released, then its outcome told: whoever acts on the notice finds the switch
     * free and the server's state read again.
     */
    private void flipThenTell(final Boolean want) {
        final Intent.Notify outcome;
        try {
            outcome = flip(want);
        } finally {
            busy.set(false);
        }
        tell(outcome);
    }

    /**
     * Dispatches an errand's outcome, null for none; called once {@link #busy} is released. Nothing is told when the
     * errand was interrupted, as comando is closing.
     */
    private void tell(final Intent.Notify outcome) {
        if (outcome != null && !Thread.currentThread().isInterrupted()) {
            intents.dispatch(outcome);
        }
    }

    /**
     * Starts or stops as the registry finds it; {@code want}, when given, is the only direction it may go. One at a
     * time: its callers hold {@link #busy}, so no monitor is held while it waits. Returns the outcome to tell once
     * {@link #busy} is released, null for none.
     */
    private Intent.Notify flip(final Boolean want) {
        final Entry e = readQuietly();
        final Optional<ProcessHandle> h = e == null ? Optional.empty() : live(e);
        final Intent.Notify outcome;
        if (want != null && want == h.isPresent()) {
            outcome = alreadyThere(want, e);
            liveEntry();
            return outcome;
        }
        try {
            if (h.isEmpty()) {
                doing = "starting";
                intents.dispatch(new Intent.Notify(Notice.Level.INFO, "Starting cdb…", false));
                // a start asked for ends a stop on purpose
                STOPPED.remove(folder);
                final Outcome o = up();
                outcome = o.entry() != null
                        ? new Intent.Notify(Notice.Level.INFO, "cdb is up: " + where(o.entry()), false)
                        : Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot start cdb: " + o.refusal(), null);
            } else if (!mine(e)) {
                // the user asked for a stop this comando may not do: say why, where the eye is, and in the log
                outcome = Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot stop cdb: " + refusal(e), null);
            } else {
                doing = "stopping";
                // a stop asked for: the watchdog of any instance in this JVM leaves it down
                STOPPED.put(folder, e.pid());
                outcome = stopLocked(e, h.get());
            }
        } finally {
            doing = "";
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
                    + (mine(e) ? "" : ", " + startedBy(e)), false);
        }
        if (e == null) {
            return new Intent.Notify(Notice.Level.INFO, "cdb is not running", false);
        }
        STOPPED.put(folder, e.pid());
        final ProcessHandle last = answered;
        if (last != null && last.pid() == e.pid() && last.isAlive() && mine(e)) {
            doing = "stopping";
            try {
                return stopLocked(e, last);
            } finally {
                doing = "";
            }
        }
        if (ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false)) {
            return Intent.Notify.logged(LOG, Notice.Level.WARN, "Cannot stop cdb: the process the registry"
                    + " names does not answer as cdb, so it is left running [pid=" + e.pid() + ", registry=" + registry
                    + ']', null);
        }
        return new Intent.Notify(Notice.Level.INFO, "cdb is not running", false);
    }

    /** Runs {@code start.sh} through {@link Processes} and returns the pid it printed. */
    private long launch(final Path script) throws IOException, InterruptedException {
        final Processes.Result r = Processes.run(List.of("/bin/bash", script.toString()), null, folder, null,
                SCRIPT_WITHIN, 64);
        final String printed = r.out().strip();
        if (r.timedOut() || r.exitCode() != 0 || !printed.matches("\\d{1,10}")) {
            throw new IOException("start.sh did not print a pid [exit=" + r.exitCode() + ", timedOut=" + r.timedOut()
                    + ", stdout=" + stdout() + ']');
        }
        return Long.parseLong(printed);
    }

    /**
     * {@code e}'s process when it lives and answers {@code e}'s token within {@link #LIVE_WITHIN} (record 146); the
     * handle is taken before the token is asked, so it is the process that answered.
     */
    private Optional<ProcessHandle> live(final Entry e) {
        if (e.pid() <= 0) {
            // a signal to pid 0 or below reaches a process group, never a server
            return Optional.empty();
        }
        final Optional<ProcessHandle> h = ProcessHandle.of(e.pid()).filter(ProcessHandle::isAlive);
        if (h.isEmpty()) {
            return h;
        }
        final JsonNode answer = exec(e.ports().http(), TOKEN_QUERY, LIVE_WITHIN, secret());
        final JsonNode token = answer == null ? null : answer.path("dataset").path(0).path(0);
        return token != null && token.isString() && e.token().equals(token.asString()) ? h : Optional.empty();
    }

    /** The registry's live entry, checked now, else null; the cache {@link #isRunning} reads is set from it. */
    private Entry liveEntry() {
        final Entry e = readQuietly();
        final Optional<ProcessHandle> h = e == null ? Optional.empty() : live(e);
        final Entry live = h.isPresent() ? e : null;
        if (h.isPresent()) {
            answered = h.get();
        }
        seen = live;
        running = live != null;
        checkedAtNanos = System.nanoTime();
        return live;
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

    /** {@code e} is this instance's to stop: of this comando's schema and started by its data root. */
    private boolean mine(final Entry e) {
        return e.version() <= REGISTRY_VERSION && owner.equals(e.owner());
    }

    /**
     * Moves {@code former}'s server to this comando's cdb on an errand of its own, under {@link #busy}; nothing when a
     * start or stop is under way, so that a later live check tries again.
     */
    private void move(final Entry former) {
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        final Thread t = errands.start("machine-cdb-move", () -> {
            final Intent.Notify outcome;
            try {
                if (STOPPED.containsKey(folder)) {
                    return;
                }
                doing = "updating";
                outcome = moved(former, moveLocked(former));
            } finally {
                doing = "";
                busy.set(false);
            }
            tell(outcome);
        });
        if (t == null) {
            busy.set(false);
        }
    }

    /**
     * The move itself, the stop and the start under one hold of {@code start.lock}, so no other instance's watchdog
     * starts its own cdb in between. Refused, the server left as it is, when it does not answer its token or does not
     * stop. When this comando's cdb exits before it is up, the former copy is started again.
     */
    private Outcome moveLocked(final Entry former) {
        try {
            return underLock(() -> {
                final Entry now = read();
                if (now == null || now.pid() != former.pid()) {
                    return Outcome.refused("another server took its place");
                }
                final Optional<ProcessHandle> h = live(now);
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
     * The bookkeeping after a move: one that ended on a live server is told and not tried again, as a warning when that
     * server is the former copy; a refused one is logged and tried again after {@link #walEvery}. Where it left no
     * server, the watchdog's next check starts one. A move cut off by comando's close is neither. Returns the notice to
     * tell, null for none.
     */
    private Intent.Notify moved(final Entry former, final Outcome o) {
        if (Thread.currentThread().isInterrupted()) {
            return null;
        }
        restarts++;
        if (o.entry() == null) {
            nextMoveNanos = System.nanoTime() + walEvery.toNanos();
            LOG.log(System.Logger.Level.WARNING, "cdb was not moved to this comando's version; trying again [why="
                    + o.refusal() + ']');
            return null;
        }
        jarSettled = true;
        if (former.jar().equals(o.entry().jar())) {
            return Intent.Notify.logged(LOG, Notice.Level.WARN, "This comando's cdb did not start, so the"
                    + " former one runs again; see " + stdout(), null);
        }
        return new Intent.Notify(Notice.Level.INFO, "cdb restarted on this comando's version: " + where(o.entry()),
                false);
    }

    /**
     * {@code e}'s server is this instance's and runs another copy of cdb's jar than this comando's starts run; false
     * when the registry's {@code jar} is no name {@link #jarName} gives, or comando's own jar cannot be read.
     */
    private boolean outdated(final Entry e) {
        if (!mine(e) || e.jar() == null || !COPY_NAME.matcher(e.jar()).matches()) {
            return false;
        }
        try {
            final String former = formerJar;
            return !e.jar().equals(former == null ? jarName(cdbJar()) : former);
        } catch (final IOException ex) {
            LOG.log(System.Logger.Level.WARNING, "cannot compare the running cdb with comando's; leaving it [jar="
                    + e.jar() + ']', ex);
            return false;
        }
    }

    /**
     * What a start needs in the machine folder: cdb's jar copied to {@code lib/} when absent (a build or
     * {@code :app:run} deletes the copy comando runs from), the data folder, the stdout log made owner-only, and
     * {@code start.sh} written whole; returns the script and the jar's name.
     */
    private Prepared prepare() throws IOException {
        final Path lib = OwnerOnly.folder(folder.resolve("lib"));
        final Path source;
        try {
            source = cdbJar();
        } catch (final IOException e) {
            return fromCopy(lib, e);
        }
        final String name = jarName(source);
        final Path javaHome = Path.of(System.getProperty("java.home"));
        if (!Files.isExecutable(javaHome.resolve("bin").resolve("java"))) {
            throw new IOException("no java launcher in comando's runtime [java.home=" + javaHome + ']');
        }
        final String text = script(folder, ports, javaHome, name);
        final Path jar = lib.resolve(name);
        if (!Files.isRegularFile(jar)) {
            copyJar(source, jar);
        }
        OwnerOnly.folder(root);
        ownerOnlyFile(stdout());
        final Path script = OwnerOnly.folder(folder.resolve("bin")).resolve("start.sh");
        AtomicFiles.writeString(script, text);
        OwnerOnly.executable(script);
        return new Prepared(script, name);
    }

    /** {@link #prepare} for the copy {@code name} already in {@code lib}. */
    private Prepared onCopy(final String name) throws IOException {
        final String text = script(folder, ports, Path.of(System.getProperty("java.home")), name);
        OwnerOnly.folder(root);
        ownerOnlyFile(stdout());
        final Path script = OwnerOnly.folder(folder.resolve("bin")).resolve("start.sh");
        AtomicFiles.writeString(script, text);
        OwnerOnly.executable(script);
        return new Prepared(script, name);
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
                throw new IOException("the registry is of version " + version
                        + ", written by a later comando or kit [file=" + registry + ']', ex);
            }
            LOG.log(System.Logger.Level.WARNING, "the machine's cdb registry does not read; no server is known"
                    + " [file=" + registry + ']', ex);
            return null;
        }
        return e == null || e.ports() == null || e.token() == null || e.owner() == null ? null : e;
    }

    /** The registry's entry, or null when there is none or it does not read; one that does not read is logged. */
    private Entry readQuietly() {
        try {
            return read();
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read the machine's cdb registry [file=" + registry + ']',
                    e);
            return null;
        }
    }

    /**
     * Record 146's steps 2 to 6, the lock held, on comando's own jar, or on {@link #formerJar} once that one did not
     * start. A server this instance launched before that still lives is gone on with, not launched again. One
     * whose start is cut off by comando's close is stopped: no registry names it, so no later start could use it.
     */
    private Outcome startLocked() throws IOException, InterruptedException {
        final Entry e = read();
        if (e != null && live(e).isPresent()) {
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
            final Prepared prepared = former == null ? prepare() : onCopy(former);
            final long pid = launch(prepared.script());
            launchedPid = pid;
            LOG.log(System.Logger.Level.INFO, "cdb starting [pid=" + pid + ", folder=" + folder + ']');
            final Optional<ProcessHandle> process = ProcessHandle.of(pid);
            if (process.isEmpty()) {
                return Outcome.refused("cdb [pid=" + pid + "] exited before it was up; see " + stdout());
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

    /** Why no server can start on the HTTP port, held by another process, {@code e} the registry's entry; else null. */
    private Outcome portHeld(final Entry e) {
        if (answers(ports.http())) {
            // the registry's own server, alive on this port but not answering its token, is no stranger
            return Outcome.refused(e != null && e.pid() > 0 && e.ports().http() == ports.http()
                    && ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false)
                    ? "port " + ports.http() + " is held by cdb [pid=" + e.pid() + "], which server.json names and"
                            + " which does not answer its token"
                    : "port " + ports.http() + " is held by a process that is not this machine's comando cdb");
        }
        return null;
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
        if (exec(ports.http(), "CREATE TABLE IF NOT EXISTS cdb_server"
                + " (ts TIMESTAMP, token VARCHAR, pid LONG, owner VARCHAR) TIMESTAMP(ts) PARTITION BY NONE BYPASS WAL",
                UP_WITHIN, secret()) == null
                || exec(ports.http(), "INSERT INTO cdb_server VALUES (now(), '" + token + "', " + pid + ", '"
                        + owner.replace("'", "''") + "')", UP_WITHIN, secret()) == null) {
            return Outcome.refused("cdb [pid=" + pid
                    + "] did not record its token in cdb_server and is left running; see " + stdout());
        }
        final Entry entry = new Entry(REGISTRY_VERSION, pid, owner, name,
                Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), ports, token, begun.jar());
        AtomicFiles.write(registry, JsonFile.pretty(JsonFile.BINDER.toTree(entry)));
        OwnerOnly.narrow(registry);
        launching = null;
        LOG.log(System.Logger.Level.INFO, "cdb up [pid=" + pid + ", ports=" + ports + ", owner=" + owner + ']');
        return Outcome.of(entry);
    }

    private Path stdout() {
        return folder.resolve("stdout.log");
    }

    /**
     * {@link #stop} under {@code start.lock}: a writer that finds the server gone waits until it has left the root.
     * Returns the outcome to tell, null when the errand was interrupted.
     */
    private Intent.Notify stopLocked(final Entry e, final ProcessHandle h) {
        try {
            final Outcome o = underLock(() -> stop(e, h));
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
            ownerOnlyFile(lockFile);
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
            armed = true;
            return Outcome.of(first);
        }
        final Outcome o;
        try {
            o = underLock(this::startLocked);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot start the machine's cdb [folder=" + folder + ']', e);
            return Outcome.refused("cannot start it: " + e.getMessage());
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return Outcome.refused("its start was interrupted");
        }
        if (o.entry() != null) {
            armed = true;
            seen = o.entry();
            running = true;
            checkedAtNanos = System.nanoTime();
        }
        return o;
    }

    /**
     * The watchdog's restart on an errand of its own, under {@link #busy}; nothing when a start or stop is under way.
     * With {@code stale}, this instance's server is stopped first: the live one whose table {@code table} is suspended,
     * or, with no table, {@code hung}, the process that answered before and lives but does not answer now; without,
     * the gone server is started.
     */
    private void restart(final Entry stale, final ProcessHandle hung, final String table) {
        if (!busy.compareAndSet(false, true)) {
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
                doing = "restarting";
                outcome = restarted(stale == null ? up() : stopThenUp(stale, hung), table, told);
            } finally {
                doing = "";
                busy.set(false);
            }
            tell(outcome);
        });
        if (t == null) {
            busy.set(false);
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
        restarts++;
        final long now = System.nanoTime();
        if (o.entry() != null) {
            failures = 0;
            nextRestartNanos = now;
            walDueNanos = now + walEvery.toNanos();
            warned = false;
            if (!table.isEmpty()) {
                resumedTable = table;
            }
            return new Intent.Notify(Notice.Level.INFO, told + where(o.entry()), false);
        }
        failures++;
        final Duration wait = backoff(failures);
        nextRestartNanos = now + wait.toNanos();
        walDueNanos = nextRestartNanos;
        if (!warned) {
            warned = true;
            return Intent.Notify.logged(LOG, Notice.Level.WARN,
                    "cdb is down and does not restart: " + o.refusal() + "; comando keeps trying", null);
        }
        LOG.log(System.Logger.Level.WARNING, "cdb did not restart; trying again [failures=" + failures
                + ", waitSeconds=" + wait.toSeconds() + ", why=" + o.refusal() + ']');
        return null;
    }

    /**
     * {@code e}'s server stopped under {@code start.lock}, then started again: a suspended table's only cure, and a
     * hung server's. A live one is stopped when it answers its token; a hung one, {@code hung} not null, only while
     * that handle's process lives: the process the watchdog saw answer, never another on its pid since. Under the
     * lock, a registry that names another process meanwhile stops nothing.
     */
    private Outcome stopThenUp(final Entry e, final ProcessHandle hung) {
        final Optional<ProcessHandle> h = hung != null ? Optional.of(hung).filter(ProcessHandle::isAlive) : live(e);
        if (h.isPresent()) {
            final Outcome stopped;
            try {
                stopped = underLock(() -> {
                    final Entry now = read();
                    return now == null || now.pid() != e.pid() ? Outcome.of(e) : stop(e, h.get());
                });
            } catch (final IOException ex) {
                LOG.log(System.Logger.Level.WARNING, "cannot stop the machine's cdb to restart it [pid=" + e.pid()
                        + ']', ex);
                return Outcome.refused("cannot stop it: " + ex.getMessage());
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return Outcome.refused("its restart was interrupted");
            }
            if (stopped.entry() == null) {
                return stopped;
            }
        }
        return up();
    }

    /** The first table {@code e}'s server lists as suspended in {@code wal_tables()}, else empty; null unanswered. */
    private String suspended(final Entry e) {
        final JsonNode answer = exec(e.ports().http(), WAL_QUERY, LIVE_WITHIN, secret());
        if (answer == null) {
            return null;
        }
        final JsonNode rows = answer.path("dataset");
        for (int i = 0; i < rows.size(); i++) {
            if (rows.path(i).path(1).asBoolean(false)) {
                return rows.path(i).path(0).asString("?");
            }
        }
        return "";
    }

    /**
     * The watchdog's step after a live check, on that check's errand; nothing while a start, stop or restart is under
     * way. A server seen live once that is gone, and not stopped on purpose in this JVM, is started again after the
     * backoff, and this instance's, alive but unanswered {@link #HUNG_AFTER} checks in a row, is stopped and started; a
     * live one is moved to this comando's cdb when it is {@link #outdated}, and asked for suspended tables at most
     * every {@link #walEvery}.
     */
    private void watch(final Entry live) {
        if (!watchdog || busy.get()) {
            return;
        }
        final long now = System.nanoTime();
        if (live != null) {
            armed = true;
            unanswered = 0;
            unmarkIfAnother(live);
            if (warned) {
                // started by someone else while the restarts failed
                failures = 0;
                warned = false;
                intents.dispatch(new Intent.Notify(Notice.Level.INFO, "cdb is up again: " + where(live), false));
            }
            if (!jarSettled && now - nextMoveNanos >= 0 && !STOPPED.containsKey(folder)) {
                if (outdated(live)) {
                    move(live);
                    return;
                }
                jarSettled = true;
            }
            if (now - walDueNanos >= 0) {
                walDueNanos = now + walEvery.toNanos();
                watchTables(live);
            }
            return;
        }
        if (!armed || STOPPED.containsKey(folder) || now - nextRestartNanos < 0) {
            return;
        }
        final Entry e = readQuietly();
        if (e != null && e.version() > REGISTRY_VERSION) {
            return;
        }
        final ProcessHandle last = answered;
        if (e != null && e.pid() > 0 && last != null && last.pid() == e.pid() && mine(e)) {
            // the handle's own liveness, not the pid's: a process that got the pid since is never signalled
            if (last.isAlive()) {
                unanswered++;
                if (unanswered >= HUNG_AFTER) {
                    LOG.log(System.Logger.Level.WARNING, "cdb is alive and does not answer; restarting it [pid="
                            + e.pid() + ", checks=" + unanswered + ']');
                    unanswered = 0;
                    restart(e, last, "");
                }
                return;
            }
            if (ProcessHandle.of(e.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                LOG.log(System.Logger.Level.WARNING, "cdb's pid now names another process; not stopping it [pid="
                        + e.pid() + ']');
            }
        }
        unanswered = 0;
        LOG.log(System.Logger.Level.WARNING, "cdb is not live; restarting it [folder=" + folder + ", failures="
                + failures + ']');
        restart(null, null, "");
    }

    /**
     * The watchdog's look at {@code live}'s suspended tables: this instance's server is restarted for a table once;
     * still suspended after that, the table is told once as a warning and left until a check finds none suspended.
     * Another instance's server is only logged: its owner alone stops it.
     */
    private void watchTables(final Entry live) {
        final String table = suspended(live);
        if (table == null) {
            return;
        }
        if (table.isEmpty()) {
            resumedTable = "";
            stuckTold = false;
        } else if (!mine(live)) {
            LOG.log(System.Logger.Level.WARNING, "cdb has a suspended table its owner must restart for [table="
                    + table + ", owner=" + live.owner() + ']');
        } else if (!table.equals(resumedTable)) {
            LOG.log(System.Logger.Level.WARNING, "cdb has a suspended table; restarting it [table=" + table
                    + ", pid=" + live.pid() + ']');
            restart(live, null, table);
        } else if (!stuckTold) {
            stuckTold = true;
            intents.dispatch(Intent.Notify.logged(LOG, Notice.Level.WARN, "cdb table " + table
                    + " is still suspended after a restart; see " + stdout(), null));
        }
    }

    /** Work done under {@code start.lock}. */
    @FunctionalInterface
    private interface Locked {
        Outcome run() throws IOException, InterruptedException;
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

    /** A server launched and not yet in {@code server.json}: its process and the name of the cdb jar it runs. */
    private record Launched(ProcessHandle process, String jar) {
    }

    /** What a start prepared: {@code start.sh} and the name of the cdb jar it runs. */
    record Prepared(Path script, String jar) {
    }

    /** A start's outcome: the live entry, or why there is none. */
    private record Outcome(Entry entry, String refusal) {

        static Outcome of(final Entry e) {
            return new Outcome(e, "");
        }

        static Outcome refused(final String why) {
            return new Outcome(null, why);
        }
    }
}
