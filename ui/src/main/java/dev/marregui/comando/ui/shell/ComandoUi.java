package dev.marregui.comando.ui.shell;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.Frame;
import java.awt.KeyboardFocusManager;
import java.awt.Taskbar;
import java.awt.event.InputEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.beans.PropertyChangeListener;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.prefs.Preferences;
import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.Timer;
import javax.swing.WindowConstants;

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
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.DayIndex;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.contract.WidgetRegistry;
import dev.marregui.comando.ui.contract.capability.FindBar;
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
import dev.marregui.comando.ui.kit.desktop.Links;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.desktop.WakeRepaint;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.media.OnePlaying;
import dev.marregui.comando.ui.kit.media.VideoPlayer;
import dev.marregui.comando.ui.kit.text.HitMarks;
import dev.marregui.comando.ui.kit.text.Previews;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.ThemeFiles;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;
import dev.marregui.comando.ui.panels.SidePane;
import dev.marregui.comando.ui.panels.StatusBar;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.lower.LowerPanel;
import dev.marregui.comando.ui.panels.lower.TerminalAccess;
import dev.marregui.comando.ui.panels.sessions.ConnectionRow;
import dev.marregui.comando.ui.panels.sessions.SessionBar;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;
import dev.marregui.comando.ui.widgets.changes.ChangesWidget;
import dev.marregui.comando.ui.widgets.console.ConsoleWidget;
import dev.marregui.comando.ui.widgets.deliverables.DeliverablesWidget;
import dev.marregui.comando.ui.widgets.diff.DiffWidget;
import dev.marregui.comando.ui.widgets.markdown.MarkdownWidget;
import dev.marregui.comando.ui.widgets.plot.PlotWidget;
import dev.marregui.comando.ui.widgets.search.SearchHub;
import dev.marregui.comando.ui.widgets.search.SearchWidget;
import dev.marregui.comando.ui.widgets.table.TableViewWidget;
import dev.marregui.comando.ui.widgets.terminal.TerminalWidget;
import dev.marregui.comando.ui.widgets.text.TextWidget;
import dev.marregui.comando.ui.widgets.transcript.AgentWidget;
import dev.marregui.comando.ui.widgets.tree.TreeWidget;
import dev.marregui.comando.ui.widgets.video.VideoWidget;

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
    private final WidgetRegistry widgets = new WidgetRegistry();
    private final RenderGuard guard = new RenderGuard();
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
    private final Runnable transcriptListener = transcriptRender::request;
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
    /** Answers the search window: written once through {@link #search} before the build, read on the EDT. */
    private volatile SearchPort search = SearchPort.NONE;
    /** Reads the tabs' topics: written once through {@link #topics} before the build, read on the EDT by the build. */
    private volatile TopicPort topics = TopicPort.NONE;
    /**
     * The kit's day index, regenerated before a panel or the side pane shows it: written once through
     * {@link #dayIndex} before the build, read on the EDT and by the errands that open files.
     */
    private volatile DayIndex dayIndex = DayIndex.NONE;
    /**
     * Where the checkpoint threshold goes, in percent of a session's context window (record 129); nowhere until
     * {@link #checkpointThreshold} sets it, on the thread that wires the application; read on the EDT.
     */
    private volatile IntConsumer checkpointThreshold = _ -> {
    };
    /** The window's parts; null before the build. */
    private ShellParts parts;
    private LayoutKeeper layout;
    /** The workspace's preview tab, which the Search and Files written views read files in (records 141, 143). */
    private Previews previews;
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
    /** The transcript the Session tab follows. */
    private Transcript watched;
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
    /** The focused panel at the last render: a tab that changes with the focus is that panel's own, never asked. */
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
        this.help = new HelpActions(deps, this::frame, this::openFile, actions::run, () -> layout.revealSidePane(),
                actions::all);
        this.kit = new KitActions(deps, this::frame);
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

    /** Builds and shows the window; call from any thread. */
    public void start() {
        Edt.later(this::build);
    }

    /** Tells the user, over the window, that the state no longer updates; call from any thread. */
    public void loopStopped() {
        Edt.later(() -> JOptionPane.showMessageDialog(frame(), "comando stopped; restart", "comando",
                JOptionPane.ERROR_MESSAGE));
    }

    /** What the search window scans; set before {@link #start()}. None by default. */
    public void search(final SearchPort port) {
        search = port;
    }

    /** How the tabs' cards read each panel's topic; set before {@link #start()}. None by default. */
    public void topics(final TopicPort port) {
        topics = port;
    }

    /** The kit's day index, regenerated before it shows; set before {@link #start()}. None by default. */
    public void dayIndex(final DayIndex index) {
        dayIndex = index;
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
     * Hands {@code sink} the checkpoint threshold kept in the settings, now and each time the palette changes it
     * (record 129); set before {@link #start}.
     */
    public void checkpointThreshold(final IntConsumer sink) {
        checkpointThreshold = sink;
        sink.accept(windowLayout.checkpointThreshold());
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
        files.openFile(chosen);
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
        checkpointThreshold.accept(windowLayout.checkpointThreshold());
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
        final WidgetContext ctx = new WidgetContext(deps.intents(), actions);
        widgets.register(ViewSpec.Table.class, _ -> new TableViewWidget());
        widgets.register(ViewSpec.Plot.class, _ -> new PlotWidget());
        widgets.register(ViewSpec.Diff.class, _ -> new DiffWidget());
        widgets.register(ViewSpec.Markdown.class, _ -> new MarkdownWidget());
        widgets.register(ViewSpec.Text.class, _ -> new TextWidget((file, line) -> {
            files.previewFile(file, HitMarks.line(line), true);
            files.pinFile(file);
        }));
        // one video plays at a time, across every video view of the window
        final OnePlaying videos = new OnePlaying();
        widgets.register(ViewSpec.Video.class, _ -> new VideoWidget(() -> VideoPlayer.create(videos)));
        widgets.register(ViewSpec.Tree.class, TreeWidget::new);
        widgets.register(ViewSpec.Search.class, _ -> new SearchWidget(parts.searchHub()));
        widgets.register(ViewSpec.Console.class, c -> new ConsoleWidget(c, deps.consoles()));
        widgets.register(ViewSpec.Agent.class, c -> new AgentWidget(c, deps.transcripts()));
        widgets.register(ViewSpec.Deliverables.class,
                _ -> new DeliverablesWidget(new DeliverablesWidget.Focus() {
                    @Override
                    public String session() {
                        return deps.state().get().focusedPanel().session();
                    }

                    @Override
                    public Runnable listen(final Runnable change) {
                        final StateLoop.Listener l = (_, _) -> change.run();
                        deps.loop().addListener(l);
                        return () -> deps.loop().removeListener(l);
                    }
                }, deps.transcripts(), openedFiles, previews));
        widgets.register(ViewSpec.Changes.class, c -> new ChangesWidget(c, repoChanges, this::openFile,
                new ChangesWidget.Actions() {
            // the comparison window drops its edits to a file rolled back or removed, and closes; what was asked
            // follows once its writes under way have answered, failed ones too, so none of them brings the file back
            @Override
            public void rollBack(final String root, final List<RepoStatus.FileChange> changes) {
                parts.diffWindow().drop(root, changes.stream().map(RepoStatus.FileChange::path).toList())
                        .whenComplete((_, _) -> deps.intents().dispatch(new Intent.RollBack(root, changes)));
            }

            @Override
            public void remove(final String root, final List<String> paths) {
                parts.diffWindow().drop(root, paths)
                        .whenComplete((_, _) -> deps.intents().dispatch(new Intent.RemoveFiles(root, paths)));
            }
        }, ResourceActions.Questions.MODAL));

        final JFrame frame = new JFrame(InstanceName.display(InstanceName.current()));
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(final WindowEvent e) {
                quitFlow.quit();
            }
        });
        // the application menu's About comando opens comando's own card, worded by about.md
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_ABOUT)) {
            Desktop.getDesktop().setAboutHandler(_ -> Edt.later(help::showAbout));
        }
        // Quit from the Dock, the application menu or a logout: without a handler the JDK calls System.exit on
        // the AppKit thread, and closing then waits on an EDT that may need that thread. The handler runs the
        // same quit as closing the window; when the user cancels it the response cancels a pending logout too, and
        // when it goes ahead the response stays unanswered because the exit ends the process.
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
            Desktop.getDesktop().setQuitHandler((_, response) -> Edt.later(() -> quitFlow.request(response)));
        }
        // a window left black by a display sleep is painted again when the screen wakes
        WakeRepaint.install();
        notifier = new Notifier(frame);
        final DiffWindow diffWindow = new DiffWindow(frame, () -> {
            final DiffWindow d = parts.diffWindow();
            if (d.change() != null) {
                deps.intents().dispatch(new Intent.OpenChange(d.root(), currentChange(d.root(), d.change()),
                        ChangeAsk.REFRESH));
            }
        }, deps.intents(), deps.texts()::write, ResourceActions.Questions.MODAL);
        AppIcon.install(frame);
        // a named instance's Dock icon carries its name's first letter, so instances differ at a glance (record 122)
        final String instance = InstanceName.current();
        if (!instance.isEmpty() && Taskbar.isTaskbarSupported()
                && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_BADGE_TEXT)) {
            Taskbar.getTaskbar().setIconBadge(instance.substring(0, 1).toUpperCase(Locale.ROOT));
        }
        final LivePlots livePlots = new LivePlots(deps.intents(), deps.results());
        UiErrands.start("pty-preload", TerminalWidget::preload);
        final Workspace workspace = new Workspace(deps.intents(), deps.texts(), deps.schemas());
        workspace.onAttention(notifier::attention);
        workspace.onClose(this::closePanel);
        workspace.onOpenFile(this::openFile);
        workspace.outline(windowLayout.outlineShown(), windowLayout::outlineShown);
        // a link double-clicked anywhere opens its file as a panel's page does: in a panel, at its heading (record 94)
        Links.install((file, heading) -> {
            if (heading != null) {
                workspace.headingWhenOpen(file, heading);
            }
            openFile(file);
        }, text -> deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, text, false)),
                session -> deps.state().get().session(session).map(x -> Path.of(x.spec().workDir())).orElse(null));
        workspace.topics(topics, deps.transcripts()::of);
        deps.schemas().addListener(schemaListener);
        final LowerPanel lower = new LowerPanel(ctx, deps.results(), deps.transcripts(), widgets);
        workspace.onThemeChosen(this::themeChosen);
        workspace.onRunsProgram(id -> lower.terminals().runningJob(id).isPresent());
        final SidePane side = new SidePane(ctx, widgets);
        // the panels moved to the right side are the partition's, beside its views
        workspace.partition(side);
        final SessionsSidebar sidebar = new SessionsSidebar(deps.intents(), new SessionsSidebar.Dialogs() {
            @Override
            public ResourceActions.Editor sessions() {
                return editor(() -> sessionsDialog);
            }

            @Override
            public void importSessions() {
                openImport();
            }

            @Override
            public void openFile(final Path file) {
                ComandoUi.this.openFile(file);
            }

            @Override
            public void editFile(final Path file) {
                workspace.editWhenOpen(file.toAbsolutePath().normalize());
                ComandoUi.this.openFile(file);
            }

            @Override
            public void newSession(final String name) {
                sessionsDialog.showNew(deps.state().get(), name);
            }
        }, deps.texts(), () -> actions.run("view.sidebar"));
        final MenuBuilder menus = new MenuBuilder(deps, actions);
        sidebar.onTabMenu(menus::tabMenu);
        // a session row shows the card a tab shows, the workspace's
        sidebar.cards(workspace.rowCards());
        sidebar.watchOpened(openedFiles);
        final StatusBar status = new StatusBar(deps.intents(), this::noticeTarget);
        // a To read row lands on the report of the session it opens (record 136)
        status.onReport(this::showReportOf);
        sidebar.onReport(this::showReportOf);
        final SessionBar sessionBar = new SessionBar(deps.intents());
        sessionBar.checkpointThreshold(windowLayout::checkpointThreshold);
        // one card at a time: the bar's closes the tabs' and the rows'
        sessionBar.onCard(workspace::hideCard);
        // Wrap up empties the panel's editor as the panel's own Clear does
        sessionBar.onClearPanel(workspace::clearText);
        // a panel's "New session ‹title›…": the session dialog, named after the panel, which joins it (record 88)
        sessionBar.onNewSession(name -> sessionsDialog.showNew(deps.state().get(), name));
        kit.attach(sidebar::kitRelease);
        // a panel's Locate button: its document in the folder tab that holds it, else its session in the Sessions tab
        // (record 119)
        workspace.onLocate((file, session) -> {
            if (!sidebar.isShown()) {
                layout.toggleSidebar();
            }
            if (file != null) {
                sidebar.revealFile(file);
            } else {
                sidebar.revealSession(session);
            }
        });
        sidebar.onFolderMenu(menus::folderMenu);
        jobs.attach(sidebar);
        final FindBar findBar = new FindBar();
        final SearchHub.Opener hitOpener = new SearchHub.Opener() {
            @Override
            public void open(final SearchHit hit, final String query) {
                openHit(hit, query);
            }

            @Override
            public boolean inSession(final String conversation) {
                return sessionOf(conversation).isPresent();
            }

            @Override
            public void showInFiles(final SearchHit hit) {
                if (!sidebar.isShown()) {
                    layout.toggleSidebar();
                }
                sidebar.revealFile(Path.of(hit.source()));
            }
        };
        // a file's hits are read in the preview tab of the workspace (record 141); built below, read at a hit's choice
        previews = new Previews() {
            @Override
            public void preview(final Path file, final HitMarks marks, final boolean takeKeyboard) {
                files.previewFile(file, marks, takeKeyboard);
            }

            @Override
            public void pin(final Path file) {
                files.pinFile(file);
            }
        };
        final SearchHub searchHub = new SearchHub(() -> FolderRoot.withGroupRoots(deps.state().get().folders()),
                () -> search, previews, hitOpener);
        parts = new ShellParts(frame, workspace, lower, side, sidebar, status, sessionBar, findBar, diffWindow,
                searchHub, livePlots);
        layout = new LayoutKeeper(deps, windowLayout, parts, this::render);
        focus = new FocusRouter(deps, parts, layout);
        files = new PanelFiles(deps, parts, focus, layout, windowLayout, openedFiles, render::request,
                new IndexFirst(() -> dayIndex, deps.intents(), deps.texts()));
        quitFlow = new QuitFlow(deps, parts, this::teardown);
        final JPanel south = new JPanel(new BorderLayout());
        south.add(findBar, BorderLayout.NORTH);
        south.add(status.component(), BorderLayout.SOUTH);
        frame.getContentPane().add(layout.component(), BorderLayout.CENTER);
        frame.getContentPane().add(south, BorderLayout.SOUTH);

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
                (s, name) -> new Intent.OpenSession(name, s.focused(), PanelId.random())), deps.intents());
        sessionsDialog.conversations(deps.catalogue());
        importDialog = new ImportSessionsDialog(frame, deps.intents(), deps.catalogue());

        // the areas paint the themes' swatches, which the commands and the menus show
        final Map<String, String> areas = Menus.areas();
        new Commands(this, deps, actions, parts, focus, layout, files, quitFlow, windowLayout).register(shortcut,
                lowerTabKey, help, kit, jobs);
        frame.setJMenuBar(menus.menuBar());
        workspace.corner(menus.cornerButtons());
        actions.bind(frame.getRootPane());
        actions.areas(areas);
        keyPriority = KeyPriority.install(actions, frame, TerminalWidget::keepsKey);
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .addPropertyChangeListener("permanentFocusOwner", focusListener);
        layout.watchKeys();
        layout.restore();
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
        final EditorPanel p = workspace.focused();
        if (p != null) {
            p.editor().requestFocus();
        }
        // started last: a probe posted during the build waits for the rest of it and reports the build itself
        watchdog = new EdtWatchdog(this::hung, this::stalled);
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
     * Where a click on a notice goes: the log's entry it names, the panel it is about; empty for a notice about
     * nothing to bring into view.
     */
    private Optional<Runnable> noticeTarget(final Notice n) {
        return switch (n.kind()) {
            case "log" -> deps.logDir() == null ? Optional.empty() : millis(n.key()).map(at -> () -> showLogEntry(at));
            case "panel" -> deps.state().get().panel(new PanelId(n.key()))
                    .map(p -> () -> deps.intents().dispatch(new Intent.FocusPanel(p.id())));
            default -> Optional.empty();
        };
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
                            + LocalTime.ofInstant(Instant.ofEpochMilli(atMillis), ZoneId.systemDefault())
                                    .truncatedTo(ChronoUnit.SECONDS), false));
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
    }

    private void render() {
        final AppState s = deps.state().get();
        // before the panes change: what just opened remembers where the keyboard was, what just closed gives it back
        focus.beforeRender(s);
        // a tab chosen on the panel that stayed focused; not one that came with another panel, nor one a request
        // brought forward or took away as it came or went (record 160)
        final boolean lowerAsked = !s.lowerTab().equals(focus.renderedLowerTab())
                && s.focused().equals(renderedFocused) && s.approvals().size() == renderedApprovals;
        renderedApprovals = s.approvals().size();
        renderedFocused = s.focused();
        guard.run("live plots", () -> parts.livePlots().onState(s));
        guard.run("sidebar", () -> parts.sidebar().render(s));
        guard.run("workspace", () -> parts.workspace().render(s));
        // after the tabs: the lower area follows the main tabs' front panel, which a move to the right side changes
        guard.run("lower layout", () -> layout.lowerFor(s, lowerAsked));
        guard.run("lower panel", () -> parts.lower().render(s));
        guard.run("report", () -> landOnReport(s));
        guard.run("find", () -> landOnFind(s));
        guard.run("side pane", () -> layout.sidePane(s, parts.side().render(s)));
        guard.run("status bar", () -> parts.status().render(s));
        guard.run("session bar", () -> parts.sessionBar().render(s));
        guard.run("kit", () -> kit.render(s));
        guard.run("connections", () -> connectionsDialog.render(s));
        guard.run("sessions", () -> sessionsDialog.render(s));
        watchTranscript(s.focusedPanel().session());
        focus.afterRender(s);
        if (parts.findBar().isOpen() && !parts.findBar().targetShowing()) {
            parts.findBar().close(); // the view it searched was closed
        }
        actions.refresh();
        if (!quitFlow.quitting()) {
            // a render already asked for when quit began must not take back the closing title
            parts.frame().setTitle(InstanceName.display(InstanceName.current()));
        }
    }

    /** Brings the Session tab forward for {@code session}'s report, shown once its transcript is the one in front. */
    private void showReportOf(final String session) {
        reportFor = session;
        focus.showLowerAndFocus(LowerTab.SESSION, parts.lower().transcript().component(), () -> { });
    }

    /** The report asked for, once the Session tab shows that session; a session removed meanwhile asks no more. */
    private void landOnReport(final AppState s) {
        if (s.session(reportFor).isEmpty()) {
            reportFor = "";
        } else if (parts.lower().transcriptSession().equals(reportFor)) {
            parts.lower().transcript().showReport();
            reportFor = "";
        }
    }

    /**
     * Opens a hit of the Search view: a file as a tab that stays, the preview tab that shows it pinned (record 141); a
     * conversation a session holds in that session's panel, with the transcript's Find on the query; any other
     * conversation by the Import dialog, which lists it.
     */
    private void openHit(final SearchHit hit, final String query) {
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
        focus.showLowerAndFocus(LowerTab.SESSION, parts.lower().transcript().component(), () -> { });
        // the session already in front renders nothing new
        landOnFind(deps.state().get());
    }

    private Optional<String> sessionOf(final String conversation) {
        return deps.state().get().sessions().stream().map(SessionState::spec)
                .filter(spec -> conversation.equals(spec.claudeSessionId())).map(SessionSpec::name).findFirst();
    }

    /** The Find asked for, once the Session tab shows that session; a session removed meanwhile asks no more. */
    private void landOnFind(final AppState s) {
        if (s.session(findFor).isEmpty()) {
            findFor = "";
        } else if (parts.lower().transcriptSession().equals(findFor)) {
            parts.findBar().open(parts.lower().transcript(), findQuery);
            findFor = "";
        }
    }

    /** Follows the transcript the Session tab shows, re-rendering it as the session writes. */
    private void watchTranscript(final String session) {
        final Transcript t = session.isEmpty() ? null : deps.transcripts().of(session);
        if (t != watched) {
            if (watched != null) {
                watched.removeListener(transcriptListener);
            }
            watched = t;
            if (t != null) {
                t.addListener(transcriptListener);
            }
        }
    }

    private void renderTranscript() {
        parts.lower().renderTranscript(parts.lower().transcriptSession());
    }

    private void forgetTerminal(final PanelId panel) {
        Edt.run(() -> {
            if (parts != null) {
                parts.lower().terminals().forget(panel);
            }
        });
    }

    /**
     * {@code shown}'s path as the repositories were last read: staged, committed or removed since it was opened, the
     * file is read again as it now differs; a file that no longer differs is read as changed, and shows no differences.
     */
    private RepoStatus.FileChange currentChange(final String root, final RepoStatus.FileChange shown) {
        for (final RepoStatus r : repoChanges.repos()) {
            if (r.root().equals(root)) {
                for (final RepoStatus.FileChange c : r.changes()) {
                    if (c.path().equals(shown.path())) {
                        return c;
                    }
                }
                // a deletion committed stays a file that is not there
                return new RepoStatus.FileChange(shown.path(), "",
                        shown.kind() == RepoStatus.Kind.DELETED ? RepoStatus.Kind.DELETED : RepoStatus.Kind.MODIFIED);
            }
        }
        return shown;
    }

    /**
     * What the sidebar's add, edit and clone menu items open in the dialog; read at the click, as the sidebar is built
     * before the dialogs.
     */
    private ResourceActions.Editor editor(final Supplier<ResourceDialog<?>> dialog) {
        return new ResourceActions.Editor() {
            @Override
            public void add() {
                dialog.get().showNew(deps.state().get());
            }

            @Override
            public void edit(final String name) {
                dialog.get().show(deps.state().get(), name);
            }

            @Override
            public void cloneOf(final String name) {
                dialog.get().showClone(deps.state().get(), name);
            }
        };
    }

    private void closePanel(final PanelId id) {
        files.closePanel(id);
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
     * the shells, the live plots and the watchdog; once, at quit or at close. No state renders after it, so the closing
     * window keeps its title.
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
        step("watchdog", () -> {
            if (watchdog != null) {
                watchdog.close();
            }
        });
        step("key priority", keyPriority::close);
        step("listeners", () -> {
            deps.loop().removeListener(stateListener);
            deps.schemas().removeListener(schemaListener);
            if (watched != null) {
                watched.removeListener(transcriptListener);
                watched = null;
            }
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
}
