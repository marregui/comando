package dev.marregui.comando.ui.shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.JFrame;
import javax.swing.JOptionPane;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.FileView;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Exportable;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.FileChoosers;
import dev.marregui.comando.ui.kit.desktop.FileSearch;
import dev.marregui.comando.ui.kit.text.HitMarks;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.lower.TerminalTabs;
import dev.marregui.comando.ui.widgets.terminal.TerminalWidget;

/**
 * A panel's file and the panel itself: files opened in a panel or the side pane, a panel saved, closed, reopened, a
 * view exported. EDT only, unless a method says otherwise.
 */
final class PanelFiles {

    private static final System.Logger LOG = System.getLogger(PanelFiles.class.getName());

    private final ComandoUi.Dependencies deps;
    private final ShellParts parts;
    private final FocusRouter focus;
    private final LayoutKeeper layout;
    private final WindowLayout windowLayout;
    private final OpenedFiles openedFiles;
    /** Asks for a render of the state, coalesced. */
    private final Runnable render;
    /** The kit's day index, regenerated before it shows. */
    private final IndexFirst dayIndex;
    /** Files whose opening is under way, so a second click does not open them twice. */
    private final Set<Path> openingFiles = new HashSet<>();
    /** The panels whose close is being checked or asked about. */
    private final Set<PanelId> closingPanels = new HashSet<>();
    /** Previews asked to stay while their file is read: each arrives as a tab that stays, previewed since or not. */
    private final Set<Path> pinOnArrival = new HashSet<>();
    /** Where a file being read goes once its panel is added, by file: the partition or a floating window. */
    private final Map<Path, Function<PanelId, Intent>> placeOnArrival = new HashMap<>();
    /** The file asked for the preview tab last, until its read answers; null when none is being read. */
    private Path previewing;
    /** What {@link #previewing} marks as it arrives: the latest hit asked for it, with the keyboard when asked. */
    private HitMarks previewMarks = HitMarks.NONE;
    private boolean previewKeyboard;

    PanelFiles(final ComandoUi.Dependencies deps, final ShellParts parts, final FocusRouter focus,
            final LayoutKeeper layout, final WindowLayout windowLayout,
            final OpenedFiles openedFiles, final Runnable render, final IndexFirst dayIndex) {
        this.deps = deps;
        this.parts = parts;
        this.focus = focus;
        this.layout = layout;
        this.windowLayout = windowLayout;
        this.openedFiles = openedFiles;
        this.render = render;
        this.dayIndex = dayIndex;
    }

    /**
     * Opens a file in a new panel bound to it, or brings forward the panel that has it. The check and the read run
     * off the EDT; a file that is binary or over {@link OpenFiles#MAX_PANEL_BYTES} goes to the side pane, read as
     * {@link FileView} reads it (a binary file said to be one, a file over {@link FileView#MAX_BYTES} refused).
     */
    void openFile(final Path chosen) {
        openFile(chosen, null);
    }

    /** {@link #openFile(Path)} at a gesture of the user's: the window the file shows in comes to the front. */
    void openAndRaise(final Path chosen) {
        parts.floats().raise(panelOf(chosen.toAbsolutePath().normalize()).map(PanelState::window).orElse(""));
        openFile(chosen);
    }

    /**
     * {@link #openFile(Path)} in the floating window {@code window} (record 205); a panel that has the file open
     * comes forward where it is.
     */
    void openInWindow(final Path chosen, final String window) {
        panelOf(chosen.toAbsolutePath().normalize()).ifPresent(p -> parts.floats().raise(p.window()));
        openFile(chosen, id -> new Intent.FloatPanel(id, window));
    }

    /** {@link #openInWindow} for a link followed there: in the main tabs when that window closed meanwhile. */
    void openLinked(final Path chosen, final String window) {
        panelOf(chosen.toAbsolutePath().normalize()).ifPresent(p -> parts.floats().raise(p.window()));
        openFile(chosen, id -> panelsIn(window).isEmpty() ? new Intent.FocusPanel(id)
                : new Intent.FloatPanel(id, window));
    }

    /**
     * Shows {@code chosen} in the preview tab, {@code marks} marked (record 141): a panel that holds the file shows
     * them and comes forward; else the file opens as the preview, which replaces the one before, once its read
     * answers; a file previewed meanwhile wins. {@code takeKeyboard} gives the panel the keyboard, else it stays where
     * it is. The check and the read run off the EDT.
     */
    void previewFile(final Path chosen, final HitMarks marks, final boolean takeKeyboard) {
        final Path file = chosen.toAbsolutePath().normalize();
        final Optional<PanelState> open = panelOf(file);
        if (open.isPresent()) {
            previewing = null;
            showHits(open.get().id(), marks, takeKeyboard);
            deps.intents().dispatch(new Intent.FocusPanel(open.get().id()));
            bringForward(open.get().id());
            parts.floats().raise(open.get().window());
            return;
        }
        // a later hit in the file being read: it arrives with that hit's marks, read once
        final boolean reading = file.equals(previewing);
        previewing = file;
        previewMarks = marks;
        previewKeyboard = takeKeyboard;
        if (reading) {
            return;
        }
        final FocusOrigins.Origin from = focus.originNow();
        UiErrands.start("preview-file", () -> {
            if (!OpenFiles.isText(file)) {
                // a search finds text only: a file that turned binary or grew since shows as other such files do
                Edt.later(() -> {
                    if (file.equals(previewing)) {
                        previewing = null;
                        openFile(file);
                    }
                });
                return;
            }
            final PanelId id = PanelId.random();
            deps.texts().open(id, file).whenComplete((opened, failure) -> Edt.later(() -> {
                if (failure == null) {
                    arrived(id, file, opened, from);
                    return;
                }
                pinOnArrival.remove(file);
                if (file.equals(previewing)) {
                    previewing = null;
                    previewMarks = HitMarks.NONE;
                    readFailed(file, failure);
                }
            }));
        });
    }

    /**
     * Keeps the preview tab of {@code chosen} as a tab that stays, with the keyboard in it (record 141); a preview
     * still being read is kept as it arrives, and a file not previewed opens as {@link #openFile} opens it.
     */
    void pinFile(final Path chosen) {
        final Path file = chosen.toAbsolutePath().normalize();
        final Optional<PanelState> open = panelOf(file);
        if (open.isPresent()) {
            if (open.get().preview()) {
                deps.intents().dispatch(new Intent.PinPanel(open.get().id()));
            }
            deps.intents().dispatch(new Intent.FocusPanel(open.get().id()));
            final EditorPanel p = parts.workspace().panel(open.get().id());
            if (p != null) {
                focus.focusOnceShown(p.focusTarget());
            }
            parts.floats().raise(open.get().window());
        } else if (file.equals(previewing)) {
            pinOnArrival.add(file);
        } else {
            openFile(file);
        }
    }

    /**
     * A file a session or a link names, opened as the sidebar opens it, or shown in the side pane, a video in the lower
     * panel; a page without a line opens in a panel, rendered. Any thread.
     */
    void showFile(final String session, final String path, final String baseDir, final int line) {
        showFile(session, path, baseDir, line, this::openFile, () -> { });
    }

    /**
     * {@link #showFile} for a link followed in {@code window}, the main one when empty, where its panel opens; what
     * shows in the main window, a refusal too, takes the user there.
     */
    void showLinked(final Intent.OpenFile link, final String window) {
        final String workDir = deps.state().get().session(link.session()).map(x -> x.spec().workDir()).orElse("");
        showFile(link.session(), link.path(), workDir, link.line(),
                window.isEmpty() ? this::openAndRaise : p -> openLinked(p, window), parts.floats()::toMainAfterRead);
    }

    /** Files ▸ Open file…: a file chosen anywhere, starting in the panels' folder. */
    void openSpec() {
        final Optional<Path> folder = deps.texts().folder();
        if (folder.isPresent()) {
            FileChoosers.open(parts.actingFrame(), "Open a file in a panel", folder.get())
                    .ifPresent(this::openAndRaise);
        }
    }

    /**
     * Opens the most recently closed tab again: a panel of comando's own, still closed, comes back with its text and
     * bindings; a document opens on its file again. A panel removed since is skipped.
     */
    void reopenPanel() {
        // a closed panel comes back in the main window
        parts.floats().raise("");
        final Workspace workspace = parts.workspace();
        while (workspace.hasClosed()) {
            final Workspace.ClosedPanel c = workspace.popClosed().orElseThrow();
            if (!c.document()) {
                if (deps.state().get().closedPanel(c.id()).isPresent()) {
                    deps.intents().dispatch(new Intent.ReopenPanel(c.id()));
                    return;
                }
            } else if (c.file() != null) {
                openFile(c.file(), c.side() ? id -> new Intent.PlacePanel(id, true) : null);
                return;
            }
        }
    }

    /** Panels save as they change; ⌘S saves now and says so, for the habit. */
    void savePanel() {
        final EditorPanel p = parts.workspace().focused();
        if (p != null) {
            final String title = p.panel().title();
            deps.texts().changed(p.panel().id(), p.editor().text());
            deps.texts().saveNow().thenAccept(error -> deps.intents().dispatch(error == null
                    ? new Intent.Notify(Notice.Level.INFO, "Saved " + title + " (panels also save as you type)", false)
                    : Intent.Notify.logged(LOG, Notice.Level.ERROR, "Cannot save the panels: " + error, null)));
        }
    }

    /**
     * Closes a panel; asks first when its shell runs a job in front, which closing would end. The job is looked up off
     * the EDT, so the close happens, or the question opens, once the check answers.
     */
    void closePanel(final PanelId id) {
        // the last panel of the main tabs is never closed: the reducer says so, with nothing asked first
        final AppState s = deps.state().get();
        if (s.panel(id).filter(PanelState::inMainTabs).isPresent()
                && s.panels().stream().filter(PanelState::inMainTabs).count() == 1) {
            deps.intents().dispatch(new Intent.ClosePanel(id));
            return;
        }
        if (!closingPanels.add(id)) {
            return; // a second close while its check runs or its question is open: that one answers it
        }
        parts.lower().terminals().checkJobs(List.of(id), jobs -> {
            try {
                answerClose(id, jobs.get(id));
            } finally {
                closingPanels.remove(id);
            }
        });
    }

    /**
     * Closes every panel of the floating window {@code window}, and so the window; asks once first when their shells
     * run programs, which closing would end.
     */
    void closeWindow(final String window) {
        final List<PanelId> ids = panelsIn(window);
        if (!Collections.disjoint(closingPanels, ids)) {
            return; // a close of one of them is being checked or asked about
        }
        closingPanels.addAll(ids);
        parts.lower().terminals().checkJobs(ids, jobs -> {
            try {
                final List<String> work = deps.state().get().panels().stream()
                        .filter(p -> p.window().equals(window) && jobs.get(p.id()) != null)
                        .map(p -> TerminalTabs.jobLine(jobs.get(p.id()), p.title())).toList();
                if (work.isEmpty() || confirm(parts.floats().frame(window), "Close the window?",
                        QuitFlow.question("Closing the window ends", work), "Close window")) {
                    // a tab that came while the question was open was not asked about: it stays, and so does its window
                    panelsIn(window).stream().filter(ids::contains)
                            .forEach(id -> deps.intents().dispatch(new Intent.ClosePanel(id)));
                }
            } finally {
                ids.forEach(closingPanels::remove);
            }
        });
    }

    /** A yes-or-no question with the action named on the button; Cancel is the default. */
    static boolean confirm(final JFrame frame, final String title, final String message, final String action) {
        final Object[] options = {action, "Cancel"};
        return JOptionPane.showOptionDialog(frame, Plain.text(message), title, JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE,
                null, options, options[1]) == 0;
    }

    /** The panel in front shows a log, which is read-only: says that nothing was written. */
    void refuseReadOnly() {
        deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN,
                "The panel shows a log, which is read-only; nothing was written", false));
    }

    /** Exports the view the user means to a file chosen in the folder of the last export. */
    void export() {
        final Exportable e = focus.capability(Exportable.class);
        if (e == null) {
            return;
        }
        final Path dir = windowLayout.exportDir();
        Capabilities.export(parts.actingFrame(), e, dir, (file, error) -> {
            if (error == null) {
                windowLayout.exportDir(file.toAbsolutePath().getParent());
                deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, "Exported to " + file, false));
            } else {
                deps.intents().dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                        "Cannot export to " + file + ": " + error, null));
            }
        });
    }

    private void showFile(final String session, final String path, final String baseDir, final int line,
            final Consumer<Path> inPanel, final Runnable toMain) {
        UiErrands.start("show-file", () -> {
            try {
                final Path p = located(session, path, baseDir);
                // a file named without a line opens as the sidebar opens it: in a panel, or its panel comes forward;
                // a binary or large one, and one at a line, show in the side pane (record 111)
                if (line <= 0 && Files.isRegularFile(p) && OpenFiles.isText(p)) {
                    Edt.run(() -> inPanel.accept(p));
                    return;
                }
                final FileView file = dayIndex.index().open(p, line,
                        why -> deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, why, false)));
                // a file opens on the user's click only: it shows even in a side pane the user hid earlier, and even
                // when it replaces the same file's view in place
                Edt.run(() -> {
                    toMain.run();
                    if (file.placement() == Placement.SIDE) {
                        layout.revealSidePane();
                    }
                    openedFiles.add(p);
                    deps.intents().dispatch(new Intent.ShowView(session, file.title(), file.spec(), file.placement()));
                    render.run();
                    // a video opened on purpose shows, also over a document that hides the lower area while it reads
                    if (file.placement() == Placement.LOWER) {
                        layout.lowerFor(parts.mainState(deps.state().get()), true);
                    }
                });
            } catch (final IOException | RuntimeException e) {
                // a path that is no path (a NUL in it) is told like a file that cannot be read
                Edt.run(toMain);
                final String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                deps.intents()
                        .dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR, "Cannot open " + path + ": " + why, e));
            }
        });
    }

    /** {@link #openFile(Path)}, the panel then moved by {@code place}; null leaves it in the main tabs. */
    private void openFile(final Path chosen, final Function<PanelId, Intent> place) {
        final Path file = chosen.toAbsolutePath().normalize();
        openedFiles.add(file);
        // what the file opens from, read now, at the request: closing it gives the keyboard back there (record 112)
        final FocusOrigins.Origin from = focus.originNow();
        // the kit's day index is regenerated first: a panel then loads the new text once, never the old text first
        dayIndex.open(file, () -> openRead(file, place, from));
    }

    /** {@link #openFile(Path, Function)} once {@code file} is as it opens, {@code from} read at the request. */
    private void openRead(final Path file, final Function<PanelId, Intent> place, final FocusOrigins.Origin from) {
        final Optional<PanelState> open = panelOf(file);
        if (open.isPresent()) {
            focus.opened("panel:" + open.get().id().value(), from);
            // a file opened on purpose stays: its preview tab is pinned, as IntelliJ's is (record 141)
            if (open.get().preview()) {
                deps.intents().dispatch(new Intent.PinPanel(open.get().id()));
            }
            deps.intents().dispatch(new Intent.FocusPanel(open.get().id()));
            bringForward(open.get().id());
            return;
        }
        // the file of a closed panel: the panel comes back, with its bindings
        for (final PanelState p : deps.state().get().closed()) {
            if (deps.texts().file(p.id()).map(f -> PanelTexts.samePath(f, file)).orElse(false)) {
                focus.opened("panel:" + p.id().value(), from);
                final Intent placed = place == null ? null : place.apply(p.id());
                // one that floats comes back in its window at once, never through the main tabs
                if (!(placed instanceof Intent.FloatPanel)) {
                    deps.intents().dispatch(new Intent.ReopenPanel(p.id()));
                }
                if (placed != null) {
                    deps.intents().dispatch(placed);
                }
                return;
            }
        }
        if (place != null) {
            // also while it is being read for another ask: the latest place wins
            placeOnArrival.put(file, place);
        }
        if (!openingFiles.add(file)) {
            return;
        }
        UiErrands.start("open-file", () -> {
            if (!OpenFiles.isText(file)) {
                Edt.later(() -> {
                    readEnded(file);
                    deps.intents().dispatch(new Intent.OpenFile("", file.toString(), 0));
                });
                return;
            }
            final PanelId id = PanelId.random();
            Edt.run(() -> focus.opened("panel:" + id.value(), from));
            deps.texts().open(id, file).thenAccept(opened -> {
                switch (opened.kind()) {
                    case BOUND -> {
                        // a file elsewhere keeps its extension, so it never takes a session's or a panel's name; a file
                        // of the panels' folder is named after its panel's title, so it takes the title without .md
                        final boolean document = deps.texts().document(id);
                        final String title = document ? PanelTexts.documentTitle(file, deps.state().get()::titleTaken)
                                : PanelTexts.titleOf(file);
                        Edt.run(() -> {
                            final Function<PanelId, Intent> arrives = placeOnArrival.remove(file);
                            final Intent placed = arrives == null ? null : arrives.apply(id);
                            // one that floats is added in its window: a render between two intents would show it in
                            // the main tabs and change their front
                            if (placed instanceof Intent.FloatPanel f) {
                                deps.intents().dispatch(new Intent.AddPanel(id, title, document, false, f.window()));
                                return;
                            }
                            deps.intents().dispatch(new Intent.AddPanel(id, title, document));
                            if (placed != null) {
                                deps.intents().dispatch(placed);
                            }
                        });
                    }
                    // a click racing the first one's panel, which comes forward on its own, or one being removed
                    case ALREADY_OPEN -> Edt.later(() -> {
                        if (panelOf(file).isEmpty() && closedPanelOf(file).isEmpty()) {
                            heldByNoPanel(file);
                        }
                    });
                    case REFUSED ->
                            deps.intents().dispatch(new Intent.Notify(Notice.Level.ERROR, opened.reason(), false));
                }
            }).whenComplete((_, failure) -> {
                if (failure != null) {
                    readFailed(file, failure);
                }
                Edt.later(() -> readEnded(file));
            });
        });
    }

    /**
     * The read of {@code file} is over. One asked for in another place that no panel took there shows in the main
     * window, or the reason it does not open does: the user is taken there.
     */
    private void readEnded(final Path file) {
        openingFiles.remove(file);
        if (placeOnArrival.remove(file) != null && panelOf(file).isEmpty()) {
            parts.floats().toMainAfterRead();
        }
    }

    /** The closed panel that holds {@code file}. */
    private Optional<PanelState> closedPanelOf(final Path file) {
        return deps.state().get().closed().stream()
                .filter(p -> deps.texts().file(p.id()).map(f -> PanelTexts.samePath(f, file)).orElse(false))
                .findFirst();
    }

    /** Says why nothing opened: a panel on its way in or out still holds {@code file}, and none can come forward. */
    private void heldByNoPanel(final Path file) {
        deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN,
                file.getFileName() + " is held by a panel still opening or closing: open it again", false));
    }

    private void readFailed(final Path file, final Throwable failure) {
        // a stage after the one that failed gets the failure wrapped
        final Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        final String why = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        deps.intents().dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                "Cannot open " + file.getFileName() + ": " + why, cause));
    }

    /**
     * Brings {@code id}'s tab forward where it is, over a view the user brought forward in the partition, which then
     * shows; a focus that did not change renders nothing that would.
     */
    private void bringForward(final PanelId id) {
        if (parts.workspace().bringForward(id)) {
            layout.revealSidePane();
        }
    }

    /**
     * The read of a file to preview answered: it becomes the preview tab with the latest hit asked for it, unless
     * another file was previewed since; one asked to stay meanwhile arrives as a tab that stays either way, the
     * keyboard in it only while it is still the file asked for.
     */
    private void arrived(
            final PanelId id,
            final Path file,
            final PanelTexts.Opened opened,
            final FocusOrigins.Origin from
    ) {
        final boolean wanted = file.equals(previewing);
        final boolean pinned = pinOnArrival.remove(file);
        final HitMarks marks = wanted ? previewMarks : HitMarks.NONE;
        final boolean takeKeyboard = wanted && (previewKeyboard || pinned);
        if (wanted) {
            previewing = null;
            previewMarks = HitMarks.NONE;
        }
        switch (opened.kind()) {
            case BOUND -> {
                if (!wanted && !pinned) {
                    deps.texts().forget(id);
                    return;
                }
                final boolean document = deps.texts().document(id);
                final String title = document
                        ? PanelTexts.documentTitle(file, deps.state().get()::titleTaken)
                        : PanelTexts.titleOf(file);
                focus.opened("panel:" + id.value(), from);
                showHits(id, marks, takeKeyboard);
                deps.intents().dispatch(new Intent.AddPanel(id, title, document, !pinned));
            }
            // a panel opened the file meanwhile, or holds it closed: it shows the hits
            case ALREADY_OPEN -> {
                if (wanted || pinned) {
                    showInPanelOf(file, marks, takeKeyboard, pinned);
                }
            }
            case REFUSED -> {
                if (wanted || pinned) {
                    deps.intents().dispatch(new Intent.Notify(Notice.Level.ERROR, opened.reason(), false));
                }
            }
        }
    }

    /**
     * The panel that holds {@code file} shows {@code marks}: an open one comes forward, pinned when {@code pin}; a
     * closed one comes back; with none, a notice says so.
     */
    private void showInPanelOf(final Path file, final HitMarks marks, final boolean takeKeyboard, final boolean pin) {
        final Optional<PanelState> open = panelOf(file);
        if (open.isPresent()) {
            if (pin && open.get().preview()) {
                deps.intents().dispatch(new Intent.PinPanel(open.get().id()));
            }
            showHits(open.get().id(), marks, takeKeyboard);
            deps.intents().dispatch(new Intent.FocusPanel(open.get().id()));
            return;
        }
        final Optional<PanelState> closed = closedPanelOf(file);
        if (closed.isEmpty()) {
            heldByNoPanel(file);
            return;
        }
        showHits(closed.get().id(), marks, takeKeyboard);
        deps.intents().dispatch(new Intent.ReopenPanel(closed.get().id()));
    }

    /** The panel {@code id}, once it shows, marks {@code marks}; with the keyboard when asked. */
    private void showHits(final PanelId id, final HitMarks marks, final boolean takeKeyboard) {
        parts.workspace().whenShown(id, p -> {
            p.showHits(marks);
            if (takeKeyboard) {
                focus.focusOnceShown(p.focusTarget());
            }
        });
    }

    /** The frame of the window that holds {@code id}'s tab. */
    private JFrame frameOf(final PanelId id) {
        return parts.floats().frame(deps.state().get().panel(id).map(PanelState::window).orElse(""));
    }

    private List<PanelId> panelsIn(final String window) {
        return deps.state().get().panels().stream().filter(p -> p.window().equals(window)).map(PanelState::id).toList();
    }

    /** The open panel bound to {@code file}. */
    private Optional<PanelState> panelOf(final Path file) {
        return deps.state().get().panels().stream()
                .filter(p -> deps.texts().file(p.id()).map(f -> PanelTexts.samePath(f, file)).orElse(false))
                .findFirst();
    }

    /**
     * The file {@code path} names, read from {@code baseDir}; a relative one that is not there is looked for under
     * that folder's tree, then under the repositories of the files {@code session}'s own tool calls named, the latest
     * first, then under the folder tabs' folders (record 111). Off the EDT.
     */
    private Path located(final String session, final String path, final String baseDir) {
        final Path p = FileView.resolve(path, baseDir);
        if (Files.exists(p) || Path.of(HomeDir.expand(path)).isAbsolute()) {
            return p;
        }
        final List<Path> roots = new ArrayList<>();
        if (baseDir != null && !baseDir.isBlank()) {
            roots.add(Path.of(baseDir));
        }
        if (session != null && !session.isEmpty()) {
            roots.addAll(WorkedIn.roots(deps.transcripts().of(session), WorkedIn.MAX_ROOTS));
        }
        for (final FolderRoot f : deps.state().get().folders()) {
            roots.add(Path.of(HomeDir.expand(f.path())));
        }
        return FileSearch.bySuffix(path, roots).orElse(p);
    }

    /**
     * Asks, when the panel's shell runs {@code job}, then closes; a panel gone meanwhile is closed without a question.
     */
    private void answerClose(final PanelId id, final String job) {
        if (job != null && deps.state().get().panel(id).isPresent()) {
            final String title = deps.state().get().panel(id).map(x -> x.title()).orElse("the panel");
            final String why = job.equals(TerminalWidget.UNCHECKED_JOB)
                    ? "comando cannot tell whether the shell in its Terminal tab is running a program; closing the "
                            + "panel ends anything it runs."
                    : "The shell in its Terminal tab is running " + job + "; closing the panel ends it.";
            if (!confirm(frameOf(id), "Close " + title + "?", why, "Close panel")) {
                return;
            }
        }
        deps.intents().dispatch(new Intent.ClosePanel(id));
    }
}
