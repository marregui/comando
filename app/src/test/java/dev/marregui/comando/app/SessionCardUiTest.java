package dev.marregui.comando.app;

import java.awt.Component;
import java.awt.Container;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.icon.Icons;

import static dev.marregui.comando.testkit.Swing.collect;
import static dev.marregui.comando.testkit.Swing.find;
import static dev.marregui.comando.testkit.Swing.first;
import static dev.marregui.comando.testkit.Swing.frame;
import static dev.marregui.comando.testkit.Swing.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/// A click on a row's ⓘ in the sidebar shows a card in the real window. Opens the window, so this runs in
/// `./gradlew :app:uiTest`; the card is painted to `build/snapshots/session-card.png`.
/// - the card is the one its panel's tab shows; it follows the pointer onto other names until left or closed
/// - a sub-agent's tab in the lower panel shows its state
/// - New session (⌘⇧K on a panel without one) offers the conversations stored on disk by title; one picked is copied in
///   its folder
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class SessionCardUiTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String ID = "0b5e7a1c-2d3e-4f50-8a9b-0c1d2e3f4a5b";

    @TempDir
    Path home;
    /** What {@link #openTwoSessions} started, null in a test that starts its own. */
    private App app;

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.close();
        }
    }

    /// Both session icons identify the configured engine and refresh when the model is edited in either direction.
    @Test
    void sessionIconsFollowModelEditsInTheSidebarAndWorkspace() throws Exception {
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false), "session-icons", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(WAIT)
                    .until(() -> loop.state().focused() != null && front("Sessions"));
            final SessionSpec work = SessionSpec.fresh("work", home.toString());
            final SessionSpec codex = SessionSpec.fresh("codex work", home.toString()).withModel("astra");
            loop.dispatch(new Intent.SaveSession("", work));
            loop.dispatch(new Intent.SaveSession("", codex));
            awaitSessionIcon("work", "claude-off");
            awaitSessionIcon("codex work", "codex-off");

            loop.dispatch(new Intent.SaveSession("work", work.withModel("gpt-6.2-sol")));
            awaitSessionIcon("work", "codex-off");

            loop.dispatch(new Intent.SaveSession("work", work.withModel("opus")));
            awaitSessionIcon("work", "claude-off");
        }
    }

    /// A click on a session's ⓘ, not resting on its row, shows its panel's card with its summary, its top at the row's
    /// and over the list's last pixels with no name under it; the name has no tooltip.
    @Test
    void aClickOnASessionsInfoShowsTheTabsCardBesideItsRow() throws Exception {
        openTwoSessions();
        final JList<?> list = sessions();
        // by name: other above work
        final Point workName = nameOf(list, "work");
        final Point otherName = nameOf(list, "other");
        mouse(list, MouseEvent.MOUSE_MOVED, workName, 0);
        // eight times the 150 ms of rest after which a card that follows the pointer opens
        // (SessionsSidebar.FOLLOW_MILLIS)
        Awaitility.await("no card on resting").during(Duration.ofMillis(1200)).atMost(Duration.ofSeconds(3))
                .until(() -> card() == null);
        final JComponent card = openCard(list, "work");
        // beside the rows, its top at the row's, reaching back over the rows' last pixels: no name under it
        final Rectangle placed =
                onEdt(() -> SwingUtilities.convertRectangle(card.getParent(), card.getBounds(), list));
        final Rectangle workRow = onEdt(() -> list.getCellBounds(rowOf(list, "work"), rowOf(list, "work")));
        assertThat(placed.y).as("its top at the row's").isBetween(workRow.y - 8, workRow.y);
        assertThat(placed.x).as("over the list's last pixels, no gap")
                .isLessThan(onEdt(() -> list.getVisibleRect().width));
        assertThat(placed.contains(workName) || placed.contains(otherName)).as("no name under it").isFalse();
        // its facts, each once
        final List<String> facts = onEdt(() -> {
            final List<JLabel> out = new ArrayList<>();
            collect(card, JLabel.class, l -> "tab-card-fact".equals(l.getName()), out);
            return out.stream().map(JLabel::getText).toList();
        });
        assertThat(facts).first().isEqualTo("stopped");
        assertThat(facts).anyMatch(f -> f.startsWith("default · effort")).noneMatch(f -> f.equals("work"));
        assertThat(onEdt(() -> text(card, "tab-card-topic"))).as("the panel's card, whose summary is read")
                .isNotNull();
        assertThat(onEdt(() -> list.getToolTipText(new MouseEvent(list, MouseEvent.MOUSE_MOVED, 0, 0,
                list.getCellBounds(1, 1).x + 60, list.getCellBounds(1, 1).y + 6, 0, false))))
                .as("no tooltip over the text").isNull();

        final Path out = Path.of("build/snapshots/session-card.png");
        Files.createDirectories(out.getParent());
        final BufferedImage image = onEdt(() -> {
            final BufferedImage b = new BufferedImage(Math.max(1, card.getWidth()), Math.max(1, card.getHeight()),
                    BufferedImage.TYPE_INT_ARGB);
            card.paint(b.getGraphics());
            return b;
        });
        ImageIO.write(image, "png", out.toFile());
        final BufferedImage rows = onEdt(() -> {
            final BufferedImage b = new BufferedImage(Math.max(1, list.getWidth()),
                    Math.max(1, list.getCellBounds(0, 0).height + 8), BufferedImage.TYPE_INT_ARGB);
            list.paint(b.getGraphics());
            return b;
        });
        ImageIO.write(rows, "png", out.resolveSibling("session-rows.png").toFile());
    }

    /// Once open, the card follows the pointer without a click: across the state icons onto another name, out of the
    /// card onto a name, and out of its left edge onto a row.
    @Test
    void theOpenCardFollowsThePointerOntoOtherNames() throws Exception {
        openTwoSessions();
        final JList<?> list = sessions();
        final Point otherName = nameOf(list, "other");
        openCard(list, "work");
        mouse(list, MouseEvent.MOUSE_MOVED, iconOf(list, "work"), 0);
        mouse(list, MouseEvent.MOUSE_MOVED, iconOf(list, "other"), 0);
        mouse(list, MouseEvent.MOUSE_MOVED, otherName, 0);
        Awaitility.await("the card follows").atMost(Duration.ofSeconds(3)).until(() -> "other".equals(cardTitle()));

        leaveCard(openCard(list, "work"), list, otherName);
        assertThat(card()).as("left, it closes").isNull();
        mouse(list, MouseEvent.MOUSE_MOVED, otherName, 0);
        Awaitility.await("and follows onto the name").atMost(Duration.ofSeconds(3))
                .until(() -> "other".equals(cardTitle()));

        // toward the scrollbar's side of the list
        final JComponent otherCard = card();
        final Point leftEdge = onEdt(() -> {
            final Point p = SwingUtilities.convertPoint(otherCard, new Point(-1, 5), list);
            p.x = Math.min(p.x, list.getVisibleRect().width - 1);
            return p;
        });
        leaveCard(otherCard, list, leftEdge);
        mouse(list, MouseEvent.MOUSE_MOVED, leftEdge, 0);
        Awaitility.await("still following").atMost(Duration.ofSeconds(3)).until(() -> cardTitle() != null);
    }

    /// The pointer leaving the card for what is not a name closes it, and it follows no more until the next click.
    @Test
    void theCardLeftOntoNoNameClosesAndFollowsNoMore() throws Exception {
        openTwoSessions();
        final JList<?> list = sessions();
        final JComponent card = openCard(list, "work");
        SwingUtilities.invokeAndWait(() -> {
            card.dispatchEvent(new MouseEvent(card, MouseEvent.MOUSE_ENTERED, 0, 0, 5, 5, 0, false));
            card.dispatchEvent(new MouseEvent(card, MouseEvent.MOUSE_EXITED, 0, 0, card.getWidth() + 40, 5, 0,
                    false));
        });
        assertThat(card()).isNull();
        assertNoCardOnto(list, "work");
    }

    /// The card's ✕ closes it, and it follows no more until the next click.
    @Test
    void theCardsCloseButtonClosesItAndItFollowsNoMore() throws Exception {
        openTwoSessions();
        final JList<?> list = sessions();
        openCard(list, "work");
        SwingUtilities.invokeAndWait(() ->
                first(JButton.class, b -> "tab-card-close".equals(b.getName()) && b.isShowing()).doClick());
        assertThat(card()).isNull();
        assertNoCardOnto(list, "other");
    }

    /// A sub-agent's tab opens in the lower panel and shows its state.
    @Test
    void aSubAgentsTabShowsItsStateInTheLowerPanel() throws Exception {
        openTwoSessions();
        app.loop().dispatch(new Intent.ShowView("", "agent · review",
                new ViewSpec.Agent("work", "toolu_1", "review", "Updating while the sub-agent runs."),
                Placement.LOWER));
        Awaitility.await("the tab").atMost(Duration.ofSeconds(5)).until(() -> onEdt(() -> first(JLabel.class,
                l -> "agent-state".equals(l.getName()) && l.isShowing())) != null);
        assertThat(onEdt(() -> first(JLabel.class, l -> "agent-state".equals(l.getName()) && l.isShowing())
                .getText())).isEqualTo("Updating while the sub-agent runs.");
    }

    /// A conversation stored under the projects folder is offered by its title, folder and age; picked, it is copied
    /// in its folder, and Save adds the session with that conversation, FORK and the folder.
    @Test
    void newSessionOffersTheStoredConversationsByTitleAndCopiesThePickedOne() throws Exception {
        final Path folder = Files.createDirectories(home.resolve("eden"));
        final Path project = Files.createDirectories(home.resolve("projects").resolve("-eden"));
        Files.writeString(project.resolve(ID + ".jsonl"), """
                {"type":"user","cwd":"%s","gitBranch":"main","message":{"role":"user","content":"draft the release \
                notes"}}
                {"type":"ai-title","aiTitle":"Broker release notes"}
                """.formatted(folder.toString().replace("\\", "\\\\")));
        try (final App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "session-dialog", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20)).until(()
                    -> loop.state().focused() != null && onEdt(() -> frame() != null));
            onEdt(() -> {
                final Component target = frame().getMostRecentFocusOwner() != null
                        ? frame().getMostRecentFocusOwner() : frame().getRootPane();
                final long now = System.currentTimeMillis();
                final int mods = Platform.menuShortcutMask() | InputEvent.SHIFT_DOWN_MASK;
                target.dispatchEvent(new KeyEvent(target, KeyEvent.KEY_PRESSED, now, mods, KeyEvent.VK_K,
                        KeyEvent.CHAR_UNDEFINED));
                target.dispatchEvent(new KeyEvent(target, KeyEvent.KEY_RELEASED, now, mods, KeyEvent.VK_K,
                        KeyEvent.CHAR_UNDEFINED));
                return null;
            });
            Awaitility.await("New session").atMost(WAIT)
                    .until(() -> onEdt(SessionCardUiTest::newSessionDialog) != null);
            final JDialog d = onEdt(SessionCardUiTest::newSessionDialog);
            final JComboBox<?> picker =
                    onEdt(() -> find(d, JComboBox.class, c -> "claudeSessionId".equals(c.getName())));
            Awaitility.await("the stored conversation offered").atMost(WAIT)
                    .until(() -> onEdt(picker::getItemCount) == 2);
            assertThat(onEdt(() -> String.valueOf(picker.getItemAt(0)))).isEqualTo("A new conversation");
            assertThat(onEdt(() -> String.valueOf(picker.getItemAt(1)))).startsWith("Broker release notes · ");

            onEdt(() -> {
                find(d, JTextField.class, t -> "name".equals(t.getName())).setText("notes");
                picker.setSelectedIndex(1);
                return null;
            });
            assertThat(onEdt(() -> find(d, JComboBox.class, c -> "startMode".equals(c.getName()))
                    .getSelectedItem())).isEqualTo("A copy of it");
            assertThat(onEdt(() -> find(d, JTextField.class, t -> "workDir".equals(t.getName())).getText()))
                    .isEqualTo(folder.toString());
            onEdt(() -> {
                find(d, JButton.class, b -> "Save".equals(b.getText())).doClick(0);
                return null;
            });
            Awaitility.await("the session added").atMost(WAIT).until(() -> loop.state().session("notes").isPresent());
            final SessionSpec spec = loop.state().session("notes").map(SessionState::spec).orElseThrow();
            assertThat(spec.claudeSessionId()).isEqualTo(ID);
            assertThat(spec.startMode()).isEqualTo(StartMode.FORK);
            assertThat(spec.workDir()).isEqualTo(folder.toString());
        }
    }

    /** Clicks the session's ⓘ and returns its card. */
    private static JComponent openCard(final JList<?> list, final String session) throws Exception {
        clickInfo(list, onEdt(() -> rowOf(list, session)));
        Awaitility.await("the card of " + session).atMost(Duration.ofSeconds(5))
                .until(() -> session.equals(cardTitle()));
        return card();
    }

    private static Point nameOf(final JList<?> list, final String session) throws Exception {
        return onEdt(() -> name(list, rowOf(list, session)));
    }

    private static Point iconOf(final JList<?> list, final String session) throws Exception {
        return onEdt(() -> {
            final Rectangle r = list.getCellBounds(rowOf(list, session), rowOf(list, session));
            return new Point(r.x + 8, r.y + r.height / 2);
        });
    }

    private static void assertNoCardOnto(final JList<?> list, final String session) throws Exception {
        mouse(list, MouseEvent.MOUSE_MOVED, nameOf(list, session), 0);
        // longer than a card that follows takes to open
        Awaitility.await("no card without a click").during(Duration.ofMillis(600)).atMost(Duration.ofSeconds(2))
                .until(() -> card() == null);
    }

    /** The New session dialog showing, or null. EDT only. */
    private static JDialog newSessionDialog() {
        for (final Window w : frame().getOwnedWindows()) {
            if (w.isShowing() && w instanceof JDialog d && "New session".equals(d.getTitle())) {
                return d;
            }
        }
        return null;
    }

    /** Clicks the sidebar's tab header named {@code tab}, as a user would; false while the window has none. */
    private static boolean front(final String tab) throws Exception {
        return onEdt(() -> {
            final JToggleButton header = first(JToggleButton.class,
                    b -> tab.equals(b.getAccessibleContext().getAccessibleName()) && b.isShowing());
            if (header != null) {
                header.doClick();
            }
            return header != null;
        });
    }

    /** The index of the session named {@code name} in {@code list}, -1 while it is not there. */
    private static int rowOf(final JList<?> list, final String name) {
        for (int i = 0; i < list.getModel().getSize(); i++) {
            final Object o = list.getModel().getElementAt(i);
            if (o instanceof SessionState s && s.name().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /** A point on the name of row {@code i}, clear of its controls. */
    private static Point name(final JList<?> list, final int i) {
        final Rectangle row = list.getCellBounds(i, i);
        return new Point(row.x + 60, row.y + 6);
    }

    /**
     * Moves onto the row at {@code index} and clicks its ⓘ, at the row's right edge, which shows the row's card; a
     * click on the name only selects.
     */
    private static void clickInfo(final JList<?> list, final int index) throws Exception {
        final Point at = onEdt(() -> {
            final Rectangle r = list.getCellBounds(index, index);
            return new Point(r.x + r.width - 14, r.y + r.height / 2);
        });
        mouse(list, MouseEvent.MOUSE_MOVED, at, 0);
        mouse(list, MouseEvent.MOUSE_CLICKED, at, 1);
    }

    /** A mouse event at {@code p} on {@code list}: a move, or a click of the first button. */
    private static void mouse(final JList<?> list, final int id, final Point p, final int clicks) throws Exception {
        SwingUtilities.invokeAndWait(() ->
                list.dispatchEvent(new MouseEvent(list, id, System.currentTimeMillis(), 0, p.x, p.y, clicks, false,
                clicks == 0 ? MouseEvent.NOBUTTON : MouseEvent.BUTTON1)));
    }

    /** The pointer goes into {@code card} and leaves it for {@code p} on {@code list}. */
    private static void leaveCard(final JComponent card, final JList<?> list, final Point p) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final Point to = SwingUtilities.convertPoint(list, p, card);
            card.dispatchEvent(new MouseEvent(card, MouseEvent.MOUSE_ENTERED, 0, 0, 5, 5, 0, false));
            card.dispatchEvent(new MouseEvent(card, MouseEvent.MOUSE_EXITED, 0, 0, to.x, to.y, 0, false));
        });
    }

    /** The title of the card shown, or null. */
    private static String cardTitle() throws Exception {
        return card() == null ? null
                : onEdt(() -> first(JLabel.class, l -> "tab-card-title".equals(l.getName()) && l.isShowing())
                        .getText());
    }

    /** The sidebar's sessions list, once the window shows it. */
    private static JList<?> sessions() throws Exception {
        return onEdt(() -> first(JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()) && l.isShowing()));
    }

    private static void awaitSessionIcon(final String name, final String iconName) {
        final Icon icon = Icons.get(iconName);
        Awaitility.await(name + " shows " + iconName).atMost(WAIT).until(() -> onEdt(() -> {
            final JList<?> list = first(JList.class,
                    l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()) && l.isShowing());
            if (list == null) {
                return false;
            }
            final int row = rowOf(list, name);
            final JTabbedPane tabs = first(JTabbedPane.class, t -> "workspace".equals(t.getName()));
            final int tab = tabs == null ? -1 : tabs.indexOfTab(name);
            return row >= 0 && tab >= 0 && rowIcon(list, row) == icon && tabs.getIconAt(tab) == icon;
        }));
    }

    private static <T> Icon rowIcon(final JList<T> list, final int row) {
        final Component cell = list.getCellRenderer()
                .getListCellRendererComponent(list, list.getModel().getElementAt(row), row, false, false);
        final List<JButton> buttons = new ArrayList<>();
        collect(cell, JButton.class, b -> "Stopped; click to start it".equals(b.getToolTipText()), buttons);
        return buttons.isEmpty() ? null : buttons.getFirst().getIcon();
    }

    /** The card, while it shows. */
    private static JComponent card() throws Exception {
        return onEdt(() -> first(JComponent.class, c -> "tab-card".equals(c.getName()) && c.isShowing()));
    }

    private static String text(final Container root, final String name) {
        final List<JTextArea> out = new ArrayList<>();
        collect(root, JTextArea.class, a -> name.equals(a.getName()) && a.isVisible(), out);
        return out.isEmpty() ? null : out.getFirst().getText();
    }

    /** Starts the app on this test's home, Sessions in front, with the sessions "work" and "other". */
    private void openTwoSessions() throws Exception {
        app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false), "card", () -> {
        });
        app.start();
        final StateLoop loop = app.loop();
        // the tab in front is kept across starts: whatever an earlier window left, Sessions comes to the front
        Awaitility.await("the window").atMost(Duration.ofSeconds(20))
                .until(() -> loop.state().focused() != null && front("Sessions"));
        Awaitility.await("the sessions").atMost(Duration.ofSeconds(5)).until(() -> sessions() != null);
        loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("work", home.toString())));
        loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("other", home.toString())));
        final JList<?> list = sessions();
        Awaitility.await("the rows").atMost(WAIT)
                .until(() -> onEdt(() -> list.getModel().getSize()) == 2);
    }
}
