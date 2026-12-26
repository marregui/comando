package dev.marregui.comando.ui.widgets.changes;

import java.awt.Component;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.Action;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JTree;
import javax.swing.KeyStroke;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.TreePath;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.async.OnEdt;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

import static org.assertj.core.api.Assertions.assertThat;

/// [ChangesWidget]: the uncommitted files of each repository as a tree, grouped by kind and folder.
/// - a repository lists changed, untracked and removed files by folder, with single-folder chains in one row
/// - repositories of one name are told apart by path; an unreadable one says why
/// - one path deleted from the index and untracked is two rows
/// - everything comes open; selecting a file follows its comparison and activating it opens it
/// - F7 and ⇧F7 select the next and the previous file, past the rows of folders and groups, and stop at the ends
/// - a new read keeps what the user closed and selected, sends nothing, and an unmounted widget follows no more
/// - the selection's menu rolls back or removes every file in it after one question
@ExtendWith(OnEdt.class)
class ChangesWidgetTest {

    private static final RepoStatus REPO = new RepoStatus("/w/eden", "ENG-1", List.of(
            change("server/src/main/java/a/A.java", RepoStatus.Kind.MODIFIED),
            change("server/src/main/java/a/B.java", RepoStatus.Kind.ADDED),
            change("README.md", RepoStatus.Kind.DELETED),
            change("notes/x.md", RepoStatus.Kind.UNTRACKED)), false, "");

    private final List<Intent> sent = new ArrayList<>();
    private final RepoChanges changes = new RepoChanges();
    private final List<Path> opened = new ArrayList<>();

    /// [ChangesWidget#build] names the repository with its branch and count, groups files as changed, untracked and
    /// removed, joins a chain of single folders into one row, and makes one target per file.
    @Test
    void aRepositoryListsWhatChangedWhatIsUntrackedAndWhatWentByFolder() {
        final Map<String, ChangesWidget.Target> targets = new HashMap<>();
        final ViewSpec.TreeNode root = ChangesWidget.build(List.of(REPO), targets);
        final ViewSpec.TreeNode repo = root.children().getFirst();
        assertThat(repo.label()).isEqualTo("eden");
        assertThat(repo.detail()).isEqualTo("ENG-1 · 4 changes");
        assertThat(repo.children()).extracting(ViewSpec.TreeNode::label)
                .containsExactly(ChangesWidget.CHANGED, ChangesWidget.UNTRACKED, ChangesWidget.REMOVED);
        final ViewSpec.TreeNode changed = repo.children().getFirst();
        assertThat(changed.detail()).isEqualTo("2 files");
        assertThat(changed.children()).extracting(ViewSpec.TreeNode::label)
                .as("a chain of single folders in one row").containsExactly("server/src/main/java/a");
        assertThat(changed.children().getFirst().children()).extracting(ViewSpec.TreeNode::label)
                .containsExactly("A.java", "B.java");
        assertThat(repo.children().get(1).children()).extracting(ViewSpec.TreeNode::label).containsExactly("notes");
        final ViewSpec.TreeNode removed = repo.children().get(2);
        assertThat(removed.children()).extracting(ViewSpec.TreeNode::label).containsExactly("README.md");
        assertThat(removed.children().getFirst().detail()).isEqualTo("deleted");
        assertThat(targets).hasSize(4);
    }

    /// Two repositories with the same folder name are labelled by full path, and a clean one says so.
    @Test
    void twoRepositoriesOfOneNameAreToldApartByPath() {
        final RepoStatus other = new RepoStatus("/z/eden", "main", List.of(), false, "");
        final ViewSpec.TreeNode root = ChangesWidget.build(List.of(REPO, other), new HashMap<>());
        assertThat(root.children()).extracting(ViewSpec.TreeNode::label).containsExactly("/w/eden", "/z/eden");
        assertThat(root.children().get(1).detail()).isEqualTo("main · " + ChangesWidget.CLEAN);
    }

    /// A path both deleted and untracked yields two targets, one per kind.
    @Test
    void onePathDeletedFromTheIndexAndUntrackedIsTwoRowsEachOpeningItsOwnComparison() {
        final Map<String, ChangesWidget.Target> targets = new HashMap<>();
        ChangesWidget.build(List.of(new RepoStatus("/r", "main", List.of(change("a.txt", RepoStatus.Kind.DELETED),
                change("a.txt", RepoStatus.Kind.UNTRACKED)), false, "")), targets);
        assertThat(targets.values()).extracting(t -> t.change().kind())
                .containsExactlyInAnyOrder(RepoStatus.Kind.DELETED, RepoStatus.Kind.UNTRACKED);
    }

    /// When a new file splits a folder chain, the folder the user closed stays closed, a new folder comes open, and the
    /// selection stays.
    @Test
    void aClosedFolderStaysClosedAndTheSelectionStaysWhenItsChainSplits() {
        final ChangesWidget w = widget();
        changes.set(List.of(REPO));
        final JTree tree = w.tree().tree();
        tree.collapseRow(rowOf(tree, "server/src/main/java/a"));
        tree.setSelectionRow(rowOf(tree, "README.md"));
        final List<RepoStatus.FileChange> more = new ArrayList<>(REPO.changes());
        more.add(change("server/src/main/java/b/C.java", RepoStatus.Kind.MODIFIED));
        changes.set(List.of(new RepoStatus(REPO.root(), REPO.branch(), more, false, "")));
        assertThat(rowShown(tree, "server/src/main/java")).as("the chain split").isTrue();
        assertThat(tree.isExpanded(tree.getPathForRow(rowOf(tree, "a")))).as("the folder the user closed").isFalse();
        assertThat(tree.isExpanded(tree.getPathForRow(rowOf(tree, "b")))).as("a new folder comes open").isTrue();
        assertThat(
                ((ViewSpec.TreeNode) ((DefaultMutableTreeNode) tree.getSelectionPath()
                        .getLastPathComponent()).getUserObject()).label())
                .isEqualTo("README.md");
    }

    /// A failed read shows its reason under the repository; no repositories shows the empty-state row.
    @Test
    void aRepositoryThatCannotBeReadSaysWhy() {
        final ViewSpec.TreeNode root =
                ChangesWidget.build(List.of(RepoStatus.failed("/w/eden", "not a git repository")), new HashMap<>());
        assertThat(root.children().getFirst().children().getFirst().label())
                .isEqualTo("✗ cannot be read: not a git repository");
        assertThat(ChangesWidget.build(List.of(), new HashMap<>()).children().getFirst().label())
                .isEqualTo(ChangesWidget.NO_REPOS);
    }

    /// All ten rows come open; selecting a file sends `OpenChange` to follow it, and activating it sends `OpenChange`
    /// to open it.
    @Test
    void everythingComesOpenAndAFileOpensItsComparison() {
        final ChangesWidget w = widget();
        changes.set(List.of(REPO));
        final JTree tree = w.tree().tree();
        assertThat(tree.getRowCount()).as("repository, three groups, two folders, four files").isEqualTo(10);
        final int row = rowOf(tree, "A.java");
        tree.setSelectionRow(row);
        assertThat(sent).containsExactly(new Intent.OpenChange("/w/eden", REPO.changes().getFirst(), ChangeAsk.FOLLOW));
        sent.clear();
        w.tree().tree().getActionMap().get("activate").actionPerformed(null);
        assertThat(sent).containsExactly(new Intent.OpenChange("/w/eden", REPO.changes().getFirst(), ChangeAsk.OPEN));
    }

    /// With nothing selected F7 selects the first file; then F7 selects the next file, past the Untracked group's
    /// and its folder's rows, each move following its comparison; F7 on the last file keeps it, and ⇧F7 goes back.
    @Test
    void f7AndShiftF7SelectTheNextAndThePreviousFile() {
        final ChangesWidget w = widget();
        changes.set(List.of(REPO));
        final JTree tree = w.tree().tree();
        final KeyStroke next = KeyStroke.getKeyStroke(KeyEvent.VK_F7, 0);
        final KeyStroke previous = KeyStroke.getKeyStroke(KeyEvent.VK_F7, InputEvent.SHIFT_DOWN_MASK);

        assertThat(press(tree, next)).as("F7 is the view's own key").isTrue();
        assertThat(selectedLabel(tree)).isEqualTo("A.java");
        press(tree, next);
        assertThat(selectedLabel(tree)).isEqualTo("B.java");
        sent.clear();
        press(tree, next);
        assertThat(selectedLabel(tree)).as("past the group's and the folder's rows").isEqualTo("x.md");
        assertThat(sent).containsExactly(new Intent.OpenChange("/w/eden", REPO.changes().get(3), ChangeAsk.FOLLOW));
        press(tree, next);
        press(tree, next);
        assertThat(selectedLabel(tree)).as("the last file stays").isEqualTo("README.md");
        assertThat(press(tree, previous)).as("⇧F7 is the view's own key").isTrue();
        assertThat(selectedLabel(tree)).isEqualTo("x.md");
    }

    /// A new read keeps a closed group closed and the selection selected without sending an intent; after unmount,
    /// reads no longer change the tree.
    @Test
    void aNewReadKeepsWhatTheUserClosedAndSelectedAndSendsNothing() {
        final ChangesWidget w = widget();
        changes.set(List.of(REPO));
        final JTree tree = w.tree().tree();
        tree.collapseRow(rowOf(tree, ChangesWidget.UNTRACKED));
        tree.setSelectionRow(rowOf(tree, "B.java"));
        sent.clear();
        final List<RepoStatus.FileChange> more = new ArrayList<>(REPO.changes());
        more.add(change("docs/new.md", RepoStatus.Kind.UNTRACKED));
        changes.set(List.of(new RepoStatus(REPO.root(), REPO.branch(), more, false, "")));
        assertThat(sent).as("the selection restored is not the user's move").isEmpty();
        assertThat(tree.isExpanded(tree.getPathForRow(rowOf(tree, ChangesWidget.UNTRACKED)))).isFalse();
        assertThat(
                ((ViewSpec.TreeNode) ((DefaultMutableTreeNode) tree.getSelectionPath()
                        .getLastPathComponent()).getUserObject()).label())
                .isEqualTo("B.java");
        w.unmount();
        changes.set(List.of());
        assertThat(tree.getRowCount()).as("unmounted: no longer follows").isGreaterThan(1);
    }

    /// A selected group stands for every file under it; the menu's roll back asks once and sends all files, cancel
    /// sends nothing, and remove sends all; a single deleted file's menu offers compare and roll back but not remove.
    @Test
    void theSelectionsMenuRollsBackOrRemovesEveryFileInItAfterOneQuestion() {
        final List<String> calls = new ArrayList<>();
        final List<String> asked = new ArrayList<>();
        final int[] answer = {1};
        final ChangesWidget.Actions recorder = new ChangesWidget.Actions() {
            @Override
            public void rollBack(final String root, final List<RepoStatus.FileChange> changes) {
                calls.add("rollBack " + root + " "
                        + String.join(",", changes.stream().map(RepoStatus.FileChange::path).toList()));
            }

            @Override
            public void remove(final String root, final List<String> paths) {
                calls.add("remove " + root + " " + String.join(",", paths));
            }
        };
        final ChangesWidget w = new ChangesWidget(new WidgetContext(sent::add, new ActionRegistry()), changes,
                opened::add, recorder,
                (_, text, _, _) -> {
                    asked.add(text);
                    return answer[0];
                });
        changes.set(List.of(REPO));
        final JTree tree = w.tree().tree();
        final TreePath group = tree.getPathForRow(rowOf(tree, ChangesWidget.CHANGED));
        final TreePath note = tree.getPathForRow(rowOf(tree, "x.md"));
        tree.setSelectionPaths(new TreePath[] {group, note});
        assertThat(w.chosen()).as("a group stands for every file under it").extracting(t -> t.change().path())
                .containsExactly("server/src/main/java/a/A.java", "server/src/main/java/a/B.java", "notes/x.md");
        final JPopupMenu menu = w.menuFor(node(group));
        assertThat(items(menu)).containsExactly("Roll back 3 files to HEAD…", "Move 3 files to the Trash…");

        ((JMenuItem) menu.getComponent(0)).doClick();
        assertThat(calls).as("cancelled").isEmpty();
        answer[0] = 0;
        ((JMenuItem) menu.getComponent(0)).doClick();
        assertThat(asked.getLast()).startsWith("Roll back 3 files to HEAD? The versions you have go to the Trash");
        assertThat(calls).containsExactly(
                "rollBack /w/eden server/src/main/java/a/A.java,server/src/main/java/a/B.java,notes/x.md");
        ((JMenuItem) menu.getComponent(1)).doClick();
        assertThat(calls.getLast())
                .isEqualTo("remove /w/eden server/src/main/java/a/A.java,server/src/main/java/a/B.java,notes/x.md");

        final TreePath readme = tree.getPathForRow(rowOf(tree, "README.md"));
        tree.setSelectionPath(readme);
        final JPopupMenu one = w.menuFor(node(readme));
        assertThat(items(one)).containsExactly("Compare with HEAD", "Roll back README.md to HEAD…",
                "Move to the Trash…");
        assertThat(one.getComponents())
                .filteredOn(c -> c instanceof JMenuItem m && m.getText().equals("Move to the Trash…"))
                .as("a removed file is not removed again").allMatch(c -> !c.isEnabled());
    }

    private static RepoStatus.FileChange change(final String path, final RepoStatus.Kind kind) {
        return new RepoStatus.FileChange(path, "", kind);
    }

    private static boolean rowShown(final JTree tree, final String label) {
        try {
            rowOf(tree, label);
            return true;
        } catch (final AssertionError _) {
            return false;
        }
    }

    /// Runs `tree`'s own binding for `key`, as a key typed in it would; false when it has none.
    private static boolean press(final JTree tree, final KeyStroke key) {
        final Object name = tree.getInputMap(JComponent.WHEN_FOCUSED).get(key);
        final Action a = name == null ? null : tree.getActionMap().get(name);
        if (a == null) {
            return false;
        }
        a.actionPerformed(new ActionEvent(tree, ActionEvent.ACTION_PERFORMED, String.valueOf(name)));
        return true;
    }

    private static String selectedLabel(final JTree tree) {
        return tree.getSelectionPath() == null ? "" : node(tree.getSelectionPath()).label();
    }

    private static ViewSpec.TreeNode node(final TreePath p) {
        return (ViewSpec.TreeNode) ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
    }

    private static List<String> items(final JPopupMenu menu) {
        final List<String> out = new ArrayList<>();
        for (final Component c : menu.getComponents()) {
            if (c instanceof JMenuItem m) {
                out.add(m.getText());
            }
        }
        return out;
    }

    private static int rowOf(final JTree tree, final String label) {
        for (int i = 0; i < tree.getRowCount(); i++) {
            final TreePath p = tree.getPathForRow(i);
            if (((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof ViewSpec.TreeNode n
                    && n.label().equals(label)) {
                return i;
            }
        }
        throw new AssertionError("no row [label=" + label + ']');
    }

    private ChangesWidget widget() {
        return new ChangesWidget(new WidgetContext(sent::add, new ActionRegistry()), changes, opened::add);
    }
}
