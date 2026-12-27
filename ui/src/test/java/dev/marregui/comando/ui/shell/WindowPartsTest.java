package dev.marregui.comando.ui.shell;

import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JTree;
import javax.swing.MenuSelectionManager;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.Swing;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;
import dev.marregui.comando.ui.panels.Workspace;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [WindowParts] wires the window's parts to each other.
/// - a file moved to the Trash in a folder tab waits for the comparison window's write of it, which would bring it back
class WindowPartsTest {

    private static final PanelTexts TEXTS = new PanelTexts() {
        @Override
        public String load(final PanelId panel) {
            return "";
        }

        @Override
        public void changed(final PanelId panel, final String text) {
        }

        @Override
        public void forget(final PanelId panel) {
        }
    };

    private final List<Intent> sent = new CopyOnWriteArrayList<>();
    private final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "p", "", "")), List.of(),
            List.of());

    /// The comparison window's write of A.java is under way when A.java is moved to the Trash from its folder tab's
    /// menu: the move is asked for only once the write has ended.
    @Test
    void aMoveToTheTrashWaitsForTheComparisonWindowsWriteUnderWay(@TempDir final Path root) throws Exception {
        final CompletableFuture<String> write = new CompletableFuture<>();
        final List<Path> writes = new CopyOnWriteArrayList<>();
        final DiffWindow diffWindow = comparing(root, writes, write);
        try {
            SwingUtilities.invokeAndWait(diffWindow.editor()::save);
            await().atMost(Duration.ofSeconds(10)).until(() -> writes.size() == 1);

            final String file = root.resolve("A.java").toString();
            SwingUtilities.invokeAndWait(() -> trash(sidebar(root, file, diffWindow), "Move A.java to the Trash…"));
            // what the item's click left on the event thread has run
            SwingUtilities.invokeAndWait(() -> { });
            assertThat(sent).as("the write has not ended").noneMatch(Intent.DeleteFiles.class::isInstance);

            write.complete(null);
            await().atMost(Duration.ofSeconds(10)).until(() -> sent.stream()
                    .anyMatch(Intent.DeleteFiles.class::isInstance));
            assertThat(sent).filteredOn(Intent.DeleteFiles.class::isInstance)
                    .containsExactly(new Intent.DeleteFiles("Files", List.of(file)));
        } finally {
            SwingUtilities.invokeAndWait(diffWindow.editor()::unmount);
        }
    }

    /// Selects the first file of the sidebar's folder and clicks `item` in its menu.
    private static void trash(final SessionsSidebar sidebar, final String item) {
        final JTree tree = Swing.find(sidebar.component(), JTree.class, (final JTree t) -> t.getRowCount() > 0);
        tree.setSize(400, 300);
        tree.expandRow(0);
        tree.setSelectionRow(1);
        final Rectangle row = tree.getRowBounds(1);
        final MouseEvent press = new MouseEvent(new OnScreen(), MouseEvent.MOUSE_PRESSED, 0, 0, row.x + 1, row.y + 1, 1,
                true, MouseEvent.BUTTON3);
        try {
            for (final MouseListener l : tree.getMouseListeners()) {
                if (MenuSelectionManager.defaultManager().getSelectedPath().length == 0) {
                    l.mousePressed(press);
                }
            }
            final JPopupMenu menu = (JPopupMenu) MenuSelectionManager.defaultManager().getSelectedPath()[0];
            Swing.find(menu, JMenuItem.class, (final JMenuItem i) -> i.getText().equals(item)).doClick();
        } finally {
            MenuSelectionManager.defaultManager().clearSelectedPath();
        }
    }

    /// The comparison window with an unsaved edit of `root`'s A.java, each write of which is added to `writes` and
    /// answers `write`.
    private DiffWindow comparing(final Path root, final List<Path> writes, final CompletableFuture<String> write)
            throws Exception {
        final AtomicReference<DiffWindow> made = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            made.set(new DiffWindow(null, () -> { }, sent::add, (file, _) -> {
                writes.add(file);
                return write;
            }, (_, _, _, _) -> 1));
            made.get().editor().show(new ChangeTexts(root.toString(),
                    new RepoStatus.FileChange("A.java", "", RepoStatus.Kind.MODIFIED), "a\n", "b\n", ""), false);
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            final AtomicReference<String> right = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> right.set(made.get().editor().diff().right().getText()));
            return "b\n".equals(right.get());
        });
        SwingUtilities.invokeAndWait(() -> made.get().editor().diff().right().insert("x", 0));
        return made.get();
    }

    /// The sidebar as the window wires it over `diffWindow`, its folder `root` showing `file`; every question is
    /// answered with its first choice.
    private SessionsSidebar sidebar(final Path root, final String file, final DiffWindow diffWindow) {
        final ComandoUi.Dependencies deps = new ComandoUi.Dependencies(sent::add, () -> state, null, null, null, null,
                new SchemaRegistry(), TEXTS, List::of, null, null, "test", null, null, () -> { });
        final ActionRegistry actions = new ActionRegistry();
        final WindowParts parts = new WindowParts(new ComandoUi(deps), deps, ComandoUi.Options.NONE, actions,
                new MenuBuilder(deps, actions), new WindowLayout(Settings.inMemory()), OpenedFiles.inMemory(),
                new RepoChanges());
        final SessionsSidebar sidebar = parts.newSidebar(new Workspace(sent::add, TEXTS, new SchemaRegistry()),
                diffWindow, (_, _, _, _) -> 0);
        final FolderRoot folder = new FolderRoot("Files", root.toString(), "", List.of(), "folder", true, "");
        sidebar.render(AppState.initial(state.panels(), List.of(), List.of(), List.of(folder)));
        sidebar.showFolder(folder, new ViewSpec.TreeNode("Files", "1 entries",
                List.of(new ViewSpec.TreeNode("A.java", "", "comando-file:" + file + "#0", List.of()))));
        return sidebar;
    }

    /// What a menu opens over in a test without a screen: it says where it is without being shown.
    private static final class OnScreen extends JPanel {

        private static final long serialVersionUID = 1L;

        @Override
        public Point getLocationOnScreen() {
            return new Point(0, 0);
        }
    }
}
