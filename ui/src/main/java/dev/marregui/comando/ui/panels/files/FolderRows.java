package dev.marregui.comando.ui.panels.files;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import javax.swing.JTree;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;



/**
 * The Files tab's tree model: which rows the configured folders make (record 118), and back from a row or a node to
 * the folder it is or lies in, and to the path it stands for.
 */
final class FolderRows {

    /** The git repositories of the open folders, as last read: a group's row names its repository's commit. */
    private final RepoChanges changes;

    private List<FolderRoot> folders = List.of();
    /** The folders and the rows of their groups ({@link FolderRoot#groupRoots}): every folder read. */
    private List<FolderRoot> all = List.of();
    /** The folders' index file names, lower case, as each cell's icon asks: made when the folders change. */
    private Set<String> indexNames = Set.of();
    /** The kit's root and its newer release, one per line; empty without a kit. */
    private String kitRelease = "";

    FolderRows(final RepoChanges changes) {
        this.changes = changes;
    }

    static boolean isGroupRow(final ViewSpec.TreeNode n) {
        return n.link().startsWith(FilesTab.GROUP_LINK);
    }

    static boolean isJobs(final ViewSpec.TreeNode n) {
        return FilesTab.JOBS_LINK.equals(n.link());
    }

    static boolean isGroupNode(final DefaultMutableTreeNode n) {
        return n.getUserObject() instanceof ViewSpec.TreeNode node && isGroupRow(node);
    }

    static boolean isJobsNode(final DefaultMutableTreeNode n) {
        return n.getUserObject() instanceof ViewSpec.TreeNode node && isJobs(node);
    }

    static boolean isTopNode(final DefaultMutableTreeNode n) {
        return isTopPath(n.getPath());
    }

    /** Whether {@code path} ends at a top-level row. */
    static boolean isTopPath(final Object[] path) {
        return path.length == FilesTab.ROW + 1;
    }

    static ViewSpec.TreeNode placeholder(final String label) {
        return new ViewSpec.TreeNode(label, "", List.of());
    }

    /** A folder node's name in a title: its row's name, then the subfolders leading to it. */
    static String title(final TreePath p) {
        final Object[] path = p.getPath();
        final StringBuilder out = new StringBuilder();
        for (int i = FilesTab.ROW; i < path.length; i++) {
            if (((DefaultMutableTreeNode) path[i]).getUserObject() instanceof ViewSpec.TreeNode c) {
                out.append(out.isEmpty() ? "" : "/").append(c.label());
            }
        }
        return out.toString();
    }

    /** A file's path from its link; a subfolder's from its folder, whose row is at {@code at}, and names under it. */
    static Path pathOf(final FolderRoot folder, final TreePath p, final int at, final ViewSpec.TreeNode n) {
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

    /** Takes the folders the tab shows, in its order. */
    void set(final List<FolderRoot> now) {
        folders = now;
        all = FolderRoot.withGroupRoots(folders);
        indexNames = FileIcons.indexNames(folders);
    }

    List<FolderRoot> folders() {
        return folders;
    }

    List<FolderRoot> all() {
        return all;
    }

    Set<String> indexNames() {
        return indexNames;
    }

    String kitRelease() {
        return kitRelease;
    }

    void kitRelease(final String now) {
        kitRelease = now;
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

    /**
     * The icon of a folder's top-level row, as configured; empty for any other node. A row is known by its name and
     * its detail, which no entry inside a folder has (theirs count entries), so a subfolder named as a folder keeps the
     * folder icon.
     */
    Optional<String> rowIcon(final ViewSpec.TreeNode n) {
        if (isJobs(n)) {
            return Optional.of(FilesTab.JOBS_ICON);
        }
        return rowFolder(n).map(FileIcons::rowIconName);
    }

    /** The folder of the tab holding {@code file} (absolute, normalized) most closely: Memory rather than Kit. */
    Optional<FolderRoot> holder(final Path file) {
        return folders.stream().filter(f -> f.contains(file) && !excluded(f, file))
                .max(Comparator.comparingInt(f -> Path.of(f.path()).normalize().getNameCount()));
    }

    /**
     * The path of a folder node: a folder row's configured path, a subfolder's from the nearest folder row above it and
     * the names leading to it; empty for a file, a placeholder or a note.
     */
    Optional<Path> folderPath(final DefaultMutableTreeNode n) {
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

    /** Whether {@code n} is a folder's row: a top-level one or a group's folder inside its row. */
    boolean isFolderRow(final DefaultMutableTreeNode n) {
        return nodeFolder(n).isPresent();
    }

    boolean isFolderRow(final TreePath p) {
        return isFolderRow((DefaultMutableTreeNode) p.getLastPathComponent());
    }

    /** The folder whose row {@code o}, a tree node, is; empty for any other node. */
    Optional<FolderRoot> nodeFolder(final Object o) {
        return o instanceof DefaultMutableTreeNode n && n.getUserObject() instanceof ViewSpec.TreeNode node
                && !isJobs(node) && n.getLevel() >= FilesTab.ROW && n.getLevel() <= FilesTab.ROW + 1
                ? rowFolder(node) : Optional.empty();
    }

    /**
     * The folder whose row {@code n} is: a group's row by its link; any other by its name and detail, a row's detail
     * being its path, which no entry inside has.
     */
    Optional<FolderRoot> rowFolder(final ViewSpec.TreeNode n) {
        if (isGroupRow(n)) {
            final String name = n.link().substring(FilesTab.GROUP_LINK.length());
            return all.stream().filter(f -> f.name().equals(name)).findFirst();
        }
        return all.stream().filter(f -> label(f).equals(n.label()) && rowDetail(f).equals(n.detail())).findFirst();
    }

    /** Where in {@code path} the nearest folder row is, counting from the top; -1 when none. */
    int folderIndex(final Object[] path) {
        for (int i = Math.min(path.length - 1, FilesTab.ROW + 1); i >= FilesTab.ROW; i--) {
            if (nodeFolder(path[i]).isPresent()) {
                return i;
            }
        }
        return -1;
    }

    /** The folder of the nearest folder row on {@code path}, the node's own when it is one. */
    Optional<FolderRoot> folderOf(final TreePath path) {
        final int at = folderIndex(path.getPath());
        return at < 0 ? Optional.empty() : nodeFolder(path.getPathComponent(at));
    }

    /** The row of folder {@code name} in {@code tree}, top-level or a group's folder inside its row; else null. */
    TreePath folderRow(final JTree tree, final String name) {
        final DefaultMutableTreeNode root = (DefaultMutableTreeNode) tree.getModel().getRoot();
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
     * The top-level rows (record 118): a folder in no group as its own row; a group's folders under one row, the
     * group's name in capitals: the folder itself for a group of one, which leads with the Jobs row for the kit's
     * group, else the folder holding them ({@link FolderRoot#groupRoots}), holding only them
     * (record 152). A group whose folders share no parent shows them as rows of their own.
     * {@code kids} gives a folder's entries; with {@code keepEmpty} false, a row with none is left out, as the filter's
     * tree wants. {@code jobs} as last read.
     */
    List<ViewSpec.TreeNode> rows(
            final Function<FolderRoot, List<ViewSpec.TreeNode>> kids,
            final boolean keepEmpty,
            final KitJobs jobs
    ) {
        final List<FolderRoot> roots = FolderRoot.groupRoots(folders);
        final List<ViewSpec.TreeNode> rows = new ArrayList<>();
        final Set<String> done = new HashSet<>();
        for (final FolderRoot f : folders) {
            if (!f.group().isEmpty() && !done.add(f.group())) {
                continue;
            }
            final List<FolderRoot> members = f.group().isEmpty() ? List.of(f)
                    : folders.stream().filter(x -> x.group().equals(f.group())).toList();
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
                if (keepEmpty && jobs.read() && f.group().equals(FilesTab.JOBS_GROUP)) {
                    inside.add(jobsRow(jobs));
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

    ViewSpec.TreeNode jobsRow(final KitJobs jobs) {
        return new ViewSpec.TreeNode(FilesTab.JOBS, KitJobsText.detail(jobs), FilesTab.JOBS_LINK, List.of());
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

    /** A folder's row's detail: its path. */
    private static String rowDetail(final FolderRoot f) {
        return Labels.shortPath(f.path());
    }

    /** A folder's row's name: its group's in capitals for the only folder of a group, else its own. */
    private String label(final FolderRoot f) {
        if (f.group().isEmpty() || folders.stream().filter(x -> x.group().equals(f.group())).count() != 1
                || !folders.contains(f)) {
            return f.name();
        }
        return f.group().toUpperCase(Locale.ROOT);
    }

    /** Adds {@code f}'s row holding {@code inside} to {@code rows}, unless it is empty and empty rows are left out. */
    private void add(
            final List<ViewSpec.TreeNode> rows,
            final FolderRoot f,
            final List<ViewSpec.TreeNode> inside,
            final boolean keepEmpty
    ) {
        if (keepEmpty || !inside.isEmpty()) {
            rows.add(new ViewSpec.TreeNode(label(f), rowDetail(f), inside));
        }
    }

    /**
     * A group's row (record 119): its name in capitals, no icon, its repository's commit for detail (and the kit's
     * newer release), known by its link rather than by a path it no longer shows.
     */
    private void addGroup(
            final List<ViewSpec.TreeNode> rows,
            final FolderRoot f,
            final List<ViewSpec.TreeNode> inside,
            final boolean keepEmpty
    ) {
        if (keepEmpty || !inside.isEmpty()) {
            rows.add(new ViewSpec.TreeNode(label(f), groupDetail(f), FilesTab.GROUP_LINK + f.name(), inside));
        }
    }

    /** A group's row's detail: the short commit of the repository whose top it is, and the kit's newer release. */
    private String groupDetail(final FolderRoot f) {
        final Path dir = Path.of(f.path()).toAbsolutePath().normalize();
        final String head = changes.repos().stream()
                .filter(r -> Path.of(r.root()).toAbsolutePath().normalize().equals(dir))
                .map(RepoStatus::shortHead).findFirst().orElse("");
        final String[] kit = kitRelease.split("\n", -1);
        final String newer = kit.length == 2 && kit[0].equals(dir.toString()) && !kit[1].isEmpty()
                ? kit[1] + " available" : "";
        return head.isEmpty() ? newer : newer.isEmpty() ? head : head + " · " + newer;
    }

    /** The group a top-level row is: its folder's, the kit's for a jobs' row of its own; empty for none. */
    private String groupOf(final ViewSpec.TreeNode row) {
        return isJobs(row) ? FilesTab.JOBS_GROUP : rowFolder(row).map(FolderRoot::group).orElse("");
    }
}
