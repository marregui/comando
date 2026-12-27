package dev.marregui.comando.app;

import java.awt.EventQueue;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.app.cdb.MachineCdb;
import dev.marregui.comando.claude.ClaudeAdapter;
import dev.marregui.comando.claude.ClaudeSettings;
import dev.marregui.comando.claude.ClaudeTopics;
import dev.marregui.comando.claude.ClaudeVersion;
import dev.marregui.comando.claude.CodexUsageReader;
import dev.marregui.comando.claude.MetricsEndpoint;
import dev.marregui.comando.claude.MetricsLog;
import dev.marregui.comando.claude.RootLaunch;
import dev.marregui.comando.claude.SessionCatalogue;
import dev.marregui.comando.claude.TranscriptSearch;
import dev.marregui.comando.claude.UiInstructions;
import dev.marregui.comando.claude.codex.CodexAdapter;
import dev.marregui.comando.claude.codex.CodexInstructions;
import dev.marregui.comando.claude.codex.CodexMapper;
import dev.marregui.comando.claude.codex.CodexSettings;
import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.effect.EffectRouter;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.DiskThread;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Queues;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.InstanceName;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.port.EnginePort;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.DayIndex;
import dev.marregui.comando.db.CdbAdapter;
import dev.marregui.comando.db.DbAdapter;
import dev.marregui.comando.db.DbRouter;
import dev.marregui.comando.db.DbSettings;
import dev.marregui.comando.mcp.AuditLog;
import dev.marregui.comando.mcp.McpServer;
import dev.marregui.comando.mcp.McpTools;
import dev.marregui.comando.tools.FolderSearch;
import dev.marregui.comando.tools.KitGit;
import dev.marregui.comando.tools.ToolSettings;
import dev.marregui.comando.tools.ToolsAdapter;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.dialogs.sessions.StoredConversation;
import dev.marregui.comando.ui.kit.desktop.DesktopTrash;
import dev.marregui.comando.ui.kit.text.LocalImages;
import dev.marregui.comando.ui.kit.text.MermaidDiagrams;
import dev.marregui.comando.ui.shell.ComandoUi;
import dev.marregui.comando.ui.shell.Setup;


/**
 * The ownership tree. Builds each component in dependency order and closes it once. The window stays up, greyed,
 * until the remaining components have closed. Quitting has already ended its shells and live plots.
 */
public final class App implements AutoCloseable {

    /**
     * How long a card waits for the user before it is denied, nothing of it kept: under the MCP server timeout Claude
     * Code is given (24 h 5 min), so comando answers first (Miguel, 2026-11-10: a card waits while its session waits).
     */
    static final Duration APPROVAL_TIMEOUT = McpGateway.APPROVAL_TIMEOUT;
    /**
     * How often the open folders of the folder tabs (Kit, Brain) are read for changes: often enough to
     * follow a session writing.
     */
    static final Duration FOLDERS_EVERY = Duration.ofSeconds(5);
    /**
     * How often the status bar's plan usage is read; each read is one local {@code claude -p /usage}, about a second.
     * Miguel's interval: 12 minutes since 2026-11-30 (20 before).
     */
    static final Duration PLAN_USAGE_EVERY = Duration.ofMinutes(12);
    /** How often the kit's version and its remote's releases are read, on a strand of their own. */
    static final Duration KIT_EVERY = Duration.ofHours(6);
    /** How often the unbounded queues are read for the metrics log; a reading is written only when it changed. */
    static final Duration QUEUES_EVERY = Duration.ofMinutes(1);
    /**
     * {@code -Dcomando.metrics=false}, set by every test and picture tool, keeps this instance off the machine's cdb:
     * no metrics are kept, and the toggle works on a folder in the data root, never on the machine's.
     */
    static final String METRICS_PROPERTY = "comando.metrics";
    /**
     * How long a close waits for the files still on their way to the disk; chosen: enough for a slow disk to take what
     * is queued, short enough that one that has stopped answering does not keep a quit from ending.
     */
    static final long DISK_DRAIN_MILLIS = 2_000;
    /** A part closing this long or longer is named in the log. */
    static final long SLOW_CLOSE_MILLIS = 100;
    private static final System.Logger LOG = System.getLogger(App.class.getName());

    private final Deque<AutoCloseable> owned = new ArrayDeque<>();
    private final StateLoop loop;
    private final TranscriptRegistry transcripts;
    private final McpServer mcp;
    private final ClaudeAdapter claude;
    private final CodexAdapter codex;
    private final EnginePort engines;
    private final Errands errands;
    private final ComandoUi ui;
    /** What {@link #start} hands the window. */
    private final ComandoUi.Options windowOptions;
    private final ToolsAdapter tools;
    private final String claudeExecutable;
    private final KitRoot root;
    private final RootLaunch launch;
    private final RootSetup setup;
    private final FileViewReloads reloads;
    /** Reads the kit's version at start and every {@link #KIT_EVERY}, and the queues every {@link #QUEUES_EVERY}. */
    private final ScheduledExecutorService kitCheck = Threads.timedStrand("kit-check");
    /** Where the queues' readings go: the sessions' metrics log. */
    private final MetricsLog metrics;
    /** The queues' last reading written; the kit-check strand's own. */
    private List<Queues.Reading> queuesWritten = List.of();
    /** Written and read by {@link #close}'s callers, the quit's thread and the shutdown hook's. */
    private volatile boolean closed;

    public App(final AppConfig config, final String version, final Runnable onQuit) {
        claudeExecutable = config.claudeExecutable();
        root = config.root();
        // every claude this instance starts gets its kit and its data root (record 122)
        launch = RootLaunch.on(root, config.home());
        try {
            ownerOnlyFolders(config);
            // what reads HomeDir.claudeDir without being handed the root reads this one, until this closes
            final KitRoot before = KitRoot.current();
            KitRoot.use(root);
            // the New session dialog names the kit's defaults beside Model, Effort and Permission mode (record 125)
            SessionKind.INSTANCE.defaults(sessionDefaults(root.dir()));
            own(() -> KitRoot.use(before));
            final KitGit git = own(new KitGit());
            setup = new RootSetup(root, git);
            final Store store = own(new Store(config.home(), config.keychain() ? Secrets.forPlatform() : Secrets.NONE));
            // the start-up checks run as errands, closed just before the store
            errands = own(new Errands("app"));
            final Store.Loaded loaded = store.load();
            final AppState initial = AppState.initial(loaded.panels(),
                    loaded.connections().stream().map(ConnectionState::closed).toList(),
                    loaded.sessions().stream().map(SessionState::closed).toList(),
                    store.withKitFolders(store.loadFolders(root.dir()), root)).withClosed(loaded.closed());

            transcripts = new TranscriptRegistry();
            final ResultRegistry results = new ResultRegistry();
            final ConsoleRegistry consoles = new ConsoleRegistry();
            final SchemaRegistry schemas = new SchemaRegistry();
            final DeferredEffects effects = new DeferredEffects();
            // the checkpoint threshold (record 129): the window's setting, in percent of a session's context window,
            // read by the reducer at each turn's end, never below 10 % (Reflection.clamp)
            final AtomicInteger checkpointThreshold = new AtomicInteger(Reflection.DEFAULT_PERCENT);
            // the log is owned before the loop, so it closes after it and records the intents of the shutdown; it
            // records the threshold too, which the reducer reads, and each change of it
            final IntentLog log = config.recordIntents()
                    ? own(new IntentLog(config.logDir(), initial, checkpointThreshold::get)) : null;
            loop = new StateLoop(initial, new Reducer(Clock.SYSTEM, appliedThreshold(log, checkpointThreshold::get)),
                    effects);
            owned.push(loop);
            store.onNotice(text -> loop.dispatch(new Intent.Notify(Notice.Level.WARN, text, false)));
            own(tellLateFailures(loop));
            store.onFoldersChanged(folders -> loop.dispatch(new Intent.FoldersRead(folders)));
            // what is wrong with the kit's manifest is told, never dropped silently (record 133): the file refused
            // whole, or each entry left out, with the palette's repair, which rewrites the file without them
            if (!root.refused().isEmpty()) {
                loop.dispatch(new Intent.Notify(Notice.Level.WARN, root.refused(), false));
            }
            for (final String problem : root.kit().map(KitRoot.Manifest::problems).orElse(List.of())) {
                loop.dispatch(new Intent.Notify(Notice.Level.WARN,
                        KitRoot.FILE + ": " + problem + "; left out. Kit ▸ Repair "
                        + KitRoot.FILE + "… rewrites the file without it", false));
            }
            if (log != null) {
                loop.addObserver(log);
            }
            // the New session dialog shows the model Claude Code picks for a session that names none (record 125)
            loop.addObserver(intent -> {
                if (intent instanceof Intent.SessionInit i && !i.info().model().isBlank()
                        && loop.state().session(i.name()).map(x -> x.spec().model().isEmpty()).orElse(false)) {
                    SessionKind.INSTANCE.cliModel(i.info().model());
                }
            });

            // the machine's one cdb, shared by every instance and the kit, outliving comando (record 146)
            final boolean machineCdb = usesMachineCdb();
            final MachineCdb cdb = new MachineCdb(machineCdb ? Path.of(System.getProperty("user.home"), ".comando-cdb")
                    : config.home().resolve("machine-cdb"), config.home(), InstanceName.current(), loop);
            // a connection to it with no password gets its owner secret at connect, never kept (record 182)
            final DbRouter db = own(new DbRouter(
                    new DbAdapter(loop, results, schemas, DbSettings.DEFAULTS, cdb::withSecret),
                    new CdbAdapter(loop, results, schemas, DbSettings.DEFAULTS, config.home().resolve("cdb"))));
            // the previews draw Mermaid diagrams with mmdc into a cache, once per diagram text
            MermaidDiagrams.install(config.home().resolve("cache").resolve("mermaid"));
            own(MermaidDiagrams::shutdown);
            // and show the pictures a document names on this machine, an SVG drawn into a cache once
            LocalImages.install(config.home().resolve("cache").resolve("images"));
            own(LocalImages::shutdown);
            McpTools mcpTools;
            try {
                mcpTools = new McpTools(loop, loop::state, transcripts, db, new AuditLog(config.auditDir()),
                        Clock.SYSTEM, APPROVAL_TIMEOUT);
                mcpTools.results(results);
                mcpTools.readOnly(panel -> store.document(panel)
                        && store.file(panel).map(PanelTexts::isLog).orElse(false));
                // the user's grants to callers: who may run destructive actions (record 121)
                mcpTools.agentsFile(config.home().resolve("agents.json"));
                // the kit's day index, regenerated before a file view shows it: the kit this window resolved
                mcpTools.dayIndex(DayIndex.of(root));
                mcp = own(McpServer.start(mcpTools, 0, version));
            } catch (final IOException e) {
                throw new UncheckedIOException("cannot start the MCP server", e);
            }
            claude = own(new ClaudeAdapter(loop, transcripts, mcp,
                    new ClaudeSettings(config.claudeExecutable(), config.runDir(), root.projects(),
                            UiInstructions.text(InstanceName.current()), launch)));
            // the shadow switch is read here alone, so no log a test builds reads the user's machine folder
            metrics = own(metricsLog(machineCdb, config.home(), cdb, loop,
                    machineCdb ? MetricsLog.machineShadow() : null));
            claude.metrics(metrics);
            final MetricsLog codexMetrics = metrics;
            final Path brain = root.brain().orElse(root.dir().resolve("BRAIN"));
            codex = own(new CodexAdapter(loop, transcripts, mcp,
                    new CodexSettings(CodexUsageReader.findExecutable(), root.dir(), config.home(),
                            CodexInstructions.text(root.dir(), brain, UiInstructions.text(InstanceName.current()))),
                    name -> {
                        final CodexMapper mapper = new CodexMapper(name, transcripts.of(name), loop);
                        mapper.metrics(codexMetrics::turn);
                        return mapper;
                    }));
            // a long Codex turn is steered to its end at the threshold, as the watermark hook does for Claude
            codex.checkpointThreshold(() -> Reflection.clamp(checkpointThreshold.get()),
                    name -> loop.state().session(name).map(SessionState::awaitsCheckpoint).orElse(false));
            mcpTools.waits(metrics);
            claude.checkpointByComando();
            final ToolsAdapter devTools = own(new ToolsAdapter(loop, consoles, ToolSettings::now,
                    DesktopTrash::moveToTrash));
            tools = devTools;
            // agents start and stop cdb as the toggle does (record 121)
            mcpTools.servers(List.of(cdb));
            final SessionCatalogue catalogue = new SessionCatalogue(root.projects());
            ui = new ComandoUi(new ComandoUi.Dependencies(
                    loop, loop::state, loop, transcripts, results, consoles, schemas, store,
                    () -> catalogue.scan(500).stream()
                            .map(e -> new StoredConversation(e.sessionId(), e.cwd(), e.branch(), e.title(),
                            e.lastPrompt(), e.modifiedMillis(), e.sizeBytes())).toList(),
                    cdb, setup, version, config.home(), config.logDir(), onQuit));
            // the tabs' topics: one reader, one Haiku process at a time, whatever the number of panels
            final ClaudeTopics topics = own(
                    new ClaudeTopics(config.claudeExecutable(), launch, config.runDir()));
            // the search window's answers: its threads end with the application (record 139)
            final Searcher searcher = own(new Searcher(List.of(
                    new FolderSearch(Searcher.SCANNERS, Searcher.MAX_HITS + 1),
                    new TranscriptSearch(root.projects()))));
            checkpointThreshold.set(ui.checkpointThreshold());
            windowOptions = new ComandoUi.Options(searcher, topics, DayIndex.of(root), checkpointThreshold::set);
            loop.onStopped(ui::loopStopped);
            // agents reach the panels' Terminals through the window, which refuses them until it is built (record 148)
            mcpTools.terminals(ui.terminals());
            // and the HTML pages the panels render, as the user sees them (record 190)
            mcpTools.pages(ui.pages());
            // the file views follow their files: one changed on disk is read again (Miguel, 2026-12-11)
            reloads = own(new FileViewReloads(loop, loop::state));
            engines = new EnginePort(claude, codex);
            effects.target = new EffectRouter(db, engines, mcp, ui, store, devTools);
            // the kit check uses KitGit and the window: its strand stops before them
            own(() -> ExecutorStop.now("app", kitCheck));
            // the machine's cdb is left running: its errands stop last, after the metrics log that writes to it
            owned.addLast(cdb);
            // the window closes last: it stays, greyed and titled "closing…", until everything behind it has closed
            owned.addLast(ui);
            LOG.log(System.Logger.Level.INFO, "comando ready [version=" + version + ", home=" + config.home()
                    + ", mcp=" + mcp.url() + ", claude=" + config.claudeExecutable() + ", root=" + root.dir()
                    + ", kit=" + (root.kit().isPresent() ? root.name() : "none") + ']');
        } catch (final RuntimeException | Error e) {
            // roll back: close what was built, in reverse order, then report the cause; the kit check's strand too,
            // when the failure came before it was owned
            try {
                close();
            } finally {
                ExecutorStop.now("app", kitCheck);
            }
            throw e;
        }
    }

    /**
     * Starts the reducer and the window, the folders' and the plans' reads, the stored conversations' loads, the
     * version and kit checks, and the link to the other instances.
     */
    public void start() {
        loop.start();
        ui.start(windowOptions);
        // every folder's repository, for the folder tabs' git marks; the reducer says when folders or Changes change
        tools.watchRepos(loop.state().folders(), false);
        // the folder tabs' open folders stay in sync whether a tab shows or not; closed ones are not read
        tools.pollFolders(FOLDERS_EVERY);
        reloads.start();
        claude.watchPlanUsage(PLAN_USAGE_EVERY);
        final List<SessionSpec> withHistory = loop.state().sessions().stream().map(SessionState::spec)
                .filter(s -> !s.claudeSessionId().isEmpty()).toList();
        for (final SessionSpec s : withHistory) {
            engines.loadHistory(s);
        }
        final String executable = claudeExecutable;
        errands.start("claude-version", () -> {
            final String problem = ClaudeVersion.check(executable, launch);
            if (!problem.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "claude version check failed [problem=" + problem + ']');
                loop.dispatch(new Intent.Notify(Notice.Level.WARN, problem, false));
            }
        });
        if (root.kit().isPresent()) {
            kitCheck.scheduleWithFixedDelay(Periodic.guarded("kit-version", this::checkKit), 0, KIT_EVERY.toMillis(),
                    TimeUnit.MILLISECONDS);
        }
        kitCheck.scheduleWithFixedDelay(Periodic.guarded("queues", this::readQueues), QUEUES_EVERY.toMillis(),
                QUEUES_EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }

    public StateLoop loop() {
        return loop;
    }

    /**
     * Closes everything in reverse order of creation; a failure in one does not stop the others. Returns once the
     * files they wrote are on the disk, after {@link #DISK_DRAIN_MILLIS} at most.
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        final long start = System.nanoTime();
        try {
            // the comparison window's edits are saved before the parts behind the window close: on the shutdown hook's
            // path no quit flow ran, and the window itself closes last; a start that failed before the window was built
            // rolls back through here with no window
            if (ui != null) {
                ui.saveEdits();
            }
            closeAll(owned);
        } finally {
            // last: a part may write as it closes, and a process that ends takes the disk thread with it
            DiskThread.shared().drain(DISK_DRAIN_MILLIS);
            LOG.log(System.Logger.Level.INFO,
                    "comando closed [millis=" + (System.nanoTime() - start) / 1_000_000 + ']');
        }
    }

    /**
     * The checkpoint threshold the reducer applies each intent under: with an intent log, the value the log read and
     * wrote for that intent, so the window's setting changed between the log's line and the reducer's read cannot make
     * a replay apply the intent otherwise than the run did; without one, the setting as it is.
     */
    static IntSupplier appliedThreshold(final IntentLog log, final IntSupplier setting) {
        return log != null ? log.applied() : setting;
    }

    /**
     * What a session gets when it names no model, effort or permission mode: the root's {@code settings.json}
     * ({@code model}, {@code effortLevel}, {@code permissions.defaultMode}); none when it is missing or unreadable.
     */
    static SessionKind.Defaults sessionDefaults(final Path root) {
        final Path file = root.resolve("settings.json");
        if (!Files.isRegularFile(file)) {
            return SessionKind.Defaults.NONE;
        }
        try {
            final JsonNode s = Mapped.read(file, m -> Json.readFirst(m.stream()));
            return new SessionKind.Defaults(s.path("model").asString(""), s.path("effortLevel").asString(""),
                    s.path("permissions").path("defaultMode").asString(""));
        } catch (final IOException | JsonException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "cannot read the kit's settings [file=" + file + ", cause=" + e.getMessage() + ']');
            return SessionKind.Defaults.NONE;
        }
    }

    @TestOnly
    McpGateway mcp() {
        return mcp;
    }

    /** The sessions' transcripts. */
    @TestOnly
    TranscriptRegistry transcripts() {
        return transcripts;
    }

    /** The window; the snapshot tool drives it as a user would. */
    ComandoUi ui() {
        return ui;
    }

    /** Whether this instance uses the machine's cdb: unless {@link #METRICS_PROPERTY} is false. */
    static boolean usesMachineCdb() {
        return Boolean.parseBoolean(System.getProperty(METRICS_PROPERTY, "true"));
    }

    /**
     * The sessions' metrics log: with the machine's cdb, its only store, at {@code endpoint}, each row naming
     * {@code home}, an outage told to {@code notices}, each batch also sent to {@code shadow} when it is a base URL;
     * without it, as the tests run, {@link MetricsLog#NONE}, which keeps nothing (record 149).
     */
    static MetricsLog metricsLog(
            final boolean machineCdb,
            final Path home,
            final MetricsEndpoint endpoint,
            final IntentSink notices,
            final String shadow
    ) {
        return machineCdb ? new MetricsLog(home.toAbsolutePath().toString(), endpoint, notices, shadow)
                : MetricsLog.NONE;
    }

    /**
     * Creates the data root's logs, run and audit folders readable by the user alone, and narrows them when they exist
     * (rule 15): the audit log records every tool call with its arguments, the run folder holds the MCP configurations
     * with their bearer tokens, the logs name files and sessions. A folder that cannot be made so is logged; comando
     * still runs.
     */
    static void ownerOnlyFolders(final AppConfig config) {
        for (final Path dir : List.of(config.logDir(), config.runDir(), config.auditDir())) {
            try {
                OwnerOnly.folder(dir);
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot make the folder the user's alone [dir=" + dir + ']', e);
            }
        }
    }

    /**
     * Closes and takes out every part of {@code owned}, the last pushed first. A part that throws is logged and the
     * rest still close: an {@link Exception} as a warning; an {@link Error} too, the first rethrown once every part has
     * closed, the later ones suppressed in it, so a failing part never leaves the processes and files of the parts
     * after it behind.
     */
    static void closeAll(final Deque<AutoCloseable> owned) {
        Error failed = null;
        while (!owned.isEmpty()) {
            final AutoCloseable c = owned.pop();
            final long partStart = System.nanoTime();
            try {
                c.close();
            } catch (final Exception e) {
                LOG.log(System.Logger.Level.WARNING, "close failed [part=" + c.getClass().getSimpleName() + ']', e);
            } catch (final Error e) {
                LOG.log(System.Logger.Level.ERROR,
                        "close failed, the other parts still close [part=" + c.getClass().getSimpleName() + ']', e);
                if (failed == null) {
                    failed = e;
                } else {
                    failed.addSuppressed(e);
                }
            }
            final long millis = (System.nanoTime() - partStart) / 1_000_000;
            if (millis >= SLOW_CLOSE_MILLIS) {
                // a quit that takes long says which part held it
                LOG.log(System.Logger.Level.INFO,
                        "closed slowly [part=" + c.getClass().getSimpleName() + ", millis=" + millis + ']');
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    /**
     * Lets the event thread, which must not wait for a slow disk, leave its writes to complete behind it, and has
     * {@code notices} told of each file that could then not be written, until the part returned here closes.
     */
    static AutoCloseable tellLateFailures(final IntentSink notices) {
        DiskThread.shared().eventThreadIs(EventQueue::isDispatchThread);
        DiskThread.shared().onLateFailure((what, failure) -> notices.dispatch(new Intent.Notify(Notice.Level.WARN,
                "Cannot " + what + ": " + Store.reason(failure), false)));
        return () -> DiskThread.shared().onLateFailure((_, _) -> { });
    }

    /**
     * Reads the unbounded queues' depths and peaks ({@link Queues}) and writes them to the metrics log when they differ
     * from the last reading written, so an idle window writes nothing; measured first, each queue is bounded later from
     * how it is used.
     */
    private void readQueues() {
        final List<Queues.Reading> now = Queues.read();
        if (!now.equals(queuesWritten)) {
            metrics.queues(now);
            queuesWritten = now;
        }
    }

    /** Reads the kit's version, its remote's newer releases, and whether the brain can be backed up, for the window. */
    private void checkKit() {
        final Setup.Status status = setup.status();
        ui.kitStatus(status);
    }

    private <T extends AutoCloseable> T own(final T resource) {
        owned.push(resource);
        return resource;
    }

    /** The reducer needs its effect handler before the adapters that implement it exist. */
    static final class DeferredEffects implements StateLoop.EffectHandler {
        /** Written once by the thread that builds the application; read by the state loop's thread. */
        volatile StateLoop.EffectHandler target;

        @Override
        public void handle(final Effect effect) {
            final StateLoop.EffectHandler t = target;
            if (t != null) {
                t.handle(effect);
            }
        }
    }
}
