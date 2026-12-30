package dev.marregui.comando.ui.panels.files;

import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.tree.TreeView;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

/**
 * What the Files tab's rows do when asked: a node's context menu and its items, a file or the jobs' row activated,
 * and a top-level row's changes shown on a double click.
 */
final class FilesMenu {

    private final IntentSink intents;
    private final Consumer<Path> open;
    /** Opens a file in a panel in its editor, rather than rendered. */
    private final Consumer<Path> editFile;
    private final ResourceActions.Questions questions;
    private final FolderRows rows;
    /** The git repositories of the open folders, as last read. */
    private final RepoChanges changes;
    /** The tree in front: the filter's while it has text, else the folders'. */
    private final Supplier<TreeView> shown;
    /** The kit's jobs as last read. */
    private final Supplier<KitJobs> jobs;
    /** Where the words beside a row go. */
    private final Supplier<FilesTab.Tell> tell;

    /** Opens the kit jobs' window; set by {@link #onJobs}. */
    private Runnable configureJobs = () -> {
    };
    /** Brings the scheduler to the manifest: applies what it has not taken yet; set by {@link #onJobs}. */
    private Runnable applyJobs = () -> {
    };
    /** Adds the items of the window that shows a file to its menu; set by {@link #onFileMenu}. */
    private BiConsumer<Path, JPopupMenu> fileMenu = (_, _) -> {
    };
    /** Adds the window's own items to a folder row's menu: the brain's backup, or the kit's backup and upgrade. */
    private BiConsumer<FolderRoot, JPopupMenu> folderMenu = (_, _) -> {
    };
    /** Runs a confirmed move to the Trash of the paths it gets; set by {@link #onTrash}. */
    private BiConsumer<List<Path>, Runnable> beforeTrash = (_, move) -> move.run();

    FilesMenu(
            final IntentSink intents,
            final Consumer<Path> open,
            final Consumer<Path> editFile,
            final ResourceActions.Questions questions,
            final FolderRows rows,
            final RepoChanges changes,
            final Supplier<TreeView> shown,
            final Supplier<KitJobs> jobs,
            final Supplier<FilesTab.Tell> tell
    ) {
        this.intents = intents;
        this.open = open;
        this.editFile = editFile;
        this.questions = questions;
        this.rows = rows;
        this.changes = changes;
        this.shown = shown;
        this.jobs = jobs;
        this.tell = tell;
    }

    /** Where a word about {@code row} goes: under its start. */
    static Point below(final TreeView t, final TreePath row) {
        final Rectangle r = t.tree().getPathBounds(row);
        return r == null ? new Point(0, 0) : new Point(r.x + 16, r.y + r.height);
    }

    /** What the jobs' row and its menu do: open the jobs' editing window; apply what the scheduler has not taken. */
    void onJobs(final Runnable configure, final Runnable apply) {
        configureJobs = configure;
        applyJobs = apply;
    }

    /** See {@link FilesTab#onFileMenu}. */
    void onFileMenu(final BiConsumer<Path, JPopupMenu> extra) {
        fileMenu = extra;
    }

    /** What a top-level row's menu gains from the window, after its own items. */
    void onFolderMenu(final BiConsumer<FolderRoot, JPopupMenu> extra) {
        folderMenu = extra;
    }

    /** See {@link FilesTab#onTrash}. */
    void onTrash(final BiConsumer<List<Path>, Runnable> before) {
        beforeTrash = before;
    }

    /**
     * The context menu of {@code n}, selected in the tree in front: a file's opens it rendered or as its text, says
     * which window shows it and, when it changed, compares it with {@code HEAD}; a folder row's opens its index file; a
     * top-level row's shows the changes inside it and gains the window's items for it, the backup (record 118); any
     * other node has none. In a deletable folder, a file's or a subfolder's menu also moves the selection to the Trash.
     */
    JPopupMenu menuFor(final ViewSpec.TreeNode n) {
        final JPopupMenu menu = new JPopupMenu();
        final TreePath at = shown.get().tree().getSelectionPath();
        if (FolderRows.isJobs(n)) {
            menu.add(IconMenus.item(FilesTab.CONFIGURE_JOBS, "kit", configureJobs));
            final JMenuItem apply = IconMenus.item(FilesTab.APPLY_JOBS, "refresh", applyJobs);
            apply.setEnabled(jobs.get().pending() && jobs.get().running().isEmpty());
            menu.add(apply);
        } else if (n.link().startsWith(SourceLinks.SCHEME)) {
            final Path file = Path.of(SourceLinks.path(n.link()));
            menu.add(IconMenus.item("Open in a panel", "text", () -> open.accept(file)));
            fileMenu.accept(file, menu);
            menu.add(IconMenus.item("Edit in a panel", "edit", () -> editFile.accept(file)));
            addCompare(menu, file);
            addTrash(menu);
        } else if (entry(n)) {
            addTrash(menu);
        } else if (selectedFolder() != null && at != null && rows.rowFolder(n).equals(Optional.of(selectedFolder()))) {
            final FolderRoot f = selectedFolder();
            // asked for by name: a missing index says so in the status bar, as any file that cannot be opened
            f.indexFile().ifPresent(index ->
                    menu.add(IconMenus.item("Open " + f.index(), "index", () -> open.accept(index))));
            if (FolderRows.isTopPath(at.getPath())) {
                addChanges(menu, at);
                folderMenu.accept(f, menu);
            }
        }
        return menu;
    }

    /**
     * The selection as entries of one deletable folder, with their full paths; empty when anything selected is not
     * such an entry, so the Trash item acts on the whole selection or is not offered.
     */
    Optional<Map.Entry<FolderRoot, List<Path>>> trashable() {
        final TreePath[] selected = shown.get().tree().getSelectionPaths();
        if (selected == null || selected.length == 0) {
            return Optional.empty();
        }
        FolderRoot folder = null;
        final List<Path> paths = new ArrayList<>(selected.length);
        for (final TreePath p : selected) {
            final Optional<FolderRoot> f = rows.folderOf(p);
            if (f.isEmpty() || !f.get().deletable() || folder != null && !folder.equals(f.get())
                    || !(((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject()
                            instanceof ViewSpec.TreeNode n)
                    || p.getPathCount() <= FilesTab.ROW + 1 || rows.isFolderRow(p)
                    || n.label().equals(ViewSpec.TreeNode.MORE) || n.label().startsWith("✗ ")
                    || !(n.link().startsWith(SourceLinks.SCHEME) || !n.children().isEmpty() || !n.detail().isEmpty())) {
                return Optional.empty();
            }
            folder = f.get();
            paths.add(FolderRows.pathOf(folder, p, rows.folderIndex(p.getPath()), n));
        }
        return Optional.of(Map.entry(folder, List.copyOf(paths)));
    }

    /** A node activated (a double click, Enter): the jobs' row opens their window, a file opens in a panel. */
    void activate(final ViewSpec.TreeNode n) {
        if (FolderRows.isJobs(n)) {
            configureJobs.run();
        } else if (n.link().startsWith(SourceLinks.SCHEME)) {
            open.accept(Path.of(SourceLinks.path(n.link())));
        }
    }

    /** Shows {@code n}'s context menu where {@code e} happened, when it has any item. */
    void menu(final ViewSpec.TreeNode n, final MouseEvent e) {
        final JPopupMenu menu = menuFor(n);
        if (menu.getComponentCount() > 0) {
            menu.show(e.getComponent(), e.getX(), e.getY());
        }
    }

    /**
     * A folder's row double-clicked: the Changes view of what the repository holding it has changed inside it, all of
     * it when the row is the repository's top folder, when there is any; else a word beside the row that there is none.
     */
    void openChanges(final TreeView t, final TreePath row) {
        final String title = FolderRows.title(row);
        final Optional<Path> folder = rows.folderPath((DefaultMutableTreeNode) row.getLastPathComponent())
                .map(p -> p.toAbsolutePath().normalize());
        final Optional<RepoStatus> repo = folder.flatMap(changes::repoOf);
        if (repo.isEmpty()) {
            tell.get().tell(t.tree(), below(t, row), "No changes to see in " + title + ": no git repository holds it");
            return;
        }
        final RepoStatus r = repo.get();
        final String inside = RepoMarks.inside(r, folder.get());
        if (!r.error().isEmpty()) {
            tell.get().tell(t.tree(), below(t, row), title + " cannot be read: " + r.error());
        } else if (RepoChanges.changesIn(r, inside).isEmpty()) {
            tell.get().tell(t.tree(), below(t, row), "No changes to see in " + title
                    + (inside.isEmpty() ? ": its working tree matches HEAD" : ": it matches HEAD"));
        } else {
            showChanges(r, inside, title);
        }
    }

    /**
     * The Changes view of {@code repo} inside {@code folder} (relative to its top folder; empty for all of it), its row
     * called {@code name}; the view keeps its one title, so it replaces the one shown.
     */
    private void showChanges(final RepoStatus repo, final String folder, final String name) {
        intents.dispatch(new Intent.ShowView("", ViewSpec.Changes.TITLE,
                new ViewSpec.Changes(repo.root(), folder, name), Placement.SIDE));
    }

    /** The folder whose row is selected in the tree in front, or null. */
    private FolderRoot selectedFolder() {
        final TreePath p = shown.get().tree().getSelectionPath();
        return p == null ? null : rows.nodeFolder(p.getLastPathComponent()).orElse(null);
    }

    /** Shows the changes inside the folder at {@code at}, of the repository holding it; says so when there are none. */
    private void addChanges(final JPopupMenu menu, final TreePath at) {
        if (at == null) {
            return;
        }
        final Optional<Path> folder = rows.folderPath((DefaultMutableTreeNode) at.getLastPathComponent());
        final Optional<RepoStatus> repo = folder.flatMap(changes::repoOf);
        if (repo.isEmpty() || !repo.get().error().isEmpty()) {
            return;
        }
        final String title = FolderRows.title(at);
        final String inside = RepoMarks.inside(repo.get(), folder.get());
        final JMenuItem item = changes.holdsChanges(folder.get())
                ? IconMenus.item("Show changes in " + title, "diff", () -> showChanges(repo.get(), inside, title))
                : IconMenus.item("No changes in " + title, "diff", () -> {
                });
        item.setEnabled(changes.holdsChanges(folder.get()));
        menu.add(item);
    }

    /** Compares {@code file} with its {@code HEAD} version when it differs from it. */
    private void addCompare(final JPopupMenu menu, final Path file) {
        changes.repoOf(file).ifPresent(repo -> {
            final String inside = Path.of(repo.root()).toAbsolutePath().normalize()
                    .relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
            repo.changes().stream().filter(c -> c.path().equals(inside)).findFirst().ifPresent(c ->
                    menu.add(IconMenus.item("Compare with HEAD", "diff",
                            () -> intents.dispatch(new Intent.OpenChange(repo.root(), c, ChangeAsk.OPEN)))));
        });
    }

    /** Whether {@code n} is a file or a subfolder, not a folder's row, a placeholder or a note such as "more…". */
    private boolean entry(final ViewSpec.TreeNode n) {
        final TreePath p = shown.get().tree().getSelectionPath();
        return p != null && p.getPathCount() > FilesTab.ROW + 1 && !rows.isFolderRow(p) && !FolderRows.isJobs(n)
                && !n.label().equals(ViewSpec.TreeNode.MORE) && !n.label().startsWith("✗ ")
                && (n.link().startsWith(SourceLinks.SCHEME) || !n.children().isEmpty() || !n.detail().isEmpty());
    }

    private void addTrash(final JPopupMenu menu) {
        trashable().ifPresent(t -> {
            final List<Path> paths = t.getValue();
            final String what = paths.size() == 1 ? paths.getFirst().getFileName().toString()
                    : paths.size() + " entries";
            menu.addSeparator();
            menu.add(IconMenus.item("Move " + what + " to the Trash…", "trash",
                    () -> moveToTrash(t.getKey(), paths)));
        });
    }

    /** Asks, naming what goes, then moves it to the Trash. */
    private void moveToTrash(final FolderRoot folder, final List<Path> paths) {
        final List<String> names = paths.stream().map(p -> Path.of(folder.path()).relativize(p).toString()).toList();
        final String shownNames = names.size() <= 5 ? String.join(", ", names)
                : String.join(", ", names.subList(0, 5)) + " and " + (names.size() - 5) + " more";
        final String text = "Move " + (names.size() == 1 ? names.getFirst()
                : names.size() + " entries (" + shownNames + ")")
                + " to the Trash? They can be put back from there."
                + (folder.listedIn().isEmpty() ? "" : " Their own lines in " + folder.listedIn() + " are taken out.");
        final Object[] options = {"Move to Trash", "Cancel"};
        if (questions.ask(shown.get().tree(), Plain.text(text), "Move to the Trash", options) == 0) {
            beforeTrash.accept(paths, () -> intents.dispatch(
                    new Intent.DeleteFiles(folder.name(), paths.stream().map(Path::toString).toList())));
        }
    }
}
