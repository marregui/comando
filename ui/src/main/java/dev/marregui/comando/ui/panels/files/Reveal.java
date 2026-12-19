package dev.marregui.comando.ui.panels.files;

import java.awt.Point;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.tree.TreeView;



/**
 * The Files tab's walk down to a file a panel asked to be shown (record 119): every row and folder on its way opened,
 * a step at a time as their trees arrive, and the file selected, or a word beside the tree when it does not show.
 */
final class Reveal {

    private final TreeView tree;
    private final FolderRows rows;
    /** The latest tree read of each folder, by name. */
    private final Map<String, ViewSpec.TreeNode> read;
    /** Where the words beside a row go. */
    private final Supplier<FilesTab.Tell> tell;
    /** Runs as the walk ends, after it is no longer under way and before what ends it shows. */
    private final Runnable ended;

    /** The file a panel asked to be shown, until its folders have been read and it is selected; null when none. */
    private Path revealing;

    Reveal(
            final TreeView tree,
            final FolderRows rows,
            final Map<String, ViewSpec.TreeNode> read,
            final Supplier<FilesTab.Tell> tell,
            final Runnable ended
    ) {
        this.tree = tree;
        this.rows = rows;
        this.read = read;
        this.tell = tell;
        this.ended = ended;
    }

    /** Starts the walk down to {@code file}, absolute and normalized; {@link #next} takes it. */
    void start(final Path file) {
        revealing = file;
    }

    /** Whether a walk is under way. */
    boolean underWay() {
        return revealing != null;
    }

    /** The next step of the walk: as far down as the trees read allow; done once the file is selected. */
    void next() {
        if (revealing == null) {
            return;
        }
        final Path file = revealing;
        final Optional<FolderRoot> holder = rows.holder(file);
        TreePath at = holder.map(f -> rows.folderRow(tree.tree(), f.name())).orElse(null);
        if (at == null) {
            end();
            tell.get().tell(tree.tree(), new Point(8, 8),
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
                if (child.getUserObject() instanceof ViewSpec.TreeNode n && n.label().equals(name)
                        && !FolderRows.isGroupRow(n) && rows.nodeFolder(child).isEmpty()) {
                    next = child;
                }
            }
            if (next == null) {
                if (!read.containsKey(f.name()) || notRead(node)) {
                    return; // its tree, or this folder's part of it, is on its way: show() goes on
                }
                end();
                tell.get().tell(tree.tree(), FilesMenu.below(tree, at),
                        "The tab does not show " + rel + " (left out, or not read)");
                return;
            }
            at = at.pathByAddingChild(next);
            if (i < rel.getNameCount() - 1) {
                tree.tree().expandPath(at);
            }
        }
        end();
        tree.tree().setSelectionPath(at);
        tree.tree().scrollPathToVisible(at);
        tree.tree().requestFocusInWindow();
    }

    /** Whether {@code node} is a subfolder whose entries were not read, as the folder holding it was closed. */
    private static boolean notRead(final DefaultMutableTreeNode node) {
        return node.getChildCount() == 1
                && ((DefaultMutableTreeNode) node.getChildAt(0)).getUserObject() instanceof ViewSpec.TreeNode n
                && n.label().equals(ViewSpec.TreeNode.MORE) && n.detail().equals(ViewSpec.TreeNode.NOT_READ);
    }

    private void end() {
        revealing = null;
        ended.run();
    }
}
