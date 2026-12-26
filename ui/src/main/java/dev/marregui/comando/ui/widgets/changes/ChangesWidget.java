package dev.marregui.comando.ui.widgets.changes;

import java.awt.Color;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JTree;
import javax.swing.KeyStroke;
import javax.swing.event.TreeExpansionEvent;
import javax.swing.event.TreeExpansionListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.Widget;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Copyable;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.tree.TreeView;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

/**
 * What the folder tabs' (Kit, Brain) git repositories hold that their last commits do not, as IDEs show
 * it before a commit: a row per repository with its branch and its count (one repository only, or one folder of it,
 * when the view says so), then up
 * to three groups, Changed, Untracked and Removed, each by folder (a chain of folders holding only one folder is one
 * row), its files named in git's colour for how they changed. A double click or Enter on a file compares it with its
 * {@code HEAD} version side by side; the menu of the selection rolls back every file in it, or under a folder in it, to
 * {@code HEAD}, or moves them to the Trash, after one question; moving the selection moves a comparison already shown
 * to the file selected. The view follows the repositories as they are read: every row is open but those the user
 * closed, known by their folders' path so a chain of folders that splits or joins stays as the user left it, and the
 * file selected stays selected.
 */
public final class ChangesWidget implements Widget<ViewSpec.Changes>, Copyable {

    /** What the view shows when the folder tabs' folders hold no git repository. */
    static final String NO_REPOS = "No git repository in the sidebar's folders";
    /** What a view of one repository shows while that repository is not among those read. */
    static final String NOT_WATCHED = "Not read as a git repository: ";
    /** The three groups of a repository's row, in this order: what changed, what is new and untracked, what went. */
    static final String CHANGED = "Changed";
    static final String UNTRACKED = "Untracked";
    static final String REMOVED = "Removed";
    static final String CLEAN = "no changes";
    /** Rows looked at, at most, for new folders to open after a read. */
    private static final int MAX_ROWS_OPENED = 3_000;
    private static final String LINK = "change:";

    private final TreeView tree = new TreeView();
    private final IntentSink intents;
    private final RepoChanges changes;
    private final Consumer<Path> openFile;
    private final Actions actions;
    private final ResourceActions.Questions questions;
    private final Runnable unlisten;
    private final Map<String, Target> targets = new HashMap<>();
    /** The rows the user closed, by {@link #key}: every other row is open. */
    private final Set<String> closed = new HashSet<>();

    /** Which repositories, and which folder of one, the view shows. */
    private ViewSpec.Changes scope = new ViewSpec.Changes();
    private boolean built;
    /** True while a read is shown: the selection it restores is not the user's move. */
    private boolean rendering;

    public ChangesWidget(final WidgetContext context, final RepoChanges changes, final Consumer<Path> openFile) {
        this(context, changes, openFile, Actions.of(context.intents()), ResourceActions.Questions.MODAL);
    }

    /** With what rolling back and removing do, and the question asked first; tests answer it. */
    public ChangesWidget(
            final WidgetContext context,
            final RepoChanges changes,
            final Consumer<Path> openFile,
            final Actions actions,
            final ResourceActions.Questions questions
    ) {
        this.intents = context.intents();
        this.changes = changes;
        this.openFile = openFile;
        this.actions = actions;
        this.questions = questions;
        tree.tree().setRootVisible(false);
        tree.tree().getAccessibleContext().setAccessibleName(ViewSpec.Changes.TITLE);
        tree.icons(this::icon);
        tree.colors(this::color);
        tree.onActivate(n -> compare(n, ChangeAsk.OPEN));
        tree.onMenu(this::menu);
        // as the comparison window's F7 walks one file's differences, the view's walks the files; the comparison shown
        // follows the selection
        ChangeEditor.bind(tree.tree(), KeyStroke.getKeyStroke(KeyEvent.VK_F7, 0), "nextChange", () -> stepFile(1));
        ChangeEditor.bind(tree.tree(), KeyStroke.getKeyStroke(KeyEvent.VK_F7, InputEvent.SHIFT_DOWN_MASK),
                "previousChange",
                () -> stepFile(-1));
        tree.tree().addTreeSelectionListener(_ -> {
            if (!rendering && tree.tree().getSelectionCount() == 1) {
                compare(tree.selected(), ChangeAsk.FOLLOW);
            }
        });
        tree.tree().addTreeExpansionListener(new TreeExpansionListener() {
            @Override
            public void treeExpanded(final TreeExpansionEvent e) {
                if (!rendering) {
                    closed.remove(key(e.getPath()));
                }
            }

            @Override
            public void treeCollapsed(final TreeExpansionEvent e) {
                if (!rendering) {
                    closed.add(key(e.getPath()));
                }
            }
        });
        Capabilities.mark(tree.component(), this);
        unlisten = changes.listen(this::refresh);
        refresh();
    }

    @Override
    public JComponent component() {
        return tree.component();
    }

    @Override
    public void render(final ViewSpec.Changes view) {
        scope = view;
        refresh();
    }

    @Override
    public void unmount() {
        unlisten.run();
    }

    @Override
    public String copyText() {
        return tree.copyText();
    }

    /** True once a tree is built: its root is a node, so the copy holds at least its label. */
    @Override
    public boolean canCopy() {
        return built;
    }

    TreeView tree() {
        return tree;
    }

    /**
     * A row's key: the labels below the root joined by '/', so a chain of folders shown as one row ("a/b/c") and the
     * same folders shown apart ("a/b", then "c") have the same key.
     */
    static String key(final TreePath p) {
        final StringBuilder out = new StringBuilder();
        for (int i = 1; i < p.getPathCount(); i++) {
            if (((DefaultMutableTreeNode) p.getPathComponent(i)).getUserObject() instanceof ViewSpec.TreeNode n) {
                out.append(i > 1 ? "/" : "").append(n.label());
            }
        }
        return out.toString();
    }

    /**
     * The rows of {@code repos}; each file's row is linked to its change in {@code targets}. A repository's row is
     * named after its folder, or after its path when two watched repositories share a name.
     */
    static ViewSpec.TreeNode build(final List<RepoStatus> repos, final Map<String, Target> targets) {
        return build(repos, new ViewSpec.Changes(), targets);
    }

    /**
     * The rows of what {@code scope} asks for: every repository, or the one at its root, called its name, with only the
     * changes inside its folder when it names one.
     */
    static ViewSpec.TreeNode build(
            final List<RepoStatus> repos,
            final ViewSpec.Changes scope,
            final Map<String, Target> targets
    ) {
        if (scope.root().isEmpty()) {
            return all(repos, targets);
        }
        targets.clear();
        final Path top = Path.of(scope.root()).toAbsolutePath().normalize();
        for (final RepoStatus r : repos) {
            if (Path.of(r.root()).toAbsolutePath().normalize().equals(top)) {
                final RepoStatus shown = scope.folder().isEmpty() ? r
                        : new RepoStatus(r.root(), r.branch(), RepoChanges.changesIn(r, scope.folder()), r.truncated(),
                                r.error(), r.head());
                final String label = scope.name().isEmpty() ? r.name() : scope.name();
                return new ViewSpec.TreeNode("Changes", "", List.of(repo(shown, label, targets)));
            }
        }
        return new ViewSpec.TreeNode("Changes", "", List.of(note(NOT_WATCHED + Labels.shortPath(scope.root()))));
    }

    /** {@code list} as folders and files, folders first; a folder holding only one folder joins it in one row. */
    static List<ViewSpec.TreeNode> folders(
            final String root,
            final List<RepoStatus.FileChange> list,
            final Map<String, Target> targets
    ) {
        final Dir top = new Dir();
        for (final RepoStatus.FileChange c : list) {
            final String[] parts = c.path().split("/");
            Dir d = top;
            d.count++;
            for (int i = 0; i < parts.length - 1; i++) {
                d = d.dirs.computeIfAbsent(parts[i], _ -> new Dir());
                d.count++;
            }
            d.files.put(parts[parts.length - 1], c);
        }
        return nodes(root, top, targets);
    }

    /**
     * The menu of {@code n}, right-clicked inside the selection: a file alone compares or opens; any selection rolls
     * back or removes its files, a folder's, a group's or a repository's row standing for every file under it.
     */
    JPopupMenu menuFor(final ViewSpec.TreeNode n) {
        final JPopupMenu menu = new JPopupMenu();
        final Target t = targets.get(n.link());
        final List<Target> chosen = chosen();
        if (t != null && chosen.size() <= 1) {
            menu.add(IconMenus.item("Compare with HEAD", "diff", () -> compare(n, ChangeAsk.OPEN)));
            if (t.change().kind() != RepoStatus.Kind.DELETED) {
                menu.add(IconMenus.item("Open in a panel", "text",
                        () -> openFile.accept(Path.of(t.root()).resolve(t.change().path()))));
            }
        }
        if (chosen.isEmpty()) {
            return menu;
        }
        if (menu.getComponentCount() > 0) {
            menu.addSeparator();
        }
        menu.add(IconMenus.item("Roll back " + what(chosen) + " to HEAD…", "rollback", () -> rollBack(chosen)));
        final List<Target> removable = chosen.stream()
                .filter(x -> x.change().kind() != RepoStatus.Kind.DELETED).toList();
        final JMenuItem trash = IconMenus.item(
                removable.isEmpty() ? "Move to the Trash…" : "Move " + what(removable) + " to the Trash…", "trash",
                () -> remove(removable));
        trash.setEnabled(!removable.isEmpty());
        menu.add(trash);
        return menu;
    }

    /** The selection's files: each file's row, and every file under a selected folder, group or repository row. */
    List<Target> chosen() {
        final TreePath[] selected = tree.tree().getSelectionPaths();
        final Set<Target> out = new LinkedHashSet<>();
        for (final TreePath p : selected == null ? new TreePath[0] : selected) {
            if (((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof ViewSpec.TreeNode n) {
                collect(n, out);
            }
        }
        return List.copyOf(out);
    }

    private static ViewSpec.TreeNode all(final List<RepoStatus> repos, final Map<String, Target> targets) {
        targets.clear();
        final Map<String, Integer> names = new HashMap<>();
        repos.forEach(r -> names.merge(r.name(), 1, Integer::sum));
        final List<ViewSpec.TreeNode> rows = new ArrayList<>(repos.size());
        for (final RepoStatus r : repos) {
            final String label = names.get(r.name()) > 1 ? Labels.shortPath(r.root()) : r.name();
            rows.add(repo(r, label, targets));
        }
        return new ViewSpec.TreeNode("Changes", "", rows.isEmpty() ? List.of(note(NO_REPOS)) : rows);
    }

    private static ViewSpec.TreeNode repo(final RepoStatus r, final String label, final Map<String, Target> targets) {
        if (!r.error().isEmpty()) {
            return new ViewSpec.TreeNode(label, Labels.shortPath(r.root()),
                    List.of(note("✗ cannot be read: " + r.error())));
        }
        final List<RepoStatus.FileChange> untracked = r.changes().stream()
                .filter(c -> c.kind() == RepoStatus.Kind.UNTRACKED).toList();
        final List<RepoStatus.FileChange> removed = r.changes().stream()
                .filter(c -> c.kind() == RepoStatus.Kind.DELETED).toList();
        final List<RepoStatus.FileChange> changed = r.changes().stream()
                .filter(c -> c.kind() != RepoStatus.Kind.UNTRACKED && c.kind() != RepoStatus.Kind.DELETED).toList();
        final List<ViewSpec.TreeNode> kids = new ArrayList<>(4);
        if (!changed.isEmpty()) {
            kids.add(new ViewSpec.TreeNode(CHANGED, files(changed.size()), folders(r.root(), changed, targets)));
        }
        if (!untracked.isEmpty()) {
            kids.add(new ViewSpec.TreeNode(UNTRACKED, files(untracked.size()), folders(r.root(), untracked, targets)));
        }
        if (!removed.isEmpty()) {
            kids.add(new ViewSpec.TreeNode(REMOVED, files(removed.size()), folders(r.root(), removed, targets)));
        }
        if (r.truncated()) {
            kids.add(new ViewSpec.TreeNode(ViewSpec.TreeNode.MORE, "more changes than the view shows", List.of()));
        }
        final String count = r.changes().isEmpty() ? CLEAN
                : r.changes().size() + (r.truncated() ? "+" : "") + (r.changes().size() == 1 ? " change" : " changes");
        final String detail = (r.branch().isEmpty() ? "" : r.branch() + " · ") + count;
        return new ViewSpec.TreeNode(label, detail, kids);
    }

    private static String files(final int n) {
        return n == 1 ? "1 file" : n + " files";
    }

    private static ViewSpec.TreeNode note(final String text) {
        return new ViewSpec.TreeNode(text, "", List.of());
    }

    private static List<ViewSpec.TreeNode> nodes(final String root, final Dir dir, final Map<String, Target> targets) {
        final List<ViewSpec.TreeNode> out = new ArrayList<>(dir.dirs.size() + dir.files.size());
        for (final Map.Entry<String, Dir> e : dir.dirs.entrySet()) {
            final StringBuilder label = new StringBuilder(e.getKey());
            Dir d = e.getValue();
            while (d.files.isEmpty() && d.dirs.size() == 1) {
                final Map.Entry<String, Dir> only = d.dirs.firstEntry();
                label.append('/').append(only.getKey());
                d = only.getValue();
            }
            out.add(new ViewSpec.TreeNode(label.toString(), files(d.count), nodes(root, d, targets)));
        }
        for (final Map.Entry<String, RepoStatus.FileChange> e : dir.files.entrySet()) {
            final RepoStatus.FileChange c = e.getValue();
            // the kind is part of the link: after git rm --cached one path is both deleted and untracked
            final String link = LINK + root + '\n' + c.kind() + '\n' + c.path();
            targets.put(link, new Target(root, c));
            final String detail = RepoChanges.describe(c.kind()) + (c.from().isEmpty() ? "" : " from " + c.from());
            out.add(new ViewSpec.TreeNode(e.getKey(), detail, link, List.of()));
        }
        return out;
    }

    private static String what(final List<Target> files) {
        return files.size() == 1 ? Path.of(files.getFirst().change().path()).getFileName().toString()
                : files.size() + " files";
    }

    private static Map<String, List<Target>> byRoot(final List<Target> files) {
        final Map<String, List<Target>> out = new LinkedHashMap<>();
        files.forEach(f -> out.computeIfAbsent(f.root(), _ -> new ArrayList<>()).add(f));
        return out;
    }

    private void refresh() {
        final ViewSpec.TreeNode selected = tree.selected();
        final String selectedLink = selected == null ? "" : selected.link();
        final ViewSpec.TreeNode root = build(changes.repos(), scope, targets);
        rendering = true;
        try {
            if (built) {
                tree.update(root);
            } else {
                built = true;
                tree.setRoot(root, 1);
            }
            openAllButClosed();
            if (targets.containsKey(selectedLink)
                    && (tree.selected() == null || !tree.selected().link().equals(selectedLink))) {
                reselect(selectedLink);
            }
        } finally {
            rendering = false;
        }
    }

    /**
     * Selects the first file's row shown after the selection, {@code by} 1, or before it, -1, past the rows of
     * repositories, groups and folders; with nothing selected, the first file or the last. Past the last file or the
     * first the selection stays, as the comparison window's F7 stays on the last difference.
     */
    private void stepFile(final int by) {
        final JTree t = tree.tree();
        // -1 with nothing selected
        final int from = by > 0 ? t.getMaxSelectionRow() : t.getMinSelectionRow();
        int row = from >= 0 || by > 0 ? from : t.getRowCount();
        for (row += by; row >= 0 && row < t.getRowCount(); row += by) {
            final Object shown = ((DefaultMutableTreeNode) t.getPathForRow(row).getLastPathComponent()).getUserObject();
            if (shown instanceof ViewSpec.TreeNode n && targets.containsKey(n.link())) {
                t.setSelectionRow(row);
                t.scrollRowToVisible(row);
                return;
            }
        }
    }

    /** Opens every row the user has not closed, so a new repository, group or folder shows its files. */
    private void openAllButClosed() {
        for (int i = 0; i < tree.tree().getRowCount() && i < MAX_ROWS_OPENED; i++) {
            final TreePath p = tree.tree().getPathForRow(i);
            if (!((DefaultMutableTreeNode) p.getLastPathComponent()).isLeaf() && !tree.tree().isExpanded(p)
                    && !closed.contains(key(p))) {
                tree.tree().expandRow(i);
            }
        }
    }

    /** Selects the file row linked {@code link}, when it shows: a folder chain that split or joined moved it. */
    private void reselect(final String link) {
        for (int i = 0; i < tree.tree().getRowCount(); i++) {
            final TreePath p = tree.tree().getPathForRow(i);
            if (((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof ViewSpec.TreeNode n
                    && n.link().equals(link)) {
                tree.tree().setSelectionPath(p);
                return;
            }
        }
    }

    private Icon icon(final ViewSpec.TreeNode n) {
        if (targets.containsKey(n.link())) {
            return Icons.get("file");
        }
        if (n.children().isEmpty()) {
            return null;
        }
        return Icons.get(switch (n.label()) {
            case CHANGED -> "changes-modified";
            case UNTRACKED -> "changes-untracked";
            case REMOVED -> "changes-removed";
            default -> "folder";
        });
    }

    private Color color(final DefaultMutableTreeNode node) {
        return node.getUserObject() instanceof ViewSpec.TreeNode n && targets.get(n.link()) instanceof Target t
                ? RepoChanges.color(t.change().kind()) : null;
    }

    /** Compares the file of row {@code n} with its {@code HEAD} version; a row that is not a file's does nothing. */
    private void compare(final ViewSpec.TreeNode n, final ChangeAsk ask) {
        final Target t = n == null ? null : targets.get(n.link());
        if (t != null) {
            intents.dispatch(new Intent.OpenChange(t.root(), t.change(), ask));
        }
    }

    private void menu(final ViewSpec.TreeNode n, final MouseEvent e) {
        final JPopupMenu menu = menuFor(n);
        if (menu.getComponentCount() > 0) {
            menu.show(e.getComponent(), e.getX(), e.getY());
        }
    }

    private void collect(final ViewSpec.TreeNode n, final Set<Target> out) {
        final Target t = targets.get(n.link());
        if (t != null) {
            out.add(t);
        }
        n.children().forEach(c -> collect(c, out));
    }

    private void rollBack(final List<Target> files) {
        final String text = "Roll back " + what(files)
                + " to HEAD? The versions you have go to the Trash, and so do files HEAD does not have.";
        if (questions.ask(tree.tree(), text, "Roll back", new Object[] {"Roll back", "Cancel"}) != 0) {
            return;
        }
        byRoot(files).forEach((root, list) -> actions.rollBack(root, list.stream().map(Target::change).toList()));
    }

    private void remove(final List<Target> files) {
        final String text = "Move " + what(files) + " to the Trash? " + (files.size() == 1 ? "It" : "They")
                + " can be put back from there.";
        if (questions.ask(tree.tree(), text, "Remove", new Object[] {"Move to Trash", "Cancel"}) != 0) {
            return;
        }
        byRoot(files).forEach((root, list) -> actions.remove(root, list.stream().map(x -> x.change().path()).toList()));
    }

    /** A file's row: its repository and its change. */
    record Target(String root, RepoStatus.FileChange change) {
    }

    /** What rolling back and removing files does; the window that shows one of them drops its edits first. */
    public interface Actions {
        /** The intents, as is. */
        static Actions of(final IntentSink intents) {
            return new Actions() {
                @Override
                public void rollBack(final String root, final List<RepoStatus.FileChange> changes) {
                    intents.dispatch(new Intent.RollBack(root, changes));
                }

                @Override
                public void remove(final String root, final List<String> paths) {
                    intents.dispatch(new Intent.RemoveFiles(root, paths));
                }
            };
        }

        void rollBack(String root, List<RepoStatus.FileChange> changes);

        void remove(String root, List<String> paths);
    }

    /** A folder of the tree being built: its subfolders and its files, each by name. */
    private static final class Dir {
        final TreeMap<String, Dir> dirs = new TreeMap<>();
        final TreeMap<String, RepoStatus.FileChange> files = new TreeMap<>();
        int count;
    }
}
