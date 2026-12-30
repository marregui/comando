package dev.marregui.comando.ui.shell;

import java.awt.Component;
import java.awt.KeyboardFocusManager;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JOptionPane;
import javax.swing.JTextArea;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.JTextComponent;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.result.ResultView;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Copyable;
import dev.marregui.comando.ui.contract.capability.Exportable;
import dev.marregui.comando.ui.contract.capability.Searchable;
import dev.marregui.comando.ui.contract.capability.Zoomable;
import dev.marregui.comando.ui.dialogs.folders.FoldersDialog;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.action.Command;
import dev.marregui.comando.ui.kit.action.CommandPalette;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.lower.TerminalTabs;
import dev.marregui.comando.ui.panels.sessions.ConnectionRow;
import dev.marregui.comando.ui.panels.sessions.SessionBar;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;
import dev.marregui.comando.ui.widgets.terminal.TerminalWidget;
import dev.marregui.comando.ui.widgets.transcript.TranscriptWidget;

/**
 * The window's command table: every command with its label, key and when it can run, registered once; and what the
 * commands that act on the focused panel, its results and its shell do. EDT only.
 */
final class Commands {

    private static final int SHIFT = InputEvent.SHIFT_DOWN_MASK;
    private static final int CTRL = InputEvent.CTRL_DOWN_MASK;
    private static final int ALT = InputEvent.ALT_DOWN_MASK;
    /** A whole percentage as typed: digits, with a {@code %} after them allowed; no sign, grouping or fraction. */
    private static final Pattern PERCENT = Pattern.compile("(\\d+)\\s*%?");

    private final ComandoUi ui;
    private final ComandoUi.Dependencies deps;
    private final ActionRegistry actions;
    private final ShellParts parts;
    private final FocusRouter focus;
    private final LayoutKeeper layout;
    private final PanelFiles files;
    private final QuitFlow quit;
    private final WindowLayout windowLayout;

    Commands(final ComandoUi ui, final ComandoUi.Dependencies deps, final ActionRegistry actions,
            final ShellParts parts, final FocusRouter focus,
            final LayoutKeeper layout, final PanelFiles files, final QuitFlow quit, final WindowLayout windowLayout) {
        this.ui = ui;
        this.deps = deps;
        this.actions = actions;
        this.parts = parts;
        this.focus = focus;
        this.layout = layout;
        this.files = files;
        this.quit = quit;
        this.windowLayout = windowLayout;
    }

    /**
     * Registers every command, {@code shortcut} the modifier of comando's commands and {@code lowerTabKey} that of the
     * lower tabs' keys; where each sits, in a menu or an area, its icon and its tooltip come from {@link Menus}.
     */
    void register(final int shortcut, final int lowerTabKey, final HelpActions help, final KitActions kit,
            final JobActions jobs) {
        final Workspace workspace = parts.workspace();
        final LivePlots livePlots = parts.livePlots();
        // file
        cmd("panel.new", "New panel", key(KeyEvent.VK_T, shortcut), () -> {
            workspace.newPanel();
            parts.floats().raise("");
        });
        cmd("panel.openSpec", "Open file…", key(KeyEvent.VK_O, shortcut), files::openSpec);
        cmd("panel.reopen", "Reopen closed panel", key(KeyEvent.VK_T, shortcut | SHIFT), files::reopenPanel,
                () -> workspace.hasClosed());
        // ⌘S saves the focused panel wherever the keyboard is; exporting a view is ⌘⇧S
        cmd("panel.save", "Save", key(KeyEvent.VK_S, shortcut), files::savePanel);
        cmd("panel.rename", "Rename panel…", null, () -> {
            final EditorPanel p = workspace.focused();
            if (p != null) {
                workspace.rename(p);
            }
        });
        // ⌘W closes the view that has the keyboard, else the panel that has it, in the main tabs or on the right side
        cmd("file.close", "Close", key(KeyEvent.VK_W, shortcut), () -> {
            final long view = focus.focusedView();
            if (view >= 0) {
                deps.intents().dispatch(new Intent.CloseView(view));
            } else {
                files.closePanel(keyboardPanel());
            }
        });
        cmd("view.export", "Export view…", key(KeyEvent.VK_S, shortcut | SHIFT), files::export,
                () -> focus.capability(Exportable.class) != null);
        // edit: each forwards its key to the focused component's own binding, so the menu shows the keys the
        // components already have; a component without the binding (the terminal) gets the key itself
        edit("edit.undo", "Undo", key(KeyEvent.VK_Z, shortcut));
        edit("edit.redo", "Redo", key(KeyEvent.VK_Z, shortcut | SHIFT));
        edit("edit.cut", "Cut", key(KeyEvent.VK_X, shortcut));
        edit("edit.copy", "Copy", key(KeyEvent.VK_C, shortcut));
        edit("edit.paste", "Paste", key(KeyEvent.VK_V, shortcut));
        edit("edit.selectAll", "Select all", key(KeyEvent.VK_A, shortcut));
        cmd("view.copy", "Copy view content", key(KeyEvent.VK_C, shortcut | SHIFT), () -> {
            final Copyable c = focus.capability(Copyable.class);
            if (c != null && Capabilities.copy(c)) {
                deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, "Copied the view's content", false));
            }
        }, () -> {
            final Copyable c = focus.capability(Copyable.class);
            return c != null && c.canCopy();
        });
        cmd("view.find", "Find…", key(KeyEvent.VK_F, shortcut),
                () -> parts.actingFindBar().open(focus.capability(Searchable.class)),
                () -> focus.capability(Searchable.class) != null);
        cmd("view.findNext", "Find next", key(KeyEvent.VK_G, shortcut), () -> parts.actingFindBar().next(true),
                () -> parts.actingFindBar().isOpen());
        cmd("view.findPrevious", "Find previous", key(KeyEvent.VK_G, shortcut | SHIFT),
                () -> parts.actingFindBar().next(false), () -> parts.actingFindBar().isOpen());
        cmd("view.findInFiles", "Find in files…", key(KeyEvent.VK_F, shortcut | SHIFT), this::toggleSearch);
        // the search's hits, while the preview tab or the Search view has the keyboard; elsewhere the focused view's
        // own F7, as the Changes view's files; a changed file's differences are walked in the comparison window, a
        // window of its own, which keeps its own F7
        final KeyStroke nextHit = key(KeyEvent.VK_F7, 0);
        final KeyStroke previousHit = key(KeyEvent.VK_F7, SHIFT);
        cmd("view.nextHit", "Next hit", nextHit, () -> hitOrOwn(1, nextHit, true), () -> hitOrOwn(1, nextHit, false));
        cmd("view.previousHit", "Previous hit", previousHit, () -> hitOrOwn(-1, previousHit, true),
                () -> hitOrOwn(-1, previousHit, false));
        final KeyStroke complete = key(KeyEvent.VK_SPACE, CTRL);
        cmd("edit.complete", "Complete SQL", complete, () -> Keys.forward(focus.editorArea(), complete, true),
                () -> focus.editorFocused() && Keys.forward(focus.editorArea(), complete, false));
        // ⌥⎋ as well, as in macOS text views: ⌃Space is the system's input-source switch on many Macs
        cmd("edit.completeAlt", "Complete SQL", key(KeyEvent.VK_ESCAPE, ALT),
                () -> Keys.forward(focus.editorArea(), complete, true),
                () -> focus.editorFocused() && Keys.forward(focus.editorArea(), complete, false));
        cmd("panel.preview", "Edit / Preview Markdown", key(KeyEvent.VK_M, shortcut | SHIFT), () -> {
            final EditorPanel p = workspace.focused();
            if (p != null) {
                p.togglePreview();
            }
        });
        // panel: running; run keys act while the keyboard is in the focused panel's editor, else the component has them
        cmd("run", "Run", key(KeyEvent.VK_ENTER, shortcut), () -> run(Target.AUTO), focus::editorFocused);
        cmd("run.claude", "Send to Claude", key(KeyEvent.VK_ENTER, shortcut | SHIFT), () -> run(Target.CLAUDE),
                focus::editorFocused);
        cmd("run.sql", "Run as SQL", key(KeyEvent.VK_ENTER, ALT), () -> run(Target.SQL), focus::editorFocused);
        // ⌃⏎ on macOS; elsewhere Ctrl+⏎ is Run and Alt+⏎ Run as SQL, so Ctrl+Alt+⏎
        cmd("terminal.run", "Run in the terminal", key(KeyEvent.VK_ENTER, Platform.macKeys() ? CTRL : shortcut | ALT),
                this::runInTerminal,
                focus::editorFocused);
        cmd("run.stop", "Stop", key(KeyEvent.VK_PERIOD, shortcut),
                () -> deps.intents().dispatch(new Intent.CancelRun(focusedId())),
                this::canStop);
        // panel: its session
        cmd("session.toggle", "Start or stop the session", null, () -> focusedSession().ifPresent(x ->
                deps.intents().dispatch(x.status().isUsable() ? new Intent.StopSession(x.name())
                        : new Intent.StartSession(x.name()))),
                () -> focusedSession().isPresent());
        cmd("session.interrupt", "Interrupt the turn", key(KeyEvent.VK_PERIOD, shortcut | SHIFT),
                () -> focusedSession().ifPresent(x -> deps.intents().dispatch(new Intent.InterruptSession(x.name()))),
                () -> focusedSession().map(SessionState::isBusy).orElse(false));
        // the Session tab emptied, the conversation going on: from the palette only, once a turn has ended (record 104)
        cmd("transcript.clear", "Clear the Session tab", null, () -> parts.actingLower().clearTranscript(),
                () -> parts.actingLower().canClearTranscript());
        // through the conversation the transcript in front shows; a component that has the key itself (the editor)
        // keeps it
        for (final TranscriptWidget.Move m : TranscriptWidget.Move.values()) {
            cmd(m.id, m.label, m.key, () -> {
                final TranscriptWidget t = focus.capability(TranscriptWidget.class);
                if (t != null) {
                    t.move(m);
                }
            }, () -> focus.capability(TranscriptWidget.class) != null);
        }
        // as the session bar's three buttons and the session's menu, with their enablement and their intents:
        // Reflect sends the session's checkpoint command alone; a stopped session starts for any of the three; none of
        // them while the checkpoint runs (record 130)
        cmd("session.reflect", "Reflect", null, () -> focusedSession().ifPresent(x ->
                        deps.intents().dispatch(SessionBar.reflectIntent(x))),
                () -> focusedSession().filter(SessionBar::canReflect).isPresent());
        cmd("session.compact", "Compact the conversation", null, () -> focusedSession().ifPresent(x ->
                        deps.intents().dispatch(SessionBar.compactIntent(x))),
                () -> focusedSession().filter(SessionBar::canCompact).isPresent());
        cmd("session.clearConversation", "Clear the conversation", null, () -> focusedSession().ifPresent(x ->
                        deps.intents().dispatch(SessionBar.clearIntent(x))),
                () -> focusedSession().filter(SessionBar::canClear).isPresent());
        // the bar's Wrap up itself: the bar keeps the wrap-up under way, which stops the session and closes the panel
        // once its /clear has taken
        cmd("session.wrapUp", "Wrap up", null, () -> parts.actingSessionBar().wrapUp(),
                () -> parts.actingSessionBar().canWrapUp());
        cmd("session.fresh", "Start a new conversation", null, () -> focusedSession().ifPresent(x ->
                        deps.intents().dispatch(new Intent.StartFresh(x.name()))),
                () -> focusedSession().filter(SessionBar::canStartFresh).isPresent());
        cmd("session.rewrite", "Rewrite the panel as a document", null, this::rewritePanel,
                () -> focusedSession().filter(x -> canRewrite(x, focusedText())).isPresent());
        // the rest of the session's menu in the sidebar, with its enablement: copy and clone read the session, so they
        // stay on while its checkpoint runs; removing it waits (record 130)
        cmd("session.copyDetails", "Copy the session's details", null, () -> focusedSession().ifPresent(x -> {
            parts.sidebar().copyDetails(x);
            deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, "Copied " + x.name() + "'s details", false));
        }), () -> focusedSession().isPresent());
        cmd("session.clone", "Clone the session…", null,
                () -> focusedSession().ifPresent(parts.sidebar()::cloneSession),
                () -> focusedSession().isPresent());
        cmd("session.remove", "Remove the session…", null,
                () -> focusedSession().ifPresent(parts.sidebar()::removeSession),
                () -> focusedSession().filter(Commands::canRemove).isPresent());
        // every session's: the context at which a turn's end runs the checkpoint, then /compact (record 129)
        cmd("session.checkpointThreshold", "Checkpoint threshold…", null, this::checkpointThreshold);
        // a session's conversation stays with its engine: only that engine's models are on (ADR 0197)
        for (final String m : Engine.sessionModels()) {
            cmd("session.model." + m, m, null, () -> focusedSession().ifPresent(x ->
                    deps.intents().dispatch(new Intent.SetSessionModel(x.name(), m))),
                    () -> focusedSession().filter(x -> !x.isCheckpointing()
                            && Engine.of(x.spec().model()) == Engine.of(m)).isPresent());
        }
        for (final String e : SessionSpec.EFFORTS) {
            cmd("session.effort." + e, e, null, () -> focusedSession().ifPresent(x ->
                    deps.intents().dispatch(new Intent.SetSessionEffort(x.name(), e))),
                    () -> focusedSession().filter(x -> !x.isCheckpointing()).isPresent());
        }
        cmd("panel.bindSession", "Open a session…", null, () -> choose("Session to open",
                deps.state().get().sessions().stream().map(x -> x.name()).toList(),
                name -> parts.floats()
                        .dispatch(new Intent.OpenSession(name, deps.state().get().focused(), PanelId.random()))));
        // the focused panel's session in the dialog, or a new one when the panel has none
        cmd("session.dialog", "Session settings…", key(KeyEvent.VK_K, shortcut | SHIFT),
                () -> ui.openSessions(deps.state().get().focusedPanel().session()));
        cmd("session.import", "Import conversations…", null, ui::openImport);
        // panel: its connection
        cmd("connection.toggle", "Connect or disconnect", null, () -> {
            final AppState s = deps.state().get();
            s.connection(s.focusedPanel().connection()).ifPresent(c -> deps.intents().dispatch(c.status().isUsable()
                    ? new Intent.CloseConnection(c.name()) : new Intent.OpenConnection(c.name())));
        }, () -> !deps.state().get().focusedPanel().connection().isEmpty());
        cmd("connection.schema", "Explore the schema", key(KeyEvent.VK_E, shortcut | SHIFT),
                () -> ui.exploreSchema(deps.state().get().focusedPanel().connection()),
                () -> !deps.state().get().focusedPanel().connection().isEmpty());
        cmd("panel.bindConnection", "Bind a connection…", null, () -> choose("Connection for this panel",
                deps.state().get().connections().stream().map(x -> x.name()).toList(),
                name -> deps.intents().dispatch(new Intent.BindConnection(deps.state().get().focused(), name))));
        // the one place connections are listed, added, cloned and removed (record 201); Help holds it too
        cmd("connection.dialog", "Manage connections…", key(KeyEvent.VK_O, shortcut | SHIFT),
                () -> ui.openConnections(deps.state().get().focusedPanel().connection()));
        // what the dialog's form and list do, on the focused panel's connection
        cmd("connection.test", "Test the connection", null, () -> focusedConnection().ifPresent(c ->
                deps.intents().dispatch(new Intent.TestConnection(c.spec()))), () -> focusedConnection().isPresent());
        cmd("connection.copyDetails", "Copy the connection's details", null, () -> focusedConnection().ifPresent(c -> {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(ConnectionRow.details(c)),
                    null);
            deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, "Copied " + c.name() + "'s details", false));
        }), () -> focusedConnection().isPresent());
        cmd("connection.clone", "Clone the connection…", null,
                () -> focusedConnection().ifPresent(c -> ui.cloneConnection(c.name())),
                () -> focusedConnection().isPresent());
        cmd("connection.remove", "Remove the connection…", null,
                () -> focusedConnection().ifPresent(c -> ui.removeConnection(c.name())),
                () -> focusedConnection().isPresent());
        if (deps.server() != null) {
            cmd("server.start", "Start the machine's cdb", null, () -> deps.server().toggle(),
                    () -> !deps.server().isRunning() && !deps.server().busy());
            cmd("server.stop", "Stop the machine's cdb", null, () -> deps.server().toggle(),
                    () -> deps.server().isRunning() && !deps.server().busy());
        }
        // panel: its results
        cmd("run.insertResult", "Attach to the editor", key(KeyEvent.VK_I, shortcut | SHIFT), this::insertLastResult,
                this::hasRun);
        cmd("run.keep", "Keep in a tab", key(KeyEvent.VK_R, shortcut | SHIFT), this::keepResult, this::hasRun);
        // always claimed: the editor's own ⌘J joins lines, which the user never means here; without a run it says so
        cmd("run.plot", "Plot", key(KeyEvent.VK_J, shortcut), this::plotLastResult);
        cmd("run.plotLive", "Plot, refreshing…", key(KeyEvent.VK_J, shortcut | SHIFT), this::plotLive, this::hasRun);
        cmd("run.plotStop", "Stop refreshing plots", null, livePlots::stopAll, () -> livePlots.size() > 0);
        // panel: tools that run in its project
        cmd("tools.gradle", "Run Gradle tasks…", key(KeyEvent.VK_G, shortcut | ALT), this::runGradle,
                () -> focusedSession().isPresent());
        cmd("files.settings", "Configure " + FoldersDialog.title(), null, ui::editFolders);
        cmd("files.jobs", "Configure kit jobs", null, jobs::configure, jobs::available);
        // the kit: its upgrade, by a session in its root, and the backups of the brain and the kit; never on their own
        cmd("kit.upgrade", KitActions.UPGRADE, null, kit::upgrade, kit::canUpgrade);
        cmd("kit.backup", KitActions.BACK_UP, null, kit::backUp, kit::canBackUp);
        cmd("kit.backupKit", KitActions.BACK_UP_KIT, null, kit::backUpKit, kit::canBackUpKit);
        cmd("kit.repair", KitActions.REPAIR, null, kit::repair, kit::canRepair);
        cmd("terminal.restart", "Restart the shell", null,
                () -> parts.actingLower().terminals().restartFocused(deps.state().get()));
        cmd("terminal.start", "Start the shell", null,
                () -> parts.actingLower().terminals().startFocused(deps.state().get()),
                () -> !parts.actingLower().terminals().focusedRunning());
        cmd("terminal.stop", "Stop the shell", null, () -> parts.actingLower().terminals().stopFocused(),
                () -> parts.actingLower().terminals().focusedRunning());
        // view
        cmd("view.palette", "Command palette", key(KeyEvent.VK_P, shortcut | SHIFT),
                () -> new CommandPalette(actions).show(parts.actingFrame()));
        cmd("focus.editor", "Focus the editor", key(KeyEvent.VK_E, shortcut), () -> {
            final EditorPanel p = workspace.focused();
            if (p != null) {
                p.editor().requestFocus();
            }
        });
        cmd("view.sidebar", "Sidebar", key(KeyEvent.VK_B, shortcut), layout::toggleSidebar);
        cmd("view.sidePane", "Side pane", key(KeyEvent.VK_BACK_SLASH, shortcut), layout::toggleSidePane,
                () -> layout.sidePaneShown() || parts.side().hasViews() || parts.side().hasPanels());
        // ⌘K, IntelliJ's key for its commit view; a focused terminal keeps it as its Clear Buffer
        cmd("view.changes", "Uncommitted changes", key(KeyEvent.VK_K, shortcut), this::toggleChanges);
        cmd("view.deliverables", "Files written by the session", null, this::toggleDeliverables);
        cmd("view.files", "Files", null, () -> {
            final SessionsSidebar sidebar = parts.sidebar();
            if (!sidebar.isShown()) {
                layout.toggleSidebar();
            }
            sidebar.selectTab(SessionsSidebar.folderTab(sidebar.selectedTab()));
            sidebar.focusFilesFilter();
        });
        cmd("view.restoreLayout", "Restore layout", null, layout::restoreArranged, layout::arranged);
        // a trial (record 144): the transcript above the prompt on a session's panel, or back below it
        cmd("view.transcriptAbove", "Transcript above the prompt", null, () -> layout.transcriptAbove(true),
                () -> !layout.transcriptAbove());
        cmd("view.transcriptBelow", "Transcript below the prompt", null, () -> layout.transcriptAbove(false),
                layout::transcriptAbove);
        // ⌃1–⌃4 follow the lower tabs' order: Session, Approvals, Terminal, Results
        cmd("view.session", "Session", key(KeyEvent.VK_1, lowerTabKey),
                () -> focus.showLowerAndFocus(LowerTab.SESSION, parts.actingLower().transcript().canvas()));
        cmd("view.approvals", "Approvals", key(KeyEvent.VK_2, lowerTabKey),
                () -> focus.showLowerAndFocus(LowerTab.APPROVALS, parts.actingLower().inbox().component(),
                        parts.actingLower().inbox()::focusFirst));
        cmd("view.terminal", "Terminal", key(KeyEvent.VK_3, lowerTabKey), () -> {
            focus.showLower();
            deps.intents().dispatch(new Intent.SelectLowerTab(LowerTab.TERMINAL));
            Edt.later(() -> parts.actingLower().terminals().focusShown(deps.state().get()));
        });
        cmd("view.results", "Results", key(KeyEvent.VK_4, lowerTabKey),
                () -> focus.showLowerAndFocus(LowerTab.RESULTS,
                        parts.actingLower().results().grid().table()));
        // ⌘⌥1–4 as well: macOS Mission Control takes ⌃1–⌃4 when its desktop shortcuts are on
        final String[] lowerTabs = {"view.session", "view.approvals", "view.terminal", "view.results"};
        for (int i = 0; i < lowerTabs.length; i++) {
            final String target = lowerTabs[i];
            cmd(target + ".alt", actions.get(target).label() + " tab", key(KeyEvent.VK_1 + i, shortcut | ALT),
                    () -> actions.run(target));
        }
        cmd("view.nextTab", "Next tab", key(KeyEvent.VK_TAB, CTRL), () -> parts.actingLower().selectRelative(1));
        cmd("view.previousTab", "Previous tab", key(KeyEvent.VK_TAB, CTRL | SHIFT),
                () -> parts.actingLower().selectRelative(-1));
        cmd("view.closeLower", "Close the view in front", key(KeyEvent.VK_W, shortcut | SHIFT),
                () -> deps.intents().dispatch(new Intent.CloseView(parts.actingLower().selectedView())),
                () -> parts.actingLower().selectedView() >= 0);
        cmd("panel.next", "Next panel", key(KeyEvent.VK_CLOSE_BRACKET, shortcut | SHIFT),
                () -> workspace.selectRelative(1));
        cmd("panel.previous", "Previous panel", key(KeyEvent.VK_OPEN_BRACKET, shortcut | SHIFT),
                () -> workspace.selectRelative(-1));
        for (int i = 1; i <= 9; i++) {
            final int n = i;
            cmd("panel." + i, "Go to panel " + i, key(KeyEvent.VK_0 + i, shortcut), () -> goToPanel(n));
        }
        cmd("view.zoomIn", "Zoom in", key(KeyEvent.VK_EQUALS, shortcut), () -> zoom(1),
                () -> focus.capability(Zoomable.class) != null);
        cmd("view.zoomOut", "Zoom out", key(KeyEvent.VK_MINUS, shortcut), () -> zoom(-1),
                () -> focus.capability(Zoomable.class) != null);
        cmd("view.zoomReset", "Reset zoom", key(KeyEvent.VK_0, shortcut), () -> {
            final Zoomable z = focus.capability(Zoomable.class);
            if (z != null) {
                z.resetZoom();
            }
        }, () -> focus.capability(Zoomable.class) != null);
        cmd("view.notices", "Recent notices", null, () -> parts.status().showHistory());
        // help
        cmd("help.tutorial", "Tutorial", null, help::showTutorial, () -> deps.home() != null);
        // ⌘/ stays the editor's comment toggle; ⌘⇧/ is the Mac's Help key
        cmd("help.keys", "Keyboard shortcuts", key(KeyEvent.VK_SLASH, shortcut | SHIFT), help::showKeys);
        cmd("help.markdown", "Markdown sheet", null, help::showMarkdownSheet);
        cmd("help.log", "Show the log", null, help::showLog, () -> deps.logDir() != null);
        cmd("help.cdbLog", "Show cdb's log", null, () -> help.showLog(deps.server()), () -> deps.server() != null);
        cmd("help.dataRoot", "Reveal comando folder", null, () -> help.reveal(deps.home()), () -> deps.home() != null);
        // the themes, from the swatch beside New panel: a ground and its tint chosen together, each with its swatch
        // (Menus), the one chosen ticked (record 103)
        for (final NamedTheme t : NamedTheme.values()) {
            cmd(t.commandId(), t.label, null, () -> ui.themeChosen(t));
            actions.choice(t.commandId(), () -> NamedTheme.chosen().orElse(null) == t);
        }
        // on macOS the application menu owns ⌘Q and calls the quit handler; a second binding would quit twice
        final boolean mac = Platform.isMac();
        cmd("app.about", "About comando", null, help::showAbout);
        cmd("app.quit", "Quit comando", mac ? null : key(KeyEvent.VK_Q, shortcut), quit::quit);
    }

    /** Rewrite, as the session's menu: as Compact (a stopped session starts for it), and a panel text to rewrite. */
    static boolean canRewrite(final SessionState x, final String text) {
        return SessionBar.canCompact(x) && !text.isBlank();
    }

    /** Remove…, as the session's menu: not while the session's checkpoint runs (record 130). */
    static boolean canRemove(final SessionState x) {
        return !x.isCheckpointing();
    }

    /**
     * Why a checkpoint threshold typed as {@code answer} is refused, in the words of its notice; empty for a whole
     * percentage from {@link Reflection#MIN_PERCENT} to 100, a {@code %} after it allowed.
     */
    static Optional<String> thresholdRefusal(final String answer) {
        final String typed = answer.strip();
        if (!PERCENT.matcher(typed).matches()) {
            return Optional.of("Checkpoint threshold kept: " + typed + " is not a whole percentage");
        }
        final int percent = thresholdOf(typed);
        if (percent < Reflection.MIN_PERCENT || percent > 100) {
            return Optional.of("Checkpoint threshold kept: " + typed + " is outside " + Reflection.MIN_PERCENT
                    + " to 100; every session checkpoints, at " + Reflection.MIN_PERCENT
                    + "% of its window at the earliest");
        }
        return Optional.empty();
    }

    /**
     * The percentage typed as {@code answer}, digits with a {@code %} after them allowed; more than three digits read
     * as the largest {@code int}, so that it is outside every range.
     */
    static int thresholdOf(final String answer) {
        final Matcher m = PERCENT.matcher(answer.strip());
        if (!m.matches()) {
            throw new IllegalArgumentException("not a whole percentage [answer=" + answer + ']');
        }
        final String digits = m.group(1);
        return digits.length() > 3 ? Integer.MAX_VALUE : Integer.parseInt(digits);
    }

    private static KeyStroke key(final int code, final int modifiers) {
        return KeyStroke.getKeyStroke(code, modifiers);
    }

    private void cmd(final String id, final String label, final KeyStroke key, final Runnable run) {
        actions.register(Command.of(id, label, Menus.icon(id), key, "", run));
    }

    private void cmd(final String id, final String label, final KeyStroke key, final Runnable run,
            final BooleanSupplier enabled) {
        actions.register(Command.of(id, label, Menus.icon(id), key, "", run, enabled));
    }

    /** An Edit command: runs the focused component's own action for {@code key}; enabled when it has one. */
    private void edit(final String id, final String label, final KeyStroke key) {
        cmd(id, label, key, () -> Keys.forward(editTarget(), key, true), () -> Keys.forward(editTarget(), key, false));
    }

    /**
     * What an Edit command acts on: the text of the comparison window while it has the keyboard, since macOS's menu bar
     * takes the command's key before that window sees it; else of the window the user is in.
     */
    private Component editTarget() {
        final Component c = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        return c != null && parts.diffWindow().holds(c) ? c : focus.focusOwnerInFrame();
    }

    /** The text selected where the keyboard is, when it is one line; a search has no use for more. */
    private String selectedLine() {
        final String selected = focus.focusOwnerInFrame() instanceof JTextComponent t ? t.getSelectedText() : null;
        return selected == null || selected.indexOf('\n') >= 0 ? "" : selected;
    }

    // ---- what the commands do

    private PanelId focusedId() {
        return deps.state().get().focused();
    }

    /** The panel that has the keyboard, in the main tabs or on the right side; else the focused one. */
    private PanelId keyboardPanel() {
        final Component c = focus.focusOwnerInFrame();
        if (c != null && SwingUtilities.getAncestorOfClass(EditorPanel.class, c) instanceof EditorPanel p
                && deps.state().get().panel(p.panel().id()).isPresent()) {
            return p.panel().id();
        }
        return focusedId();
    }

    /** ⌘{@code n}: the {@code n}th panel, the main tabs' first, then the right side's, takes the keyboard. */
    private void goToPanel(final int n) {
        final EditorPanel p = parts.workspace().numbered(n);
        if (p != null) {
            deps.intents().dispatch(new Intent.FocusPanel(p.panel().id()));
            // the focused panel asked for again renders nothing new: its tab comes forward here, over a side view
            if (parts.workspace().bringForward(p.panel().id())) {
                layout.revealSidePane();
            }
            focus.focusOnceShown(p.focusTarget());
            parts.floats().raise("");
        }
    }

    /**
     * The preview tab or the Search view has the keyboard: F7 and ⇧F7 walk the search's hits; the comparison window
     * keeps its own F7, which macOS's menu bar would otherwise take first.
     */
    private boolean onHits() {
        final Component owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        if (owner != null && parts.diffWindow().holds(owner)) {
            return false;
        }
        final AppState s = deps.state().get();
        final long view = focus.focusedView();
        if (view >= 0) {
            return s.view(view).map(v -> v.spec() instanceof ViewSpec.Search).orElse(false);
        }
        final Component c = focus.focusOwnerInFrame();
        return c != null && SwingUtilities.getAncestorOfClass(EditorPanel.class, c) instanceof EditorPanel p
                && s.panel(p.panel().id()).map(PanelState::preview).orElse(false);
    }

    /**
     * F7 or ⇧F7, {@code by} 1 or -1: the search's next or previous hit where there are hits, else the focused
     * component's own binding for {@code key}, as the Changes view's next or previous file; run only when
     * {@code run}. False when neither has it, so the key reaches the comparison window, whose F7 is its root's.
     */
    private boolean hitOrOwn(final int by, final KeyStroke key, final boolean run) {
        if (onHits()) {
            if (run) {
                parts.searchHub().step(by);
            }
            return true;
        }
        return Keys.forward(editTarget(), key, run);
    }

    private Optional<SessionState> focusedSession() {
        final AppState s = deps.state().get();
        return s.session(s.focusedPanel().session());
    }

    private Optional<ConnectionState> focusedConnection() {
        final AppState s = deps.state().get();
        return s.connection(s.focusedPanel().connection());
    }

    private boolean canStop() {
        final AppState s = deps.state().get();
        return s.runOf(s.focused()).map(r -> r.status().isActive()).orElse(false)
                || focusedSession().map(SessionState::isBusy).orElse(false);
    }

    private boolean hasRun() {
        final AppState s = deps.state().get();
        return s.runOf(s.focused()).isPresent();
    }

    /** Runs the editor's selection or the block under the caret. */
    private void run(final Target target) {
        final EditorPanel p = parts.workspace().focused();
        if (p != null) {
            p.runSelection(target);
        }
    }

    /**
     * Opens the Changes view of every folder's repository in the side pane; closes it when it shows them all, widens
     * it when it shows one.
     */
    private void toggleChanges() {
        final Optional<ViewState> open = deps.state().get().views().stream()
                .filter(v -> v.spec() instanceof ViewSpec.Changes).findFirst();
        if (open.isPresent() && open.get().spec() instanceof final ViewSpec.Changes changes
                && changes.root().isEmpty()) {
            deps.intents().dispatch(new Intent.CloseView(open.get().id()));
        } else {
            layout.revealSidePane();
            showInMain(new Intent.ShowView("", ViewSpec.Changes.TITLE, new ViewSpec.Changes(), Placement.SIDE));
        }
    }

    /** Opens the Files written view in the side pane (record 143); closes it when it is open. */
    private void toggleDeliverables() {
        final Optional<ViewState> open = deps.state().get().views().stream()
                .filter(v -> v.spec() instanceof ViewSpec.Deliverables).findFirst();
        if (open.isPresent()) {
            deps.intents().dispatch(new Intent.CloseView(open.get().id()));
        } else {
            layout.revealSidePane();
            showInMain(new Intent.ShowView("", ViewSpec.Deliverables.TITLE, new ViewSpec.Deliverables(),
                    Placement.SIDE));
        }
    }

    /**
     * Opens the Search view in the side pane with the keyboard in its field, the selection, when it is one line, as its
     * text; a view open already takes the keyboard, and one that has it closes, as ⌘K does the Changes view.
     */
    private void toggleSearch() {
        final Optional<ViewState> open = deps.state().get().views().stream()
                .filter(v -> v.spec() instanceof ViewSpec.Search).findFirst();
        if (open.isPresent() && focus.focusedView() == open.get().id()) {
            deps.intents().dispatch(new Intent.CloseView(open.get().id()));
            return;
        }
        // the selection is read before the side pane moves the keyboard
        final String selection = selectedLine();
        parts.floats().toMain();
        layout.revealSidePane();
        if (open.isPresent()) {
            // a view shown again with the same spec renders nothing new, so its tab is brought forward here, where the
            // user moved it
            if (open.get().placement() == Placement.LOWER) {
                deps.intents().dispatch(new Intent.SelectLowerTab(LowerTab.view(open.get().id())));
            } else {
                parts.side().front(open.get().id());
            }
        } else {
            deps.intents().dispatch(new Intent.ShowView("", ViewSpec.Search.TITLE, new ViewSpec.Search(),
                    Placement.SIDE));
        }
        parts.searchHub().ask(selection);
    }

    /** Asks for Gradle tasks, naming the build they run in; the last ones are remembered across restarts. */
    private void runGradle() {
        final String dir = focusedSession().map(x -> Labels.shortPath(x.spec().workDir()))
                .orElse("the session's directory");
        final String tasks = (String) JOptionPane.showInputDialog(parts.actingFrame(),
                Plain.text("Tasks and options, run in " + dir + ":"),
                "Run Gradle", JOptionPane.PLAIN_MESSAGE, null, null, windowLayout.gradleTasks());
        if (tasks != null && !tasks.isBlank()) {
            windowLayout.gradleTasks(tasks.strip());
            deps.intents().dispatch(new Intent.RunGradle(focusedId(), tasks.strip()));
        }
    }

    /**
     * Asks for the share of a session's context window, in percent, at which the session falls due and its turn end
     * runs its checkpoint, then {@code /compact} (record 129): from {@link Reflection#MIN_PERCENT} to 100;
     * anything else is refused with the reason and the threshold kept. Kept across restarts; a session started from
     * then on is told who checkpoints it.
     */
    private void checkpointThreshold() {
        final String answer = (String) JOptionPane.showInputDialog(parts.actingFrame(),
                Plain.text("Share of a session's context window, in percent, at which it falls due and a turn's end "
                        + "runs its checkpoint, "
                        + "then /compact; " + Reflection.MIN_PERCENT + " to 100:"),
                "Checkpoint threshold", JOptionPane.PLAIN_MESSAGE, null, null,
                Integer.toString(windowLayout.checkpointThreshold()));
        if (answer == null || answer.isBlank()) {
            return;
        }
        final Optional<String> refused = thresholdRefusal(answer);
        if (refused.isPresent()) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, refused.get(), false));
            return;
        }
        final int percent = thresholdOf(answer);
        ui.checkpointThresholdChosen(percent);
        deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, "Checkpoint, then /compact, at " + percent
                + "% of a session's context window", false));
    }

    /**
     * Has the focused panel's session rewrite the panel's whole text as a professional Markdown document, as the
     * session's menu does ({@link EditorPanel#polishPrompt}).
     */
    private void rewritePanel() {
        final PanelState p = deps.state().get().focusedPanel();
        final String text = focusedText();
        if (!text.isBlank()) {
            deps.intents()
                    .dispatch(new Intent.RunText(p.id(), EditorPanel.polishPrompt(p.title(), text), Target.CLAUDE));
        }
    }

    /** The focused panel's text; empty before its editor exists. */
    private String focusedText() {
        final EditorPanel p = parts.workspace().focused();
        return p == null ? "" : p.editor().text();
    }

    /** Types the editor's selection, or the line under the caret, into the panel's shell and runs it. */
    private void runInTerminal() {
        final EditorPanel p = parts.workspace().focused();
        if (p == null) {
            return;
        }
        String text = p.editor().area().getSelectedText();
        if (text == null || text.isBlank()) {
            final JTextArea area = p.editor().area();
            try {
                final int line = area.getLineOfOffset(area.getCaretPosition());
                text = area.getText(area.getLineStartOffset(line),
                        area.getLineEndOffset(line) - area.getLineStartOffset(line));
            } catch (final BadLocationException _) {
                return;
            }
        }
        final String command = text.strip();
        if (command.isEmpty()) {
            return;
        }
        deps.intents().dispatch(new Intent.SelectLowerTab(LowerTab.TERMINAL));
        Edt.later(() -> {
            // the posted send may run before the render that creates the panel's terminal: render it here first
            final TerminalTabs tabs = parts.actingLower().terminals();
            tabs.render(deps.state().get(), true);
            final TerminalWidget t = tabs.focused();
            if (t != null) {
                t.send(command + "\n");
            }
        });
    }

    private void zoom(final int steps) {
        final Zoomable z = focus.capability(Zoomable.class);
        if (z != null) {
            z.zoom(steps);
        }
    }

    /** Asks for one of {@code names}; nothing happens when there are none or the user cancels. */
    private void choose(final String title, final List<String> names, final Consumer<String> chosen) {
        if (names.isEmpty()) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "Nothing to choose: add one first", false));
            return;
        }
        // names can come from stored conversations: shown guarded, mapped back to the real name
        final List<String> shown = names.stream().map(Plain::text).toList();
        final Object pick = JOptionPane.showInputDialog(parts.actingFrame(), title, title, JOptionPane.PLAIN_MESSAGE,
                null, shown.toArray(), shown.getFirst());
        if (pick != null) {
            chosen.accept(names.get(shown.indexOf(pick.toString())));
        }
    }

    // ---- the focused panel's results

    /**
     * Puts the focused panel's last result in the editor as a fenced block, to send with a prompt: the selected
     * rows when the grid has a selection, else the first 50 rows; the error when the run failed.
     */
    private void insertLastResult() {
        final AppState s = deps.state().get();
        final SqlRun run = s.runOf(s.focused()).orElse(null);
        final EditorPanel p = parts.workspace().focused();
        // its session runs its checkpoint: the panel takes no text from the user meanwhile (record 130)
        if (p == null || p.locked()) {
            return;
        }
        if (!p.editable()) {
            files.refuseReadOnly();
            return;
        }
        if (run == null) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "The panel has no result to attach", false));
            return;
        }
        final ResultView r = parts.actingLower().results().shown();
        String block;
        if (run.status() == RunStatus.FAILED) {
            block = Attachments.error(run.sql(), run.error());
        } else if (r == null) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "The panel's run returned no rows", false));
            return;
        } else {
            block = Attachments.rows(run.sql(), r, selectedResultRows(r));
        }
        p.editor().append(block);
        p.editor().requestFocus();
    }

    /** The grid's selected rows as result rows, in the order shown, at most 500; empty when nothing is selected. */
    private int[] selectedResultRows(final ResultView r) {
        return Arrays.stream(parts.actingLower().results().grid().selectedSourceRows())
                .filter(i -> i >= 0 && i < r.rowCount()).limit(500).toArray();
    }

    /**
     * Plots the focused panel's last result: the first time or numeric column as x, the other numeric ones as series.
     */
    private void plotLastResult() {
        try {
            final ViewSpec.Plot plot = ResultViews.plot(parts.actingLower().results().shown());
            showInMain(new Intent.ShowView("", "plot · " + deps.state().get().focusedPanel().title(), plot,
                    Placement.LOWER));
        } catch (final IllegalArgumentException e) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, e.getMessage(), false));
        }
    }

    /** Re-runs the focused panel's last query every N seconds, N asked for, and plots each result again. */
    private void plotLive() {
        final AppState s = deps.state().get();
        final SqlRun run = s.runOf(s.focused()).orElse(null);
        if (run == null) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "Run the query to plot first", false));
            return;
        }
        ViewSpec.Plot plot;
        try {
            plot = ResultViews.plot(parts.actingLower().results().shown());
        } catch (final IllegalArgumentException e) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, e.getMessage(), false));
            return;
        }
        final String every = (String) JOptionPane.showInputDialog(parts.actingFrame(),
                "Re-run the query and refresh the plot every N seconds:",
                "Live plot", JOptionPane.PLAIN_MESSAGE, null, null, "5");
        if (every == null) {
            return;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(every.strip());
        } catch (final NumberFormatException _) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "Not a number of seconds: " + every, false));
            return;
        }
        if (seconds < 1 || seconds > LivePlots.MAX_SECONDS) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN,
                    "Refresh every 1 to " + LivePlots.MAX_SECONDS + " seconds", false));
            return;
        }
        final String title = "live · " + s.focusedPanel().title();
        parts.livePlots().start(s.focused(), run.sql(), title, seconds);
        // the plot checked before the dialog: a run that ended while it was open is plotted by the first refresh
        showInMain(new Intent.ShowView("", title, plot, Placement.LOWER));
    }

    /** Copies the focused panel's last result into its own tab, which later runs do not replace. */
    private void keepResult() {
        final ResultView r = parts.actingLower().results().shown();
        final AppState s = deps.state().get();
        final SqlRun run = s.runOf(s.focused()).orElse(null);
        if (r == null || run == null) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, "The panel has no result to keep", false));
            return;
        }
        final String sql = run.sql().replace('\n', ' ').strip();
        final String title = "result · " + Clip.keepStart(sql, 41) + " #" + run.requestId();
        showInMain(new Intent.ShowView("", title, ResultViews.table(r), Placement.LOWER));
    }

    /** Shows a view the user asked for, from a floating window too, which shows none: they are taken to it. */
    private void showInMain(final Intent.ShowView view) {
        parts.floats().toMain();
        deps.intents().dispatch(view);
    }
}
