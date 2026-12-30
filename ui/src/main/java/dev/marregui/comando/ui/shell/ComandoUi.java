package dev.marregui.comando.ui.shell;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Frame;
import java.awt.KeyboardFocusManager;
import java.awt.event.InputEvent;
import java.beans.PropertyChangeListener;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.prefs.Preferences;
import javax.swing.JFrame;
import javax.swing.JMenuBar;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.Timer;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.InstanceName;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.model.SearchHit;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.PagePort;
import dev.marregui.comando.core.port.SearchPort;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.port.TopicPort;
import dev.marregui.comando.core.port.UiPort;
import dev.marregui.comando.core.resource.ConnectionKind;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.DayIndex;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.dialogs.folders.FoldersDialog;
import dev.marregui.comando.ui.dialogs.resource.ResourceDialog;
import dev.marregui.comando.ui.dialogs.sessions.ImportSessionsDialog;
import dev.marregui.comando.ui.dialogs.sessions.StoredConversation;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.action.Command;
import dev.marregui.comando.ui.kit.action.KeyPriority;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.async.Coalescer;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.EdtWatchdog;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.ThemeFiles;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;
import dev.marregui.comando.ui.panels.StatusBar;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.lower.LowerPanel;
import dev.marregui.comando.ui.panels.lower.TerminalAccess;
import dev.marregui.comando.ui.panels.sessions.ConnectionRow;
import dev.marregui.comando.ui.widgets.terminal.TerminalWidget;

/**
 * The Swing shell and the UI port. Builds the window from its parts and renders the state on the EDT, at most once
 * per pending change; the commands, the layout, the keyboard's routing, the panels' files and quitting are its
 * collaborators'. Owns the dialogs and desktop notifications. {@code app} alone constructs it; {@link #start} builds
 * the window on the EDT and {@link #close} ends it.
 */
public final class ComandoUi implements UiPort, AutoCloseable {

    /** The folder of the data root that holds the user's theme files. */
    static final String THEMES_FOLDER = "themes";
    private static final System.Logger LOG = System.getLogger(ComandoUi.class.getName());
    /** How long closing waits for the event thread to close the window. */
    private static final Duration CLOSE_BOUND = Duration.ofSeconds(5);
    /** The connection kind's password attribute, the connection dialog's one secret field. */
    private static final String PASSWORD = "password";

    /**
     * The modifier of comando's commands, ⌘ on macOS and Ctrl elsewhere; read per window, so a test may build one with
     * either desktop's keys ({@link Platform#KEYS_PROPERTY}).
     */
    private final int shortcut = Platform.menuShortcutMask();
    /**
     * The modifier of the lower tabs' keys: ⌃ on macOS; elsewhere Ctrl is the panels' (⌘1…⌘9), so Alt takes its place.
     */
    private final int lowerTabKey = Platform.macKeys() ? InputEvent.CTRL_DOWN_MASK : InputEvent.ALT_DOWN_MASK;
    private final Dependencies deps;
    private final HelpActions help;
    private final KitActions kit;
    /** The kit's scheduled jobs: the Kit tab's Jobs row and the window that edits them. */
    private final JobActions jobs;
    private final ActionRegistry actions = new ActionRegistry();
    private final Renderer renderer = new Renderer();
    private final Coalescer render = new Coalescer(this::render);
    private final Coalescer transcriptRender = new Coalescer(this::renderTranscript);
    /**
     * What the window keeps, in {@code settings.json} in the data root; without that file, read once from the Java
     * preferences node, which tests point elsewhere with {@code comando.prefsNode}.
     */
    private final WindowLayout windowLayout;
    /**
     * The panels' Terminals as agents reach them (record 148); both suppliers are read on the EDT, where the build sets
     * the parts.
     */
    private final TerminalAccess terminals;
    /** The panels' HTML pages as agents reach them; both suppliers are read on the EDT, where the build sets parts. */
    private final PageAccess pages;
    /** Follows the transcript the Session tab shows. */
    private final TranscriptFollower transcriptFollower = new TranscriptFollower(transcriptRender::request);
    /** The watched git repositories as last read, for the Changes view. */
    private final RepoChanges repoChanges = new RepoChanges();
    /** The files opened in a panel or the side pane: a new file opened once is no longer marked in the folder tabs. */
    private final OpenedFiles openedFiles;
    private final Consumer<String> schemaListener = _ -> render.request();
    private final StateLoop.Listener stateListener = (_, _) -> render.request();
    /** The theme files left out at start, one line each, told in a notice once the window is built. */
    private final List<String> themeProblems;
    private FocusRouter focus;
    private final PropertyChangeListener focusListener = e -> {
        if (e.getNewValue() instanceof Component c) {
            focus.keyboardMoved(c);
        }
        actions.refresh();
    };
    /**
     * What the application hands the window as it starts: written once, before the build, by the thread that calls
     * {@link #start(Options)}; read on the EDT and, for the day index, by the errands that open files.
     */
    private volatile Options options = Options.NONE;
    /** The window's parts; null before the build. */
    private ShellParts parts;
    private LayoutKeeper layout;
    /** The session whose report a To read row asked for, until its transcript is in front; empty when none. */
    private String reportFor = "";
    /** The session whose transcript is to be searched for {@link #findQuery} once it is the one shown. */
    private String findFor = "";
    private String findQuery = "";
    private PanelFiles files;
    private QuitFlow quitFlow;
    /**
     * Told the name of each step of closing before it runs; nothing by default. Written by a test's thread through
     * {@link #beforeEachStep} before the quit, read on the EDT by the steps.
     */
    private volatile Consumer<String> beforeStep = _ -> {
    };
    private Notifier notifier;
    private ResourceDialog<ConnectionSpec> connectionsDialog;
    private ResourceDialog<SessionSpec> sessionsDialog;
    private ImportSessionsDialog importDialog;
    private EdtWatchdog watchdog;
    /**
     * When the stack of the EDT's last hang was logged, in epoch millis, where the stall's notice points; written by
     * {@link #hung} and read by {@link #stalled}, both on the watchdog's thread.
     */
    private long hangLoggedAtMillis;
    private KeyPriority keyPriority;
    /** Refreshes what changes with time alone: elapsed times, the server state. */
    private Timer tickTimer;
    /** The requests waiting at the last render: a lower tab that changed as one came or went was not asked for. */
    private int renderedApprovals;
    /** The main window's lower tab at the last render. */
    private LowerTab renderedLowerTab = LowerTab.SESSION;
    /**
     * The main window's panel in front at the last render: a tab that changes with the focus is that panel's own, never
     * asked.
     */
    private PanelId renderedFocused;
    private boolean tornDown;

    public ComandoUi(final Dependencies deps) {
        this.deps = deps;
        // the user's themes, read once before anything names a theme: the commands, the swatch, the theme kept
        // (record 126)
        final ThemeFiles.Read themes = ThemeFiles.read(deps.home() == null ? null : deps.home().resolve(THEMES_FOLDER));
        NamedTheme.offer(themes.themes());
        this.themeProblems = themes.problems();
        this.windowLayout = new WindowLayout(deps.home() == null ? Settings.inMemory()
                : Settings.open(deps.home().resolve("settings.json"),
                Preferences.userRoot().node(System.getProperty("comando.prefsNode", "dev/marregui/comando"))));
        this.openedFiles = deps.home() == null ? OpenedFiles.inMemory()
                : OpenedFiles.load(deps.home().resolve("opened-files"));
        this.help = new HelpActions(deps, this::frame, this::openFile, actions::run, () -> {
            parts.floats().toMain();
            layout.revealSidePane();
        },
                actions::all);
        this.kit = new KitActions(deps, this::frame, i -> parts.floats().dispatch(i));
        this.jobs = new JobActions(deps, this::frame, this::openFile);
        this.terminals = new TerminalAccess(() -> parts == null ? null : parts.lower().terminals(), deps.state());
        this.pages = new PageAccess(() -> parts == null ? null : parts.workspace()::panel, deps.state());
    }

    /**
     * The connection dialog's save. The password field is filled with the stored password, so only typing into it says
     * the password was given again: a connection pointed at another host, port, database or user keeps a password typed
     * in the form, and drops one carried along as the form was filled, with its keychain item (record 20).
     */
    public static Intent saveConnection(final String previous, final ConnectionSpec spec, final Set<String> typed) {
        return new Intent.SaveConnection(previous, spec, typed.contains(PASSWORD));
    }

    /**
     * Every command registered once {@link #start} has run, with its key on this desktop; the keyboard tests read them.
     */
    public List<Command> commands() {
        return actions.all();
    }

    /** About comando, over the window; the application menu's item and the palette open it. */
    public void showAbout() {
        help.showAbout();
    }

    /** Shows the kit's newer release on the Kit tab's KIT row, and whether the brain and the kit can be backed up. */
    public void kitStatus(final Setup.Status status) {
        kit.show(status);
    }

    /** Builds and shows the window, given {@code given}; call from any thread. */
    public void start(final Options given) {
        options = given;
        Edt.later(this::build);
    }

    /** Tells the user, over the window, that the state no longer updates; call from any thread. */
    public void loopStopped() {
        Edt.later(() -> JOptionPane.showMessageDialog(frame(), "comando stopped; restart", "comando",
                JOptionPane.ERROR_MESSAGE));
    }

    /** The panels' Terminals for agents (record 148): any thread but the EDT; refused until the window is built. */
    public TerminalPort terminals() {
        return terminals;
    }

    /** The panels' HTML pages for agents: any thread but the EDT; refused until the window is built. */
    public PagePort pages() {
        return pages;
    }

    /**
     * The checkpoint threshold kept in the settings, in percent of a session's context window (record 129); a later
     * choice in the palette goes to {@link Options#checkpointThreshold}. Before the window starts, or on the EDT.
     */
    public int checkpointThreshold() {
        return windowLayout.checkpointThreshold();
    }

    @Override
    public void editPanel(final PanelId panel, final String text, final EditMode mode) {
        Edt.run(() -> {
            final EditorPanel p = parts == null ? null : parts.workspace().panel(panel);
            if (p == null) {
                return;
            }
            if (!p.editable()) {
                files.refuseReadOnly();
                return;
            }
            switch (mode) {
                case REPLACE -> p.editor().replaceAll(text);
                case INSERT -> p.editor().insertAtCaret(text);
                case APPEND -> p.editor().appendQuietly(text);
                case CARET -> {
                    p.editor().area().replaceSelection(text);
                    p.editor().requestFocus();
                }
            }
        });
    }

    @Override
    public void notifyDesktop(final String title, final String text) {
        Edt.run(() -> {
            if (notifier != null) {
                notifier.notify(KeyText.of(title), KeyText.of(text));
            }
        });
    }

    @Override
    public void forgetPanel(final PanelId panel) {
        deps.texts().forget(panel);
        forgetTerminal(panel);
    }

    @Override
    public void deletePanel(final PanelId panel) {
        deps.texts().delete(panel);
        forgetTerminal(panel);
    }

    /**
     * Opens the file in a panel, or shows it in the side pane: a binary or large one, and one at a line (record 111).
     */
    @Override
    public void showFile(final String session, final String path, final String baseDir, final int line) {
        Edt.run(() -> files.showFile(session, path, baseDir, line));
    }

    @Override
    public void arrange(final Layout layout) {
        Edt.run(() -> {
            if (this.layout != null) {
                this.layout.arrangeWhenIdle(layout);
            }
        });
    }

    @Override
    public void showFolder(final FolderRoot folder, final ViewSpec.TreeNode tree) {
        Edt.run(() -> parts.sidebar().showFolder(folder, tree));
    }

    @Override
    public void showRepos(final List<RepoStatus> repos) {
        Edt.run(() -> {
            repoChanges.set(repos);
            if (parts != null) {
                parts.sidebar().showRepos(repos);
            }
        });
    }

    /**
     * A change read for the comparison window; one that follows the selection, or is read again, shows only in a
     * window already open.
     */
    @Override
    public void showChange(final ChangeTexts texts, final ChangeAsk ask) {
        Edt.run(() -> {
            if (parts == null || ask != ChangeAsk.OPEN && !parts.diffWindow().isShowing()) {
                return;
            }
            parts.diffWindow().show(texts, ask);
        });
    }

    @Override
    public void showPlanUsage(final PlanUsage usage) {
        Edt.run(() -> parts.status().planUsage(usage));
    }

    /**
     * Opens a file in a new panel bound to it, or brings forward the panel that has it; a binary or large file goes to
     * the side pane. Called on the EDT.
     */
    public void openFile(final Path chosen) {
        files.openAndRaise(chosen);
    }

    /** Ends the shells and live plots and closes the window, without quitting the application. */
    @Override
    public void close() {
        try {
            // bounded: an event thread stuck at quit must not keep the process, and comando's lock, alive forever
            final boolean closed = Edt.runAndWait(() -> {
                if (parts == null) {
                    return;
                }
                teardown();
                step("jobs", jobs::stop);
                step("comparison window", parts.diffWindow()::dispose);
                parts.frame().dispose();
                // told after the steps, the window gone, and outside their guard, so a test can fail the close itself
                beforeStep.accept("close");
            }, CLOSE_BOUND);
            if (!closed) {
                LOG.log(System.Logger.Level.WARNING,
                        "cannot close the window, the event thread is busy; quitting without it [seconds="
                        + CLOSE_BOUND.toSeconds() + ']');
            }
        } catch (final RuntimeException e) {
            // a close never throws (architecture §7): what failed is logged, the rest still closes
            LOG.log(System.Logger.Level.WARNING, "the window did not close cleanly", e);
        } finally {
            // the gestures' errands still running: interrupted and waited for, bounded
            UiErrands.closeAll();
            // last, as the window's teardown saves the layout: its write, off the event thread, reaches the disk
            windowLayout.close();
        }
    }

    /**
     * Writes the comparison window's edits, waiting a bounded time; for a part that closes before the store, so the
     * edits reach their file on the shutdown hook's path too, where the window itself closes last. Any thread.
     */
    public void saveEdits() {
        try {
            Edt.runAndWait(() -> {
                if (parts != null) {
                    parts.diffWindow().saveNow();
                }
            }, CLOSE_BOUND);
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot save the comparison window's edits", e);
        }
    }

    /** Opens the file of a link: in the floating window it was followed in, else as {@link #openFile} does. */
    void openLink(final Path chosen) {
        final String window = parts.floats().followed();
        if (window.isEmpty()) {
            openFile(chosen);
        } else {
            files.openLinked(chosen, window);
        }
    }

    /**
     * A theme was chosen, from the swatch beside New panel or the palette: kept, and every window takes its ground and
     * its tint in one pass, faded in over the theme before (record 103).
     */
    void themeChosen(final NamedTheme theme) {
        windowLayout.theme(theme);
        // the colours set from the state (the Approvals tab's title, the status bar's approvals) are set again
        LayoutKeeper.fadeTo(theme, this::render);
    }

    /**
     * A checkpoint threshold was chosen in the palette, in percent of a session's context window: kept in the settings
     * and handed on (record 129).
     */
    void checkpointThresholdChosen(final int percent) {
        windowLayout.checkpointThreshold(percent);
        options.checkpointThreshold().accept(windowLayout.checkpointThreshold());
    }

    /** The folder tabs' folders in their window; saving replaces them. */
    void editFolders() {
        final KitRoot root = deps.setup().root();
        final List<Path> roots = new ArrayList<>(List.of(HomeDir.claudeDir()));
        // Save creates a missing index only in the kit and its brain: never in a user's own Claude Code folder (D10)
        final List<Path> indexRoots = new ArrayList<>();
        if (root.kit().isPresent()) {
            roots.add(root.dir());
            indexRoots.add(root.dir());
            root.brain().ifPresent(indexRoots::add);
        }
        root.brain().ifPresent(roots::add);
        FoldersDialog.show(parts.frame(), deps.state().get().folders(), repoChanges, deps.intents(), root.folders(),
                roots, indexRoots);
    }

    /** The user asked for the explorer: it shows, even in a side pane the user hid earlier. */
    void exploreSchema(final String connection) {
        parts.floats().toMain();
        layout.revealSidePane();
        deps.intents().dispatch(new Intent.ExploreSchema(connection));
    }

    void openConnections(final String select) {
        connectionsDialog.show(deps.state().get(), select);
    }

    void cloneConnection(final String of) {
        connectionsDialog.showClone(deps.state().get(), of);
    }

    void removeConnection(final String name) {
        connectionsDialog.showRemove(deps.state().get(), name);
    }

    void openSessions(final String select) {
        sessionsDialog.show(deps.state().get(), select);
    }

    void openImport() {
        importDialog.show(deps.state().get());
    }

    /** The session dialog on a new session named {@code name}. */
    void newSession(final String name) {
        sessionsDialog.showNew(deps.state().get(), name);
    }

    /**
     * What the sidebar's add, edit and clone menu items open in the session dialog; read at the click, as the sidebar
     * is built before the dialogs.
     */
    ResourceActions.Editor sessionsEditor() {
        return new ResourceActions.Editor() {
            @Override
            public void add() {
                sessionsDialog.showNew(deps.state().get());
            }

            @Override
            public void edit(final String name) {
                sessionsDialog.show(deps.state().get(), name);
            }

            @Override
            public void cloneOf(final String name) {
                sessionsDialog.showClone(deps.state().get(), name);
            }
        };
    }

    /**
     * Where a click on a notice goes: the log's entry it names, the panel it is about; empty for a notice about
     * nothing to bring into view.
     */
    Optional<Runnable> noticeTarget(final Notice n) {
        return switch (n.kind()) {
            case "log" -> deps.logDir() == null ? Optional.empty() : millis(n.key()).map(at -> () -> showLogEntry(at));
            case "panel" -> deps.state().get().panel(new PanelId(n.key()))
                    .map(p -> () -> {
                        deps.intents().dispatch(new Intent.FocusPanel(p.id()));
                        parts.floats().raise(p.window());
                    });
            default -> Optional.empty();
        };
    }

    /** Brings the Session tab forward for {@code session}'s report, shown once its transcript is the one in front. */
    void showReportOf(final String session) {
        reportFor = session;
        focus.showLowerAndFocus(LowerTab.SESSION, lowerOf(session).transcript().component(), () -> { });
    }

    /**
     * Opens a hit of the Search view: a file as a tab that stays, the preview tab that shows it pinned (record 141); a
     * conversation a session holds in that session's panel, with the transcript's Find on the query; any other
     * conversation by the Import dialog, which lists it.
     */
    void openHit(final SearchHit hit, final String query) {
        if (hit.kind() != SearchHit.Kind.CONVERSATION) {
            files.pinFile(Path.of(hit.source()));
            return;
        }
        final Optional<String> session = sessionOf(hit.conversation());
        if (session.isEmpty()) {
            openImport();
            return;
        }
        findFor = session.get();
        findQuery = query;
        deps.intents().dispatch(new Intent.OpenSession(findFor, deps.state().get().focused(), PanelId.random()));
        parts.floats().raise(deps.state().get().homePanel(findFor).map(PanelState::window).orElse(""));
        focus.showLowerAndFocus(LowerTab.SESSION, lowerOf(findFor).transcript().component(), () -> { });
        // the session already in front renders nothing new
        landOnFind(deps.state().get());
    }

    Optional<String> sessionOf(final String conversation) {
        return deps.state().get().sessions().stream().map(SessionState::spec)
                .filter(spec -> conversation.equals(spec.claudeSessionId())).map(SessionSpec::name).findFirst();
    }

    /** Opens, shows and closes the panels' files; null while the parts are built. */
    PanelFiles files() {
        return files;
    }

    /** The window's arrangement; null while the parts are built. */
    LayoutKeeper layout() {
        return layout;
    }

    /** What quitting does; null while the parts are built. */
    QuitFlow quitFlow() {
        return quitFlow;
    }

    /**
     * Whether {@code p} is {@code dir} or inside it, links followed: {@code ~/.claude/MEMORY} may link into the brain.
     */
    static boolean inside(final Path p, final Path dir) {
        return MenuBuilder.inside(p, dir);
    }

    /** "Quitting stops main's turn.", or what it stops one per line when several things run. */
    static String quitQuestion(final List<String> work) {
        return QuitFlow.quitQuestion(work);
    }

    /**
     * Runs {@code hook} with the name of each step of closing just before the step, on the EDT; for tests, which make
     * a step fail by throwing from it. It is also told {@code "teardown"} before the teardown's steps and
     * {@code "close"} after the close's, outside every step's guard, so a test can make the teardown or the close
     * itself fail.
     * Set before the quit.
     */
    @TestOnly
    void beforeEachStep(final Consumer<String> hook) {
        beforeStep = hook;
    }

    private static Optional<Long> millis(final String key) {
        try {
            return Optional.of(Long.parseLong(key));
        } catch (final NumberFormatException _) {
            return Optional.empty();
        }
    }

    /** {@code kind=…, in=…, comando=…}, the part of a stall's line that groups stalls of one cause. */
    private static String fields(final EdtWatchdog.Stall stall) {
        // where is "in=<frame> comando=<frame:line>"; frames hold no space
        return stall.where().isEmpty() ? "kind=" + stall.kind()
                : "kind=" + stall.kind() + ", " + stall.where().replace(" ", ", ");
    }

    private static Map<String, Status> statuses(final List<Map.Entry<String, Status>> entries) {
        final Map<String, Status> m = new LinkedHashMap<>();
        for (final Map.Entry<String, Status> e : entries) {
            m.put(e.getKey(), e.getValue());
        }
        return m;
    }

    private JFrame frame() {
        return parts == null ? null : parts.frame();
    }

    private void build() {
        Theme.install();
        for (final String problem : themeProblems) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "Theme file left out: " + problem, false));
        }
        // a file of a later comando is kept as it is and not written: told once, at the window's start (record 133)
        for (final String later : List.of(windowLayout.settingsRefusal(), openedFiles.refusal())) {
            if (!later.isEmpty()) {
                deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, later, false));
            }
        }
        final MenuBuilder menus = new MenuBuilder(deps, actions);
        final WindowParts window = new WindowParts(this, deps, options, actions, menus, windowLayout, openedFiles,
                repoChanges);
        deps.schemas().addListener(schemaListener);
        parts = window.build();
        notifier = window.notifier();
        kit.attach(parts.sidebar()::kitRelease);
        jobs.attach(parts.sidebar());
        final JFrame frame = parts.frame();
        layout = new LayoutKeeper(deps, windowLayout, parts, this::render);
        focus = new FocusRouter(deps, parts, layout);
        files = new PanelFiles(deps, parts, focus, layout, windowLayout, openedFiles, render::request,
                new IndexFirst(() -> options.dayIndex(), deps.intents(), deps.texts()));
        quitFlow = new QuitFlow(deps, parts, this::teardown);
        final JPanel south = new JPanel(new BorderLayout());
        south.add(parts.findBar(), BorderLayout.NORTH);
        south.add(parts.status().component(), BorderLayout.SOUTH);
        frame.getContentPane().add(layout.component(), BorderLayout.CENTER);
        frame.getContentPane().add(south, BorderLayout.SOUTH);

        buildDialogs(frame);

        // the areas paint the themes' swatches, which the commands and the menus show
        final Map<String, String> areas = Menus.areas();
        new Commands(this, deps, actions, parts, focus, layout, files, quitFlow, windowLayout).register(shortcut,
                lowerTabKey, help, kit, jobs);
        final JMenuBar bar = menus.menuBar();
        // before Help, as on every macOS menu bar
        bar.add(parts.floats().menu(), bar.getMenuCount() - 1);
        frame.setJMenuBar(bar);
        parts.workspace().corner(menus.cornerButtons());
        actions.bind(frame.getRootPane());
        actions.areas(areas);
        keyPriority = KeyPriority.install(actions, w -> parts.floats().idOf(w).isPresent(),
                TerminalWidget::keepsKey);
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .addPropertyChangeListener("permanentFocusOwner", focusListener);
        layout.watchKeys();
        layout.restore();
        addRenderedParts();
        deps.loop().addListener(stateListener);
        render();
        frame.setVisible(true);
        if (windowLayout.maximized()) {
            frame.setExtendedState(frame.getExtendedState() | Frame.MAXIMIZED_BOTH);
        }
        layout.saveOnMove();
        tickTimer = new Timer(1_000, _ -> tick());
        tickTimer.start();
        help.writeTutorial();
        final EditorPanel p = parts.workspace().focused();
        if (p != null) {
            p.editor().requestFocus();
        }
        // started last: a probe posted during the build waits for the rest of it and reports the build itself
        watchdog = new EdtWatchdog(this::hung, this::stalled);
    }

    /** The connections', the sessions' and the import's dialogs, over {@code frame}. */
    private void buildDialogs(final JFrame frame) {
        connectionsDialog = new ResourceDialog<>(frame, new ResourceDialog.Config<>(
                ConnectionKind.INSTANCE,
                s -> s.connections().stream().map(ConnectionState::spec).toList(),
                s -> statuses(s.connections().stream().map(c -> Map.entry(c.name(), c.status())).toList()),
                ComandoUi::saveConnection,
                Intent.TestConnection::new,
                Intent.OpenConnection::new,
                Intent.CloseConnection::new,
                (s, name) -> new Intent.BindConnection(s.focused(), name)),
                // the dialog lists the connections left of the form, the one place to add and remove them (record 201)
                new ResourceDialog.Listing(ConnectionRow.renderer(deps.state()::get), Intent.RemoveConnection::new,
                        "Disconnect"), deps.intents());
        sessionsDialog = new ResourceDialog<>(frame, new ResourceDialog.Config<>(
                SessionKind.INSTANCE,
                s -> s.sessions().stream().map(SessionState::spec).toList(),
                s -> statuses(s.sessions().stream().map(x -> Map.entry(x.name(), x.status())).toList()),
                (previous, spec, _) -> new Intent.SaveSession(previous, spec),
                null,
                Intent.StartSession::new,
                Intent.StopSession::new,
                (s, name) -> new Intent.OpenSession(name, s.focused(), PanelId.random())), parts.floats()::dispatch);
        sessionsDialog.conversations(deps.catalogue());
        importDialog = new ImportSessionsDialog(frame, deps.intents(), deps.catalogue());
    }

    /** The EDT reached its hang limit: its stack goes to the log, where the stall's notice will take the user. */
    private void hung(final EdtWatchdog.Stall stall) {
        hangLoggedAtMillis = System.currentTimeMillis();
        LOG.log(System.Logger.Level.WARNING,
                "the EDT has not answered [millis=" + stall.millis() + ", " + fields(stall) + "]:\n"
                + stall.stack());
    }

    /**
     * A stall of the EDT ended after {@code millis}: a short one is a line with its kind and where the EDT was, a
     * hang a warning after the stack logged at its limit; the user hears of one that lasted a second or more, and a
     * click on the notice opens the log at the line that says where: the hang's stack, or the short one's line.
     */
    private void stalled(final EdtWatchdog.Stall stall, final long millis) {
        final long whereMillis;
        if (stall.reported()) {
            // the watchdog reported this stall just before, on this thread
            whereMillis = hangLoggedAtMillis;
            LOG.log(System.Logger.Level.WARNING, "the EDT answered again [millis=" + millis + ']');
        } else {
            whereMillis = System.currentTimeMillis();
            LOG.log(System.Logger.Level.INFO, "the EDT was busy [millis=" + millis + ", " + fields(stall) + ']');
        }
        if (millis >= 1_000) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "The window stopped responding for "
                    + Labels.elapsed(millis) + "; click to see where in the log", false, Notice.log(whereMillis)));
        }
    }

    /**
     * Opens the log that holds the entry written at {@code atMillis}, scrolled to it, its line flashed; the log as
     * Help ▸ Show the log opens it, with a notice, when the logs kept no longer hold it.
     */
    private void showLogEntry(final long atMillis) {
        final Path dir = deps.logDir();
        UiErrands.start("log-entry", () -> {
            final Optional<Path> log = HelpFiles.logHolding(dir, atMillis);
            Edt.later(() -> {
                if (log.isPresent()) {
                    parts.workspace().entryWhenOpen(log.get().toAbsolutePath().normalize(), atMillis);
                    openFile(log.get());
                } else {
                    help.showLog();
                    deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO,
                            "The logs comando keeps no longer hold the entry of "
                            + StatusBar.utcText(atMillis), false));
                }
            });
        });
    }

    /**
     * Once a second: elapsed times on the session bar, the panels' tabs and the results, uptimes on the session rows,
     * and the sessions whose reading turn never came, which turn to To read.
     */
    private void tick() {
        parts.sessionBar().tick();
        parts.workspace().tick();
        parts.sidebar().tick();
        parts.status().tick();
        parts.lower().results().tick();
        parts.floats().tick();
    }

    private void render() {
        renderer.render(deps.state().get());
    }

    /** What a render draws, in the order it draws it; each part on its own, so one that throws stops no other. */
    private void addRenderedParts() {
        // before the panes change: what just opened remembers where the keyboard was, what just closed gives it back
        renderer.add("keyboard before", focus::beforeRender);
        renderer.add("live plots", parts.livePlots()::onState);
        renderer.add("sidebar", parts.sidebar()::render);
        renderer.add("workspace", parts.workspace()::render);
        // after the tabs: the lower area follows the main tabs' front panel, which a move to the right side changes
        renderer.add("lower layout", this::renderLowerLayout);
        renderer.add("lower panel", s -> parts.lower().render(parts.mainState(s)));
        // after the main lower panel: a shell back in the main window leaves its floating window before that closes
        renderer.add("floating windows", parts.floats()::render);
        renderer.add("report", this::landOnReport);
        renderer.add("find", this::landOnFind);
        renderer.add("side pane", s -> layout.sidePane(parts.mainState(s), parts.side().render(s)));
        renderer.add("status bar", parts.status()::render);
        renderer.add("session bar", s -> parts.sessionBar().render(parts.mainState(s)));
        renderer.add("kit", kit::render);
        renderer.add("connections", connectionsDialog::render);
        renderer.add("sessions", sessionsDialog::render);
        renderer.add("transcript followed",
                s -> watchTranscript(parts.mainState(s).focusedPanel().session()));
        renderer.add("keyboard after", focus::afterRender);
        renderer.add("find bar", _ -> {
            if (parts.findBar().isOpen() && !parts.findBar().targetShowing()) {
                parts.findBar().close(); // the view it searched was closed
            }
        });
        renderer.add("commands", _ -> actions.refresh());
        renderer.add("title", _ -> {
            if (!quitFlow.quitting()) {
                // a render already asked for when quit began must not take back the closing title
                parts.frame().setTitle(InstanceName.display(InstanceName.current()));
            }
        });
    }

    private void renderLowerLayout(final AppState all) {
        final AppState s = parts.mainState(all);
        // a tab chosen on the panel that stayed focused; not one that came with another panel, nor one a request
        // brought forward or took away as it came or went (record 160)
        final boolean lowerAsked = !s.lowerTab().equals(renderedLowerTab)
                && s.focused().equals(renderedFocused) && s.approvals().size() == renderedApprovals;
        renderedApprovals = s.approvals().size();
        renderedFocused = s.focused();
        renderedLowerTab = s.lowerTab();
        layout.lowerFor(s, lowerAsked);
    }

    /** The report asked for, once the Session tab shows that session; a session removed meanwhile asks no more. */
    private void landOnReport(final AppState s) {
        if (s.session(reportFor).isEmpty()) {
            reportFor = "";
        } else if (parts.actingLower().transcriptSession().equals(reportFor)) {
            parts.actingLower().transcript().showReport();
            reportFor = "";
        }
    }

    /** The Find asked for, once the Session tab shows that session; a session removed meanwhile asks no more. */
    private void landOnFind(final AppState s) {
        if (s.session(findFor).isEmpty()) {
            findFor = "";
        } else if (parts.actingLower().transcriptSession().equals(findFor)) {
            parts.actingFindBar().open(parts.actingLower().transcript(), findQuery);
            findFor = "";
        }
    }

    /** Follows the transcript the Session tab shows, re-rendering it as the session writes. */
    private void watchTranscript(final String session) {
        transcriptFollower.follow(session.isEmpty() ? null : deps.transcripts().of(session));
    }

    private void renderTranscript() {
        parts.lower().renderTranscript(parts.lower().transcriptSession());
    }

    /** The lower panel of the window whose panel shows {@code session}, else the main one's. */
    private LowerPanel lowerOf(final String session) {
        return parts.floats().showing(session).map(FloatWindow::lower).orElse(parts.lower());
    }

    private void forgetTerminal(final PanelId panel) {
        Edt.run(() -> {
            if (parts != null) {
                parts.lower().terminals().forget(panel);
            }
        });
    }

    /** Runs one step of closing; a step that throws is logged and the next steps still run. */
    private void step(final String what, final Runnable step) {
        try {
            beforeStep.accept(what);
            step.run();
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "closing the window failed [step=" + what + ']', e);
        }
    }

    /**
     * Saves the layout and the comparison window's edits, then stops what the window runs: its timers and listeners,
     * the shells, the live plots, the floating windows and the watchdog; once, at quit or at close. No state renders
     * after it, so the closing window keeps its title.
     */
    private void teardown() {
        if (tornDown) {
            return;
        }
        tornDown = true;
        // told before the steps and outside their guard, so a test can fail the teardown itself
        beforeStep.accept("teardown");
        // first, before any step changes what the window shows: a quit and a close (the shutdown hook's path, where
        // no quit flow ran) save the same layout, once
        step("layout saved", layout::saveQuietly);
        // the comparison's edits reach their file before the store closes on the quit path only: on the shutdown
        // hook's path the store closes first, and the edits are kept only if the application calls saveEdits before it
        // only a quit the user asked for waits for a dialog: the hook's path must end by itself
        step("comparison's edits", () -> {
            if (quitFlow.quitting()) {
                parts.diffWindow().saveAtQuit();
            } else {
                parts.diffWindow().saveNow();
            }
        });
        // each step on its own: one that throws leaves the others to run
        step("tick", () -> {
            if (tickTimer != null) {
                tickTimer.stop();
            }
        });
        step("layout", layout::stop);
        step("focus listener", () -> KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removePropertyChangeListener("permanentFocusOwner", focusListener));
        step("terminals", parts.lower().terminals()::closeAll);
        step("live plots", parts.livePlots()::stopAll);
        step("floating windows", parts.floats()::dispose);
        step("watchdog", () -> {
            if (watchdog != null) {
                watchdog.close();
            }
        });
        step("key priority", keyPriority::close);
        step("listeners", () -> {
            deps.loop().removeListener(stateListener);
            deps.schemas().removeListener(schemaListener);
            transcriptFollower.follow(null);
        });
    }

    /** What the shell needs from the application. */
    public record Dependencies(
            IntentSink intents,
            Supplier<AppState> state,
            StateLoop loop,
            TranscriptRegistry transcripts,
            ResultRegistry results,
            ConsoleRegistry consoles,
            SchemaRegistry schemas,
            PanelTexts texts,
            Supplier<List<StoredConversation>> catalogue,
            ServerToggle server,
            Setup setup,
            String version,
            Path home,
            Path logDir,
            Runnable onQuit) {
    }

    /**
     * What the application hands the window as it starts: {@code search} answers the search window, {@code topics}
     * reads the panels' topics for the tabs' cards, {@code dayIndex} is the kit's day index, regenerated before a panel
     * or the side pane shows it, and {@code checkpointThreshold} hears, on the EDT, each threshold chosen in the
     * palette, in percent of a session's context window (record 129).
     */
    public record Options(SearchPort search, TopicPort topics, DayIndex dayIndex, IntConsumer checkpointThreshold) {

        /** Finds nothing, reads no topic, has no day index and tells nobody the threshold. */
        public static final Options NONE = new Options(SearchPort.NONE, TopicPort.NONE, DayIndex.NONE, _ -> {
        });
    }
}
