package dev.marregui.comando.ui.panels.sessions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.async.OnEdt;

import static org.assertj.core.api.Assertions.assertThat;

/// [SessionMenu]'s items for the window of a session's own panel, under Open in a panel.
///
/// - not open: a new window for it
/// - in the main window: a move to a new window and its close, both disabled for the last panel of the main tabs
/// - floating: the way back and its close
@ExtendWith(OnEdt.class)
class SessionMenuFloatTest {

    private static final PanelId OWN = new PanelId("own");
    private static final PanelId OTHER = new PanelId("other");
    private static final SessionState SESSION = SessionState.closed(SessionSpec.fresh("work", "/w"));
    private static final PanelState OWN_PANEL = new PanelState(OWN, "work", "", "work");
    private static final PanelState OTHER_PANEL = new PanelState(OTHER, "other", "", "");

    private final List<Intent> sent = new ArrayList<>();
    private final List<PanelId> closed = new ArrayList<>();

    /// A session with no open panel offers a new window, and opens its panel in a window with an id of its own.
    @Test
    void aSessionNotOpenOpensInANewWindow() {
        final List<JMenuItem> items = windowItems(OTHER_PANEL);
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Open in a new window");

        items.getFirst().doClick(0);
        assertThat(sent).singleElement().isInstanceOfSatisfying(Intent.OpenSession.class, i -> {
            assertThat(i.session()).isEqualTo("work");
            assertThat(i.target()).isEqualTo(OTHER);
            assertThat(i.newPanel()).isNotEqualTo(OTHER);
            assertThat(i.window()).isNotEmpty();
        });
    }

    /// A panel in the main window beside another floats to a new window, and closes as its tab does.
    @Test
    void aPanelInTheMainWindowFloatsOrCloses() {
        final List<JMenuItem> items = windowItems(OTHER_PANEL, OWN_PANEL);
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Float in a new window", "Close panel");
        assertThat(items).allMatch(JMenuItem::isEnabled).allMatch(i -> i.getIcon() != null);

        items.getFirst().doClick(0);
        assertThat(sent).singleElement().isInstanceOfSatisfying(Intent.FloatPanel.class, i -> {
            assertThat(i.panel()).isEqualTo(OWN);
            assertThat(i.window()).isNotEmpty();
        });
        items.getLast().doClick(0);
        assertThat(closed).containsExactly(OWN);
    }

    /// The last panel of the main tabs neither floats nor closes, though another panel floats.
    @Test
    void theLastPanelOfTheMainTabsNeitherFloatsNorCloses() {
        final List<JMenuItem> items = windowItems(OWN_PANEL, OTHER_PANEL.withWindow("w"));
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Float in a new window", "Close panel");
        assertThat(items).noneMatch(JMenuItem::isEnabled);
    }

    /// A floating panel returns to the main window, or closes.
    @Test
    void aFloatingPanelReturnsOrCloses() {
        final List<JMenuItem> items = windowItems(OTHER_PANEL, OWN_PANEL.withWindow("w"));
        assertThat(items).extracting(JMenuItem::getText).containsExactly("Return to main window", "Close panel");
        assertThat(items).allMatch(JMenuItem::isEnabled).allMatch(i -> i.getIcon() != null);

        items.getFirst().doClick(0);
        assertThat(sent).containsExactly(new Intent.PlacePanel(OWN, false));
        items.getLast().doClick(0);
        assertThat(closed).containsExactly(OWN);
    }

    /** The items between Open in a panel and the first separator of the session's menu, with {@code panels} open. */
    private List<JMenuItem> windowItems(final PanelState... panels) {
        final SessionsSidebar sidebar = new SessionsSidebar(sent::add, new SessionsSidebar.Dialogs() {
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
            public void closePanel(final PanelId panel) {
                closed.add(panel);
            }
        }, () -> {
        });
        sidebar.render(AppState.initial(List.of(panels), List.of(), List.of(SESSION)));
        return Stream.of(sidebar.sessionMenu(SESSION).getComponents())
                .takeWhile(c -> !(c instanceof JPopupMenu.Separator))
                .map(JMenuItem.class::cast)
                .skip(1)
                .toList();
    }
}
