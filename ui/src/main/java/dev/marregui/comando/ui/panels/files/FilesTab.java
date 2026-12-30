package dev.marregui.comando.ui.panels.files;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.event.HierarchyEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.TreeExpansionEvent;
import javax.swing.event.TreeExpansionListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.icon.OverlayIcon;
import dev.marregui.comando.ui.kit.overlay.Balloon;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.tree.TreeView;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

/**
 * One of the sidebar's folder tabs (Kit, Brain; {@link FilesShelf} says which holds which folder), both this
 * component: the folders the tab takes of those the user configured ({@link FolderRoot}) as a navigator of their
 * folders and files. A folder in no group is a top-level row; a group is one top-level row, its name in capitals
 * (record 118): the folder itself for a group of one, such as KIT or SCRATCHPAD, else the folder holding the group's
 * folders, such as BRAIN, with only them inside it (record 152). A group's row is open when it first appears in a
 * tab that has shown and each time the tab shows again: it titles its folders, so a row the user closes opens at the
 * next showing. A hairline parts one group's row from the next. A click selects, and on a folder opens or closes it;
 * a double click (or Enter) opens a file in a panel; nothing opens a panel but a file asked for. Each kind of file has
 * its icon, and a folder's index file leads it, offered by name in its row's menu. Only the folders whose rows are
 * open are read and kept in sync ({@link Intent.WatchFolders}), so a closed folder costs nothing, and of an open one
 * only as deep as it shows: its entries, and those of each subfolder that shows, so a subfolder inside a closed one is
 * read once it is opened. The tree follows them as the tools adapter reads them, keeping what the user opened and
 * selected, and the newest day folder is open at a folder's first read. A folder's row has the icon it was configured
 * with. In a git repository, what git ignores is left out; every name has
 * one colour, red only for a file in conflict, and how a file differs from {@code HEAD} is said by the marks after the
 * names leading down to it: the rising arrow for a change, the dot for a new file (record 98). A repository's top
 * folder has git's mark on its icon and, while the repository has changes, a rising arrow after its name; hovering it
 * says its branch and what it holds uncommitted. A double click on a top-level row opens the Changes view of what the
 * repository holding it changed inside it, or says there is nothing to see, and opens or closes nothing; a top-level
 * row's menu shows those changes and, from the window, backs the brain or the kit up, as the unit they are: the folders
 * inside offer neither (record 118). A changed file's menu compares it with {@code HEAD}. Every folder lies inside
 * Claude Code's folder, the kit's or the brain's, which may lie anywhere: the tab is no browser of code repositories.
 *
 * <p>With a kit, a Jobs row is the first inside the kit's row, in the Kit tab (record 118): the kit's scheduled jobs
 * at a glance (record 117), its detail what runs next, its marks a pending change (the dot) and a failed last run
 * (the name in red); a double click or its menu opens the window that edits them, and its menu applies a change the
 * scheduler has not taken yet.
 *
 * <p>The tab has no buttons, and a file's menu opens it, rendered or as text; the folders are configured in
 * {@code folders.json}, through the windows the tab's own menu opens. In a folder configured as deletable, the menu
 * also moves the selected files and subfolders to the Trash, after asking; that is the only thing the tab writes. The
 * filter under the tree finds files and folders by name across every folder: while it has text, a second tree shows the
 * matches with the folders leading to them, and every folder is read once so the closed ones are searched too. Clearing
 * it (Esc) brings back the tree as the user left it.</p>
 *
 * <p>The tab's jobs are split among collaborators: {@link FolderRows} the tree model, {@link RepoMarks} what git
 * sees, {@link FilesMenu} what rows do when asked, {@link NameFilter} the search, {@link Reveal} the walk to a file,
 * {@link WatchedFolders} what is read; the tab holds the state they share and the trees.</p>
 */
public final class FilesTab {

    /** A git repository's top folder: its mark after its name while it has changes. */
    static final String CHANGES_ICON = "changes";
    /** After the name of a new (untracked) file and of each folder on the way down to one. */
    static final String NEW_ICON = "new-file";
    static final String NEW_TIP = "Open to reach the new files inside, which git does not track yet";
    /** On a folder on the way down to a changed file, and on the file: the trail of the rising arrow (record 97). */
    static final String CHANGED_TIP = "Open to reach the files inside that differ from the last commit";
    static final String CHANGED_FILE_TIP = "Differs from the last commit; right-click to compare with HEAD";
    /** Where a top-level row is in a node's path: under the tree's hidden root. A group's folders are one deeper. */
    static final int ROW = 1;
    /** The kit's jobs' row: its name, the link that tells it from a folder's, the group whose row it leads, icon. */
    static final String JOBS = "Jobs";
    static final String JOBS_LINK = "comando-kit-jobs:";
    static final String JOBS_GROUP = "Kit";
    static final String JOBS_ICON = "folder-jobs";
    /** What tells a group's row (BRAIN, KIT) from an entry: its folder's name follows (record 119). */
    static final String GROUP_LINK = "comando-group:";
    static final String CONFIGURE_JOBS = "Configure kit jobs";
    static final String APPLY_JOBS = "Apply pending changes";

    /** The entry an unread folder shows until its tree arrives; it also makes the row openable. */
    static final String READING = "reading…";
    /** The entry an empty folder shows. */
    static final String EMPTY = "empty";
    /** The entry the filter shows when nothing matches. */
    static final String NO_MATCH = "nothing matches";

    /** Which configured folders the tab shows, each as the tab shows it and in its order; not those of another tab. */
    private final Function<List<FolderRoot>, List<FolderRoot>> shelf;
    private final TreeView tree = new TreeView();
    private final TreeView found = new TreeView();
    private final JTextField filter = new JTextField();
    private final CardLayout cards = new CardLayout();
    private final JPanel center = new JPanel(cards);
    private final JPanel body = new JPanel(new BorderLayout());
    /** The git repositories of the open folders, as last read: their files' and folders' colours. */
    private final RepoChanges changes = new RepoChanges();
    /** The latest tree read of each folder, by name. */
    private final Map<String, ViewSpec.TreeNode> read = new HashMap<>();
    /** The folders whose latest tree was read only as deep as it showed: a closed subfolder's entries are not in it. */
    private final Set<String> partlyRead = new HashSet<>();
    /** Folders whose newest day was opened, the first time their row was open with their tree read; never again. */
    private final Set<String> dayOpened = new HashSet<>();
    /**
     * The group rows (KIT, BRAIN, SCRATCHPAD) opened since the tab last showed, by folder name: a group's row is a
     * title over its folders, so it opens when it first appears and each time the tab shows again; one the user
     * closes stays closed until then.
     */
    private final Set<String> groupsOpened = new HashSet<>();
    private final FolderRows rows = new FolderRows(changes);
    private final RepoMarks marks = new RepoMarks(changes, rows);
    private final FilesMenu menu;
    private final NameFilter search;
    private final Reveal reveal;
    private final WatchedFolders watching;

    private Tell tell = Tell.BALLOON;
    /** Whether the tab has shown: until then no group's row opens, so a tab never shown reads none of its folders. */
    private boolean shown;
    /**
     * Whether the open folders are watched: false while the tab does not show or no comando window is active (comando
     * in the background), when none is watched, so their repositories are read only as often as the closed folders'
     * and their trees not at all; true again reads them at once. True until the tab first shows: one never shown
     * (a test) is watched as it opens. A {@link #reveal} reads what it walks into whatever this says, and the watch
     * drops back when it is done.
     */
    private boolean attended = true;
    /** Whether the tab hears which window is active, from the first time it shows. */
    private boolean hearingWindows;
    /** A look at the watch is posted to follow the filter's text, after the edit under way. */
    private boolean watchPending;
    /** True while code, not the user, expands rows: a restored row neither opens its index nor changes the watch. */
    private boolean restoring;
    private boolean built;
    /** The kit's jobs as last read; {@link KitJobs#NONE} hides their row. */
    private KitJobs jobs = KitJobs.NONE;

    FilesTab(final IntentSink intents, final Consumer<Path> open, final Consumer<Path> editFile) {
        this(intents, open, editFile, ResourceActions.Questions.MODAL);
    }

    /** Every folder, its watch its own, with the question asked before entries go to the Trash; tests answer it. */
    FilesTab(
            final IntentSink intents,
            final Consumer<Path> open,
            final Consumer<Path> editFile,
            final ResourceActions.Questions questions
    ) {
        this(intents, Function.identity(), new FolderWatch(intents).part(), open, editFile, questions);
    }

    /** The folders {@code shelf} takes, read through {@code watch}. */
    public FilesTab(
            final IntentSink intents,
            final Function<List<FolderRoot>, List<FolderRoot>> shelf,
            final FolderWatch.Part watch,
            final Consumer<Path> open,
            final Consumer<Path> editFile,
            final ResourceActions.Questions questions
    ) {
        this.shelf = shelf;
        this.menu = new FilesMenu(intents, open, editFile, questions, rows, changes, this::shown, () -> jobs,
                () -> tell);
        this.search = new NameFilter(intents, rows, found, read, partlyRead);
        this.reveal = new Reveal(tree, rows, read, () -> tell, this::revealed);
        this.watching = new WatchedFolders(watch, tree, rows);
        for (final TreeView t : List.of(tree, found)) {
            t.tree().setRootVisible(false);
            t.icons(n -> {
                if (FolderRows.isGroupRow(n)) {
                    return TreeView.NO_ICON; // BRAIN, KIT: the name alone (record 119)
                }
                final String icon = rows.rowIcon(n).orElseGet(() -> FileIcons.iconName(n, rows.indexNames()));
                return icon.isEmpty() ? null : FileIcons.icon(icon);
            });
            t.colors(this::colorOf);
            // a repository's top folder: its own icon with git's mark on it, in git's colours
            t.nodeIcons(n -> FolderRows.isGroupNode(n) ? null : marks.repoAt(n).map(_ -> (Icon) new OverlayIcon(
                    FileIcons.icon(n.getUserObject() instanceof ViewSpec.TreeNode node
                            ? rows.rowIcon(node).orElse("folder") : "folder"),
                    Icons.get(Icons.GIT_BADGE))).orElse(null));
            t.tips(n -> FolderRows.isJobsNode(n) ? KitJobsText.tip(jobs) : marks.tip(n));
            t.trailing(this::marks);
            // one click opens or closes a folder; a double click on a top-level row shows its changes instead
            t.toggleOnClick(true);
            t.sidebar(t == tree ? this::header : _ -> null);
            t.tree().addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(final MouseEvent e) {
                    if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                        final TreePath p = t.tree().getPathForLocation(e.getX(), e.getY());
                        if (p != null && FolderRows.isTopPath(p.getPath())
                                && !FolderRows.isJobsNode((DefaultMutableTreeNode) p.getLastPathComponent())) {
                            t.undoClickToggle(p);
                            menu.openChanges(t, p);
                        }
                    }
                }
            });
            t.onActivate(menu::activate);
            t.onMenu(menu::menu);
            if (t.component() instanceof JScrollPane sp) {
                // unlike the sidebar's lists: a name wider than the tab scrolls into view rather than being cut at the
                // edge
                sp.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
            }
        }
        // the first row as far from the top as a row is from the separator under it (record 118)
        tree.spaceAbove();
        tree.tree().getAccessibleContext().setAccessibleName("Files");
        found.tree().getAccessibleContext().setAccessibleName("Files found");
        tree.tree().addTreeExpansionListener(new TreeExpansionListener() {
            @Override
            public void treeExpanded(final TreeExpansionEvent e) {
                if (!restoring) {
                    if (rows.isFolderRow(e.getPath())) {
                        rows.folderOf(e.getPath()).ifPresent(x -> openNewestDay(x.name()));
                    }
                    // a subfolder opened is read, with one level inside it, as its folder's tree is read
                    watchOpen(false);
                }
            }

            @Override
            public void treeCollapsed(final TreeExpansionEvent e) {
                if (!restoring) {
                    watchOpen(false);
                }
            }
        });

        filter.putClientProperty("JTextField.placeholderText", "Filter by name");
        filter.putClientProperty("JTextField.showClearButton", true);
        filter.getAccessibleContext().setAccessibleName("Filter files");
        filter.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                filterChanged();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                filterChanged();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
                filterChanged();
            }
        });
        filter.registerKeyboardAction(_ -> filter.setText(""), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_FOCUSED);

        center.add(tree.component(), "tree");
        center.add(found.component(), "found");
        final JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        bottom.add(filter, BorderLayout.CENTER);
        // the sidebar's ground (record 98); the filter a field on it, its text the names' ivory
        SidebarLook.ground(bottom);
        SidebarLook.ground(center);
        SidebarLook.ground(body);
        filter.setForeground(SidebarLook.TEXT);
        body.add(center, BorderLayout.CENTER);
        body.add(bottom, BorderLayout.SOUTH); // under the tree
        body.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                if (body.isShowing() && !hearingWindows) {
                    hearingWindows = true;
                    // the tab lives as long as the window: the listener is never removed
                    KeyboardFocusManager.getCurrentKeyboardFocusManager()
                            .addPropertyChangeListener("activeWindow", _ -> attend());
                }
                if (body.isShowing()) {
                    showing();
                }
                attend();
            }
        });
    }

    /** The tree, the filter under it. */
    public JComponent component() {
        return body;
    }

    public JTextField filter() {
        return filter;
    }

    /** Names the tab's trees for assistive technology: its tab's name, and that name with "found" for the filter's. */
    public void name(final String title) {
        tree.tree().getAccessibleContext().setAccessibleName(title);
        found.tree().getAccessibleContext().setAccessibleName(title + " found");
    }

    /**
     * How closely a folder of the tab holds {@code file}: the depth of the deepest folder holding it, so the sidebar
     * reveals a file in the tab whose folder is nearest it; -1 when no folder of the tab holds it.
     */
    public int holds(final Path file) {
        return rows.holder(file.toAbsolutePath().normalize())
                .map(f -> Path.of(f.path()).normalize().getNameCount()).orElse(-1);
    }

    /**
     * Follows the configured folders: a folder that changed or went is forgotten, and the open ones are watched again,
     * so a folder edited while open is read with its new settings at once. A folder renamed and otherwise unchanged
     * keeps its tree, and stays open when it was.
     */
    public void render(final AppState s) {
        final List<FolderRoot> now = shelf.apply(s.folders());
        if (built && now.equals(rows.folders())) {
            return;
        }
        final List<FolderRoot> before = rows.folders();
        final Set<String> nowNames = new HashSet<>(now.stream().map(FolderRoot::name).toList());
        final Set<String> renamed = new HashSet<>();
        final Set<String> reopen = new HashSet<>();
        for (final FolderRoot f : now) {
            if (before.stream().anyMatch(b -> b.name().equals(f.name()))) {
                continue;
            }
            before.stream().filter(old -> !nowNames.contains(old.name()) && old.withName(f.name()).equals(f))
                    .findFirst().ifPresent(old -> {
                        rename(old.name(), f.name());
                        renamed.add(f.name());
                        final TreePath row = folderRow(old.name());
                        if (row != null && tree.tree().isExpanded(row)) {
                            reopen.add(f.name());
                        }
                    });
        }
        final List<FolderRoot> allBefore = rows.all();
        rows.set(now);
        final Set<String> keep = new HashSet<>(renamed);
        rows.all().stream().filter(allBefore::contains).forEach(f -> keep.add(f.name()));
        read.keySet().retainAll(keep);
        partlyRead.retainAll(keep);
        dayOpened.retainAll(keep);
        groupsOpened.retainAll(keep);
        search.retain(keep);
        rebuild();
        restoring = true;
        try {
            for (final String name : reopen) {
                final TreePath row = folderRow(name);
                if (row != null) {
                    tree.tree().expandPath(row);
                }
            }
        } finally {
            restoring = false;
        }
        watchOpen(true);
        if (searching()) {
            search.readUnread(watching::open);
            search.refilter(filter.getText(), true, jobs);
        }
    }

    /**
     * Shows {@code file} in the tree (record 119): the filter cleared, every row and folder on its way opened, whether
     * the user closed them or they were never read, and the file selected and scrolled into view. A folder not read yet
     * is read first, and the walk goes on when its tree arrives. Says beside the tree when no folder of the tab shows
     * the file. Opens no panel.
     */
    public void reveal(final Path file) {
        if (searching()) {
            filter.setText("");
        }
        reveal.start(file.toAbsolutePath().normalize());
        if (!attended) {
            // the folders already open are read too: the walk may go down one of them
            watchOpen(false);
        }
        reveal.next();
    }

    /**
     * A folder as read; a later read keeps the tree as the user left it. A tree read with settings that are no longer
     * the folder's, or of a folder no longer configured, is ignored.
     */
    public void show(final FolderRoot folder, final ViewSpec.TreeNode folderTree) {
        final List<FolderRoot> taken = shelf.apply(List.of(folder));
        if (taken.isEmpty() || !rows.folders().contains(taken.getFirst())) {
            return;
        }
        final String name = folder.name();
        final boolean same = folderTree.equals(read.put(name, folderTree));
        if (partial(folderTree)) {
            partlyRead.add(name);
        } else {
            partlyRead.remove(name);
        }
        search.arrived(name);
        if (!same) { // read again with nothing changed: the rows are already these
            rebuild();
        }
        openNewestDay(name);
        reveal.next();
        if (searching()) {
            search.refilter(filter.getText(), false, jobs);
        }
        // a subfolder the rebuild could not open again is no longer read
        watchOpen(false);
    }

    /** The open folders' git repositories as read: the marks of changed and new files and of the folders above them. */
    public void showRepos(final List<RepoStatus> repos) {
        final List<RepoStatus> before = changes.repos();
        final List<String> heads = before.stream().map(RepoStatus::head).toList();
        changes.set(repos);
        if (changes.repos() != before) {
            if (!changes.repos().stream().map(RepoStatus::head).toList().equals(heads)) {
                rebuild(); // a group's row names its repository's commit
            }
            remark();
        }
    }

    /**
     * The kit at {@code dir} and its newest release when newer than the one checked out ("" when none): the kit's row
     * says it after its commit (record 119).
     */
    public void kitRelease(final Path dir, final String newer) {
        final String now = dir == null ? "" : dir.toAbsolutePath().normalize() + "\n" + newer;
        if (!now.equals(rows.kitRelease())) {
            rows.kitRelease(now);
            rebuild();
        }
    }

    /** The files the user opens from now on, and those opened before: a new file among them is marked no more. */
    public void watchOpened(final OpenedFiles files) {
        marks.listen(files, this::remark);
        remark();
    }

    /**
     * The kit's jobs as read: their row shows, follows the kit's folders, and says what runs next, what failed and what
     * waits; {@link KitJobs#NONE} takes it away.
     */
    public void showJobs(final KitJobs now) {
        if (now.equals(jobs)) {
            return;
        }
        final boolean changedRows = now.read() != jobs.read()
                || !KitJobsText.detail(now).equals(KitJobsText.detail(jobs));
        jobs = now;
        if (changedRows) {
            rebuild();
        }
        tree.rowsChanged();
    }

    /** What the jobs' row and its menu do: open the jobs' editing window; apply what the scheduler has not taken. */
    public void onJobs(final Runnable configure, final Runnable apply) {
        menu.onJobs(configure, apply);
    }

    /** What a file's menu gains after Open in a panel: the items that move its panel between windows and close it. */
    public void onFileMenu(final BiConsumer<Path, JPopupMenu> extra) {
        menu.onFileMenu(extra);
    }

    /** What a top-level row's menu gains from the window, after its own items. */
    public void onFolderMenu(final BiConsumer<FolderRoot, JPopupMenu> extra) {
        menu.onFolderMenu(extra);
    }

    /**
     * What runs a move to the Trash the user confirmed: it gets the files and folders that go and the move itself, and
     * runs the move once nothing can write them again, or never.
     */
    public void onTrash(final BiConsumer<List<Path>, Runnable> before) {
        menu.onTrash(before);
    }

    TreeView tree() {
        return tree;
    }

    /** The separator above a top-level row (record 118); see {@link FolderRows#header}. */
    String header(final DefaultMutableTreeNode n) {
        return rows.header(n);
    }

    /** The tab shows again: every group's row opens, those the user closed included ({@link #groupsOpened}). */
    void showing() {
        shown = true;
        groupsOpened.clear();
        openGroups();
    }

    /** Watches the open folders while {@code now}, none otherwise; see {@link #attended}. */
    void attention(final boolean now) {
        if (now != attended) {
            attended = now;
            watchOpen(false);
        }
    }

    TreeView found() {
        return found;
    }

    /** For tests: where the words beside a row go. */
    void tell(final Tell tell) {
        this.tell = tell;
    }

    /**
     * The colour of a node's name when it is not the names' one (record 98): red for a file in conflict, as an error
     * is; none for anything else. How a file or folder differs from {@code HEAD} is said by the marks after its name,
     * the arrow and the dot, not by its colour.
     */
    Color colorOf(final DefaultMutableTreeNode n) {
        if (FolderRows.isJobsNode(n)) {
            return jobs.failed().isEmpty() && jobs.error().isEmpty() ? null : Theme.DANGER;
        }
        return marks.colorOf(n);
    }

    @TestOnly
    boolean holdsNew(final DefaultMutableTreeNode n) {
        return marks.holdsNew(n);
    }

    @TestOnly
    Optional<RepoStatus> repoAt(final DefaultMutableTreeNode n) {
        return marks.repoAt(n);
    }

    @TestOnly
    static String repoTip(final RepoStatus r) {
        return RepoMarks.repoTip(r);
    }

    @TestOnly
    Optional<String> rowIcon(final ViewSpec.TreeNode n) {
        return rows.rowIcon(n);
    }

    @TestOnly
    static String rowIconName(final FolderRoot f) {
        return FileIcons.rowIconName(f);
    }

    @TestOnly
    JPopupMenu menuFor(final ViewSpec.TreeNode n) {
        return menu.menuFor(n);
    }

    @TestOnly
    static String jobsDetail(final KitJobs j) {
        return KitJobsText.detail(j);
    }

    @TestOnly
    static String jobsTip(final KitJobs j) {
        return KitJobsText.tip(j);
    }

    @TestOnly
    Optional<Map.Entry<FolderRoot, List<Path>>> trashable() {
        return menu.trashable();
    }

    @TestOnly
    static List<ViewSpec.TreeNode> matches(final List<ViewSpec.TreeNode> nodes, final String q) {
        return NameFilter.matches(nodes, q, new int[] {NameFilter.MAX_FOUND_ROWS});
    }

    @TestOnly
    static String iconName(final ViewSpec.TreeNode n, final Set<String> indexNames) {
        return FileIcons.iconName(n, indexNames);
    }

    /** Whether {@code t} holds a subfolder whose entries were not read, as it was closed at the read. */
    private static boolean partial(final ViewSpec.TreeNode t) {
        if (t.label().equals(ViewSpec.TreeNode.MORE) && t.detail().equals(ViewSpec.TreeNode.NOT_READ)) {
            return true;
        }
        for (final ViewSpec.TreeNode c : t.children()) {
            if (partial(c)) {
                return true;
            }
        }
        return false;
    }

    /** Follows whether the tab shows in an active comando window; see {@link #attended}. */
    private void attend() {
        attention(body.isShowing() && KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow() != null);
    }

    /** Ends a {@link #reveal}: a tab not {@link #attended} watches nothing again. */
    private void revealed() {
        if (!attended) {
            watchOpen(false);
        }
    }

    /** Moves what is known of folder {@code from} to its new name {@code to}. */
    private void rename(final String from, final String to) {
        final ViewSpec.TreeNode t = read.remove(from);
        if (t != null) {
            read.put(to, t);
        }
        if (partlyRead.remove(from)) {
            partlyRead.add(to);
        }
        if (dayOpened.remove(from)) {
            dayOpened.add(to);
        }
        search.rename(from, to);
    }

    /** Works out which folders lead down to a new file or a changed one, then repaints. */
    private void remark() {
        marks.remark();
        // a mark that appears or goes changes a row's width, which a repaint alone would not take
        tree.rowsChanged();
        found.rowsChanged();
    }

    /** The marks after a node's name: the dot on the jobs' row while a change waits; see {@link RepoMarks#marks}. */
    private Icon marks(final DefaultMutableTreeNode n) {
        if (FolderRows.isJobsNode(n)) {
            return jobs.pending() ? Icons.get(NEW_ICON) : null;
        }
        return marks.marks(n);
    }

    private void rebuild() {
        final List<ViewSpec.TreeNode> top = rows.rows(f -> {
            final ViewSpec.TreeNode t = read.get(f.name());
            return t == null ? List.of(FolderRows.placeholder(READING))
                    : t.children().isEmpty() ? List.of(FolderRows.placeholder(EMPTY)) : t.children();
        }, true, jobs);
        if (jobs.read() && top.stream().noneMatch(r -> r.children().stream().anyMatch(FolderRows::isJobs))) {
            top.add(rows.jobsRow(jobs)); // no kit's folder to lead: last, in a row of its own
        }
        final ViewSpec.TreeNode root = new ViewSpec.TreeNode("Files", "", top.isEmpty()
                ? List.of(FolderRows.placeholder("No folders yet: right-click the tab to add some"))
                : top);
        restoring = true;
        try {
            if (built) {
                tree.update(root);
            } else {
                built = true;
                tree.setRoot(root, 1);
            }
        } finally {
            restoring = false;
        }
        if (shown) {
            openGroups();
        }
    }

    /**
     * Opens each group's row not opened since the tab last showed ({@link #groupsOpened}), as the user would: its
     * folder is watched and its newest day opened.
     */
    private void openGroups() {
        final DefaultMutableTreeNode root = (DefaultMutableTreeNode) tree.tree().getModel().getRoot();
        for (int i = 0; i < root.getChildCount(); i++) {
            final DefaultMutableTreeNode c = (DefaultMutableTreeNode) root.getChildAt(i);
            if (FolderRows.isGroupNode(c) && rows.nodeFolder(c).filter(f -> groupsOpened.add(f.name())).isPresent()) {
                tree.tree().expandPath(new TreePath(root).pathByAddingChild(c));
            }
        }
    }

    /**
     * Opens the last date-named folder directly under {@code name}'s row, such as a scratchpad's newest day: once per
     * folder, the first time its row is open with its tree read.
     */
    private void openNewestDay(final String name) {
        final TreePath row = folderRow(name);
        if (row == null || !tree.tree().isExpanded(row) || !read.containsKey(name) || !dayOpened.add(name)) {
            return;
        }
        final DefaultMutableTreeNode node = (DefaultMutableTreeNode) row.getLastPathComponent();
        TreePath newest = null;
        for (int i = 0; i < node.getChildCount(); i++) {
            final DefaultMutableTreeNode c = (DefaultMutableTreeNode) node.getChildAt(i);
            if (c.getUserObject() instanceof ViewSpec.TreeNode n && n.label().matches("\\d{4}-\\d{2}-\\d{2}")
                    && !n.children().isEmpty()) {
                newest = row.pathByAddingChild(c);
            }
        }
        if (newest != null) {
            restoring = true;
            try {
                tree.tree().expandPath(newest);
            } finally {
                restoring = false;
            }
            // the day opened is read as deep as it shows
            watchOpen(false);
        }
    }

    /** The row of the folder called {@code name}, a top-level one or a group's folder inside its row; else null. */
    private TreePath folderRow(final String name) {
        return rows.folderRow(tree.tree(), name);
    }

    /**
     * The open folders, each read as deep as it shows ({@link WatchedFolders#send}): whole while the filter has text,
     * as it searches every level; none while the tab is not {@link #attended}, unless a {@link #reveal} is under way.
     */
    private void watchOpen(final boolean force) {
        watching.send(attended || reveal.underWay(), searching(), force);
    }

    /** The tree in front: the filter's while it has text, else the folders'. */
    private TreeView shown() {
        return searching() ? found : tree;
    }

    private boolean searching() {
        return !filter.getText().isBlank();
    }

    private void filterChanged() {
        // the open folders are read whole while the filter has text, and as deep as they show again once it is cleared;
        // once the edit is done, as a replaced text clears the field for a moment, which must not read them again
        if (!watchPending) {
            watchPending = true;
            SwingUtilities.invokeLater(() -> {
                watchPending = false;
                if (searching()) {
                    search.readUnread(watching::open);
                    search.refilter(filter.getText(), true, jobs);
                    cards.show(center, "found");
                } else {
                    cards.show(center, "tree");
                }
                watchOpen(false);
            });
        }
    }

    /** Says a word beside a row, asking nothing: a balloon; tests record it. */
    interface Tell {
        Tell BALLOON = Balloon::show;

        void tell(JComponent owner, Point at, String text);
    }
}
