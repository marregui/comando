package dev.marregui.comando.ui.panels.files;

import java.awt.Color;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.swing.Icon;
import javax.swing.tree.DefaultMutableTreeNode;

import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.icon.RowIcon;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

/**
 * How the Files tab says what git sees (record 98): the marks after the names leading down to a changed or a new
 * file, the colour of a file in conflict, and the hover text of a repository's folders.
 */
final class RepoMarks {

    /** The git repositories of the open folders, as last read. */
    private final RepoChanges changes;
    private final FolderRows rows;

    /** The files the user opened: a new file opened once is marked no more. */
    private OpenedFiles opened = OpenedFiles.inMemory();
    private Runnable stopHearingOpened = () -> { };
    /** The folders on the way down to a new file not opened yet. */
    private Set<Path> towardsNew = Set.of();
    /** The folders on the way down to a file git tracks that differs from {@code HEAD}. */
    private Set<Path> towardsChanged = Set.of();
    /** The arrow and the dot after one name, made once. */
    private Icon changedAndNew;

    RepoMarks(final RepoChanges changes, final FolderRows rows) {
        this.changes = changes;
        this.rows = rows;
    }

    /** What a repository's top folder says on hover: its branch, and what it holds that its last commit does not. */
    static String repoTip(final RepoStatus r) {
        return changesTip(r, r.changes(), "");
    }

    /** {@code folder}'s path inside {@code repo}, relative to its top folder; empty for the top folder itself. */
    static String inside(final RepoStatus repo, final Path folder) {
        return Path.of(repo.root()).toAbsolutePath().normalize().relativize(folder).toString().replace('\\', '/');
    }

    /**
     * The files the user opens from now on, and those opened before; {@code changed} runs each time they change. The
     * files heard before are heard no more.
     */
    void listen(final OpenedFiles files, final Runnable changed) {
        stopHearingOpened.run();
        opened = files;
        stopHearingOpened = files.listen(changed);
    }

    /** Works out which folders lead down to a new file or a changed one; the trees are repainted by the caller. */
    void remark() {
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
    }

    /** Red for a file in conflict, as an error is; none for anything else, the jobs' row aside. */
    Color colorOf(final DefaultMutableTreeNode n) {
        if (!(n.getUserObject() instanceof ViewSpec.TreeNode node) || changes.repos().isEmpty()
                || !node.link().startsWith(SourceLinks.SCHEME)) {
            return null;
        }
        return changes.of(Path.of(SourceLinks.path(node.link())))
                .filter(k -> k == RepoStatus.Kind.CONFLICTED).map(_ -> Theme.DANGER).orElse(null);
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
        return rows.folderPath(n).map(p -> p.toAbsolutePath().normalize()).filter(this::leadsToNew).isPresent();
    }

    /** Whether {@code n} is a file git tracks that differs from {@code HEAD}: changed, added, renamed, in conflict. */
    boolean isChanged(final DefaultMutableTreeNode n) {
        if (!(n.getUserObject() instanceof ViewSpec.TreeNode node) || !node.link().startsWith(SourceLinks.SCHEME)) {
            return false;
        }
        return changes.of(Path.of(SourceLinks.path(node.link())))
                .filter(k -> k != RepoStatus.Kind.UNTRACKED).isPresent();
    }

    /** Whether {@code n} is a folder (a folder row or a subfolder) on the way down to a file {@link #isChanged}. */
    boolean holdsChanged(final DefaultMutableTreeNode n) {
        return rows.folderPath(n).filter(p -> towardsChanged.contains(p.toAbsolutePath().normalize())).isPresent();
    }

    /** The repository whose top folder node {@code n} is, a folder row or a subfolder; empty for any other node. */
    Optional<RepoStatus> repoAt(final DefaultMutableTreeNode n) {
        return changes.repos().isEmpty() ? Optional.empty() : rows.folderPath(n).flatMap(changes::repoAt);
    }

    /**
     * The marks after a node's name: a row's rising arrow while what it holds differs from {@code HEAD} (a repository's
     * top folder's anywhere), and the same arrow on the way down to each file git tracks that differs and on the file
     * (record 97); the dot on the way down to a new file not opened yet; both on a node that has both. The jobs' row
     * aside.
     */
    Icon marks(final DefaultMutableTreeNode n) {
        if (changes.repos().isEmpty()) {
            return null;
        }
        // asked for every row at every paint: the folder's path is worked out once
        final Optional<Path> folder = rows.folderPath(n);
        final boolean changed;
        final boolean fresh;
        if (folder.isPresent()) {
            final Path p = folder.get();
            final Path at = p.toAbsolutePath().normalize();
            changed = towardsChanged.contains(at)
                    || changes.repoAt(p).filter(r -> !r.changes().isEmpty()).isPresent()
                    || rows.isFolderRow(n) && changes.holdsChanges(p) || isChanged(n);
            fresh = leadsToNew(at) || isNew(n);
        } else {
            changed = isChanged(n);
            fresh = isNew(n);
        }
        if (changed && fresh) {
            if (changedAndNew == null) {
                changedAndNew = new RowIcon(Icons.get(FilesTab.CHANGES_ICON), Icons.get(FilesTab.NEW_ICON));
            }
            return changedAndNew;
        }
        return changed ? Icons.get(FilesTab.CHANGES_ICON) : fresh ? Icons.get(FilesTab.NEW_ICON) : null;
    }

    /**
     * A node's hover text, the jobs' row aside: a group's row's, a repository's top folder's, a top-level row's in a
     * repository, else what leads down to a new or a changed file, or a changed file's; null for none.
     */
    String tip(final DefaultMutableTreeNode n) {
        return FolderRows.isGroupNode(n) ? groupTip(n)
                : repoAt(n).map(RepoMarks::repoTip).or(() -> rowTip(n))
                .orElse(holdsNew(n) ? FilesTab.NEW_TIP : isChanged(n) ? FilesTab.CHANGED_FILE_TIP
                        : holdsChanged(n) ? FilesTab.CHANGED_TIP : null);
    }

    /** Adds the folders from {@code file}'s up to {@code root} to {@code into}, stopping at one already there. */
    private static void addFolders(final Path file, final Path root, final Set<Path> into) {
        for (Path p = file.getParent(); p != null && p.startsWith(root); p = p.getParent()) {
            if (!into.add(p)) {
                return;
            }
        }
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

    private boolean leadsToNew(final Path folder) {
        return towardsNew.contains(folder)
                || changes.of(folder).filter(k -> k == RepoStatus.Kind.UNTRACKED).isPresent();
    }

    /** A top-level row's hover text in a repository: the branch, and what it holds that the last commit does not. */
    private Optional<String> rowTip(final DefaultMutableTreeNode n) {
        if (!FolderRows.isTopNode(n) || FolderRows.isJobsNode(n)) {
            return Optional.empty();
        }
        final Optional<Path> folder = rows.folderPath(n).map(p -> p.toAbsolutePath().normalize());
        return folder.flatMap(changes::repoOf)
                .map(r -> changesTip(r, RepoChanges.changesIn(r, inside(r, folder.get())), " here"));
    }

    /** A group's row's tooltip: where it is, then its repository's branch and changes. */
    private String groupTip(final DefaultMutableTreeNode n) {
        final String where = rows.nodeFolder(n).map(f -> Labels.shortPath(f.path())).orElse("");
        return repoAt(n).map(r -> Plain.text(where + " · ") + repoTip(r))
                .orElse(where.isEmpty() ? null : Plain.text(where));
    }
}
