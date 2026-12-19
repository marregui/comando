package dev.marregui.comando.ui.panels.files;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.ui.kit.tree.TreeView;



/**
 * Which of the Files tab's folders its watch reads ({@link Intent.WatchFolders}): those whose rows are open, each as
 * deep as it shows, sent only when they changed.
 */
final class WatchedFolders {

    /** Where the tab's open folders go to be read; the sidebar's tabs share one watch. */
    private final FolderWatch.Part watch;
    private final TreeView tree;
    private final FolderRows rows;

    /** The open folders as last sent in {@link Intent.WatchFolders}; the adapter starts watching none. */
    private List<String> watched = List.of();
    /** The open folders' open subfolders as last sent in {@link Intent.WatchFolders}, by folder name. */
    private Map<String, List<String>> watchedOpen = Map.of();

    WatchedFolders(final FolderWatch.Part watch, final TreeView tree, final FolderRows rows) {
        this.watch = watch;
        this.tree = tree;
        this.rows = rows;
    }

    /** Whether folder {@code name}'s row is open in the folders' tree. */
    boolean open(final String name) {
        final TreePath row = rows.folderRow(tree.tree(), name);
        return row != null && tree.tree().isExpanded(row);
    }

    /**
     * The open folders, in their order, each with its open subfolders so it is read only as deep as it shows; sent
     * when they changed, or when {@code force} and any is open. While {@code searching}, the open folders are read
     * whole, as the filter searches every level; unless {@code reading}, none is sent.
     */
    void send(final boolean reading, final boolean searching, final boolean force) {
        final List<String> open = new ArrayList<>();
        for (final FolderRoot f : rows.folders()) {
            final TreePath row = rows.folderRow(tree.tree(), f.name());
            if (row != null && tree.tree().isExpanded(row)) {
                open.add(f.name());
            }
        }
        final List<String> sent = reading ? open : List.of();
        final Map<String, List<String>> inside = !reading || searching ? Map.of() : openInside(open);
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
            if (n == root || rows.isFolderRow(n)) {
                continue;
            }
            final Optional<FolderRoot> f = rows.folderOf(p);
            final Optional<Path> dir = rows.folderPath(n);
            if (f.isPresent() && dir.isPresent() && inside.containsKey(f.get().name())) {
                inside.get(f.get().name()).add(dir.get().toAbsolutePath().normalize().toString());
            }
        }
        final Map<String, List<String>> sorted = new HashMap<>();
        inside.forEach((name, paths) -> sorted.put(name, paths.stream().sorted().toList()));
        return Map.copyOf(sorted);
    }
}
