package dev.marregui.comando.ui.shell;

import java.awt.Desktop;
import java.awt.Taskbar;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javax.swing.JFrame;
import javax.swing.JTabbedPane;
import javax.swing.WindowConstants;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.InstanceName;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.model.SearchHit;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.contract.WidgetRegistry;
import dev.marregui.comando.ui.contract.capability.FindBar;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Links;
import dev.marregui.comando.ui.kit.desktop.WakeRepaint;
import dev.marregui.comando.ui.kit.media.OnePlaying;
import dev.marregui.comando.ui.kit.media.VideoPlayer;
import dev.marregui.comando.ui.kit.text.HitMarks;
import dev.marregui.comando.ui.kit.text.Previews;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;
import dev.marregui.comando.ui.panels.SidePane;
import dev.marregui.comando.ui.panels.StatusBar;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.lower.LowerPanel;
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
 * Builds the window's parts and wires each to the others, once, on the EDT. What a part asks of the shell (its files,
 * its layout, its dialogs, its quit) is read from {@link ComandoUi} at the user's gesture: those are built after the
 * parts, over them.
 */
final class WindowParts {

    private final ComandoUi ui;
    private final ComandoUi.Dependencies deps;
    private final ComandoUi.Options options;
    private final ActionRegistry actions;
    private final MenuBuilder menus;
    private final WindowLayout windowLayout;
    private final OpenedFiles openedFiles;
    private final RepoChanges repoChanges;
    private final WidgetRegistry widgets = new WidgetRegistry();
    /**
     * The workspace's preview tab, which the Search and Files written views read files in (records 141, 143); the files
     * are read at a hit's choice.
     */
    private final Previews previews = new Previews() {
        @Override
        public void preview(final Path file, final HitMarks marks, final boolean takeKeyboard) {
            ui.files().previewFile(file, marks, takeKeyboard);
        }

        @Override
        public void pin(final Path file) {
            ui.files().pinFile(file);
        }
    };
    private Notifier notifier;
    /** The parts built; null until {@link #build} ends, so the wiring reads them at a gesture only. */
    private ShellParts parts;

    WindowParts(final ComandoUi ui, final ComandoUi.Dependencies deps, final ComandoUi.Options options,
            final ActionRegistry actions, final MenuBuilder menus, final WindowLayout windowLayout,
            final OpenedFiles openedFiles, final RepoChanges repoChanges) {
        this.ui = ui;
        this.deps = deps;
        this.options = options;
        this.actions = actions;
        this.menus = menus;
        this.windowLayout = windowLayout;
        this.openedFiles = openedFiles;
        this.repoChanges = repoChanges;
    }

    /**
     * The parts, wired to each other; the frame is not laid out and not shown. The order is the parts' own: the frame
     * before what is built over it, the widgets before the panes that hold them, the workspace before what acts on it.
     */
    ShellParts build() {
        final WidgetContext ctx = new WidgetContext(i -> dispatchFrom("", i), actions);
        registerWidgets();
        final JFrame frame = newFrame();
        notifier = new Notifier();
        final DiffWindow diffWindow = newDiffWindow(frame);
        AppIcon.install(frame);
        badgeDockIcon();
        final LivePlots livePlots = new LivePlots(deps.intents(), deps.results());
        UiErrands.start("pty-preload", TerminalWidget::preload);
        final Workspace workspace = newWorkspace();
        final LowerPanel lower = new LowerPanel(ctx, deps.results(), deps.transcripts(), widgets);
        workspace.onRunsProgram(id -> lower.terminals().runningJob(id).isPresent());
        final SidePane side = new SidePane(ctx, widgets);
        // the panels moved to the right side are the partition's, beside its views
        workspace.partition(side);
        final SessionsSidebar sidebar = newSidebar(workspace, diffWindow, ResourceActions.Questions.MODAL);
        final StatusBar status = new StatusBar(this::dispatchGesture, ui::noticeTarget);
        // a To read row lands on the report of the session it opens (record 136)
        status.onReport(ui::showReportOf);
        final SessionBar sessionBar = newSessionBar(workspace, new SessionBar(deps.intents()));
        final SearchHub searchHub = newSearchHub(sidebar);
        parts = new ShellParts(frame, workspace, lower, side, sidebar, status, sessionBar, new FindBar(), diffWindow,
                searchHub, livePlots,
                new FloatWindow.All(frame, workspace, deps.state(), deps.intents(), this::newFloat));
        return parts;
    }

    /** The desktop's notifications, which {@link #build} made. */
    Notifier notifier() {
        return notifier;
    }

    /**
     * The folder tabs and the Sessions tab, and what brings a panel's document or session into view there. A move to
     * the Trash, asked with {@code questions}, waits for the writes of {@code diffWindow}.
     */
    SessionsSidebar newSidebar(final Workspace workspace, final DiffWindow diffWindow,
            final ResourceActions.Questions questions) {
        final SessionsSidebar sidebar = new SessionsSidebar(this::dispatchGesture,
                new SessionsSidebar.Dialogs() {
            @Override
            public ResourceActions.Editor sessions() {
                return ui.sessionsEditor();
            }

            @Override
            public void importSessions() {
                ui.openImport();
            }

            @Override
            public void openFile(final Path file) {
                ui.openFile(file);
            }

            @Override
            public void openInWindow(final Path file) {
                ui.files().openInWindow(file, PanelId.random().value());
            }

            @Override
            public void closePanel(final PanelId panel) {
                ui.files().closePanel(panel);
            }

            @Override
            public void editFile(final Path file) {
                workspace.editWhenOpen(file.toAbsolutePath().normalize());
                ui.openFile(file);
            }

            @Override
            public void newSession(final String name) {
                ui.newSession(name);
            }
        }, deps.texts(), () -> actions.run("view.sidebar"), questions);
        sidebar.onTabMenu(menus::tabMenu);
        sidebar.onFolderMenu(menus::folderMenu);
        // as for a file removed in the Changes view: no write of the comparison window brings it back
        sidebar.onTrash((files, move) -> diffWindow.dropThen(
                files.stream().map(f -> f.toAbsolutePath().normalize()).toList(), "Not moved to the Trash", move));
        // a session row shows the card a tab shows, the workspace's
        sidebar.cards(workspace.rowCards());
        sidebar.watchOpened(openedFiles);
        sidebar.onReport(ui::showReportOf);
        // a panel's Locate button: its document in the folder tab that holds it, else its session in the Sessions tab
        // (record 119)
        workspace.onLocate((file, session) -> {
            showSidebar(sidebar);
            if (file != null) {
                sidebar.revealFile(file);
            } else {
                sidebar.revealSession(session);
            }
        });
        return sidebar;
    }

    /** A named instance's Dock icon carries its name's first letter, so instances differ at a glance (record 122). */
    private static void badgeDockIcon() {
        final String instance = InstanceName.current();
        if (!instance.isEmpty() && Taskbar.isTaskbarSupported()
                && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_BADGE_TEXT)) {
            Taskbar.getTaskbar().setIconBadge(instance.substring(0, 1).toUpperCase(Locale.ROOT));
        }
    }

    /** The widget of each kind of view. */
    private void registerWidgets() {
        widgets.register(ViewSpec.Table.class, _ -> new TableViewWidget());
        widgets.register(ViewSpec.Plot.class, _ -> new PlotWidget());
        widgets.register(ViewSpec.Diff.class, _ -> new DiffWidget());
        widgets.register(ViewSpec.Markdown.class, _ -> new MarkdownWidget());
        widgets.register(ViewSpec.Text.class, _ -> new TextWidget((file, line) -> {
            ui.files().previewFile(file, HitMarks.line(line), true);
            ui.files().pinFile(file);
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
        widgets.register(ViewSpec.Changes.class, c -> new ChangesWidget(c, repoChanges, ui::openFile,
                new ChangesWidget.Actions() {
            // the comparison window drops its edits to a file rolled back or removed, and closes; what was asked
            // follows once its writes under way have answered, failed ones too, so none of them brings the file back
            @Override
            public void rollBack(final String root, final List<RepoStatus.FileChange> changes) {
                parts.diffWindow().dropThen(root, changes.stream().map(RepoStatus.FileChange::path).toList(),
                        "Not rolled back", () -> deps.intents().dispatch(new Intent.RollBack(root, changes)));
            }

            @Override
            public void remove(final String root, final List<String> paths) {
                parts.diffWindow().dropThen(root, paths, "Not removed",
                        () -> deps.intents().dispatch(new Intent.RemoveFiles(root, paths)));
            }
        }, ResourceActions.Questions.MODAL));
    }

    /** The window, not shown yet, and what the desktop's own menus and its close button do. */
    private JFrame newFrame() {
        final JFrame frame = new JFrame(InstanceName.display(InstanceName.current()));
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(final WindowEvent e) {
                ui.quitFlow().quit();
            }
        });
        // the application menu's About comando opens comando's own card, worded by about.md
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_ABOUT)) {
            Desktop.getDesktop().setAboutHandler(_ -> Edt.later(ui::showAbout));
        }
        // Quit from the Dock, the application menu or a logout: without a handler the JDK calls System.exit on
        // the AppKit thread, and closing then waits on an EDT that may need that thread. The handler runs the
        // same quit as closing the window; when the user cancels it the response cancels a pending logout too, and
        // when it goes ahead the response stays unanswered because the exit ends the process.
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
            Desktop.getDesktop().setQuitHandler((_, response) -> Edt.later(() -> ui.quitFlow().request(response)));
        }
        // a window left black by a display sleep is painted again when the screen wakes
        WakeRepaint.install();
        return frame;
    }

    /** The comparison window; its refresh asks for the change it shows again, as the repositories now read. */
    private DiffWindow newDiffWindow(final JFrame frame) {
        return new DiffWindow(frame, () -> {
            final DiffWindow d = parts.diffWindow();
            if (d.change() != null) {
                deps.intents().dispatch(new Intent.OpenChange(d.root(), currentChange(d.root(), d.change()),
                        ChangeAsk.REFRESH));
            }
        }, deps.intents(), deps.texts()::write, ResourceActions.Questions.MODAL);
    }

    /** The panels' tabs, and the links double-clicked anywhere, which open their file as a panel. */
    private Workspace newWorkspace() {
        final Workspace workspace = new Workspace(this::dispatchLink, deps.texts(), deps.schemas());
        workspace.onAttention(notifier::attention);
        workspace.onClose(id -> ui.files().closePanel(id));
        workspace.onOpenFile(ui::openLink);
        workspace.onFloat(id -> deps.intents().dispatch(new Intent.FloatPanel(id, PanelId.random().value())));
        workspace.outline(windowLayout.outlineShown(), windowLayout::outlineShown);
        // a link double-clicked anywhere opens its file as a panel's page does: in a panel, at its heading (record 94)
        Links.install((file, heading) -> {
            if (heading != null) {
                workspace.headingWhenOpen(file, heading);
            }
            ui.openLink(file);
        }, text -> deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, text, false)),
                session -> deps.state().get().session(session).map(x -> Path.of(x.spec().workDir())).orElse(null));
        workspace.topics(options.topics(), deps.transcripts()::of);
        workspace.onThemeChosen(ui::themeChosen);
        return workspace;
    }

    /** The floating window {@code window} over {@code strip}, not shown yet; the shells stay the main window's. */
    private FloatWindow newFloat(final String window, final JTabbedPane strip) {
        final LowerPanel lower = new LowerPanel(new WidgetContext(i -> dispatchFrom(window, i), actions),
                deps.results(), deps.transcripts(), widgets, parts.lower());
        final FloatWindow w = new FloatWindow(window, strip, parts.workspace(), lower,
                newSessionBar(parts.workspace(), new SessionBar(deps.intents(), parts.sessionBar())),
                deps.transcripts(), () -> ui.files().closeWindow(window));
        actions.bind(w.frame().getRootPane());
        return w;
    }

    /** An intent of the sidebar or the status bar, which send some before the windows are built. */
    private void dispatchGesture(final Intent i) {
        if (parts == null) {
            deps.intents().dispatch(i);
        } else {
            parts.floats().dispatch(i);
        }
    }

    /**
     * An intent of {@code window}'s lower panel: a lower tab is chosen for the panel in front of that window, whichever
     * is focused, and a file its conversation links to opens in that window.
     */
    private void dispatchFrom(final String window, final Intent i) {
        if (i instanceof Intent.OpenFile f) {
            ui.files().showLinked(f, window);
            return;
        }
        if (i instanceof Intent.SelectLowerTab) {
            parts.floats().focusFront(window);
        }
        deps.intents().dispatch(i);
    }

    /** An intent of the panels: a file a floating page links to opens in its window. */
    private void dispatchLink(final Intent i) {
        dispatchFrom(i instanceof Intent.OpenFile ? parts.floats().followed() : "", i);
    }

    private SessionBar newSessionBar(final Workspace workspace, final SessionBar sessionBar) {
        sessionBar.checkpointThreshold(windowLayout::checkpointThreshold);
        // one card at a time: the bar's closes the tabs' and the rows'
        sessionBar.onCard(workspace::hideCard);
        // Wrap up empties the panel's editor as the panel's own Clear does
        sessionBar.onClearPanel(workspace::clearText);
        // a panel's "New session ‹title›…": the session dialog, named after the panel, which joins it (record 88)
        sessionBar.onNewSession(ui::newSession);
        return sessionBar;
    }

    /** The Search view's hub; a file's hits are read in the preview tab of the workspace (record 141). */
    private SearchHub newSearchHub(final SessionsSidebar sidebar) {
        return new SearchHub(() -> FolderRoot.withGroupRoots(deps.state().get().folders()), options::search, previews,
                new SearchHub.Opener() {
                    @Override
                    public void open(final SearchHit hit, final String query) {
                        ui.openHit(hit, query);
                    }

                    @Override
                    public boolean inSession(final String conversation) {
                        return ui.sessionOf(conversation).isPresent();
                    }

                    @Override
                    public void showInFiles(final SearchHit hit) {
                        showSidebar(sidebar);
                        sidebar.revealFile(Path.of(hit.source()));
                    }
                });
    }

    private void showSidebar(final SessionsSidebar sidebar) {
        if (!sidebar.isShown()) {
            ui.layout().toggleSidebar();
        }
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
}
