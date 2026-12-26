package dev.marregui.comando.ui.panels.files;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.tree.TreeView;

/**
 * The Files tab's search by name: the filter's tree of the matches and the folders leading to them, and the reads
 * that let it search the closed folders too.
 */
final class NameFilter {

    /** Matches collected and rows expanded at most, so a filter of one letter stays quick. */
    static final int MAX_FOUND_ROWS = 2_000;

    private final IntentSink intents;
    private final FolderRows rows;
    private final TreeView found;
    /** The latest tree read of each folder, by name. */
    private final Map<String, ViewSpec.TreeNode> read;
    /** The folders whose latest tree was read only as deep as it showed: a closed subfolder's entries are not in it. */
    private final Set<String> partlyRead;
    /** Folders read for the filter and not yet arrived: each is asked for once, not at every keystroke. */
    private final Set<String> requested = new HashSet<>();

    /** The folders the filter's tree shows, so a read that adds one opens it there without resetting the others. */
    private Set<String> foundRows = Set.of();

    NameFilter(
            final IntentSink intents,
            final FolderRows rows,
            final TreeView found,
            final Map<String, ViewSpec.TreeNode> read,
            final Set<String> partlyRead
    ) {
        this.intents = intents;
        this.rows = rows;
        this.found = found;
        this.read = read;
        this.partlyRead = partlyRead;
    }

    /**
     * {@code nodes} cut to the name matches of {@code q} and the folders above them; a match keeps its entries. It
     * stops at the first match past the {@code left}, one counter for the whole search, it may give: that one is left
     * out, and the counter below zero says there are more.
     */
    static List<ViewSpec.TreeNode> matches(final List<ViewSpec.TreeNode> nodes, final String q, final int[] left) {
        final List<ViewSpec.TreeNode> out = new ArrayList<>();
        for (final ViewSpec.TreeNode n : nodes) {
            if (left[0] < 0) {
                break;
            }
            if (matches(n.label(), q)) {
                left[0]--;
                if (left[0] >= 0) {
                    out.add(n);
                }
            } else if (!n.children().isEmpty()) {
                final List<ViewSpec.TreeNode> kids = matches(n.children(), q, left);
                if (!kids.isEmpty()) {
                    out.add(new ViewSpec.TreeNode(n.label(), n.detail(), n.link(), kids));
                }
            }
        }
        return out;
    }

    /** Forgets the folders asked for that are not among {@code keep}. */
    void retain(final Set<String> keep) {
        requested.retainAll(keep);
    }

    /** Moves what is known of folder {@code from} to its new name {@code to}. */
    void rename(final String from, final String to) {
        if (requested.remove(from)) {
            requested.add(to);
        }
    }

    /** Folder {@code name}'s tree arrived: it may be asked for again. */
    void arrived(final String name) {
        requested.remove(name);
    }

    /**
     * Reads, once, every closed folder never read or last read only as deep as it showed, so the filter searches every
     * level of the closed ones too; the open ones ({@code open}) are watched whole while the filter has text.
     */
    void readUnread(final Predicate<String> open) {
        final List<String> unread = rows.folders().stream().map(FolderRoot::name)
                .filter(name -> !open.test(name) && (!read.containsKey(name) || partlyRead.contains(name))
                        && requested.add(name))
                .toList();
        if (!unread.isEmpty()) {
            intents.dispatch(new Intent.BrowseFolders(unread));
        }
    }

    /**
     * Shows the matches of {@code text}. On new text ({@code reset}) the tree is built afresh with the folders leading
     * to every match open; on a read while the text stands, the tree keeps what the user opened, closed and selected,
     * and only a folder new to it is opened to its matches.
     */
    void refilter(final String text, final boolean reset, final KitJobs jobs) {
        final String q = text.strip().toLowerCase(Locale.ROOT);
        final int[] left = {MAX_FOUND_ROWS};
        final List<ViewSpec.TreeNode> matched = rows.rows(f -> {
            final ViewSpec.TreeNode t = read.get(f.name());
            return t == null ? List.of() : matches(t.children(), q, left);
        }, false, jobs);
        final Set<String> opening = new HashSet<>(matched.stream().map(ViewSpec.TreeNode::label).toList());
        final List<ViewSpec.TreeNode> shown = new ArrayList<>(matched);
        if (matched.isEmpty()) {
            shown.add(FolderRows.placeholder(FilesTab.NO_MATCH));
        } else if (left[0] < 0) {
            shown.add(FolderRows.placeholder("The first " + MAX_FOUND_ROWS + " matches: type more of the name"));
        }
        final ViewSpec.TreeNode root = new ViewSpec.TreeNode("Found", "", shown);
        if (reset) {
            found.setRoot(root, 1);
        } else {
            found.update(root);
            opening.removeAll(foundRows);
        }
        foundRows = Set.copyOf(matched.stream().map(ViewSpec.TreeNode::label).toList());
        // open the folders leading to a match, not the matches: a matching folder stays closed until opened
        for (int i = 0; i < found.tree().getRowCount() && i < MAX_FOUND_ROWS; i++) {
            final TreePath p = found.tree().getPathForRow(i);
            if (p.getPathCount() >= FilesTab.ROW + 1
                    && ((DefaultMutableTreeNode) p.getPathComponent(FilesTab.ROW)).getUserObject()
                            instanceof ViewSpec.TreeNode row
                    && opening.contains(row.label())
                    && ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject()
                            instanceof ViewSpec.TreeNode n
                    && !n.children().isEmpty() && (rows.isFolderRow(p) || !matches(n.label(), q))) {
                found.tree().expandRow(i);
            }
        }
    }

    private static boolean matches(final String label, final String q) {
        return label.toLowerCase(Locale.ROOT).contains(q);
    }
}
