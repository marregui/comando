package dev.marregui.comando.ui.panels.files;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.HierarchyEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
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
import javax.swing.tree.TreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.icon.OverlayIcon;
import dev.marregui.comando.ui.kit.icon.RowIcon;
import dev.marregui.comando.ui.kit.overlay.Balloon;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.SourceLinks;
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

    /** Rows of the filter's tree expanded at most, so a filter of one letter stays quick. */
    private static final int MAX_FOUND_ROWS = 2_000;

    private final IntentSink intents;
    /** Which configured folders the tab shows, each as the tab shows it and in its order; not those of another tab. */
    private final Function<List<FolderRoot>, List<FolderRoot>> shelf;
    /** Where the tab's open folders go to be read; the sidebar's tabs share one watch. */
    private final FolderWatch.Part watch;
    private final Consumer<Path> open;
    /** Opens a file in a panel in its editor, rather than rendered. */
    private final Consumer<Path> editFile;
    private final ResourceActions.Questions questions;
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
    /** Folders read for the filter and not yet arrived: each is asked for once, not at every keystroke. */
    private final Set<String> requested = new HashSet<>();

    private Tell tell = Tell.BALLOON;
    /** The files the user opened: a new file opened once is marked no more. */
    private OpenedFiles opened = OpenedFiles.inMemory();
    private Runnable stopHearingOpened = () -> { };
    /** The folders on the way down to a new file not opened yet. */
    private Set<Path> towardsNew = Set.of();
    /** The folders on the way down to a file git tracks that differs from {@code HEAD}. */
    private Set<Path> towardsChanged = Set.of();
    /** The arrow and the dot after one name, made once. */
    private Icon changedAndNew;

    private List<FolderRoot> folders = List.of();
    /** The folders and the rows of their groups ({@link FolderRoot#groupRoots}): every folder read. */
    private List<FolderRoot> all = List.of();
    /** The file a panel asked to be shown, until its folders have been read and it is selected; null when none. */
    private Path revealing;
    /** The kit's root and its newer release, one per line; empty without a kit. */
    private String kitRelease = "";
    /** The folders' index file names, lower case, as each cell's icon asks: made when the folders change. */
    private Set<String> indexNames = Set.of();
    /** Whether the tab has shown: until then no group's row opens, so a tab never shown reads none of its folders. */
    private boolean shown;
    /** The folders the filter's tree shows, so a read that adds one opens it there without resetting the others. */
    private Set<String> foundRows = Set.of();
    /** The open folders as last sent in {@link Intent.WatchFolders}; the adapter starts watching none. */
    private List<String> watched = List.of();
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
    /** The open folders' open subfolders as last sent in {@link Intent.WatchFolders}, by folder name. */
    private Map<String, List<String>> watchedOpen = Map.of();
    /** A look at the watch is posted to follow the filter's text, after the edit under way. */
    private boolean watchPending;
    /** True while code, not the user, expands rows: a restored row neither opens its index nor changes the watch. */
    private boolean restoring;
    private boolean built;
    /** The kit's jobs as last read; {@link KitJobs#NONE} hides their row. */
    private KitJobs jobs = KitJobs.NONE;
    /** Opens the kit jobs' window; set by {@link #onJobs}. */
    private Runnable configureJobs = () -> {
    };
    /** Brings the scheduler to the manifest: applies what it has not taken yet; set by {@link #onJobs}. */
    private Runnable applyJobs = () -> {
    };
    /** Adds the window's own items to a folder row's menu: the brain's backup, or the kit's backup and upgrade. */
    private BiConsumer<FolderRoot, JPopupMenu> folderMenu = (f, m) -> {
    };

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
        this.intents = intents;
        this.shelf = shelf;
        this.watch = watch;
        this.open = open;
        this.editFile = editFile;
        this.questions = questions;
        for (final TreeView t : List.of(tree, found)) {
            t.tree().setRootVisible(false);
            t.icons(n -> {
                if (isGroupRow(n)) {
                    return TreeView.NO_ICON; // BRAIN, KIT: the name alone (record 119)
                }
                final String icon = rowIcon(n).orElseGet(() -> iconName(n, indexNames));
                return icon.isEmpty() ? null : icon(icon);
            });
            t.colors(this::colorOf);
            // a repository's top folder: its own icon with git's mark on it, in git's colours
            t.nodeIcons(n -> isGroupNode(n) ? null : repoAt(n).map(r -> (Icon) new OverlayIcon(
                    icon(n.getUserObject() instanceof ViewSpec.TreeNode node
                            ? rowIcon(node).orElse("folder") : "folder"),
                    Icons.get(Icons.GIT_BADGE))).orElse(null));
            t.tips(n -> isJobsNode(n) ? jobsTip(jobs) : isGroupNode(n) ? groupTip(n)
                    : repoAt(n).map(FilesTab::repoTip).or(() -> rowTip(n))
                    .orElse(holdsNew(n) ? NEW_TIP : isChanged(n) ? CHANGED_FILE_TIP : holdsChanged(n) ? CHANGED_TIP : null));
            t.trailing(this::marks);
            // one click opens or closes a folder; a double click on a top-level row shows its changes instead
            t.toggleOnClick(true);
            t.sidebar(t == tree ? this::header : n -> null);
            t.tree().addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(final MouseEvent e) {
                    if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                        final TreePath p = t.tree().getPathForLocation(e.getX(), e.getY());
                        if (p != null && isTopPath(p.getPath())
                                && !isJobsNode((DefaultMutableTreeNode) p.getLastPathComponent())) {
                            t.undoClickToggle(p);
                            openChanges(t, p);
                        }
                    }
                }
            });
            t.onActivate(this::activate);
            t.onMenu(this::menu);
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
                    if (isFolderRow(e.getPath())) {
                        folderOf(e.getPath()).ifPresent(x -> openNewestDay(x.name()));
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
        filter.registerKeyboardAction(e -> filter.setText(""), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_FOCUSED);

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
                    KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("activeWindow", w -> attend());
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
        return holder(file.toAbsolutePath().normalize())
                .map(f -> Path.of(f.path()).normalize().getNameCount()).orElse(-1);
    }

    /**
     * Follows the configured folders: a folder that changed or went is forgotten, and the open ones are watched again,
     * so a folder edited while open is read with its new settings at once. A folder renamed and otherwise unchanged
     * keeps its tree, and stays open when it was.
     */
    public void render(final AppState s) {
        final List<FolderRoot> now = shelf.apply(s.folders());
        if (built && now.equals(folders)) {
            return;
        }
        final List<FolderRoot> before = folders;
        final Set<String> nowNames = new HashSet<>(now.stream().map(FolderRoot::name).toList());
        final Set<String> renamed = new HashSet<>();
        final Set<String> reopen = new HashSet<>();
        for (final FolderRoot f : now) {
            if (before.stream().anyMatch(b -> b.name().equals(f.name()))) {
                continue;
            }
            before.stream().filter(old -> !nowNames.contains(old.name()) && old.withName(f.name()).equals(f)).findFirst().ifPresent(old -> {
                rename(old.name(), f.name());
                renamed.add(f.name());
                final TreePath row = folderRow(old.name());
                if (row != null && tree.tree().isExpanded(row)) {
                    reopen.add(f.name());
                }
            });
        }
        final List<FolderRoot> allBefore = all;
        folders = now;
        all = FolderRoot.withGroupRoots(folders);
        indexNames = indexNames(folders);
        final Set<String> keep = new HashSet<>(renamed);
        all.stream().filter(allBefore::contains).forEach(f -> keep.add(f.name()));
        read.keySet().retainAll(keep);
        partlyRead.retainAll(keep);
        dayOpened.retainAll(keep);
        groupsOpened.retainAll(keep);
        requested.retainAll(keep);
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
            readUnread();
            refilter(true);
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
        revealing = file.toAbsolutePath().normalize();
        if (!attended) {
            // the folders already open are read too: the walk may go down one of them
            watchOpen(false);
        }
        revealNext();
    }

    /**
     * A folder as read; a later read keeps the tree as the user left it. A tree read with settings that are no longer
     * the folder's, or of a folder no longer configured, is ignored.
     */
    public void show(final FolderRoot folder, final ViewSpec.TreeNode folderTree) {
        final List<FolderRoot> taken = shelf.apply(List.of(folder));
        if (taken.isEmpty() || !folders.contains(taken.getFirst())) {
            return;
        }
        final String name = folder.name();
        read.put(name, folderTree);
        if (partial(folderTree)) {
            partlyRead.add(name);
        } else {
            partlyRead.remove(name);
        }
        requested.remove(name);
        rebuild();
        openNewestDay(name);
        revealNext();
        if (searching()) {
            refilter(false);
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
        if (!now.equals(kitRelease)) {
            kitRelease = now;
            rebuild();
        }
    }

    /** The files the user opens from now on, and those opened before: a new file among them is marked no more. */
    public void watchOpened(final OpenedFiles files) {
        stopHearingOpened.run();
        opened = files;
        stopHearingOpened = files.listen(this::remark);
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
        final boolean rows = now.read() != jobs.read() || !jobsDetail(now).equals(jobsDetail(jobs));
        jobs = now;
        if (rows) {
            rebuild();
        }
        tree.rowsChanged();
    }

    /** What the jobs' row and its menu do: open the jobs' editing window; apply what the scheduler has not taken. */
    public void onJobs(final Runnable configure, final Runnable apply) {
        configureJobs = configure;
        applyJobs = apply;
    }

    /** What a top-level row's menu gains from the window, after its own items. */
    public void onFolderMenu(final BiConsumer<FolderRoot, JPopupMenu> extra) {
        folderMenu = extra;
    }

    TreeView tree() {
        return tree;
    }

    /**
     * The separator above a top-level row (record 118): the hairline alone, an empty header, where a row of another
     * group than the row above it begins; null for the first row, any other row and every node inside one.
     */
    String header(final DefaultMutableTreeNode n) {
        if (!isTopNode(n) || !(n.getUserObject() instanceof ViewSpec.TreeNode node)
                || !(n.getParent() instanceof DefaultMutableTreeNode root)) {
            return null;
        }
        final int i = root.getIndex(n);
        if (i <= 0 || !(((DefaultMutableTreeNode) root.getChildAt(i - 1)).getUserObject()
                instanceof ViewSpec.TreeNode prev)) {
            return null;
        }
        return groupOf(node).equals(groupOf(prev)) ? null : "";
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

    RepoChanges changes() {
        return changes;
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
        if (isJobsNode(n)) {
            return jobs.failed().isEmpty() && jobs.error().isEmpty() ? null : Theme.DANGER;
        }
        if (!(n.getUserObject() instanceof ViewSpec.TreeNode node) || changes.repos().isEmpty() || !node.link().startsWith(SourceLinks.SCHEME)) {
            return null;
        }
        return changes.of(Path.of(SourceLinks.path(node.link()))).filter(k -> k == RepoStatus.Kind.CONFLICTED).map(k -> Theme.DANGER).orElse(null);
    }

    /** Whether {@code n} is a file git does not track yet and the user has not opened. */
    boolean isNew(final DefaultMutableTreeNode n) {
        if (!(n.getUserObject() instanceof ViewSpec.TreeNode node) || !node.link().startsWith(SourceLinks.SCHEME)) {
            return false;
        }
        final Path file = Path.of(SourceLinks.path(node.link()));
        return changes.of(file).filter(k -> k == RepoStatus.Kind.UNTRACKED).isPresent() && !opened.contains(file);
    }

    /**
     * Whether {@code n} is a folder (a folder row or a subfolder) on the way down to a new file not opened yet, or
     * inside a folder git does not track.
     */
    boolean holdsNew(final DefaultMutableTreeNode n) {
        return folderPath(n).map(p -> p.toAbsolutePath().normalize())
                .filter(p -> towardsNew.contains(p)
                        || changes.of(p).filter(k -> k == RepoStatus.Kind.UNTRACKED).isPresent())
                .isPresent();
    }

    /** Whether {@code n} is a file git tracks that differs from {@code HEAD}: changed, added, renamed, in conflict. */
    boolean isChanged(final DefaultMutableTreeNode n) {
        if (!(n.getUserObject() instanceof ViewSpec.TreeNode node) || !node.link().startsWith(SourceLinks.SCHEME)) {
            return false;
        }
        return changes.of(Path.of(SourceLinks.path(node.link()))).filter(k -> k != RepoStatus.Kind.UNTRACKED).isPresent();
    }

    /** Whether {@code n} is a folder (a folder row or a subfolder) on the way down to a file {@link #isChanged}. */
    boolean holdsChanged(final DefaultMutableTreeNode n) {
        return folderPath(n).filter(p -> towardsChanged.contains(p.toAbsolutePath().normalize())).isPresent();
    }

    /** The repository whose top folder node {@code n} is, a folder row or a subfolder; empty for any other node. */
    Optional<RepoStatus> repoAt(final DefaultMutableTreeNode n) {
        return changes.repos().isEmpty() ? Optional.empty() : folderPath(n).flatMap(changes::repoAt);
    }

    /** What a repository's top folder says on hover: its branch, and what it holds that its last commit does not. */
    static String repoTip(final RepoStatus r) {
        return changesTip(r, r.changes(), "");
    }

    static boolean isGroupRow(final ViewSpec.TreeNode n) {
        return n.link().startsWith(GROUP_LINK);
    }

    /**
     * The icon of a folder's top-level row, as configured; empty for any other node. A row is known by its name and
     * its detail, which no entry inside a folder has (theirs count entries), so a subfolder named as a folder keeps the
     * folder icon.
     */
    Optional<String> rowIcon(final ViewSpec.TreeNode n) {
        if (isJobs(n)) {
            return Optional.of(JOBS_ICON);
        }
        return rowFolder(n).map(FilesTab::rowIconName);
    }

    /**
     * The icon called {@code name}: a folder's along the tint's ramp, from the sidebar's family (record 98); a file's
     * as its kind's colours have it.
     */
    static Icon icon(final String name) {
        return Icons.folder(name);
    }

    /** {@code folder} for the plain icon, else {@code folder-<icon>}. */
    static String rowIconName(final FolderRoot f) {
        return f.icon().equals(FolderRoot.FOLDER) ? "folder" : "folder-" + f.icon();
    }

    /**
     * The context menu of {@code n}, selected in the tree in front: a file's opens it rendered or as its text and, when
     * it changed, compares it with {@code HEAD}; a folder row's opens its index file; a top-level row's shows the
     * changes inside it and gains the window's items for it, the backup (record 118); any other node has none. In a
     * deletable folder, a file's or a subfolder's menu also moves the selection to the Trash.
     */
    JPopupMenu menuFor(final ViewSpec.TreeNode n) {
        final JPopupMenu menu = new JPopupMenu();
        final TreePath at = shown().tree().getSelectionPath();
        if (isJobs(n)) {
            menu.add(IconMenus.item(CONFIGURE_JOBS, "kit", configureJobs));
            final JMenuItem apply = IconMenus.item(APPLY_JOBS, "refresh", applyJobs);
            apply.setEnabled(jobs.pending() && jobs.running().isEmpty());
            menu.add(apply);
        } else if (n.link().startsWith(SourceLinks.SCHEME)) {
            final Path file = Path.of(SourceLinks.path(n.link()));
            menu.add(IconMenus.item("Open in a panel", "text", () -> open.accept(file)));
            menu.add(IconMenus.item("Edit in a panel", "edit", () -> editFile.accept(file)));
            addCompare(menu, file);
            addTrash(menu);
        } else if (entry(n)) {
            addTrash(menu);
        } else if (selectedFolder() != null && at != null && rowFolder(n).equals(Optional.of(selectedFolder()))) {
            final FolderRoot f = selectedFolder();
            // asked for by name: a missing index says so in the status bar, as any file that cannot be opened
            f.indexFile().ifPresent(index ->
                    menu.add(IconMenus.item("Open " + f.index(), "index", () -> open.accept(index))));
            if (isTopPath(at.getPath())) {
                addChanges(menu, at);
                folderMenu.accept(f, menu);
            }
        }
        return menu;
    }

    KitJobs jobs() {
        return jobs;
    }

    static boolean isJobs(final ViewSpec.TreeNode n) {
        return JOBS_LINK.equals(n.link());
    }

    /** The jobs' row's detail: how many, then what runs now, or how many are paused and what runs next; or unread. */
    static String jobsDetail(final KitJobs j) {
        if (!j.error().isEmpty()) {
            return "cannot be read";
        }
        if (j.jobs().isEmpty()) {
            return "none";
        }
        final String count = j.jobs().size() == 1 ? "1 job" : j.jobs().size() + " jobs";
        if (!j.running().isEmpty()) {
            return count + " · running " + String.join(", ", j.running());
        }
        final String paused = j.paused().isEmpty() ? "" : " · " + j.paused().size() + " paused";
        return j.nextUp().map(e -> count + paused + " · next " + day(e.next())).orElse(count + paused);
    }

    /** One line on the jobs' row, most pressing first: unreadable, running, failed, pending, then what runs next. */
    static String jobsTip(final KitJobs j) {
        String tip;
        if (!j.error().isEmpty()) {
            tip = "Kit jobs cannot be read: " + j.error();
        } else if (!j.running().isEmpty()) {
            tip = "Running now: " + String.join(", ", j.running());
        } else if (!j.failed().isEmpty()) {
            tip = "Last run failed: " + String.join(", ", j.failed()) + "; double-click to see the jobs";
        } else if (j.pending()) {
            tip = "The scheduler lags the manifest; right-click to apply pending changes";
        } else if (j.jobs().isEmpty()) {
            tip = "No scheduled jobs in comando-kit.json; double-click to add one";
        } else {
            tip = j.nextUp()
                    .map(e -> "Next: " + e.job().name() + " " + day(e.next()) + "; double-click to configure the jobs")
                    .orElse("Double-click to configure the kit's scheduled jobs");
        }
        return Plain.text(Clip.keepStart(tip, 80));
    }

    /** {@code 2026-11-02T07:30+01:00} as {@code Mon 07:30}; as given when it is no such time. */
    static String day(final String iso) {
        try {
            final OffsetDateTime t = OffsetDateTime.parse(iso);
            final String d = t.getDayOfWeek().name();
            return d.charAt(0) + d.substring(1, 3).toLowerCase(Locale.ROOT)
                    + String.format(Locale.ROOT, " %02d:%02d", t.getHour(), t.getMinute());
        } catch (final DateTimeParseException e) {
            return iso;
        }
    }

    /**
     * The selection as entries of one deletable folder, with their full paths; empty when anything selected is not
     * such an entry, so the Trash item acts on the whole selection or is not offered.
     */
    Optional<Map.Entry<FolderRoot, List<Path>>> trashable() {
        final TreePath[] selected = shown().tree().getSelectionPaths();
        if (selected == null || selected.length == 0) {
            return Optional.empty();
        }
        FolderRoot folder = null;
        final List<Path> paths = new ArrayList<>(selected.length);
        for (final TreePath p : selected) {
            final Optional<FolderRoot> f = folderOf(p);
            if (f.isEmpty() || !f.get().deletable() || folder != null && !folder.equals(f.get())
                    || !(((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject()
                            instanceof ViewSpec.TreeNode n)
                    || p.getPathCount() <= ROW + 1 || isFolderRow(p) || n.label().equals(ViewSpec.TreeNode.MORE)
                    || n.label().startsWith("✗ ")
                    || !(n.link().startsWith(SourceLinks.SCHEME) || !n.children().isEmpty() || !n.detail().isEmpty())) {
                return Optional.empty();
            }
            folder = f.get();
            paths.add(pathOf(folder, p, folderIndex(p.getPath()), n));
        }
        return Optional.of(Map.entry(folder, List.copyOf(paths)));
    }

    /** Whether {@code t} holds a subfolder whose entries were not read, as it was closed at the read. */
    static boolean partial(final ViewSpec.TreeNode t) {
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

    /** {@code nodes} cut to the name matches of {@code q} and the folders above them; a match keeps its entries. */
    static List<ViewSpec.TreeNode> matches(final List<ViewSpec.TreeNode> nodes, final String q) {
        final List<ViewSpec.TreeNode> out = new ArrayList<>();
        for (final ViewSpec.TreeNode n : nodes) {
            if (matches(n.label(), q)) {
                out.add(n);
            } else if (!n.children().isEmpty()) {
                final List<ViewSpec.TreeNode> kids = matches(n.children(), q);
                if (!kids.isEmpty()) {
                    out.add(new ViewSpec.TreeNode(n.label(), n.detail(), n.link(), kids));
                }
            }
        }
        return out;
    }

    /**
     * The icon of a node: folders (work folders apart), then files by name and extension; a folder's index file has
     * the index icon. Empty for an entry that is neither, such as {@link #READING}: the look's own leaf icon then.
     */
    static String iconName(final ViewSpec.TreeNode n, final Set<String> indexNames) {
        final String name = n.label().toLowerCase(Locale.ROOT);
        if (!n.link().startsWith(SourceLinks.SCHEME)) {
            if (n.children().isEmpty() && n.detail().isEmpty() || n.label().equals(ViewSpec.TreeNode.MORE)) {
                return "";
            }
            return name.equals("work") ? "folder-work" : "folder";
        }
        if (indexNames.contains(name)) {
            return "index";
        }
        final String ext = name.lastIndexOf('.') < 0 ? "" : name.substring(name.lastIndexOf('.') + 1);
        if (name.contains("plan") && ext.equals("md")) {
            return "plan";
        }
        if (name.startsWith("read-")) {
            return "read";
        }
        return switch (ext) {
            case "md", "markdown" -> "markdown";
            case "java", "kt", "kts", "py", "js", "ts", "go", "clj", "rs", "c", "h", "cpp", "scala", "groovy" -> "code";
            case "json", "jsonl", "yaml", "yml", "toml", "xml", "properties", "conf" -> "json";
            case "sh", "zsh", "bash" -> "terminal";
            case "sql" -> "database";
            case "csv", "tsv", "parquet" -> "table";
            case "png", "jpg", "jpeg", "gif", "svg", "webp" -> "image";
            case "patch", "diff" -> "diff";
            case "txt", "log", "out" -> "text";
            default -> "file";
        };
    }

    /** Whether {@code node} is a subfolder whose entries were not read, as the folder holding it was closed. */
    private static boolean notRead(final DefaultMutableTreeNode node) {
        return node.getChildCount() == 1
                && ((DefaultMutableTreeNode) node.getChildAt(0)).getUserObject() instanceof ViewSpec.TreeNode n
                && n.label().equals(ViewSpec.TreeNode.MORE) && n.detail().equals(ViewSpec.TreeNode.NOT_READ);
    }

    /** Whether {@code f} leaves {@code file} out: a name on its way that the folder excludes. */
    private static boolean excluded(final FolderRoot f, final Path file) {
        final Path rel = Path.of(f.path()).toAbsolutePath().normalize().relativize(file);
        for (final Path part : rel) {
            if (f.excludes(part.toString())) {
                return true;
            }
        }
        return false;
    }

    /** Adds the folders from {@code file}'s up to {@code root} to {@code into}, stopping at one already there. */
    private static void addFolders(final Path file, final Path root, final Set<Path> into) {
        for (Path p = file.getParent(); p != null && p.startsWith(root); p = p.getParent()) {
            if (!into.add(p)) {
                return;
            }
        }
    }

    /** {@code folder}'s path inside {@code repo}, relative to its top folder; empty for the top folder itself. */
    private static String inside(final RepoStatus repo, final Path folder) {
        return Path.of(repo.root()).toAbsolutePath().normalize().relativize(folder).toString().replace('\\', '/');
    }

    private static boolean isTopNode(final DefaultMutableTreeNode n) {
        return isTopPath(n.getPath());
    }

    /** A folder node's name in a title: its row's name, then the subfolders leading to it. */
    private static String title(final TreePath p) {
        final Object[] path = p.getPath();
        final StringBuilder out = new StringBuilder();
        for (int i = ROW; i < path.length; i++) {
            if (((DefaultMutableTreeNode) path[i]).getUserObject() instanceof ViewSpec.TreeNode c) {
                out.append(out.isEmpty() ? "" : "/").append(c.label());
            }
        }
        return out.toString();
    }

    /** Whether {@code path} ends at a top-level row. */
    private static boolean isTopPath(final Object[] path) {
        return path.length == ROW + 1;
    }

    /** {@code r}'s branch and {@code changes} by kind; {@code where} follows the count, " here" for a folder. */
    private static String changesTip(
            final RepoStatus r,
            final List<RepoStatus.FileChange> changes,
            final String where) {
        if (!r.error().isEmpty()) {
            return Plain.text(Clip.keepStart("Git: cannot be read: " + r.error(), 80));
        }
        final String on = r.branch().isEmpty() || r.branch().equals("(detached)")
                ? "Detached HEAD" : "On " + r.branch();
        if (changes.isEmpty()) {
            return Plain.text(on + " · nothing to commit" + where);
        }
        final Map<RepoStatus.Kind, Integer> kinds = new EnumMap<>(RepoStatus.Kind.class);
        changes.forEach(c -> kinds.merge(c.kind(), 1, Integer::sum));
        final List<String> parts = new ArrayList<>();
        kinds.forEach((k, n) -> parts.add(n + " " + RepoChanges.describe(k)));
        final int n = changes.size();
        return Plain.text(Clip.keepStart(on + " · " + n + (r.truncated() ? "+" : "") + " uncommitted" + where + ": "
                + String.join(", ", parts), 80));
    }

    private static Point below(final TreeView t, final TreePath row) {
        final Rectangle r = t.tree().getPathBounds(row);
        return r == null ? new Point(0, 0) : new Point(r.x + 16, r.y + r.height);
    }

    private static Set<String> indexNames(final List<FolderRoot> folders) {
        final Set<String> names = new HashSet<>();
        for (final FolderRoot f : folders) {
            if (!f.index().isEmpty()) {
                names.add(Path.of(f.index()).getFileName().toString().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    private static boolean isGroupNode(final DefaultMutableTreeNode n) {
        return n.getUserObject() instanceof ViewSpec.TreeNode node && isGroupRow(node);
    }

    /** A folder's row's detail: its path. */
    private static String rowDetail(final FolderRoot f) {
        return Labels.shortPath(f.path());
    }

    private static ViewSpec.TreeNode placeholder(final String label) {
        return new ViewSpec.TreeNode(label, "", List.of());
    }

    private static boolean isJobsNode(final DefaultMutableTreeNode n) {
        return n.getUserObject() instanceof ViewSpec.TreeNode node && isJobs(node);
    }

    /** A file's path from its link; a subfolder's from its folder, whose row is at {@code at}, and names under it. */
    private static Path pathOf(final FolderRoot folder, final TreePath p, final int at, final ViewSpec.TreeNode n) {
        if (n.link().startsWith(SourceLinks.SCHEME)) {
            return Path.of(SourceLinks.path(n.link()));
        }
        Path out = Path.of(folder.path());
        for (int i = at + 1; i < p.getPathCount(); i++) {
            if (((DefaultMutableTreeNode) p.getPathComponent(i)).getUserObject() instanceof ViewSpec.TreeNode c) {
                out = out.resolve(c.label());
            }
        }
        return out;
    }

    private static boolean matches(final String label, final String q) {
        return label.toLowerCase(Locale.ROOT).contains(q);
    }

    /** Follows whether the tab shows in an active comando window; see {@link #attended}. */
    private void attend() {
        attention(body.isShowing() && KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow() != null);
    }

    /** The folder of the tab holding {@code file} (absolute, normalized) most closely: Memory rather than Kit. */
    private Optional<FolderRoot> holder(final Path file) {
        return folders.stream().filter(f -> f.contains(file) && !excluded(f, file))
                .max(Comparator.comparingInt(f -> Path.of(f.path()).normalize().getNameCount()));
    }

    /** The next step of {@link #reveal}: as far down as the trees read allow; done once the file is selected. */
    private void revealNext() {
        if (revealing == null) {
            return;
        }
        final Path file = revealing;
        final Optional<FolderRoot> holder = holder(file);
        TreePath at = holder.map(f -> folderRow(f.name())).orElse(null);
        if (at == null) {
            revealed();
            tell.tell(tree.tree(), new Point(8, 8),
                    "Not in a folder the sidebar shows: " + Labels.shortPath(file.toString()));
            return;
        }
        final FolderRoot f = holder.get();
        for (int i = 1; i < at.getPathCount(); i++) {
            tree.tree().expandPath(new TreePath(Arrays.copyOf(at.getPath(), i + 1)));
        }
        final Path rel = Path.of(f.path()).toAbsolutePath().normalize().relativize(file);
        for (int i = 0; i < rel.getNameCount(); i++) {
            final String name = rel.getName(i).toString();
            final DefaultMutableTreeNode node = (DefaultMutableTreeNode) at.getLastPathComponent();
            DefaultMutableTreeNode next = null;
            for (int c = 0; c < node.getChildCount() && next == null; c++) {
                final DefaultMutableTreeNode child = (DefaultMutableTreeNode) node.getChildAt(c);
                if (child.getUserObject() instanceof ViewSpec.TreeNode n && n.label().equals(name) && !isGroupRow(n)
                        && nodeFolder(child).isEmpty()) {
                    next = child;
                }
            }
            if (next == null) {
                if (!read.containsKey(f.name()) || notRead(node)) {
                    return; // its tree, or this folder's part of it, is on its way: show() goes on
                }
                revealed();
                tell.tell(tree.tree(), below(tree, at), "The tab does not show " + rel + " (left out, or not read)");
                return;
            }
            at = at.pathByAddingChild(next);
            if (i < rel.getNameCount() - 1) {
                tree.tree().expandPath(at);
            }
        }
        revealed();
        tree.tree().setSelectionPath(at);
        tree.tree().scrollPathToVisible(at);
        tree.tree().requestFocusInWindow();
    }

    /** Ends a {@link #reveal}: a tab not {@link #attended} watches nothing again. */
    private void revealed() {
        revealing = null;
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
        if (requested.remove(from)) {
            requested.add(to);
        }
    }

    /** Works out which folders lead down to a new file or a changed one, then repaints. */
    private void remark() {
        final Set<Path> towards = new HashSet<>();
        final Set<Path> towardsTracked = new HashSet<>();
        for (final RepoStatus r : changes.repos()) {
            final Path root = Path.of(r.root()).toAbsolutePath().normalize();
            for (final RepoStatus.FileChange c : r.changes()) {
                final Path file = root.resolve(c.path()).normalize();
                final boolean fresh = c.kind() == RepoStatus.Kind.UNTRACKED;
                if (fresh && opened.contains(file)) {
                    continue;
                }
                addFolders(file, root, fresh ? towards : towardsTracked);
            }
        }
        towardsNew = towards;
        towardsChanged = towardsTracked;
        // a mark that appears or goes changes a row's width, which a repaint alone would not take
        tree.rowsChanged();
        found.rowsChanged();
    }

    /**
     * The path of a folder node: a folder row's configured path, a subfolder's from the nearest folder row above it and
     * the names leading to it; empty for a file, a placeholder or a note.
     */
    private Optional<Path> folderPath(final DefaultMutableTreeNode n) {
        if (!(n.getUserObject() instanceof ViewSpec.TreeNode node) || node.link().startsWith(SourceLinks.SCHEME)
                || isJobs(node)) {
            return Optional.empty();
        }
        final TreeNode[] path = n.getPath();
        final int at = folderIndex(path);
        if (at < 0 || node.label().equals(ViewSpec.TreeNode.MORE) || node.label().startsWith("✗ ")
                || node.children().isEmpty() && node.detail().isEmpty()) {
            return Optional.empty();
        }
        Path p = Path.of(nodeFolder(path[at]).orElseThrow().path());
        for (int i = at + 1; i < path.length; i++) {
            if (((DefaultMutableTreeNode) path[i]).getUserObject() instanceof ViewSpec.TreeNode c) {
                p = p.resolve(c.label());
            }
        }
        return Optional.of(p);
    }

    /**
     * A folder's row double-clicked: the Changes view of what the repository holding it has changed inside it, all of
     * it when the row is the repository's top folder, when there is any; else a word beside the row that there is none.
     */
    private void openChanges(final TreeView t, final TreePath row) {
        final String title = title(row);
        final Optional<Path> folder = folderPath((DefaultMutableTreeNode) row.getLastPathComponent())
                .map(p -> p.toAbsolutePath().normalize());
        final Optional<RepoStatus> repo = folder.flatMap(changes::repoOf);
        if (repo.isEmpty()) {
            tell.tell(t.tree(), below(t, row), "No changes to see in " + title + ": no git repository holds it");
            return;
        }
        final RepoStatus r = repo.get();
        final String inside = inside(r, folder.get());
        if (!r.error().isEmpty()) {
            tell.tell(t.tree(), below(t, row), title + " cannot be read: " + r.error());
        } else if (RepoChanges.changesIn(r, inside).isEmpty()) {
            tell.tell(t.tree(), below(t, row), "No changes to see in " + title
                    + (inside.isEmpty() ? ": its working tree matches HEAD" : ": it matches HEAD"));
        } else {
            showChanges(r, inside, title);
        }
    }

    /** Whether {@code n} is a folder's row: a top-level one or a group's folder inside its row. */
    private boolean isFolderRow(final DefaultMutableTreeNode n) {
        return nodeFolder(n).isPresent();
    }

    private boolean isFolderRow(final TreePath p) {
        return isFolderRow((DefaultMutableTreeNode) p.getLastPathComponent());
    }

    /** The folder whose row {@code o}, a tree node, is; empty for any other node. */
    private Optional<FolderRoot> nodeFolder(final Object o) {
        return o instanceof DefaultMutableTreeNode n && n.getUserObject() instanceof ViewSpec.TreeNode node
                && !isJobs(node) && n.getLevel() >= ROW && n.getLevel() <= ROW + 1 ? rowFolder(node) : Optional.empty();
    }

    /**
     * The folder whose row {@code n} is: a group's row by its link; any other by its name and detail, a row's detail
     * being its path, which no entry inside has.
     */
    private Optional<FolderRoot> rowFolder(final ViewSpec.TreeNode n) {
        if (isGroupRow(n)) {
            final String name = n.link().substring(GROUP_LINK.length());
            return all.stream().filter(f -> f.name().equals(name)).findFirst();
        }
        return all.stream().filter(f -> label(f).equals(n.label()) && rowDetail(f).equals(n.detail())).findFirst();
    }

    /** Where in {@code path} the nearest folder row is, counting from the top; -1 when none. */
    private int folderIndex(final Object[] path) {
        for (int i = Math.min(path.length - 1, ROW + 1); i >= ROW; i--) {
            if (nodeFolder(path[i]).isPresent()) {
                return i;
            }
        }
        return -1;
    }

    /** A folder's row's name: its group's in capitals for the only folder of a group, else its own. */
    private String label(final FolderRoot f) {
        if (f.group().isEmpty() || folders.stream().filter(x -> x.group().equals(f.group())).count() != 1 || !folders.contains(f)) {
            return f.name();
        }
        return f.group().toUpperCase(Locale.ROOT);
    }

    /**
     * The marks after a node's name: a row's rising arrow while what it holds differs from {@code HEAD} (a repository's
     * top folder's anywhere), and the same arrow on the way down to each file git tracks that differs and on the file
     * (record 97); the dot on the way down to a new file not opened yet; both on a node that has both.
     */
    private Icon marks(final DefaultMutableTreeNode n) {
        if (isJobsNode(n)) {
            return jobs.pending() ? Icons.get(NEW_ICON) : null;
        }
        final boolean changed = repoAt(n).filter(r -> !r.changes().isEmpty()).isPresent()
                || isFolderRow(n) && folderPath(n).filter(changes::holdsChanges).isPresent()
                || isChanged(n) || holdsChanged(n);
        final boolean fresh = isNew(n) || holdsNew(n);
        if (changed && fresh) {
            if (changedAndNew == null) {
                changedAndNew = new RowIcon(Icons.get(CHANGES_ICON), Icons.get(NEW_ICON));
            }
            return changedAndNew;
        }
        return changed ? Icons.get(CHANGES_ICON) : fresh ? Icons.get(NEW_ICON) : null;
    }

    /** A top-level row's hover text in a repository: the branch, and what it holds that the last commit does not. */
    private Optional<String> rowTip(final DefaultMutableTreeNode n) {
        if (!isTopNode(n) || isJobsNode(n)) {
            return Optional.empty();
        }
        final Optional<Path> folder = folderPath(n).map(p -> p.toAbsolutePath().normalize());
        return folder.flatMap(changes::repoOf).map(r -> changesTip(r, RepoChanges.changesIn(r, inside(r, folder.get())), " here"));
    }

    /**
     * The Changes view of {@code repo} inside {@code folder} (relative to its top folder; empty for all of it), its row
     * called {@code name}; the view keeps its one title, so it replaces the one shown.
     */
    private void showChanges(final RepoStatus repo, final String folder, final String name) {
        intents.dispatch(new Intent.ShowView("", ViewSpec.Changes.TITLE, new ViewSpec.Changes(repo.root(), folder, name), Placement.SIDE));
    }

    private void rebuild() {
        final List<ViewSpec.TreeNode> rows = rows(f -> {
            final ViewSpec.TreeNode t = read.get(f.name());
            return t == null ? List.of(placeholder(READING)) : t.children().isEmpty() ? List.of(placeholder(EMPTY)) : t.children();
        }, true);
        if (jobs.read() && rows.stream().noneMatch(r -> r.children().stream().anyMatch(FilesTab::isJobs))) {
            rows.add(jobsRow()); // no kit's folder to lead: last, in a row of its own
        }
        final ViewSpec.TreeNode root = new ViewSpec.TreeNode("Files", "",
                rows.isEmpty() ? List.of(placeholder("No folders yet: right-click the tab to add some")) : rows);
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
            if (isGroupNode(c) && nodeFolder(c).filter(f -> groupsOpened.add(f.name())).isPresent()) {
                tree.tree().expandPath(new TreePath(root).pathByAddingChild(c));
            }
        }
    }

    /**
     * The top-level rows (record 118): a folder in no group as its own row; a group's folders under one row, the
     * group's name in capitals: the folder itself for a group of one, which leads with the Jobs row for the kit's
     * group, else the folder holding them ({@link FolderRoot#groupRoots}), holding only them
     * (record 152). A group whose folders share no parent shows them as rows of their own.
     * {@code kids} gives a folder's entries; with {@code keepEmpty} false, a row with none is left out, as the filter's
     * tree wants.
     */
    private List<ViewSpec.TreeNode> rows(final Function<FolderRoot, List<ViewSpec.TreeNode>> kids, final boolean keepEmpty) {
        final List<FolderRoot> roots = FolderRoot.groupRoots(folders);
        final List<ViewSpec.TreeNode> rows = new ArrayList<>();
        final Set<String> done = new HashSet<>();
        for (final FolderRoot f : folders) {
            if (!f.group().isEmpty() && !done.add(f.group())) {
                continue;
            }
            final List<FolderRoot> members = f.group().isEmpty() ? List.of(f) : folders.stream().filter(x -> x.group().equals(f.group())).toList();
            final Optional<FolderRoot> groupRoot = roots.stream().filter(r -> r.group().equals(f.group())).findFirst();
            if (groupRoot.isPresent()) {
                final List<ViewSpec.TreeNode> inside = new ArrayList<>();
                for (final FolderRoot m : members) {
                    add(inside, m, kids.apply(m), keepEmpty);
                }
                addGroup(rows, groupRoot.get(), inside, keepEmpty);
            } else if (members.size() == 1 && f.group().isEmpty()) {
                add(rows, f, kids.apply(f), keepEmpty);
            } else if (members.size() == 1) {
                final List<ViewSpec.TreeNode> inside = new ArrayList<>();
                if (keepEmpty && jobs.read() && f.group().equals(JOBS_GROUP)) {
                    inside.add(jobsRow());
                }
                inside.addAll(kids.apply(f));
                addGroup(rows, f, inside, keepEmpty);
            } else {
                for (final FolderRoot m : members) {
                    add(rows, m, kids.apply(m), keepEmpty);
                }
            }
        }
        return rows;
    }

    /** Adds {@code f}'s row holding {@code inside} to {@code rows}, unless it is empty and empty rows are left out. */
    private void add(final List<ViewSpec.TreeNode> rows, final FolderRoot f, final List<ViewSpec.TreeNode> inside, final boolean keepEmpty) {
        if (keepEmpty || !inside.isEmpty()) {
            rows.add(new ViewSpec.TreeNode(label(f), rowDetail(f), inside));
        }
    }

    /**
     * A group's row (record 119): its name in capitals, no icon, its repository's commit for detail (and the kit's
     * newer release), known by its link rather than by a path it no longer shows.
     */
    private void addGroup(final List<ViewSpec.TreeNode> rows, final FolderRoot f, final List<ViewSpec.TreeNode> inside, final boolean keepEmpty) {
        if (keepEmpty || !inside.isEmpty()) {
            rows.add(new ViewSpec.TreeNode(label(f), groupDetail(f), GROUP_LINK + f.name(), inside));
        }
    }

    /** A group's row's detail: the short commit of the repository whose top it is, and the kit's newer release. */
    private String groupDetail(final FolderRoot f) {
        final Path dir = Path.of(f.path()).toAbsolutePath().normalize();
        final String head = changes.repos().stream().filter(r -> Path.of(r.root()).toAbsolutePath().normalize().equals(dir))
                .map(RepoStatus::shortHead).findFirst().orElse("");
        final String[] kit = kitRelease.split("\n", -1);
        final String newer = kit.length == 2 && kit[0].equals(dir.toString()) && !kit[1].isEmpty() ? kit[1] + " available" : "";
        return head.isEmpty() ? newer : newer.isEmpty() ? head : head + " · " + newer;
    }

    /** A group's row's tooltip: where it is, then its repository's branch and changes. */
    private String groupTip(final DefaultMutableTreeNode n) {
        final String where = nodeFolder(n).map(f -> Labels.shortPath(f.path())).orElse("");
        return repoAt(n).map(r -> Plain.text(where + " · ") + repoTip(r))
                .orElse(where.isEmpty() ? null : Plain.text(where));
    }

    private ViewSpec.TreeNode jobsRow() {
        return new ViewSpec.TreeNode(JOBS, jobsDetail(jobs), JOBS_LINK, List.of());
    }

    /** The group a top-level row is: its folder's, the kit's for a jobs' row of its own; empty for none. */
    private String groupOf(final ViewSpec.TreeNode row) {
        return isJobs(row) ? JOBS_GROUP : rowFolder(row).map(FolderRoot::group).orElse("");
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
            if (c.getUserObject() instanceof ViewSpec.TreeNode n && n.label().matches("\\d{4}-\\d{2}-\\d{2}") && !n.children().isEmpty()) {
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
        final DefaultMutableTreeNode root = (DefaultMutableTreeNode) tree.tree().getModel().getRoot();
        for (int i = 0; i < root.getChildCount(); i++) {
            final DefaultMutableTreeNode c = (DefaultMutableTreeNode) root.getChildAt(i);
            final TreePath top = new TreePath(root).pathByAddingChild(c);
            if (nodeFolder(c).filter(f -> f.name().equals(name)).isPresent()) {
                return top;
            }
            for (int j = 0; j < c.getChildCount(); j++) {
                final DefaultMutableTreeNode m = (DefaultMutableTreeNode) c.getChildAt(j);
                if (nodeFolder(m).filter(f -> f.name().equals(name)).isPresent()) {
                    return top.pathByAddingChild(m);
                }
            }
        }
        return null;
    }

    /**
     * The open folders, in their order, each with its open subfolders so it is read only as deep as it shows; sent
     * when they changed, or when {@code force} and any is open. While the filter has text, the open folders are read
     * whole, as it searches every level; while the tab is not {@link #attended}, none is sent, unless a
     * {@link #reveal} is under way.
     */
    private void watchOpen(final boolean force) {
        final List<String> open = new ArrayList<>();
        for (final FolderRoot f : folders) {
            final TreePath row = folderRow(f.name());
            if (row != null && tree.tree().isExpanded(row)) {
                open.add(f.name());
            }
        }
        final boolean reading = attended || revealing != null;
        final List<String> sent = reading ? open : List.of();
        final Map<String, List<String>> inside = !reading || searching() ? Map.of() : openInside(open);
        if (!sent.equals(watched) || !inside.equals(watchedOpen) || force && !sent.isEmpty()) {
            watched = List.copyOf(sent);
            watchedOpen = inside;
            watch.watch(watched, watchedOpen, force);
        }
    }

    /**
     * By name, for each of the folders {@code open}, the absolute paths of its subfolders open in the tree, sorted; a
     * subfolder inside a closed one is not open, as it does not show.
     */
    private Map<String, List<String>> openInside(final List<String> open) {
        final Map<String, List<String>> inside = new HashMap<>();
        open.forEach(name -> inside.put(name, new ArrayList<>()));
        final DefaultMutableTreeNode root = (DefaultMutableTreeNode) tree.tree().getModel().getRoot();
        final Enumeration<TreePath> expanded = tree.tree().getExpandedDescendants(new TreePath(root));
        while (expanded != null && expanded.hasMoreElements()) {
            final TreePath p = expanded.nextElement();
            final DefaultMutableTreeNode n = (DefaultMutableTreeNode) p.getLastPathComponent();
            if (n == root || isFolderRow(n)) {
                continue;
            }
            final Optional<FolderRoot> f = folderOf(p);
            final Optional<Path> dir = folderPath(n);
            if (f.isPresent() && dir.isPresent() && inside.containsKey(f.get().name())) {
                inside.get(f.get().name()).add(dir.get().toAbsolutePath().normalize().toString());
            }
        }
        final Map<String, List<String>> sorted = new HashMap<>();
        inside.forEach((name, paths) -> sorted.put(name, paths.stream().sorted().toList()));
        return Map.copyOf(sorted);
    }

    /** The folder of the nearest folder row on {@code path}, the node's own when it is one. */
    private Optional<FolderRoot> folderOf(final TreePath path) {
        final int at = folderIndex(path.getPath());
        return at < 0 ? Optional.empty() : nodeFolder(path.getPathComponent(at));
    }

    /** The tree in front: the filter's while it has text, else the folders'. */
    private TreeView shown() {
        return searching() ? found : tree;
    }

    /** The folder whose row is selected in the tree in front, or null. */
    private FolderRoot selectedFolder() {
        final TreePath p = shown().tree().getSelectionPath();
        return p == null ? null : nodeFolder(p.getLastPathComponent()).orElse(null);
    }

    private void activate(final ViewSpec.TreeNode n) {
        if (isJobs(n)) {
            configureJobs.run();
        } else if (n.link().startsWith(SourceLinks.SCHEME)) {
            open.accept(Path.of(SourceLinks.path(n.link())));
        }
    }

    private void menu(final ViewSpec.TreeNode n, final MouseEvent e) {
        final JPopupMenu menu = menuFor(n);
        if (menu.getComponentCount() > 0) {
            menu.show(e.getComponent(), e.getX(), e.getY());
        }
    }

    /** Shows the changes inside the folder at {@code at}, of the repository holding it; says so when there are none. */
    private void addChanges(final JPopupMenu menu, final TreePath at) {
        if (at == null) {
            return;
        }
        final Optional<Path> folder = folderPath((DefaultMutableTreeNode) at.getLastPathComponent());
        final Optional<RepoStatus> repo = folder.flatMap(changes::repoOf);
        if (repo.isEmpty() || !repo.get().error().isEmpty()) {
            return;
        }
        final String title = title(at);
        final String inside = inside(repo.get(), folder.get());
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
            final String inside = Path.of(repo.root()).toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
            repo.changes().stream().filter(c -> c.path().equals(inside)).findFirst().ifPresent(c ->
                    menu.add(IconMenus.item("Compare with HEAD", "diff", () -> intents.dispatch(new Intent.OpenChange(repo.root(), c, ChangeAsk.OPEN)))));
        });
    }

    /** Whether {@code n} is a file or a subfolder, not a folder's row, a placeholder or a note such as "more…". */
    private boolean entry(final ViewSpec.TreeNode n) {
        final TreePath p = shown().tree().getSelectionPath();
        return p != null && p.getPathCount() > ROW + 1 && !isFolderRow(p) && !isJobs(n) && !n.label().equals(ViewSpec.TreeNode.MORE) && !n.label().startsWith("✗ ")
                && (n.link().startsWith(SourceLinks.SCHEME) || !n.children().isEmpty() || !n.detail().isEmpty());
    }

    private void addTrash(final JPopupMenu menu) {
        trashable().ifPresent(t -> {
            final List<Path> paths = t.getValue();
            final String what = paths.size() == 1 ? paths.getFirst().getFileName().toString() : paths.size() + " entries";
            menu.addSeparator();
            menu.add(IconMenus.item("Move " + what + " to the Trash…", "trash", () -> moveToTrash(t.getKey(), paths)));
        });
    }

    /** Asks, naming what goes, then moves it to the Trash. */
    private void moveToTrash(final FolderRoot folder, final List<Path> paths) {
        final List<String> names = paths.stream().map(p -> Path.of(folder.path()).relativize(p).toString()).toList();
        final String shownNames = names.size() <= 5 ? String.join(", ", names)
                : String.join(", ", names.subList(0, 5)) + " and " + (names.size() - 5) + " more";
        final String text = "Move " + (names.size() == 1 ? names.getFirst() : names.size() + " entries (" + shownNames + ")")
                + " to the Trash? They can be put back from there."
                + (folder.listedIn().isEmpty() ? "" : " Their own lines in " + folder.listedIn() + " are taken out.");
        final Object[] options = {"Move to Trash", "Cancel"};
        if (questions.ask(shown().tree(), Plain.text(text), "Move to the Trash", options) == 0) {
            intents.dispatch(new Intent.DeleteFiles(folder.name(), paths.stream().map(Path::toString).toList()));
        }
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
                watchOpen(false);
            });
        }
        if (searching()) {
            readUnread();
            refilter(true);
            cards.show(center, "found");
        } else {
            cards.show(center, "tree");
        }
    }

    /**
     * Reads, once, every closed folder never read or last read only as deep as it showed, so the filter searches every
     * level of the closed ones too; the open ones are watched whole while the filter has text.
     */
    private void readUnread() {
        final List<String> unread = folders.stream().map(FolderRoot::name)
                .filter(name -> !open(name) && (!read.containsKey(name) || partlyRead.contains(name)) && requested.add(name)).toList();
        if (!unread.isEmpty()) {
            intents.dispatch(new Intent.BrowseFolders(unread));
        }
    }

    /** Whether folder {@code name}'s row is open in the folders' tree. */
    private boolean open(final String name) {
        final TreePath row = folderRow(name);
        return row != null && tree.tree().isExpanded(row);
    }

    /**
     * Shows the matches. On new text ({@code reset}) the tree is built afresh with the folders leading to every match
     * open; on a read while the text stands, the tree keeps what the user opened, closed and selected, and only a
     * folder new to it is opened to its matches.
     */
    private void refilter(final boolean reset) {
        final String q = filter.getText().strip().toLowerCase(Locale.ROOT);
        final List<ViewSpec.TreeNode> rows = rows(f -> {
            final ViewSpec.TreeNode t = read.get(f.name());
            return t == null ? List.of() : matches(t.children(), q);
        }, false);
        final Set<String> opening = new HashSet<>(rows.stream().map(ViewSpec.TreeNode::label).toList());
        final ViewSpec.TreeNode root = new ViewSpec.TreeNode("Found", "", rows.isEmpty() ? List.of(placeholder(NO_MATCH)) : rows);
        if (reset) {
            found.setRoot(root, 1);
        } else {
            found.update(root);
            opening.removeAll(foundRows);
        }
        foundRows = Set.copyOf(rows.stream().map(ViewSpec.TreeNode::label).toList());
        // open the folders leading to a match, not the matches: a matching folder stays closed until opened
        for (int i = 0; i < found.tree().getRowCount() && i < MAX_FOUND_ROWS; i++) {
            final TreePath p = found.tree().getPathForRow(i);
            if (p.getPathCount() >= ROW + 1 && ((DefaultMutableTreeNode) p.getPathComponent(ROW)).getUserObject() instanceof ViewSpec.TreeNode row
                    && opening.contains(row.label())
                    && ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof ViewSpec.TreeNode n
                    && !n.children().isEmpty() && (isFolderRow(p) || !matches(n.label(), q))) {
                found.tree().expandRow(i);
            }
        }
    }

    /** Says a word beside a row, asking nothing: a balloon; tests record it. */
    interface Tell {
        Tell BALLOON = Balloon::show;

        void tell(JComponent owner, Point at, String text);
    }
}
