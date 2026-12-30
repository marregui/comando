package dev.marregui.comando.ui.panels.files;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import javax.swing.JMenuItem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.async.OnEdt;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;

import static org.assertj.core.api.Assertions.assertThat;

/// [FilesMenu]'s items for the window of the panel that has a file open, as the sidebar wires them in each folder tab,
/// between Open in a panel and Edit in a panel.
///
/// - not open: a new window for it
/// - in the main window: a move to a new window and its close, both disabled for the last panel of the main tabs
/// - floating: the way back and its close
@ExtendWith(OnEdt.class)
class FilesMenuFloatTest {

    private static final PanelId DOC = new PanelId("doc");
    private static final PanelId OTHER = new PanelId("other");
    private static final Path FILE = Path.of("/kb/PLAN.md");
    private static final PanelState DOC_PANEL = new PanelState(DOC, "PLAN.md", "", "", true);
    private static final PanelState OTHER_PANEL = new PanelState(OTHER, "other", "", "");

    private final List<Intent> sent = new ArrayList<>();
    private final List<PanelId> closed = new ArrayList<>();
    private final List<Path> inWindow = new ArrayList<>();

    /// A file no panel has open is opened in a new window.
    @Test
    void aFileNotOpenOpensInANewWindow() {
        final List<JMenuItem> items = windowItems(OTHER_PANEL);
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Open in a new window");

        items.getFirst().doClick(0);
        assertThat(inWindow).containsExactly(FILE);
        assertThat(sent).isEmpty();
    }

    /// A file open in the main window beside another panel floats to a new window, and closes as its tab does.
    @Test
    void aFileInTheMainWindowFloatsOrCloses() {
        final List<JMenuItem> items = windowItems(OTHER_PANEL, DOC_PANEL);
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Float in a new window", "Close panel");
        assertThat(items).allMatch(JMenuItem::isEnabled).allMatch(i -> i.getIcon() != null);

        items.getFirst().doClick(0);
        assertThat(sent).singleElement().isInstanceOfSatisfying(Intent.FloatPanel.class, i -> {
            assertThat(i.panel()).isEqualTo(DOC);
            assertThat(i.window()).isNotEmpty();
        });
        items.getLast().doClick(0);
        assertThat(closed).containsExactly(DOC);
    }

    /// The last panel of the main tabs neither floats nor closes, though another panel floats.
    @Test
    void theLastPanelOfTheMainTabsNeitherFloatsNorCloses() {
        final List<JMenuItem> items = windowItems(DOC_PANEL, OTHER_PANEL.withWindow("w"));
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Float in a new window", "Close panel");
        assertThat(items).noneMatch(JMenuItem::isEnabled);
    }

    /// A file in a floating window returns to the main window, or closes.
    @Test
    void aFloatingFileReturnsOrCloses() {
        final List<JMenuItem> items = windowItems(OTHER_PANEL, DOC_PANEL.withWindow("w"));
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Return to main window", "Close panel");
        assertThat(items).allMatch(JMenuItem::isEnabled).allMatch(i -> i.getIcon() != null);

        items.getFirst().doClick(0);
        assertThat(sent).containsExactly(new Intent.PlacePanel(DOC, false));
        items.getLast().doClick(0);
        assertThat(closed).containsExactly(DOC);
    }

    /** What every folder tab's menu of the file offers between its two opens, with {@code panels} open. */
    private List<JMenuItem> windowItems(final PanelState... panels) {
        final SessionsSidebar sidebar = new SessionsSidebar(sent::add, new Dialogs(), new Texts(), () -> {
        }, (_, _, _, _) -> -1);
        sidebar.render(AppState.initial(List.of(panels), List.of(), List.of()));
        final ViewSpec.TreeNode node =
                new ViewSpec.TreeNode("PLAN.md", "", SourceLinks.SCHEME + FILE, List.of());
        final List<List<JMenuItem>> menus = sidebar.folderTabs().stream()
                .map(t -> Stream.of(t.menuFor(node).getComponents()).map(JMenuItem.class::cast).toList())
                .toList();
        assertThat(menus).hasSize(2).allSatisfy(m -> {
            assertThat(m.getFirst().getText()).isEqualTo("Open in a panel");
            assertThat(m.getLast().getText()).isEqualTo("Edit in a panel");
            assertThat(m).hasSameSizeAs(menus.getFirst());
        });
        return menus.getFirst().subList(1, menus.getFirst().size() - 1);
    }

    /** The window's side: records the panels closed and the files opened in a window. */
    private final class Dialogs implements SessionsSidebar.Dialogs {
        @Override
        public ResourceActions.Editor sessions() {
            return null;
        }

        @Override
        public void importSessions() {
        }

        @Override
        public void openFile(final Path file) {
        }

        @Override
        public void openInWindow(final Path file) {
            inWindow.add(file);
        }

        @Override
        public void closePanel(final PanelId panel) {
            closed.add(panel);
        }
    }

    /** Texts kept nowhere: the document's panel has the file, any other none. */
    private static final class Texts implements PanelTexts {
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

        @Override
        public Optional<Path> file(final PanelId panel) {
            return panel.equals(DOC) ? Optional.of(FILE) : Optional.empty();
        }
    }
}
