package dev.marregui.comando.ui.panels;

import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.HeadlessException;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.swing.AbstractButton;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JToggleButton;
import javax.swing.JTree;
import javax.swing.ListCellRenderer;
import javax.swing.LookAndFeel;
import javax.swing.RepaintManager;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;
import javax.swing.UIManager;
import javax.swing.plaf.basic.BasicHTML;

import com.formdev.flatlaf.FlatDarkLaf;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.InstancesPort;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.InstancesState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.States;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Versions;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.resource.ResourceActions;
import dev.marregui.comando.ui.kit.theme.Theme;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [SessionsSidebar] and its rows ([SessionRow], [ConnectionRow]): seven tabs: sessions, connections, the
/// kit, the brain, the scratchpad, the logbook and instances.
/// - the column is seven icon tabs in one row and hides to a rail whose buttons show it again
/// - a folder tab shows one row per folder and opens a file with a double click
/// - a session row's state icon connects, its name opens, its ⓘ shows the card, its menu holds the session's commands
/// - several sessions are selected at once: a render keeps them, a right click inside them opens the group's menu, ⇧
///   and ⌘ presses pick rows and start no drag, ⌘C copies each one's details
/// - every item of the session, connection and tab menus has an icon
/// - tab menus add; row menus edit, clone and remove, with no bar of buttons
/// - sessions list running first, then by name, until a drag orders them; a started row stays put under the pointer
/// - a row is one line: the state icon, the name dimmed while its own panel is closed, approvals, context and CLI
///   version
/// - a connection row matches a session row, its icon connects, its name binds, its ⓘ shows the card, its details hide
///   the password
/// - the band follows the focused panel: its session, its connection, the panel itself in the panels without a session
/// - each row is kept per session so its HTML is parsed once
/// - CLI versions compare by number, a missing part as zero
class SessionsSidebarTest {

    private static final SessionsSidebar.Dialogs NO_DIALOGS = new Dialogs();

    private static LookAndFeel previous;

    @BeforeAll
    static void flatLaf() throws Exception {
        previous = UIManager.getLookAndFeel();
        // the application's look: the tab strip's trailing button is FlatLaf's
        UIManager.setLookAndFeel(new FlatDarkLaf());
    }

    @AfterAll
    static void restore() throws Exception {
        UIManager.setLookAndFeel(previous);
    }

    /// The Sessions, Connections, Kit, Brain, Scratchpad, Logbook and Instances tabs sit in one row as icons named by
    /// tooltip, packed under 280 px, with no Panels tab; the hide button is on every tab, hiding leaves a 16–40 px
    /// rail whose buttons show the sidebar, at a given tab for the per-tab ones.
    @Test
    void theColumnIsEightTabsInOneRowAndHidesToARailWhoseButtonTogglesItBack() throws Exception {
        final AtomicInteger toggles = new AtomicInteger();
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> s[0] = new SessionsSidebar(intent -> {
        }, NO_DIALOGS, toggles::incrementAndGet));
        final SessionsSidebar sidebar = s[0];
        final List<String> order = List.of("Sessions", "Connections", "IntelliJ",
                "Kit", "Brain", "Scratchpad", "Logbook",
                "Instances");
        final Map<String, Rectangle> at = new HashMap<>();
        final Map<String, String> text = new HashMap<>();
        SwingUtilities.invokeAndWait(() -> {
            sidebar.component().setSize(420, 500);
            layout(sidebar.component());
            for (final String t : order) {
                final JToggleButton h = header(sidebar, t);
                at.put(t, SwingUtilities.convertRectangle(h.getParent(), h.getBounds(), sidebar.component()));
                text.put(t, h.getText());
            }
        });
        for (int i = 1; i < order.size(); i++) {
            assertThat(at.get(order.get(i)).y).as("one row").isEqualTo(at.get("Sessions").y);
            assertThat(at.get(order.get(i)).x).as("in the order " + order).isGreaterThan(at.get(order.get(i - 1)).x);
        }
        assertThat(text.values()).as("icons alone").containsOnly("");
        assertThat(header(sidebar, "Kit").getClientProperty("JButton.buttonType")).as("drawn as a tab")
                .isEqualTo("tab");
        assertThat(header(sidebar, "Kit").getIcon()).as("the Kit tab's own mark, not the tree's folder")
                .isSameAs(Icons.get("files-kit"));
        assertThat(header(sidebar, "Brain").getIcon()).as("the Brain tab's mark").isSameAs(Icons.get("files-brain"));
        assertThat(header(sidebar, "Scratchpad").getIcon()).as("the Scratchpad tab's mark")
                .isSameAs(Icons.get("files-scratchpad"));
        assertThat(header(sidebar, "Instances").getIcon()).as("the Instances tab's mark").isSameAs(Icons.get("instances"));
        assertThat(header(sidebar, "Logbook").getIcon()).as("the Logbook tab's mark").isSameAs(Icons.get("logbook"));
        assertThat(header(sidebar, "Logbook").getToolTipText()).isEqualTo("Logbook: the scratchpad's open tasks; 0 need you");
        assertThat(at.get("Logbook").x + at.get("Logbook").width).as("packed: eight icons in a narrow sidebar")
                .isLessThan(280);
        for (final String t : order) {
            final JToggleButton h = header(sidebar, t);
            assertThat(h.getToolTipText()).as(t + " is named by its tooltip").startsWith(t + ": ").hasSizeLessThanOrEqualTo(80);
            assertThat(h.getAccessibleContext().getAccessibleName()).isEqualTo(t);
        }

        assertThat(search(sidebar.component(), JToggleButton.class, b -> "Panels".equals(b.getAccessibleContext().getAccessibleName())))
                .as("no Panels tab: a session and its panel are one row (record 91)").isNull();
        for (final int tab : new int[] {SessionsSidebar.SESSIONS, SessionsSidebar.CONNECTIONS,
                SessionsSidebar.INTELLIJ, SessionsSidebar.KIT,
                SessionsSidebar.BRAIN, SessionsSidebar.SCRATCHPAD, SessionsSidebar.LOGBOOK,
                SessionsSidebar.INSTANCES}) {
            SwingUtilities.invokeAndWait(() -> sidebar.selectTab(tab));
            assertThat(sidebar.selectedTab()).isEqualTo(tab);
            assertThat(header(sidebar, order.get(tab)).isSelected()).as("tab " + tab + " is " + order.get(tab))
                    .isTrue();
        }
        SwingUtilities.invokeAndWait(() -> header(sidebar, "Connections").doClick());
        assertThat(sidebar.selectedTab()).as("a click selects").isEqualTo(SessionsSidebar.CONNECTIONS);

        final AbstractButton hide = button(sidebar.component(), KeyText.of("Hide the sidebar (⌘B)"));
        final AbstractButton show = button(sidebar.component(), KeyText.of("Show the sidebar (⌘B)"));
        assertThat(sidebar.isShown()).isTrue();
        assertThat(shows(show, sidebar.component())).as("no rail beside the tabs").isFalse();
        for (final int tab : new int[] {SessionsSidebar.SESSIONS, SessionsSidebar.CONNECTIONS,
                SessionsSidebar.INTELLIJ, SessionsSidebar.KIT,
                SessionsSidebar.BRAIN, SessionsSidebar.SCRATCHPAD, SessionsSidebar.LOGBOOK,
                SessionsSidebar.INSTANCES}) {
            SwingUtilities.invokeAndWait(() -> sidebar.selectTab(tab));
            assertThat(shows(hide, sidebar.component())).as("the hide button on every tab").isTrue();
        }

        hide.doClick();
        assertThat(toggles).hasValue(1);

        SwingUtilities.invokeAndWait(() -> sidebar.show(false));
        assertThat(sidebar.isShown()).isFalse();
        assertThat(shows(hide, sidebar.component())).isFalse();
        assertThat(shows(show, sidebar.component())).isTrue();
        assertThat(sidebar.railWidth()).as("a rail, not a column").isBetween(16, 40);

        show.doClick();
        assertThat(toggles).hasValue(2);
        // a tab's button on the rail shows the sidebar at that tab
        for (final String t : order) {
            assertThat(shows(button(sidebar.component(), "Show the sidebar at " + t), sidebar.component())).as(t + " on the rail").isTrue();
        }
        final AbstractButton files = button(sidebar.component(), "Show the sidebar at Brain");
        assertThat(files.getIcon()).as("in the tab's icon").isSameAs(header(sidebar, "Brain").getIcon());
        SwingUtilities.invokeAndWait(files::doClick);
        assertThat(sidebar.selectedTab()).isEqualTo(SessionsSidebar.BRAIN);
        assertThat(toggles).as("and shows the sidebar").hasValue(3);

        SwingUtilities.invokeAndWait(() -> sidebar.show(true));
        assertThat(shows(hide, sidebar.component())).isTrue();
        assertThat(shows(show, sidebar.component())).isFalse();
    }

    /// A folder tab hides its root, shows one row per folder, watches a folder only when expanded, and opens a file on
    /// a double click, not a single one.
    @Test
    void theFilesTabShowsOneRowPerFolderAndOpensAFileWithADoubleClick() throws Exception {
        final List<Path> opened = new CopyOnWriteArrayList<>();
        final SessionsSidebar.Dialogs dialogs = new Dialogs() {
            @Override
            public void openFile(final Path file) {
                opened.add(file);
            }
        };
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "spec", "", "")), List.of(), List.of(),
                List.of(new FolderRoot("Scratchpad", "/s", "", List.of()), new FolderRoot("Notes", "/n", "", List.of())));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, dialogs, () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        SwingUtilities.invokeAndWait(() -> sidebar.selectTab(SessionsSidebar.KIT));
        assertThat(intents).as("no folder open: none is watched, and a tab switch reads nothing").isEmpty();

        final JTree tree = find(sidebar.component(), JTree.class,
                t -> "Kit".equals(t.getAccessibleContext().getAccessibleName()));
        assertThat(tree.isRootVisible()).isFalse();
        assertThat(tree.getRowCount()).as("one row per folder").isEqualTo(2);
        SwingUtilities.invokeAndWait(() -> tree.expandRow(0));
        assertThat(intents).last().isEqualTo(new Intent.WatchFolders(List.of("Scratchpad"), Map.of("Scratchpad", List.of())));

        final ViewSpec.TreeNode doc = new ViewSpec.TreeNode("READ-01-X.md", "1 kB", "comando-file:/s/2026-10-14/READ-01-X.md#0", List.of());
        final ViewSpec.TreeNode read = new ViewSpec.TreeNode("Scratchpad", "/s", List.of(
                new ViewSpec.TreeNode("2026-10-14", "1 entry", List.of(doc)),
                new ViewSpec.TreeNode("PLAN.md", "2 kB", "comando-file:/s/PLAN.md#0", List.of())));
        SwingUtilities.invokeAndWait(() -> sidebar.showFolder(state.folder("Scratchpad").orElseThrow(), read));
        assertThat(tree.getRowCount()).as("Scratchpad, its day open with its file, PLAN.md, Notes").isEqualTo(5);

        SwingUtilities.invokeAndWait(() -> {
            tree.setSize(260, 400);
            tree.doLayout();
            final Rectangle row = tree.getRowBounds(2);
            tree.dispatchEvent(new MouseEvent(tree, MouseEvent.MOUSE_CLICKED, 0, 0, row.x + 4, row.y + row.height / 2, 1, false,
                    MouseEvent.BUTTON1));
        });
        assertThat(opened).as("one click selects, opens nothing").isEmpty();
        SwingUtilities.invokeAndWait(() -> {
            final Rectangle row = tree.getRowBounds(2);
            tree.dispatchEvent(new MouseEvent(tree, MouseEvent.MOUSE_CLICKED, 0, 0, row.x + 4, row.y + row.height / 2, 2, false,
                    MouseEvent.BUTTON1));
        });
        assertThat(opened).containsExactly(Path.of("/s/2026-10-14/READ-01-X.md"));
    }

    /// A click on the state icon sends `StartSession` and its tooltip says so, a ⇧ or ⌘ click on it sends nothing;
    /// the name has no tooltip; a double click on the icon binds nothing, on the name it sends `OpenSession` for the
    /// focused panel; the model and effort items check the current value and send the change.
    @Test
    void aSessionRowConnectsAndChangesModelAndEffort() throws Exception {
        final SessionsSidebar.Dialogs dialogs = new Dialogs();
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final SessionState edge =
                SessionState.closed(SessionSpec.fresh("eden", "/w/eden").withModel("opus").withEffort("high"));
        final PanelState panel = new PanelState(new PanelId("p"), "spec", "", "");
        final AppState state = AppState.initial(List.of(panel), List.of(), List.of(edge));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, dialogs, () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final JList<?> list = find(sidebar.component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });

        final Rectangle power = bounds(sidebar, SessionRow.Control.POWER);
        click(list, power, 1);
        assertThat(intents).containsExactly(new Intent.StartSession("eden"));
        assertThat(list.getToolTipText(event(list, power, 0))).isEqualTo("Stopped; click to start it");
        final Rectangle row = cell(list, 0);
        assertThat(list.getToolTipText(event(list, new Rectangle(row.x + 30, row.y + 4, 4, 4), 0)))
                .as("over the text no tooltip: the row's card shows there, as a tab's").isNull();

        intents.clear();
        for (final int key : new int[] {MouseEvent.SHIFT_DOWN_MASK, MouseEvent.META_DOWN_MASK}) {
            SwingUtilities.invokeAndWait(() -> list.dispatchEvent(new MouseEvent(list, MouseEvent.MOUSE_CLICKED, 0, key,
                    power.x + power.width / 2, power.y + power.height / 2, 1, false, MouseEvent.BUTTON1)));
        }
        assertThat(intents).as("a ⇧ or ⌘ click on the icon picks the row and starts nothing").isEmpty();

        click(list, power, 2);
        assertThat(intents).as("a double click on a control binds nothing").doesNotHaveAnyElementsOfTypes(Intent.BindSession.class, Intent.OpenSession.class);
        intents.clear();
        final Rectangle cell = list.getCellBounds(0, 0);
        click(list, new Rectangle(cell.x + 40, cell.y + 4, 1, 1), 2);
        assertThat(intents).singleElement().isInstanceOfSatisfying(Intent.OpenSession.class, o -> {
            assertThat(o.session()).isEqualTo("eden");
            assertThat(o.target()).isEqualTo(new PanelId("p"));
        });

        intents.clear();
        final List<JMenuItem> models = sidebar.modelItems(edge);
        assertThat(models).extracting(JMenuItem::getText).containsExactly("fable", "opus", "sonnet", "haiku");
        assertThat(models).filteredOn(AbstractButton::isSelected).extracting(JMenuItem::getText).containsExactly("opus");
        SwingUtilities.invokeAndWait(() -> models.getFirst().doClick());
        final List<JMenuItem> efforts = sidebar.effortItems(edge);
        assertThat(efforts).filteredOn(AbstractButton::isSelected).extracting(JMenuItem::getText).containsExactly("high");
        SwingUtilities.invokeAndWait(() -> efforts.getLast().doClick());
        assertThat(intents).containsExactly(new Intent.SetSessionModel("eden", "fable"),
                new Intent.SetSessionEffort("eden", "max"));
    }

    /// There is no button bar over the lists; tab menus open the new and import dialogs, row menus open edit and clone,
    /// and removing an open connection asks to disconnect first before sending `RemoveConnection`.
    @Test
    void tabMenusAddAndRowMenusEditCloneAndRemoveWithNoBarOfButtons() throws Exception {
        final List<String> opened = new CopyOnWriteArrayList<>();
        final SessionsSidebar.Dialogs dialogs = new Dialogs() {
            @Override
            public ResourceActions.Editor sessions() {
                return recording("session", opened);
            }

            @Override
            public ResourceActions.Editor connections() {
                return recording("connection", opened);
            }

            @Override
            public void importSessions() {
                opened.add("import");
            }
        };
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<String> asked = new CopyOnWriteArrayList<>();
        final SessionState edge = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        final ConnectionState local = ConnectionState.closed(ConnectionSpec.questDbDefaults("local")).with(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "local", "")), List.of(local), List.of(edge));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, dialogs, () -> {
            }, (parent, text, title, options) -> {
                asked.add(title + ": " + List.of(options));
                return 0;
            });
            s[0].render(state);
        });
        final Component root = s[0].component();
        assertThat(search(root, AbstractButton.class, b -> b.getToolTipText() != null && b.getToolTipText().contains("selected")))
                .as("no bar of buttons over a list").isNull();
        final SessionsSidebar sidebar = s[0];

        SwingUtilities.invokeAndWait(() -> {
            menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), "New session…").doClick();
            menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), "Import stored conversations…").doClick();
            menuItem(sidebar.tabMenu(SessionsSidebar.CONNECTIONS), "New connection…").doClick();
            menuItem(sidebar.sessionMenu(edge), "Edit…").doClick();
            menuItem(sidebar.connectionMenu(local), "Clone…").doClick();
        });
        assertThat(opened).containsExactly("new session", "import", "new connection", "edit session eden",
                "clone connection local");

        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.connectionMenu(local), "Remove…").doClick());
        assertThat(asked).as("an open connection is disconnected first, or left")
                .containsExactly("Remove local: [Disconnect and remove, Leave it]");
        assertThat(intents).containsExactly(new Intent.RemoveConnection("local"));
        intents.clear();
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(edge), "Remove…").doClick());
        assertThat(intents).containsExactly(new Intent.RemoveSession("eden"));
    }

    /// A stopped session's menu has no rewrite item and no clear item; a running one's offers to rewrite its focused
    /// panel, sending a `RunText` to the session with the panel's whole text, and to clear the conversation; with focus
    /// elsewhere and the first panel empty, the rewrite item is disabled.
    @Test
    void aRunningSessionsMenuHasItsPanelRewrittenAsADocumentAndClearsItsConversation() throws Exception {
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final PanelId notes = new PanelId("notes");
        final PanelId strategy = new PanelId("strategy");
        final PanelId other = new PanelId("other");
        final Map<PanelId, String> texts = new HashMap<>(Map.of(strategy, "i am loving comando so far\n\nthe strategy is ..."));
        final PanelTexts store = new PanelTexts() {
            @Override
            public String load(final PanelId panel) {
                return texts.getOrDefault(panel, "");
            }

            @Override
            public void changed(final PanelId panel, final String text) {
            }

            @Override
            public void forget(final PanelId panel) {
            }
        };
        final SessionState stopped = SessionState.closed(SessionSpec.fresh("work", "/w"));
        final SessionState running = stopped.withStatus(Status.OPEN, "");
        final List<PanelState> panels = List.of(new PanelState(notes, "notes", "", "work"), new PanelState(strategy, "strategy", "", "work"),
                new PanelState(other, "other", "", ""));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), store, () -> {
            }, ResourceActions.Questions.MODAL);
            s[0].render(AppState.initial(panels, List.of(), List.of(stopped)));
        });
        final SessionsSidebar sidebar = s[0];
        assertThat(on(() -> itemTexts(sidebar.sessionMenu(stopped)))).as("stopped: the session starts to rewrite or clear, as for a prompt")
                .anyMatch(t -> t.startsWith("Rewrite")).contains("Clear the conversation");

        SwingUtilities.invokeAndWait(() -> sidebar.render(AppState.initial(panels, List.of(), List.of(running)).withPanels(panels, strategy)));
        assertThat(on(() -> itemTexts(sidebar.sessionMenu(running)))).as("running: a conversation to clear")
                .contains("Clear the conversation");
        final JMenuItem rewrite = on(() -> menuItem(sidebar.sessionMenu(running), "Rewrite strategy as a document"));
        assertThat(rewrite.isEnabled()).as("the focused panel, the session's").isTrue();
        assertThat(rewrite.getToolTipText()).isEqualTo(EditorPanel.POLISH_TIP);
        SwingUtilities.invokeAndWait(rewrite::doClick);
        assertThat(intents).singleElement().isInstanceOfSatisfying(Intent.RunText.class, r -> {
            assertThat(r.panel()).isEqualTo(strategy);
            assertThat(r.target()).as("to the panel's session, never to SQL").isEqualTo(Target.CLAUDE);
            assertThat(r.text()).startsWith("Rewrite the text below, the whole text of the comando panel \"strategy\"")
                    .contains("replace the panel's text with it (comando's ui_set_editor, panel \"strategy\")")
                    .endsWith("\n\ni am loving comando so far\n\nthe strategy is ...");
        });

        intents.clear();
        SwingUtilities.invokeAndWait(() -> sidebar.render(AppState.initial(panels, List.of(), List.of(running)).withPanels(panels, other)));
        final JMenuItem first = on(() -> menuItem(sidebar.sessionMenu(running), "Rewrite notes as a document"));
        assertThat(first.isEnabled()).as("focus elsewhere: the session's first panel, empty, asks nothing").isFalse();
    }

    /// A click on a name selects and shows no card, so a double click on the name acts with no card first; a click on
    /// the ⓘ of the row the pointer is over shows its card beside the widest row at once; moving onto another name
    /// switches the card after a short follow, onto a control tells the card the pointer left, and a closed card, or a
    /// double click that opens the session, stops the following.
    @Test
    @SuppressWarnings("unchecked")
    void aClickOnASessionsNameShowsItsCardWhichFollowsThePointerOntoOtherNamesUntilItCloses() throws Exception {
        final List<String> told = new CopyOnWriteArrayList<>();
        final List<Consumer<Point>> closer = new CopyOnWriteArrayList<>();
        final List<Integer> beside = new CopyOnWriteArrayList<>();
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work")).withStatus(Status.OPEN, "");
        final SessionState other = SessionState.closed(SessionSpec.fresh("other", "/w/other")).withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "work")), List.of(), List.of(work, other));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> {
            }, new Dialogs(), () -> {
            });
            s[0].cards(new SessionsSidebar.Cards() {
                @Override
                public void show(final String session, final JComponent over, final Rectangle row) {
                    throw new AssertionError("a row's card is placed beside the rows");
                }

                @Override
                public void show(final String session, final JComponent over, final Rectangle row, final int at) {
                    told.add("show " + session + " " + row.y);
                    beside.add(at);
                }

                @Override
                public void left() {
                    told.add("left");
                }

                @Override
                public void onClose(final Consumer<Point> r) {
                    closer.add(r);
                }
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        assertThat(closer).as("the sidebar hears the card close").hasSize(1);
        final JList<?> list = find(sidebar.component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });
        final int iWork = on(() -> rowIndex(list, "work"));
        final int iOther = on(() -> rowIndex(list, "other"));
        final Rectangle workRow = cell(list, iWork);
        final Rectangle otherRow = cell(list, iOther);
        final Rectangle workName = new Rectangle(workRow.x + 60, workRow.y + 6, 1, 1);
        final Rectangle otherName = new Rectangle(otherRow.x + 60, otherRow.y + 6, 1, 1);

        click(list, workName, 0);
        assertThat(told).as("resting on a name shows nothing").isEmpty();
        assertThat(sidebar.following()).isFalse();
        click(list, workName, 1);
        assertThat(told).as("a click on the name selects: no card").isEmpty();
        final Rectangle workInfo = on(() -> sidebar.controlBounds(iWork, SessionRow.Control.INFO));
        assertThat(workInfo.x).as("the ⓘ at the row's right edge").isGreaterThan(workRow.x + workRow.width / 2);
        click(list, workInfo, 0);
        click(list, workInfo, 1);
        assertThat(told).as("a click on the ⓘ shows its card, at once").containsExactly("show work " + workRow.y);
        final int widest = on(() -> {
            int most = 0;
            for (int i = 0; i < list.getModel().getSize(); i++) {
                final Component r = ((ListCellRenderer<Object>) list.getCellRenderer()).getListCellRendererComponent((JList<Object>) list,
                        list.getModel().getElementAt(i), i, false, false);
                most = Math.max(most, r.getPreferredSize().width);
            }
            return most;
        });
        assertThat(beside).as("beside the widest row's icon, name and marks, reaching back over its padding")
                .containsExactly(widest - SessionsSidebar.OVERLAP);
        assertThat(widest).as("short names: the card starts within the list").isLessThan(260);
        assertThat(sidebar.following()).isTrue();

        click(list, otherName, 0);
        assertThat(sidebar.cardRow()).as("onto another name: its card waits the short follow").isEqualTo("other");
        SwingUtilities.invokeAndWait(sidebar::showCardNow);
        assertThat(told).as("in place of the first, which is not told to close").containsExactly("show work " + workRow.y, "show other " + otherRow.y);

        final Rectangle power = bounds(sidebar, SessionRow.Control.POWER);
        click(list, power, 0);
        assertThat(told).as("onto a control: the card is told, and closes unless the pointer goes into it").endsWith("left");
        SwingUtilities.invokeAndWait(() -> closer.getFirst().accept(null));
        assertThat(sidebar.following()).as("closed off the names: it follows no more").isFalse();
        click(list, workName, 0);
        assertThat(sidebar.cardRow()).isEqualTo("work");
        assertThat(told).as("back on a name: nothing without a click").hasSize(3);

        click(list, workInfo, 1);
        click(list, workName, 1);
        click(list, workName, 2);
        assertThat(told).as("a double click opens the session: its card closes").endsWith("show work " + workRow.y, "left");
        assertThat(sidebar.following()).isFalse();

        click(list, workInfo, 1);
        SwingUtilities.invokeAndWait(() -> closer.getFirst().accept(null));
        assertThat(sidebar.following()).as("closed by its ✕ or a click on it").isFalse();
    }

    private static List<String> itemTexts(final JPopupMenu menu) {
        final List<String> out = new ArrayList<>();
        for (final Component c : menu.getComponents()) {
            if (c instanceof JMenuItem m) {
                out.add(m.getText());
            }
        }
        return out;
    }

    private static <T> T on(final Callable<T> c) throws Exception {
        final AtomicReference<T> out = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try {
                out.set(c.call());
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });
        return out.get();
    }

    private static JMenuItem menuItem(final JPopupMenu menu, final String text) {
        for (final Component c : menu.getComponents()) {
            if (c instanceof JMenuItem m && text.equals(m.getText())) {
                return m;
            }
        }
        throw new AssertionError("no item " + text);
    }

    private static ResourceActions.Editor recording(final String noun, final List<String> opened) {
        return new ResourceActions.Editor() {
            @Override
            public void add() {
                opened.add("new " + noun);
            }

            @Override
            public void edit(final String name) {
                opened.add("edit " + noun + " " + name);
            }

            @Override
            public void cloneOf(final String name) {
                opened.add("clone " + noun + " " + name);
            }
        };
    }

    /// A running session with a focused panel shows its name in the tint; one whose own panel is closed, or that has no
    /// panel, is muted; the row's controls are the state icon and the ⓘ, and the icon's tooltip says what a click does.
    @Test
    void aRowDimsTheNameWhileItsOwnPanelIsNotOpenAndItsStateIconConnects() throws Exception {
        final SessionState edge = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work")).withStatus(Status.OPEN, "");
        final SessionState old = SessionState.closed(SessionSpec.fresh("old", "/w/old"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "work", "", "work"),
                new PanelState(new PanelId("q"), "PLAN.md", "", "work", true)), List.of(), List.of(edge, work, old))
                .withClosed(List.of(new PanelState(new PanelId("e"), "eden", "", "eden")));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> {
            }, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final JList<?> list = find(s[0].component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        assertThat(rowText(list, 0)).as("running first; one of its panels has the focus").isEqualTo("work");
        assertThat(rowColor(list, 0)).isEqualTo(Theme.tint().body);
        assertThat(rowText(list, 1)).as("its own panel closed").isEqualTo("eden");
        assertThat(rowColor(list, 1)).isEqualTo(Theme.MUTED);
        assertThat(rowText(list, 2)).as("no panel").isEqualTo("old");
        assertThat(rowColor(list, 2)).isEqualTo(Theme.MUTED);

        final SessionRow row = (SessionRow) render(list, 0);
        assertThat(row.tip(new Rectangle(0, 0, 260, 60), new Point(0, 0))).isEmpty();
        assertThat(SessionRow.Control.values()).as("the state icon and the ⓘ: the rest is in the menu")
                .containsExactly(SessionRow.Control.POWER, SessionRow.Control.INFO);
        final Rectangle power = s[0].controlBounds(0, SessionRow.Control.POWER);
        assertThat(list.getToolTipText(event(list, power, 0))).isEqualTo("Running; click to stop the session");
    }

    /// Each list's band is on the row of the focused panel: its session, even for a document, its connection, and the
    /// panel itself among the panels without a session; a list with no such row has no band. Moving it dispatches
    /// nothing. A row selected by hand keeps the band over later renders, until the focus moves or the focused panel is
    /// bound to something else.
    @Test
    void theBandFollowsTheFocusedPanelAndARowSelectedByHandHoldsItUntilTheNextFocus() throws Exception {
        final PanelState a = new PanelState(new PanelId("a"), "a", "db", "one");
        final PanelState b = new PanelState(new PanelId("b"), "b", "", "two");
        final PanelState loose = new PanelState(new PanelId("c"), "loose", "", "");
        final PanelState document = new PanelState(new PanelId("d"), "notes.md", "", "three", true);
        final List<ConnectionState> dbs = List.of(ConnectionState.closed(ConnectionSpec.questDbDefaults("db")),
                ConnectionState.closed(ConnectionSpec.questDbDefaults("other")));
        final List<SessionState> sessions = List.of(SessionState.closed(SessionSpec.fresh("one", "/w")),
                SessionState.closed(SessionSpec.fresh("two", "/w")),
                SessionState.closed(SessionSpec.fresh("three", "/w")));
        final AppState base = AppState.initial(List.of(a, b, loose, document), dbs, sessions);
        final List<Intent> sent = new CopyOnWriteArrayList<>();
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(sent::add, new Dialogs(), () -> {
            });
            s[0].render(base);
        });
        final JList<?> list = find(s[0].component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        final JList<?> connections = find(s[0].component(), JList.class,
                l -> "Connections".equals(l.getAccessibleContext().getAccessibleName()));
        final JList<?> panels = s[0].loosePanels().list();
        assertThat(bands(list, connections, panels)).as("from the first render").containsExactly("one", "db", "");

        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(b.id())));
        assertThat(bands(list, connections, panels)).as("no connection, no band").containsExactly("two", "", "");
        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(loose.id())));
        assertThat(bands(list, connections, panels)).as("no session, no band").containsExactly("", "", "loose");
        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(document.id())));
        assertThat(bands(list, connections, panels)).as("a document's session").containsExactly("three", "", "");

        final AppState back = base.withFocused(a.id());
        SwingUtilities.invokeAndWait(() -> {
            s[0].render(back);
            list.setSelectedIndex(rowIndex(list, "two"));
            connections.setSelectedIndex(1);
            s[0].render(back);
        });
        assertThat(bands(list, connections, panels)).as("by hand, the focus unmoved")
                .containsExactly("two", "other", "");
        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(b.id())));
        assertThat(bands(list, connections, panels)).as("the next focus ends it").containsExactly("two", "", "");

        final PanelState rebound = new PanelState(b.id(), "b", "other", "three");
        SwingUtilities.invokeAndWait(() -> s[0].render(AppState.initial(List.of(rebound, a), dbs, sessions)));
        assertThat(bands(list, connections, panels)).as("bound to others, the focus unmoved")
                .containsExactly("three", "other", "");
        assertThat(sent).as("the band moves no state").isEmpty();
    }

    /// Sessions sort running first, then by name ignoring case; dragging a row sends `OrderSessions` and keeps that
    /// order, also when a session starts, until the Sort item restores it; a drop in place sends nothing.
    @Test
    void sessionsListRunningFirstThenByNameUntilADragOrdersThemAndSortRestoresIt() throws Exception {
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final SessionState beta = SessionState.closed(SessionSpec.fresh("beta", "/w/b"));
        final SessionState alpha = SessionState.closed(SessionSpec.fresh("Alpha", "/w/a"));
        final SessionState gamma = SessionState.closed(SessionSpec.fresh("gamma", "/w/g")).withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(), List.of(beta, alpha, gamma));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final JList<?> list = find(sidebar.component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        final String sortItem = "Sort: running first, then by name";
        assertThat(names(list)).containsExactly("gamma", "Alpha", "beta");
        assertThat(on(() -> menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), sortItem).isEnabled())).as("already sorted").isFalse();

        // beta dragged by its text above gamma
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });
        final Rectangle from = cell(list, 2);
        final Rectangle to = cell(list, 0);
        SwingUtilities.invokeAndWait(() -> {
            try {
                list.dispatchEvent(mouse(list, MouseEvent.MOUSE_PRESSED, from.x + 60, from.y + 6, MouseEvent.BUTTON1_DOWN_MASK));
            } catch (final HeadlessException e) {
                // the list's own press handler asks the toolkit for the menu key; the row's drag saw the press first
            }
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_DRAGGED, from.x + 60, from.y - 10, MouseEvent.BUTTON1_DOWN_MASK));
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_DRAGGED, to.x + 60, to.y + 2, MouseEvent.BUTTON1_DOWN_MASK));
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_RELEASED, to.x + 60, to.y + 2, 0));
        });
        assertThat(intents).containsExactly(new Intent.OrderSessions(List.of("beta", "gamma", "Alpha")));
        assertThat(names(list)).containsExactly("beta", "gamma", "Alpha");
        assertThat(list.getSelectedValue()).isEqualTo(beta);
        assertThat(sidebar.manualOrder()).isTrue();
        assertThat(on(() -> menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), sortItem).isEnabled())).isTrue();

        // the stored order comes back from the reducer and stands, a session starting or not
        final SessionState alphaRunning = alpha.withStatus(Status.OPEN, "");
        SwingUtilities.invokeAndWait(() -> sidebar.render(state.withSessions(List.of(beta, gamma, alphaRunning))));
        assertThat(names(list)).containsExactly("beta", "gamma", "Alpha");

        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), sortItem).doClick());
        assertThat(sidebar.manualOrder()).isFalse();
        assertThat(names(list)).containsExactly("Alpha", "gamma", "beta");

        intents.clear();
        SwingUtilities.invokeAndWait(() -> sidebar.drop(0, 1));
        assertThat(intents).as("dropped where it was: nothing moves").isEmpty();
    }

    /// A running session's menu offers reflect, compact, clear, model, effort and copy details and no fresh start; a
    /// stopped one's offers the fresh start and no compact; each item sends its intent or copies the details.
    @Test
    void aSessionsMenuHoldsWhatItsRowHeld() throws Exception {
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<String> copied = new CopyOnWriteArrayList<>();
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work").withModel("opus").withEffort("high").resumable("conv-1"))
                .withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "work")), List.of(), List.of(work));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), () -> {
            });
            s[0].clipboard = copied::add;
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        assertThat(on(() -> itemTexts(sidebar.sessionMenu(work))))
                .as("running: the bar's three commands, no fresh start")
                .contains("Reflect", "Compact the conversation", "Clear the conversation", "Model: opus",
                        "Effort: high", "Copy details")
                .doesNotContain("Checkpoint", "Start a new conversation");
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(work), "Reflect").doClick());
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(work), "Compact the conversation").doClick());
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(work), "Clear the conversation").doClick());
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(work), "Copy details").doClick());
        assertThat(intents).as("each its own command: the reflect alone, no compact after it").containsExactly(
                new Intent.SessionCommand("work", work.spec().checkpoint()),
                new Intent.SessionCommand("work", "/compact"),
                new Intent.SessionCommand("work", "/clear"));
        assertThat(copied).singleElement().asString().startsWith("Session: work\nPath: /w/work\n");

        final SessionState stopped = work.withStatus(Status.CLOSED, "");
        SwingUtilities.invokeAndWait(() -> sidebar.render(state.withSessions(List.of(stopped))));
        assertThat(on(() -> itemTexts(sidebar.sessionMenu(stopped)))).as("stopped: a fresh start, and Compact and Clear, which start it")
                .contains("Start a new conversation", "Compact the conversation", "Clear the conversation");
        intents.clear();
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(stopped), "Start a new conversation").doClick());
        assertThat(intents).containsExactly(new Intent.StartFresh("work"));
    }

    /** Three stopped sessions {@code a}, {@code b}, {@code c}, listed by name. */
    private static AppState threeSessions() {
        return AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(SessionState.closed(SessionSpec.fresh("a", "/w/a")),
                        SessionState.closed(SessionSpec.fresh("b", "/w/b")),
                        SessionState.closed(SessionSpec.fresh("c", "/w/c"))));
    }

    /** The names of the rows selected in {@code list}, then the anchor's and the lead's; on the EDT. */
    private static List<String> picked(final JList<?> list) {
        final List<String> out = new ArrayList<>();
        for (final Object o : list.getSelectedValuesList()) {
            out.add(((SessionState) o).name());
        }
        out.add("anchor " + ((SessionState) list.getModel().getElementAt(list.getAnchorSelectionIndex())).name());
        out.add("lead " + ((SessionState) list.getModel().getElementAt(list.getLeadSelectionIndex())).name());
        return out;
    }

    /// Several rows are selected at once, and a render that moves them keeps every one of them selected wherever it
    /// went, with the range's anchor and lead; a render that changes nothing changes no selection.
    @Test
    void aSelectionOfSeveralSessionsSurvivesARenderThatMovesThem() throws Exception {
        final AppState state = threeSessions();
        final SessionsSidebar sidebar = sidebar(state, new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        // b, then ⇧ c
        SwingUtilities.invokeAndWait(() -> list.setSelectionInterval(1, 2));
        assertThat(on(() -> picked(list))).containsExactly("b", "c", "anchor b", "lead c");

        final AtomicInteger changes = new AtomicInteger();
        SwingUtilities.invokeAndWait(() -> list.addListSelectionListener(e -> changes.incrementAndGet()));
        SwingUtilities.invokeAndWait(() -> sidebar.render(state));
        assertThat(changes).as("the same rows: the same selection, no event").hasValue(0);

        final List<SessionState> moved = new ArrayList<>(state.sessions());
        moved.set(2, moved.get(2).withStatus(Status.OPEN, ""));
        SwingUtilities.invokeAndWait(() -> sidebar.render(state.withSessions(moved)));
        assertThat(names(list)).as("c runs: first").containsExactly("c", "a", "b");
        assertThat(on(() -> picked(list))).as("both kept where they went").containsExactly("c", "b", "anchor b",
                "lead c");
    }

    /// A right click inside a selection of several keeps it and opens the menu for all of them, which has no session's
    /// own items; one outside it selects that row alone and opens its session's menu.
    @Test
    void aRightClickInsideASelectionOfSeveralOpensTheGroupsMenuAndOneOutsideSelectsThatRowAlone() throws Exception {
        final SessionsSidebar sidebar = sidebar(threeSessions(), new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        SwingUtilities.invokeAndWait(() -> list.setSelectionInterval(0, 1));

        assertThat(on(() -> itemTexts(sidebar.rowMenu(1)))).as("inside: the group's menu, not b's")
                .isNotEmpty().doesNotContain("Edit…", "Copy details");
        assertThat(on(() -> picked(list))).as("the selection kept").startsWith("a", "b").hasSize(4);

        assertThat(on(() -> itemTexts(sidebar.rowMenu(2)))).as("outside: c's own menu")
                .contains("Edit…", "Copy details");
        assertThat(on(() -> picked(list))).as("c alone").containsExactly("c", "anchor c", "lead c");

        assertThat(on(() -> itemTexts(sidebar.rowMenu(2)))).as("one selected: its own menu").contains("Edit…");
    }

    /// A press with ⇧ or ⌘ picks rows: dragging from it moves no session and sends nothing, where a plain press-drag
    /// reorders.
    @Test
    void aPressWithShiftOrCommandPicksRowsAndStartsNoDrag() throws Exception {
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final SessionsSidebar sidebar = sidebar(threeSessions(), intents);
        final JList<?> list = sessionList(sidebar);
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });
        final Rectangle from = cell(list, 2);
        final Rectangle to = cell(list, 0);
        for (final int key : new int[] {MouseEvent.SHIFT_DOWN_MASK, MouseEvent.META_DOWN_MASK}) {
            SwingUtilities.invokeAndWait(() -> {
                for (final MouseEvent e : List.of(
                        mouse(list, MouseEvent.MOUSE_PRESSED, from.x + 60, from.y + 6,
                                MouseEvent.BUTTON1_DOWN_MASK | key),
                        mouse(list, MouseEvent.MOUSE_DRAGGED, from.x + 60, from.y - 10,
                                MouseEvent.BUTTON1_DOWN_MASK | key),
                        mouse(list, MouseEvent.MOUSE_DRAGGED, to.x + 60, to.y + 2, MouseEvent.BUTTON1_DOWN_MASK | key),
                        mouse(list, MouseEvent.MOUSE_RELEASED, to.x + 60, to.y + 2, key))) {
                    try {
                        list.dispatchEvent(e);
                    } catch (final HeadlessException _) {
                        // the list's own press and drag handlers ask the toolkit for the menu key;
                        // the row's saw it first
                    }
                }
            });
            assertThat(intents).as("no drag from a press with " + MouseEvent.getModifiersExText(key)).isEmpty();
            assertThat(names(list)).containsExactly("a", "b", "c");
        }
    }

    /// The model and effort choices for several sessions check the one they all run, none when they differ, and a
    /// choice sets it on every one of them.
    @Test
    void theChoicesForSeveralSessionsCheckWhatTheyShareAndSetEachOne() throws Exception {
        final SessionState a = SessionState.closed(SessionSpec.fresh("a", "/w/a").withModel("opus").withEffort("high"));
        final SessionState b =
                SessionState.closed(SessionSpec.fresh("b", "/w/b").withModel("sonnet").withEffort("high"));
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<JMenuItem> models = on(() -> SessionsSidebar.modelChoices(List.of(a, b), intents::add));
        final List<JMenuItem> efforts = on(() -> SessionsSidebar.effortChoices(List.of(a, b), intents::add));
        assertThat(models).as("two models: none checked").noneMatch(AbstractButton::isSelected);
        assertThat(efforts).filteredOn(AbstractButton::isSelected).extracting(JMenuItem::getText)
                .containsExactly("high");
        SwingUtilities.invokeAndWait(() -> models.getFirst().doClick());
        SwingUtilities.invokeAndWait(() -> efforts.getLast().doClick());
        assertThat(intents).containsExactly(new Intent.SetSessionModel("a", "fable"),
                new Intent.SetSessionModel("b", "fable"), new Intent.SetSessionEffort("a", "max"),
                new Intent.SetSessionEffort("b", "max"));
    }

    /// ⌘C, through the list's transfer handler, copies the details of every selected session, one block each, in the
    /// list's order and none of the sessions not selected.
    @Test
    void copyTakesTheDetailsOfEverySelectedSessionOneBlockEach() throws Exception {
        final SessionsSidebar sidebar = sidebar(threeSessions(), new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        final Clipboard board = new Clipboard("test");
        SwingUtilities.invokeAndWait(() -> {
            list.setSelectedIndices(new int[] {0, 2});
            list.getTransferHandler().exportToClipboard(list, board, TransferHandler.COPY);
        });
        final String copied = (String) board.getData(DataFlavor.stringFlavor);
        assertThat(copied).startsWith("Session: a\nPath: /w/a\n").contains("\n\nSession: c\nPath: /w/c\n")
                .doesNotContain("Session: b");
    }

    /// Every item of a session's menu, running or stopped, of a connection's menu and of the Sessions and Connections
    /// tabs' menus has an icon, the Model and Effort submenus too.
    @Test
    void everyItemOfTheSessionConnectionAndTabMenusHasAnIcon() throws Exception {
        final SessionState stopped = SessionState.closed(SessionSpec.fresh("work", "/w/work").resumable("conv-1"));
        final SessionState running = stopped.withStatus(Status.OPEN, "");
        final ConnectionState local = ConnectionState.closed(ConnectionSpec.questDbDefaults("local"));
        final List<PanelState> panels = List.of(new PanelState(new PanelId("p"), "main", "", "work"));
        final AppState state = AppState.initial(panels, List.of(local), List.of(running))
                .withPanels(panels, new PanelId("p"));
        final SessionsSidebar sidebar = sidebar(state, new CopyOnWriteArrayList<>());
        final Map<String, JPopupMenu> menus = new LinkedHashMap<>();
        SwingUtilities.invokeAndWait(() -> {
            menus.put("running", sidebar.sessionMenu(running));
            menus.put("stopped", sidebar.sessionMenu(stopped));
            menus.put("connection", sidebar.connectionMenu(local));
            menus.put("Sessions tab", sidebar.tabMenu(SessionsSidebar.SESSIONS));
            menus.put("Connections tab", sidebar.tabMenu(SessionsSidebar.CONNECTIONS));
        });
        for (final Map.Entry<String, JPopupMenu> m : menus.entrySet()) {
            final List<String> bare = on(() -> {
                final List<String> out = new ArrayList<>();
                for (final Component c : m.getValue().getComponents()) {
                    if (c instanceof JMenuItem i && i.getIcon() == null) {
                        out.add(i.getText());
                    }
                }
                return out;
            });
            assertThat(bare).as(m.getKey() + " menu: items with no icon").isEmpty();
        }
        assertThat(on(() -> itemTexts(menus.get("running")))).as("the submenus are among them")
                .anyMatch(x -> x.startsWith("Model: ")).anyMatch(x -> x.startsWith("Effort: "));
    }

    /// A session started while the pointer is over the list keeps its place with its new state until the pointer
    /// leaves; [SessionsSidebar#held] drops a removed session and puts a new one last.
    @Test
    void aSessionStartedUnderThePointerKeepsItsRowUntilThePointerLeaves() throws Exception {
        final SessionState developer = SessionState.closed(SessionSpec.fresh("comando developer", "/w"));
        final SessionState improvement = SessionState.closed(SessionSpec.fresh("comando improvement", "/w"));
        final SessionState goose = SessionState.closed(SessionSpec.fresh("Goose", "/w"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(), List.of(developer, improvement, goose));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> { }, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final JList<?> list = find(sidebar.component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        assertThat(names(list)).containsExactly("comando developer", "comando improvement", "Goose");

        // the second row started with the pointer on the list: it stays second, so the pointer is still on it
        final AppState started = state.withSessions(List.of(developer, improvement.withStatus(Status.OPEN, ""), goose));
        SwingUtilities.invokeAndWait(() -> {
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_ENTERED, 10, 30, 0));
            sidebar.render(started);
        });
        assertThat(names(list)).containsExactly("comando developer", "comando improvement", "Goose");
        assertThat(((SessionState) list.getModel().getElementAt(1)).status()).as("with its new state").isEqualTo(Status.OPEN);

        // the pointer leaves: running first
        SwingUtilities.invokeAndWait(() -> list.dispatchEvent(mouse(list, MouseEvent.MOUSE_EXITED, -1, -1, 0)));
        assertThat(names(list)).containsExactly("comando improvement", "comando developer", "Goose");

        assertThat(SessionsSidebar.held(List.of(developer, improvement), List.of(goose, improvement)))
                .as("a removed session goes, a new one comes last").containsExactly(improvement, goose);
    }

    /** {@code x} as the reducer leaves it when its work ends with the user elsewhere. */
    private static SessionState unread(final SessionState x) {
        return x.withSpec(x.spec().withUnread(1L));
    }

    /** What the row at {@code index} says of its group. */
    private static String group(final JList<?> list, final int index) throws Exception {
        return on(() -> description(list, index));
    }

    private static <T> String description(final JList<T> list, final int index) {
        return list.getCellRenderer().getListCellRendererComponent(list, list.getModel().getElementAt(index), index,
                false, false)
                .getAccessibleContext().getAccessibleDescription();
    }

    private static SessionsSidebar sidebar(final AppState state, final List<Intent> intents) throws Exception {
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        return s[0];
    }

    private static JList<?> sessionList(final SessionsSidebar sidebar) {
        return find(sidebar.component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
    }

    /** Four sessions, one for each group, stored in the opposite order. */
    private static AppState oneOfEachGroup() {
        final SessionState idle = SessionState.closed(SessionSpec.fresh("idle", "/w"));
        final SessionState read = unread(SessionState.closed(SessionSpec.fresh("read", "/w")));
        final SessionState busy = SessionState.closed(SessionSpec.fresh("busy", "/w")).withStatus(Status.OPEN,
                "").withTurns(1, 1L);
        final SessionState asks = SessionState.closed(SessionSpec.fresh("asks", "/w"));
        return AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(), List.of(idle,
                read, busy, asks))
                .withApprovals(List.of(new Approval(1L, "asks", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L)));
    }

    /// The rows read in the groups' order, each saying its group, and only the first row of a group carries a heading,
    /// which makes it taller; a group with no session shows nothing.
    @Test
    void sessionsAreGroupedByWhatTheyAskOfTheUser() throws Exception {
        final AppState state = oneOfEachGroup();
        final SessionsSidebar sidebar = sidebar(state, new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        assertThat(names(list)).containsExactly("asks", "busy", "read", "idle");
        assertThat(List.of(group(list, 0), group(list, 1), group(list, 2), group(list, 3)))
                .containsExactly("Needs you", "Working", "To read", "Idle");

        final SessionState other = SessionState.closed(SessionSpec.fresh("other", "/w"));
        final AppState idle = state.withApprovals(List.of()).withSessions(List.of(state.session("idle").orElseThrow(),
                other));
        SwingUtilities.invokeAndWait(() -> sidebar.render(idle));
        assertThat(names(list)).containsExactly("idle", "other");
        assertThat(cell(list, 0).height).as("the heading sits in the first row").isGreaterThan(cell(list, 1).height);
    }

    /// Within a group the list's own order holds: a sort, or the stored order once the user dragged.
    @Test
    void aGroupKeepsTheListsOrder() {
        final SessionState a = SessionState.closed(SessionSpec.fresh("a", "/w"));
        final SessionState b = SessionState.closed(SessionSpec.fresh("b", "/w"));
        final SessionState c = SessionState.closed(SessionSpec.fresh("c", "/w"));
        final Map<String, Attention> groups = Map.of("a", Attention.IDLE, "b", Attention.TO_READ, "c", Attention.IDLE);
        assertThat(SessionsSidebar.grouped(List.of(c, a, b), groups)).containsExactly(b, c, a);
    }

    /// A drop beside rows of the session's group moves it; a drop in another group changes nothing and sends nothing.
    @Test
    void aDragOrdersAGroupAndADropInAnotherGroupIsIgnored() throws Exception {
        final SessionState a = unread(SessionState.closed(SessionSpec.fresh("a", "/w")));
        final SessionState b = unread(SessionState.closed(SessionSpec.fresh("b", "/w")));
        final SessionState c = SessionState.closed(SessionSpec.fresh("c", "/w"));
        final SessionState d = SessionState.closed(SessionSpec.fresh("d", "/w"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(a, b, c, d));
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final SessionsSidebar sidebar = sidebar(state, intents);
        final JList<?> list = sessionList(sidebar);
        assertThat(names(list)).containsExactly("a", "b", "c", "d");

        SwingUtilities.invokeAndWait(() -> sidebar.drop(3, 1));
        assertThat(names(list)).as("an Idle row among the To read ones").containsExactly("a", "b", "c", "d");
        assertThat(intents).isEmpty();
        assertThat(sidebar.manualOrder()).isFalse();

        SwingUtilities.invokeAndWait(() -> sidebar.drop(1, 0));
        assertThat(names(list)).containsExactly("b", "a", "c", "d");
        assertThat(intents).containsExactly(new Intent.OrderSessions(List.of("b", "a", "c", "d")));

        // the last of a group dropped at its end: the gap has the group on its one side
        intents.clear();
        SwingUtilities.invokeAndWait(() -> sidebar.drop(2, 4));
        assertThat(names(list)).containsExactly("b", "a", "d", "c");
    }

    /// A drag inside a group moves that session alone: `b`, working, sits between `a` and `c` in the stored order, and
    /// `c` dragged above `a` leaves `a` before `b` for when `b` is back in their group.
    @Test
    void aDragInsideAGroupLeavesTheSessionsOfOtherGroupsWhereTheyWere() throws Exception {
        final SessionState a = SessionState.closed(SessionSpec.fresh("a", "/w"));
        final SessionState b = SessionState.closed(SessionSpec.fresh("b", "/w")).withTurns(1, 1_000L);
        final SessionState c = SessionState.closed(SessionSpec.fresh("c", "/w"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(a, b, c));
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final SessionsSidebar sidebar = sidebar(state, intents);
        final JList<?> list = sessionList(sidebar);
        assertThat(names(list)).containsExactly("b", "a", "c");

        SwingUtilities.invokeAndWait(() -> sidebar.drop(2, 1));

        assertThat(names(list)).containsExactly("b", "c", "a");
        assertThat(intents).containsExactly(new Intent.OrderSessions(List.of("c", "a", "b")));
    }

    /// A double click on a To read row asks for the session's report and opens it; on any other row it only opens.
    @Test
    void aDoubleClickOnAToReadRowAsksForItsReport() throws Exception {
        final AppState state = oneOfEachGroup();
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<String> reports = new CopyOnWriteArrayList<>();
        final SessionsSidebar sidebar = sidebar(state, intents);
        sidebar.onReport(reports::add);
        final JList<?> list = sessionList(sidebar);
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });

        click(list, cell(list, 3), 2);
        assertThat(reports).as("an idle row").isEmpty();
        assertThat(intents).filteredOn(Intent.OpenSession.class::isInstance).hasSize(1);

        click(list, cell(list, 2), 2);
        assertThat(reports).containsExactly("read");
        assertThat(intents).filteredOn(Intent.OpenSession.class::isInstance).hasSize(2);
    }

    /// With the pointer on the list a row keeps its place and its group, and leaving lets it move.
    @Test
    void aRowUnderThePointerKeepsItsGroupUntilThePointerLeaves() throws Exception {
        final AppState state = oneOfEachGroup();
        final SessionsSidebar sidebar = sidebar(state, new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        final AppState read = state.withSession(state.session("read")
                .map(x -> x.withSpec(x.spec().withUnread(0L))).orElseThrow());
        SwingUtilities.invokeAndWait(() -> {
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_ENTERED, 10, 30, 0));
            sidebar.render(read);
        });
        assertThat(names(list)).containsExactly("asks", "busy", "read", "idle");
        assertThat(group(list, 2)).isEqualTo("To read");

        SwingUtilities.invokeAndWait(() -> list.dispatchEvent(mouse(list, MouseEvent.MOUSE_EXITED, -1, -1, 0)));
        assertThat(group(list, 2)).isEqualTo("Idle");
    }

    /// A heading can move with no session changing, a request being the app's and not the session's: the row that now
    /// opens a group grows to hold its heading.
    @Test
    void aHeadingThatMovesWithNoRowChangingStillGetsItsHeight() throws Exception {
        final SessionState a = SessionState.closed(SessionSpec.fresh("a", "/w"));
        final SessionState b = SessionState.closed(SessionSpec.fresh("b", "/w"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(a, b));
        final SessionsSidebar sidebar = sidebar(state, new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        final int plain = cell(list, 1).height;
        SwingUtilities.invokeAndWait(() -> sidebar.render(state.withApprovals(List.of(
                new Approval(1L, "a", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L)))));
        assertThat(names(list)).containsExactly("a", "b");
        assertThat(cell(list, 1).height).isGreaterThan(plain);
    }

    /// Work whose reading turn never came turns To read at the tick, with no state change to carry it.
    @Test
    void theTickMovesAReturnWhoseGraceEnded() throws Exception {
        final BackgroundTask agent = new BackgroundTask("a1", "local_agent", "review agent", 0L);
        final SessionState open = SessionState.closed(SessionSpec.fresh("back", "/w")).withStatus(Status.OPEN, "");
        final SessionState returned = unread(open.withTurns(1, 1_000L).withTasks(List.of(agent), 1_500L).withTurns(0,
                2_000L)
                .withTasks(List.of(), 10_000L));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(returned));
        final long[] now = {11_000L};
        final SessionsSidebar sidebar = sidebar(state.withSessions(List.of()), new CopyOnWriteArrayList<>());
        final JList<?> list = sessionList(sidebar);
        SwingUtilities.invokeAndWait(() -> {
            sidebar.clock = () -> now[0];
            sidebar.render(state);
        });
        assertThat(group(list, 0)).isEqualTo("Working");

        now[0] = 10_000L + Attention.REPORT_GRACE_MILLIS;
        SwingUtilities.invokeAndWait(sidebar::tick);
        assertThat(group(list, 0)).isEqualTo("To read");
    }

    /// A running session's details list name, path, branch, id, status, uptime, context share and model in that order;
    /// a new session says it has no id yet and its context is unknown, with no uptime.
    @Test
    void theDetailsNameWhatADecisionOnTheSessionNeeds() {
        final long started = 1_760_000_000_000L;
        final SessionState running = SessionState.closed(SessionSpec.fresh("eden", "/w/eden").withModel("opus")
                        .resumable("e41164bc-160c-4e3e-b43b-3218489da4e1"))
                .withStatus(Status.OPEN, "").withStarted(started).withBranch("main")
                .withUsage(0.0, 84_000L, 200_000L, started);
        final String details = SessionRow.details(running, started + (3 * 60 + 5) * 60_000L, ZoneOffset.UTC, "");
        assertThat(details).isEqualTo("""
                Session: eden
                Path: /w/eden
                Branch: main
                Session id: e41164bc-160c-4e3e-b43b-3218489da4e1
                Status: running
                Uptime: 3 h 05 min, since 08:53
                Context: 42% (84.0k of 200.0k tokens)
                Model: opus, effort default
                """);
        assertThat(SessionRow.details(SessionState.closed(SessionSpec.fresh("new", "/w/new")), started, ZoneOffset.UTC, ""))
                .contains("Session id: none yet\n", "Status: closed\n", "Context: unknown until a turn ends\n").doesNotContain("Uptime");
    }

    /// The row title is the bold name, muted when its own panel is closed, with waiting approvals counted and the
    /// context in purple when a checkpoint is due; running and stopped rows are one line of equal height with their
    /// state icons, and the power tooltip names the running tool.
    @Test
    void aRowIsOneLineItsStateIconAndTheName() throws Exception {
        final long started = 1_760_000_000_000L;
        final SessionState running = SessionState.closed(
                SessionSpec.fresh("eden", "/w/eden").resumable("e41164bc-160c-4e3e-b43b-3218489da4e1"))
                .withStatus(Status.OPEN, "").withStarted(started).withUsage(0.0, 84_000L, 200_000L, started).withBranch("main");
        assertThat(SessionRow.title(running, true, false, 0, "")).isEqualTo(new IconRow.Title("eden", null, List.of()));
        assertThat(SessionRow.title(running, false, false, 2, "")).as("its own panel not open: dimmed; approvals waiting")
                .isEqualTo(new IconRow.Title("eden", Theme.MUTED, List.of(new IconRow.Mark("⚑2", Theme.ATTENTION))));
        assertThat(SessionRow.title(running.withReflection(new Reflection(true, false)), true, false, 0, "").marks())
                .as("the checkpoint due: the context in purple").containsExactly(new IconRow.Mark("42%", Theme.THINKING));
        final SessionRow[] row = new SessionRow[1];
        final int[] height = new int[3];
        final Icon[] icons = new Icon[2];
        SwingUtilities.invokeAndWait(() -> {
            row[0] = new SessionRow();
            row[0].show(running, true, false, 0, false, Color.BLACK, Color.WHITE, "");
            height[0] = row[0].getPreferredSize().height;
            icons[0] = row[0].stateIcon();
            row[0].show(SessionState.closed(SessionSpec.fresh("new", "/w/new")), false, false, 0, false, Color.BLACK, Color.WHITE, "");
            height[1] = row[0].getPreferredSize().height;
            icons[1] = row[0].stateIcon();
            height[2] = new JLabel("<html>x</html>").getPreferredSize().height;
        });
        System.out.println("session row height: running " + height[0] + " px, stopped " + height[1] + " px, a line " + height[2] + " px");
        assertThat(height[0]).isEqualTo(height[1]);
        assertThat(height[0]).as("one line").isLessThan(2 * height[2] + 2);
        assertThat(icons).containsExactly(Icons.get("claude"), Icons.get("claude-off"));
        assertThat(SessionIcons.of(Status.OPENING)).isEqualTo("claude-starting");
        assertThat(SessionIcons.of(Status.FAILED)).isEqualTo("claude-failed");
        assertThat(SessionRow.powerTip(running)).isEqualTo("Running; click to stop the session");
        assertThat(SessionRow.powerTip(running.withTurns(1, started).withActivity("Bash", started)))
                .isEqualTo("Working: Bash; running; click to stop the session");
    }

    /// A production connection shows a "prod" mark, in the accent colour when focused; the icon follows the state, the
    /// tooltip says what a click does, details and the card's facts never show the password, and the row is as tall as
    /// a session row.
    @Test
    void aConnectionRowIsItsStateIconAndItsNameAsASessionsIs() throws Exception {
        final ConnectionState open = ConnectionState.closed(new ConnectionSpec("live", "db.example", 8812, "qdb", "admin", "secret", true))
                .with(Status.OPEN, "");
        assertThat(ConnectionRow.title(open, false)).isEqualTo(new IconRow.Title("live", null, List.of(new IconRow.Mark("prod", Theme.DANGER))));
        assertThat(ConnectionRow.title(open, true).nameColor()).as("the focused panel uses it: the accent colour")
                .isEqualTo(Theme.tint().body);
        assertThat(List.of(ConnectionRow.icon(Status.OPEN), ConnectionRow.icon(Status.CLOSED), ConnectionRow.icon(Status.OPENING),
                ConnectionRow.icon(Status.FAILED))).containsExactly("database", "database-off", "database-starting", "database-failed");
        assertThat(ConnectionRow.powerTip(open)).isEqualTo("Connected; click to disconnect");
        assertThat(ConnectionRow.powerTip(open.with(Status.FAILED, "refused"))).isEqualTo("Failed: refused; click to connect");
        assertThat(ConnectionRow.details(open)).as("never the password").doesNotContain("secret")
                .isEqualTo("Connection: live\nHost: db.example:8812\nDatabase: qdb\nUser: admin\nTLS: prefer\nStatus: connected\n"
                        + "Production: Claude's writes are refused\n");
        assertThat(CardFacts.of(open, List.of("main", "notes")).text()).as("the card: facts alone, each once")
                .isEqualTo("State: connected\nDatabase: qdb on db.example:8812\nUser: admin\nTLS: prefer\n"
                        + "Production: yes; Claude's writes are refused\nPanels: main · notes");
        assertThat(CardFacts.of(open, List.of()).title()).isEqualTo("live");

        final int[] height = new int[2];
        SwingUtilities.invokeAndWait(() -> {
            height[0] = new ConnectionRow().show(open, false, false, Color.BLACK, Color.WHITE).getPreferredSize().height;
            height[1] = new SessionRow().show(SessionState.closed(SessionSpec.fresh("new", "/w/new")), true, false, 0, false,
                    Color.BLACK, Color.WHITE, "").getPreferredSize().height;
        });
        assertThat(height[0]).as("as tall as a session row").isEqualTo(height[1]);
    }

    /// A click on a connection's icon connects or disconnects; a double click on the name binds it to the focused
    /// panel; a click on the ⓘ shows its card, a click on the name only selects, and moving onto the icon tells the
    /// card it was left; "Copy details" copies its facts without the password.
    @Test
    void aConnectionRowsIconConnectsItsNameBindsAndShowsTheCardAndItsMenuCopies() throws Exception {
        final List<String> told = new CopyOnWriteArrayList<>();
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final ConnectionState local = ConnectionState.closed(ConnectionSpec.questDbDefaults("local"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(local), List.of());
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), () -> {
            });
            s[0].cards(new SessionsSidebar.Cards() {
                @Override
                public void show(final String session, final JComponent over, final Rectangle row) {
                    told.add("session " + session);
                }

                @Override
                public void showConnection(final String connection, final JComponent over, final Rectangle row) {
                    told.add("connection " + connection + " " + row.y);
                }

                @Override
                public void left() {
                    told.add("left");
                }
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final List<String> copied = new CopyOnWriteArrayList<>();
        sidebar.clipboard = copied::add;
        final JList<?> list = find(sidebar.component(), JList.class, l -> "Connections".equals(l.getAccessibleContext().getAccessibleName()));
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });
        final Rectangle row = cell(list, 0);
        final Rectangle[] icon = new Rectangle[1];
        SwingUtilities.invokeAndWait(() -> icon[0] = sidebar.connectionIconBounds(0));
        assertThat(icon[0].width).as("the icon is laid out").isPositive();

        assertThat(on(() -> list.getToolTipText(event(list, icon[0], 0)))).isEqualTo("Disconnected; click to connect");
        assertThat(on(() -> list.getToolTipText(mouse(list, MouseEvent.MOUSE_MOVED, row.x + 80, row.y + 6, 0))))
                .as("over the name no tooltip: the card").isNull();

        click(list, icon[0], 1);
        assertThat(intents).as("a click on the icon connects").containsExactly(new Intent.OpenConnection("local"));
        SwingUtilities.invokeAndWait(() -> sidebar.render(state.withConnections(List.of(local.with(Status.OPEN, "")))));
        click(list, icon[0], 1);
        assertThat(intents).last().as("and disconnects").isEqualTo(new Intent.CloseConnection("local"));
        click(list, new Rectangle(row.x + 70, row.y, 20, row.height), 2);
        assertThat(intents).last().as("a double click on the name binds it").isEqualTo(new Intent.BindConnection(new PanelId("p"), "local"));

        SwingUtilities.invokeAndWait(() -> list.dispatchEvent(mouse(list, MouseEvent.MOUSE_MOVED, row.x + 80, row.y + 6, 0)));
        assertThat(told).as("resting on the name shows nothing").isEmpty();
        click(list, new Rectangle(row.x + 80, row.y + 6, 1, 1), 1);
        assertThat(told).as("a click on the name selects: no card").isEmpty();
        final Rectangle info = on(() -> sidebar.connectionInfoBounds(0));
        assertThat(on(() -> list.getToolTipText(event(list, info, 0)))).as("the ⓘ's tip").isEqualTo(IconRow.INFO_TIP);
        click(list, info, 0);
        click(list, info, 1);
        assertThat(told).as("a click on the ⓘ shows its card").containsExactly("connection local " + row.y);
        SwingUtilities.invokeAndWait(() -> list.dispatchEvent(event(list, icon[0], 0)));
        assertThat(told).as("onto the icon: its tip, the card told").containsExactly("connection local " + row.y, "left");

        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.connectionMenu(local), "Copy details").doClick());
        assertThat(copied).singleElement().asString().startsWith("Connection: local\nHost: localhost:8812").doesNotContain("quest\n");
    }

    /// A stopped session's chips read "default"; a running one shows the model as reported and the CLI's effort
    /// setting; the session's own effort takes precedence at once, its own model only once it is stopped; a full model
    /// id asked for is shortened.
    @Test
    void theModelAndEffortChipsSayWhatTheSessionRunsAt() {
        final SessionState stopped = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        assertThat(List.of(SessionRow.modelName(stopped), SessionRow.effortName(stopped))).containsExactly("default", "default");
        assertThat(SessionRow.modelName(SessionState.closed(stopped.spec().withModel("claude-opus-5-5")))).as("a full id asked for, shortened")
                .isEqualTo("opus");
        final SessionState running = stopped.withStatus(Status.OPEN, "")
                .withInfo(new SessionInfo("id", "claude-opus-5-5", "/w", "2.1", "default", List.of(), "high"), 0L);
        assertThat(List.of(SessionRow.modelName(running), SessionRow.effortName(running))).as("as reported, and from Claude Code's settings")
                .containsExactly("opus", "high");
        assertThat(SessionRow.modelTip(running)).startsWith("Model: claude-opus-5-5, as the session reported it");
        assertThat(SessionRow.effortTip(running)).isEqualTo("Effort: high, Claude Code's setting for this model; a turn may raise it; click to change");
        final SessionState set = running.withSpec(running.spec().withEffort("low").withModel("haiku"));
        assertThat(SessionRow.effortName(set)).as("the session's own setting first").isEqualTo("low");
        assertThat(SessionRow.modelName(set)).as("the model it runs until it starts again").isEqualTo("opus");
        assertThat(SessionRow.modelName(set.withStatus(Status.CLOSED, ""))).isEqualTo("haiku");
    }
    /// What the session's messages ran at wins: while a turn runs, its latest message's model and effort (a skill
    /// raised `low` to `high`, and its tips say so); after the turn, the effort its first message ran at (a `/effort`
    /// typed in the prompt), over the one set for the session; a stopped session shows its own setting again.
    @Test
    void theChipsFollowWhatTheSessionsMessagesRanAt() {
        final SessionState running = SessionState.closed(SessionSpec.fresh("eden", "/w/eden").withEffort("medium"))
                .withStatus(Status.OPEN, "")
                .withInfo(new SessionInfo("id", "claude-opus-5-5", "/w", "2.1", "default", List.of(), "medium"), 0L);
        final SessionState raised = running.withInfo(running.info().ranAt("claude-opus-5-5", "low", true).ranAt("claude-sonnet-5-5", "high", false));
        assertThat(List.of(SessionRow.modelName(raised), SessionRow.effortName(raised))).containsExactly("sonnet", "high");
        assertThat(SessionRow.effortTip(raised)).isEqualTo("Effort: high for the rest of this turn, raised from the session's own low; click to change");
        assertThat(SessionRow.modelTip(raised)).isEqualTo("Model: claude-sonnet-5-5 for the rest of this turn, the session's own claude-opus-5-5 after it;"
                + " click to change");

        final SessionState after = raised.withInfo(raised.info().turnEnded());
        assertThat(List.of(SessionRow.modelName(after), SessionRow.effortName(after))).as("the session's own, as its turn started")
                .containsExactly("opus", "low");
        assertThat(SessionRow.effortTip(after)).isEqualTo("Effort: low, as the session runs it; a turn may raise it; click to change");
        assertThat(SessionRow.effortName(after.withStatus(Status.CLOSED, ""))).as("stopped: its own setting").isEqualTo("medium");
    }


    /// A running session on an older CLI than another session gets an amber `↑` and a details line saying so; a stopped
    /// one gets none; [Versions#compare] compares numerically and treats empty as oldest.
    @Test
    void aRowSaysWhichCliVersionItRunsAndWhenAnotherSessionRunsANewerOne() {
        final long started = 1_760_000_000_000L;
        final SessionState older = running("eden", "2.1.302", started);
        final SessionState newer = running("docs", "2.1.303", started);
        final String newest = SessionRow.newestCli(List.of(older, newer, SessionState.closed(SessionSpec.fresh("new", "/w/new"))));
        assertThat(newest).isEqualTo("2.1.303");

        assertThat(SessionRow.title(newer, true, false, 0, newest).marks()).isEmpty();
        assertThat(SessionRow.title(older, true, false, 0, newest).marks()).as("started before the update: an amber arrow after the name")
                .containsExactly(new IconRow.Mark("↑", Theme.ATTENTION));
        assertThat(SessionRow.details(older, started, ZoneOffset.UTC, newest))
                .contains("Claude Code: 2.1.302, older than the 2.1.303 another session runs; start this one again to use it\n");
        assertThat(SessionRow.details(newer, started, ZoneOffset.UTC, newest)).contains("Claude Code: 2.1.303\n");
        assertThat(SessionRow.title(older.withStatus(Status.CLOSED, ""), true, false, 0, newest).marks())
                .as("a stopped session runs no Claude Code").isEmpty();

        assertThat(Versions.compare("2.1.303", "2.1.302")).isPositive();
        assertThat(Versions.compare("2.2.0", "2.1.303")).isPositive();
        assertThat(Versions.compare("2.1.10", "2.1.9")).as("by number, not text").isPositive();
        assertThat(Versions.compare("", "2.1.303")).isNegative();
        assertThat(SessionRow.newestCli(List.of())).isEmpty();
    }

    /// [Versions#compare] treats a missing part as 0 and reads only the leading digits of a part, so a
    /// suffixed build compares by its number.
    @Test
    void versionsCompareByTheirNumbersWithMissingPartsAsZero() {
        assertThat(Versions.compare("2.1.303", "2.1.303")).isZero();
        assertThat(Versions.compare("2.1", "2.1.0")).as("a missing part is 0").isZero();
        assertThat(Versions.compare("2.1.4-beta", "2.1.3")).as("the digits before a suffix").isPositive();
        assertThat(Versions.compare("2.1.303", "")).isPositive();
    }

    /// While a session works, each turn of the wheel repaints that row's state icon alone: not the idle rows, not the
    /// whole list.
    @Test
    void theWheelRepaintsOnlyTheWorkingRowsIcon() throws Exception {
        final long now = System.currentTimeMillis();
        final SessionState busy = running("busy", "2.1.300", now).withTurns(1, now);
        final SessionState idle = running("idle", "2.1.300", now);
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "spec", "", "")), List.of(), List.of(busy, idle));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> {
            }, NO_DIALOGS, () -> {
            });
            s[0].render(state);
        });
        final JList<?> list = find(s[0].component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        final List<Rectangle> dirty = new CopyOnWriteArrayList<>();
        final Rectangle[] cells = new Rectangle[2];
        final RepaintManager previous = RepaintManager.currentManager(list);
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
            for (int i = 0; i < 2; i++) {
                final String name = ((SessionState) list.getModel().getElementAt(i)).name();
                cells["busy".equals(name) ? 0 : 1] = list.getCellBounds(i, i);
            }
            RepaintManager.setCurrentManager(new RepaintManager() {
                @Override
                public void addDirtyRegion(final JComponent c, final int x, final int y, final int w, final int h) {
                    if (c == list) {
                        dirty.add(new Rectangle(x, y, w, h));
                    }
                    super.addDirtyRegion(c, x, y, w, h);
                }
            });
            try {
                s[0].spinRows();
            } finally {
                RepaintManager.setCurrentManager(previous);
            }
        });
        assertThat(dirty).as("one region, the working row's").hasSize(1);
        final Rectangle r = dirty.getFirst();
        assertThat(cells[0].contains(r)).as("inside the working row " + cells[0] + ": " + r).isTrue();
        assertThat(r.intersects(cells[1])).as("the idle row is left alone").isFalse();
        assertThat(r.width).as("the icon, not the row").isLessThan(cells[0].width);
    }

    private static SessionState running(final String name, final String cliVersion, final long started) {
        return SessionState.closed(SessionSpec.fresh(name, "/w/" + name)).withStatus(Status.OPEN, "").withStarted(started)
                .withInfo(new SessionInfo("id-" + name, "claude-opus-5-5", "/w/" + name, cliVersion, "auto", List.of()), started);
    }

    private static List<String> names(final JList<?> list) throws Exception {
        final List<String> out = new CopyOnWriteArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            for (int i = 0; i < list.getModel().getSize(); i++) {
                out.add(((SessionState) list.getModel().getElementAt(i)).name());
            }
        });
        return out;
    }

    /** What each list's band is on: a session's or a connection's name, a panel's title, or empty for none. */
    private static List<String> bands(final JList<?>... lists) throws Exception {
        final List<String> out = new CopyOnWriteArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            for (final JList<?> list : lists) {
                out.add(switch (list.getSelectedValue()) {
                    case null -> "";
                    case SessionState x -> x.name();
                    case ConnectionState c -> c.name();
                    case PanelsWithoutSession.Row r -> r.panel().title();
                    default -> throw new AssertionError(list.getSelectedValue());
                });
            }
        });
        return out;
    }

    /** The index of the session row named {@code name}; on the EDT. */
    private static int rowIndex(final JList<?> list, final String name) {
        for (int i = 0; i < list.getModel().getSize(); i++) {
            if (((SessionState) list.getModel().getElementAt(i)).name().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private static Rectangle cell(final JList<?> list, final int index) throws Exception {
        final Rectangle[] r = new Rectangle[1];
        SwingUtilities.invokeAndWait(() -> r[0] = list.getCellBounds(index, index));
        return r[0];
    }

    private static MouseEvent mouse(final Component c, final int id, final int x, final int y, final int modifiers) {
        return new MouseEvent(c, id, System.currentTimeMillis(), modifiers, x, y, id == MouseEvent.MOUSE_PRESSED || id == MouseEvent.MOUSE_RELEASED ? 1 : 0,
                false, id == MouseEvent.MOUSE_MOVED || id == MouseEvent.MOUSE_DRAGGED ? MouseEvent.NOBUTTON : MouseEvent.BUTTON1);
    }

    /// Each session has its own row component, so drawing another row does not replace it; no label of a row holds
    /// HTML, so no draw parses one.
    @Test
    void eachSessionKeepsItsOwnRowAndNoRowLabelHoldsHtml() throws Exception {
        final SessionState edge = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work")).withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "work")), List.of(), List.of(edge, work));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> {
            }, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final JList<?> list = find(s[0].component(), JList.class, l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        final Component first = render(list, 0);
        final Component second = render(list, 1);
        assertThat(second).isNotSameAs(first);
        render(list, 0);
        assertThat(render(list, 1)).isSameAs(second);
        for (final Component row : List.of(first, second)) {
            assertThat(search(row, JLabel.class, l -> l.getText() != null && l.getText().startsWith("<html>"))).isNull();
            assertThat(search(row, JLabel.class, l -> l.getClientProperty(BasicHTML.propertyKey) != null)).isNull();
        }
    }

    private static Component render(final JList<?> list, final int index) throws Exception {
        final Component[] c = new Component[1];
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
            @SuppressWarnings("unchecked")
            final JList<Object> l = (JList<Object>) list;
            c[0] = l.getCellRenderer().getListCellRendererComponent(l, l.getModel().getElementAt(index), index, false, false);
        });
        return c[0];
    }

    /// The row's line as text (the name and its marks), read on the EDT in the same step as the render: the list shares
    /// one renderer, which a paint reuses.
    private static String rowText(final JList<?> list, final int index) throws Exception {
        final String[] text = new String[1];
        SwingUtilities.invokeAndWait(() -> text[0] = row(list, index).titleText());
        return text[0];
    }

    /// The colour the row's name is drawn in, read like [#rowText].
    private static Color rowColor(final JList<?> list, final int index) throws Exception {
        final Color[] color = new Color[1];
        SwingUtilities.invokeAndWait(() -> color[0] = row(list, index).titleColor());
        return color[0];
    }

    private static IconRow row(final JList<?> list, final int index) {
        @SuppressWarnings("unchecked")
        final JList<Object> l = (JList<Object>) list;
        return (IconRow) l.getCellRenderer().getListCellRendererComponent(l, l.getModel().getElementAt(index), index, false, false);
    }

    private static Rectangle bounds(final SessionsSidebar sidebar, final SessionRow.Control control) throws Exception {
        final Rectangle[] r = new Rectangle[1];
        SwingUtilities.invokeAndWait(() -> r[0] = sidebar.controlBounds(0, control));
        assertThat(r[0].width).as(control + " is laid out").isPositive();
        return r[0];
    }

    private static MouseEvent event(final Component c, final Rectangle at, final int clicks) {
        return new MouseEvent(c, clicks == 0 ? MouseEvent.MOUSE_MOVED : MouseEvent.MOUSE_CLICKED, 0, 0,
                at.x + at.width / 2, at.y + at.height / 2, clicks, false, MouseEvent.BUTTON1);
    }

    private static void click(final Component c, final Rectangle at, final int clicks) throws Exception {
        SwingUtilities.invokeAndWait(() -> c.dispatchEvent(event(c, at, clicks)));
    }

    /** Dialogs that do nothing, for tests that override what they look at. */
    private static class Dialogs implements SessionsSidebar.Dialogs {
        @Override
        public ResourceActions.Editor sessions() {
            return recording("session", new CopyOnWriteArrayList<>());
        }

        @Override
        public void importSessions() {
        }

        @Override
        public ResourceActions.Editor connections() {
            return recording("connection", new CopyOnWriteArrayList<>());
        }

        @Override
        public void exploreSchema(final String connection) {
        }

        @Override
        public void openFile(final Path file) {
        }
    }

    private static void layout(final Component c) {
        if (c instanceof Container k) {
            k.doLayout();
            for (final Component child : k.getComponents()) {
                layout(child);
            }
        }
    }

    /** Whether {@code c} and every ancestor up to {@code root} are visible. */
    private static boolean shows(final Component c, final Component root) {
        for (Component x = c; x != null; x = x.getParent()) {
            if (!x.isVisible()) {
                return false;
            }
            if (x == root) {
                return true;
            }
        }
        return false;
    }

    /// A look at the files (the Files command) stays on the folder tab in front, and goes to the Kit tab from any
    /// other.
    @Test
    void aLookAtTheFilesKeepsTheFolderTabInFrontElseTheKit() {
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.BRAIN)).isEqualTo(SessionsSidebar.BRAIN);
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.SCRATCHPAD)).isEqualTo(SessionsSidebar.SCRATCHPAD);
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.KIT)).isEqualTo(SessionsSidebar.KIT);
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.SESSIONS)).isEqualTo(SessionsSidebar.KIT);
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.INSTANCES)).isEqualTo(SessionsSidebar.KIT);
    }

    /// A file shown from elsewhere brings to the front the folder tab whose folder holds it most closely: a scratchpad
    /// file the Scratchpad tab, a memory file the Brain tab, a file no tab holds the Kit tab (record 152).
    @Test
    void aFileShownComesUpInTheTabWhoseFolderHoldsIt() throws Exception {
        final AppState state = AppState.initial(
                List.of(new PanelState(new PanelId("p"), "spec", "", "")), List.of(), List.of(),
                List.of(new FolderRoot("Kit", "/k", "", List.of("BRAIN"), "folder", false, "", "Kit"),
                        new FolderRoot("Scratchpad", "/k/BRAIN/SCRATCHPAD", "", List.of(), "scratchpad", true,
                                "INDEX.md", "Brain"),
                        new FolderRoot("Memory", "/k/BRAIN/MEMORY", "MEMORY.md", List.of(), "memory", false, "",
                                "Brain")));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> {
            }, NO_DIALOGS, () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final Map<String, Integer> shown = new LinkedHashMap<>();
        for (final String file : List.of("/k/BRAIN/SCRATCHPAD/2026-11-12/INDEX.md", "/k/BRAIN/MEMORY/MEMORY.md",
                "/k/CLAUDE.md", "/elsewhere/x.md")) {
            SwingUtilities.invokeAndWait(() -> {
                sidebar.revealFile(Path.of(file));
                shown.put(file, sidebar.selectedTab());
            });
        }
        assertThat(shown.values()).containsExactly(SessionsSidebar.SCRATCHPAD, SessionsSidebar.BRAIN,
                SessionsSidebar.KIT, SessionsSidebar.KIT);
    }

    /// The Instances tab's header, which says why no instance shows, never widens the sidebar: the sidebar's minimum
    /// width, the widest of its tabs', bounds the window's divider, and a label's minimum is its whole text; the row of
    /// seven tab icons (record 152) is the widest, under 280 px.
    @Test
    void theInstancesHeaderDoesNotWidenTheSidebarsMinimum() throws Exception {
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> {
            }, NO_DIALOGS, () -> {
            });
            s[0].instances(InstancesPort.NONE, () -> false, () -> false, () -> {
            });
            s[0].render(States.twoPanels());
            s[0].component().setSize(420, 500);
            layout(s[0].component());
        });
        final int[] min = new int[1];
        SwingUtilities.invokeAndWait(() -> min[0] = s[0].component().getMinimumSize().width);
        assertThat(min[0]).as("frontear is down: the header shows its longest text").isLessThan(280);
    }

    /// The Instances tab lists this instance, the others present and one that left, with their sessions; a click on a
    /// row shows its card (an instance's facts, a session's state and last exchange) and a double click does nothing;
    /// an instance's menu asks and refuses, one that left is forgotten, this instance's sets its role, a session's has
    /// none; a question asked opens its reply in a side view, a question answered opens the session that answered it
    /// here; the questions list shows the newest first.
    @Test
    void theInstancesTabShowsWhatEachInstanceDoesAndActsThroughItsPort() throws Exception {
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<String> acts = new CopyOnWriteArrayList<>();
        final InstancesPort port = new InstancesPort() {
            @Override
            public void ask(final String instance, final String text) {
                acts.add("ask " + instance + " " + text);
            }

            @Override
            public void deny(final String instance, final boolean denied) {
                acts.add("deny " + instance + " " + denied);
            }

            @Override
            public void forget(final String instance) {
                acts.add("forget " + instance);
            }

            @Override
            public void role(final String role) {
                acts.add("role " + role);
            }
        };
        final List<String> shownCards = new CopyOnWriteArrayList<>();
        final SessionsSidebar.Cards cards = new SessionsSidebar.Cards() {
            @Override
            public void show(final String session, final JComponent over, final Rectangle row) {
            }

            @Override
            public void showFacts(final String key, final String title, final List<Map.Entry<String, String>> facts, final String heading, final String text, final JComponent over,
                                  final Rectangle row, final int beside) {
                shownCards.add(key + " " + title);
            }

            @Override
            public void left() {
                shownCards.add("left");
            }
        };
        final long now = Instant.parse("2026-10-30T10:00:00Z").toEpochMilli();
        final ZoneId utc = ZoneOffset.UTC;
        final InstancesState.Instance me = new InstancesState.Instance("main", "comando", "2.0.0", "", "a710bbf", false, "2026-10-30T07:00:00Z",
                List.of(new InstancesState.Member("work", true)), true, true, 0L);
        final InstancesState.Member consult = new InstancesState.Member("consult-main", true, "OPEN", "running Bash", now - 125_000, "opus", "high", 42,
                "~/work", "main", List.of("gradle check"), "what is X?", "X is a gateway.");
        final InstancesState.Instance expert = new InstancesState.Instance("comando-expert", "Comando Expert", "1.9.0", "comando specialist",
                "17be4f5", true, "2026-10-30T07:30:00Z", List.of(consult));
        final InstancesState.Instance gone = new InstancesState.Instance("b", "comando · b", "2.0.0", "", "eb16ce5", false, "2026-10-29T07:30:00Z",
                List.of(), false, false, now - 3_600_000);
        final InstancesState.Consult asked = new InstancesState.Consult("1", InstancesState.Direction.ASKED, "comando-expert", "Comando Expert", "",
                "what is X?", InstancesState.Status.OK, 1_000, 3_000, "X is a gateway.");
        final InstancesState.Consult answered = new InstancesState.Consult("2", InstancesState.Direction.ANSWERED, "comando-expert", "Comando Expert",
                "consult-comando-expert", "and Y?", InstancesState.Status.WAITING, 2_000, 0, "");
        final AppState s = States.twoPanels().withSessions(List.of(SessionState.closed(SessionSpec.fresh("consult-comando-expert", "/tmp"))))
                .withInstances(new InstancesState(true, me, List.of(expert, gone), List.of(asked, answered), List.of()));
        final InstancesTab[] t = new InstancesTab[1];
        SwingUtilities.invokeAndWait(() -> {
            t[0] = new InstancesTab(intents::add, () -> port, () -> cards);
            t[0].render(s);
        });
        final InstancesTab tab = t[0];

        final JTree tree = find(tab.component(), JTree.class, x -> true);
        final Object root = tree.getModel().getRoot();
        assertThat(tree.getModel().getChildCount(root)).as("this instance, the other, the one that left").isEqualTo(3);
        final Object other = tree.getModel().getChild(root, 1);
        assertThat(tree.getModel().getChildCount(other)).as("its sessions under it").isEqualTo(1);
        assertThat(InstancesTab.line(me, true, "2.0.0", now, utc)).isEqualTo("comando (this one)");
        assertThat(InstancesTab.line(expert, false, "2.0.0", now, utc)).as("its role, and its version as it differs")
                .isEqualTo("Comando Expert · comando specialist · comando 1.9.0");
        assertThat(InstancesTab.line(gone, false, "2.0.0", now, utc)).as("when it was last seen").isEqualTo("comando · b · left 09:00");
        assertThat(InstancesTab.line(consult)).as("what its turn is doing").isEqualTo("consult-main · running Bash");
        assertThat(InstancesTab.line(asked, 5_000)).isEqualTo("→ Comando Expert · you · answered · 2 s — what is X?");

        final InstancesTab.Card mine = InstancesTab.cardOf(new InstancesTab.Row(me, null, true), "2.0.0", false, now, utc);
        assertThat(mine.title()).isEqualTo("comando (this one)");
        assertThat(mine.facts()).extracting(Map.Entry::getKey).as("the same facts as another's")
                .containsExactly("State", "comando", "Kit", "Up", "Host", "Id");
        assertThat(mine.facts().getFirst().getValue()).isEqualTo("busy: 1 of 1 session running a turn");
        final InstancesTab.Card theirs = InstancesTab.cardOf(new InstancesTab.Row(expert, null, false), "2.0.0", true, now, utc);
        assertThat(theirs.facts()).contains(Map.entry("Role", "comando specialist"), Map.entry("comando", "1.9.0 · this one runs 2.0.0"),
                Map.entry("Kit", "17be4f5"), Map.entry("Questions", "refused here"));
        assertThat(InstancesTab.cardOf(new InstancesTab.Row(gone, null, false), "2.0.0", false, now, utc).facts().getFirst())
                .isEqualTo(Map.entry("State", "left; last seen 09:00"));
        final InstancesTab.Card session = InstancesTab.cardOf(new InstancesTab.Row(expert, consult, false), "2.0.0", false, now, utc);
        assertThat(session.facts()).containsExactly(Map.entry("State", "busy: running Bash · 2 min"), Map.entry("Model", "opus · effort high"),
                Map.entry("Context", "42% used"), Map.entry("Folder", "~/work · main"), Map.entry("Background", "gradle check"),
                Map.entry("Instance", "Comando Expert"));
        final InstancesState.Member stopped = new InstancesState.Member("old", false, "CLOSED", "", 0L, "", "", -1, "", "", List.of(), "", "");
        final InstancesState.Member failed = new InstancesState.Member("bad", false, "FAILED", "", 0L, "", "", -1, "", "", List.of(), "", "");
        final InstancesState.Member idle = new InstancesState.Member("idle", false, "OPEN", "", 0L, "", "", -1, "", "", List.of(), "", "");
        assertThat(List.of(InstancesTab.dot(consult), InstancesTab.dot(idle), InstancesTab.dot(stopped), InstancesTab.dot(failed)))
                .as("busy, idle, stopped, failed: as the Sessions tab colours them")
                .containsExactly(Theme.CLAUDE, Theme.OK, Theme.MUTED, Theme.DANGER);
        assertThat(session.text()).isEqualTo("Asked: what is X?\n\nSaid: X is a gateway.");

        SwingUtilities.invokeAndWait(() -> {
            tree.setSize(400, 400);
            tree.doLayout();
            final Rectangle row = tree.getRowBounds(1);
            for (int clicks = 1; clicks <= 2; clicks++) {
                tree.dispatchEvent(new MouseEvent(tree, MouseEvent.MOUSE_CLICKED, 0, 0, row.x + 5, row.y + 2, clicks, false, MouseEvent.BUTTON1));
            }
        });
        assertThat(shownCards).as("a click shows the card; a double click adds nothing").containsExactly("instance:comando-expert Comando Expert");
        assertThat(acts).as("a double click asks nothing").isEmpty();

        final List<String> items = new ArrayList<>();
        final List<String> own = new ArrayList<>();
        final List<String> left = new ArrayList<>();
        final List<String> sessionItems = new ArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            final JPopupMenu menu = tab.menuFor(new InstancesTab.Row(expert, null, false));
            for (final Component c : menu.getComponents()) {
                items.add(c instanceof JMenuItem m ? m.getText() : "—");
            }
            ((JMenuItem) menu.getComponent(1)).doClick();
            for (final Component c : tab.menuFor(new InstancesTab.Row(me, null, true)).getComponents()) {
                own.add(c instanceof JMenuItem m ? m.getText() : "—");
            }
            final JPopupMenu goneMenu = tab.menuFor(new InstancesTab.Row(gone, null, false));
            for (final Component c : goneMenu.getComponents()) {
                left.add(c instanceof JMenuItem m ? m.getText() : "—");
            }
            ((JMenuItem) goneMenu.getComponent(0)).doClick();
            for (final Component c : tab.menuFor(new InstancesTab.Row(expert, consult, false)).getComponents()) {
                sessionItems.add(c instanceof JMenuItem m ? m.getText() : "—");
            }
        });
        assertThat(items).containsExactly("Ask Comando Expert…", "Refuse questions from Comando Expert", "—",
                "Copy the instance id (comando-expert)");
        assertThat(own).containsExactly("Set the role…", "—", "Copy the instance id (main)");
        assertThat(left).containsExactly("Forget comando · b", "—", "Copy the instance id (b)");
        assertThat(sessionItems).as("a session's row has no menu").isEmpty();
        await("the refusal and the forgetting, each written on its own errand").atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(acts).containsExactlyInAnyOrder("deny comando-expert true", "forget b"));

        @SuppressWarnings("unchecked")
        final JList<InstancesState.Consult> list = find(tab.component(), JList.class, x -> true);
        assertThat(list.getModel().getElementAt(0)).as("newest first").isEqualTo(answered);
        SwingUtilities.invokeAndWait(() -> {
            tab.open(asked);
            tab.open(answered);
        });
        assertThat(intents).filteredOn(Intent.ShowView.class::isInstance).singleElement().satisfies(i -> {
            final Intent.ShowView v = (Intent.ShowView) i;
            assertThat(v.title()).isEqualTo("Question to Comando Expert");
            assertThat(((ViewSpec.Markdown) v.spec()).markdown()).contains("what is X?", "X is a gateway.");
        });
        assertThat(intents).filteredOn(Intent.OpenSession.class::isInstance).extracting(i -> ((Intent.OpenSession) i).session())
                .containsExactly("consult-comando-expert");
    }

    private static AbstractButton button(final Component root, final String name) {
        return find(root, AbstractButton.class, b -> name.equals(b.getAccessibleContext().getAccessibleName()));
    }

    /// Each tab's menu lists its own actions first, then the window commands added by the shell; a folder tab has only
    /// the window commands.
    @Test
    void eachTabsMenuOffersItsOwnActionsThenTheWindowsThenHidingTheSidebar() throws Exception {
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> s[0] = new SessionsSidebar(intent -> {
        }, NO_DIALOGS, () -> {
        }));
        final SessionsSidebar sidebar = s[0];
        sidebar.onTabMenu((tab, menu) -> menu.add(new JMenuItem("window command " + tab)));
        final Map<Integer, List<String>> items = new HashMap<>();
        SwingUtilities.invokeAndWait(() -> {
            for (final int tab : new int[] {SessionsSidebar.SESSIONS, SessionsSidebar.CONNECTIONS,
                SessionsSidebar.KIT, SessionsSidebar.BRAIN, SessionsSidebar.SCRATCHPAD}) {
                final List<String> texts = new ArrayList<>();
                for (final Component c : sidebar.tabMenu(tab).getComponents()) {
                    texts.add(c instanceof JMenuItem m ? m.getText() : "—");
                }
                items.put(tab, texts);
            }
        });
        assertThat(items.get(SessionsSidebar.SESSIONS)).containsExactly("New session…", "Import stored conversations…",
                "Sort: running first, then by name", "window command 0");
        assertThat(items.get(SessionsSidebar.CONNECTIONS)).containsExactly("New connection…", "window command 1");
        for (final int tab : new int[] {SessionsSidebar.KIT, SessionsSidebar.BRAIN, SessionsSidebar.SCRATCHPAD}) {
            assertThat(items.get(tab)).as("the configuration windows alone").containsExactly("window command " + tab);
        }
    }

    /** The tab header named {@code title}: by its accessible name, which stays when a narrow row drops its text. */
    private static JToggleButton header(final SessionsSidebar sidebar, final String title) {
        return find(sidebar.component(), JToggleButton.class, b -> title.equals(b.getAccessibleContext().getAccessibleName()));
    }

    private static <T extends Component> T find(final Component root, final Class<T> type, final Predicate<T> match) {
        final T found = search(root, type, match);
        assertThat(found).as(type.getSimpleName()).isNotNull();
        return found;
    }

    /// A session's or a connection's name wider than the sidebar scrolls into view sideways instead of being cut at the
    /// edge; while every name fits, the lists fill the tab and show no scrollbar.
    @Test
    void aNameWiderThanTheSidebarScrollsIntoView() throws Exception {
        final String longName = "a-session-with-a-name-far-wider-than-a-narrow-sidebar";
        final SessionState session = SessionState.closed(SessionSpec.fresh(longName, "/w/eden"));
        final ConnectionState connection = ConnectionState.closed(ConnectionSpec.questDbDefaults("a-connection-named-far-wider-than-the-sidebar"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(connection), List.of(session));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intent -> {
            }, NO_DIALOGS, () -> {
            });
            s[0].render(state);
        });
        final Component root = s[0].component();
        final JList<?> sessions = search(root, JList.class, l -> l.getModel().getSize() > 0 && l.getModel().getElementAt(0) instanceof SessionState);
        final JList<?> connections = search(root, JList.class, l -> l.getModel().getSize() > 0 && l.getModel().getElementAt(0) instanceof ConnectionState);
        for (final JList<?> list : List.of(sessions, connections)) {
            final JScrollPane sp = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, list);
            assertThat(sp.getHorizontalScrollBarPolicy()).isEqualTo(JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);

            SwingUtilities.invokeAndWait(() -> {
                sp.setSize(120, 300);
                sp.doLayout();
                sp.getViewport().doLayout();
            });
            assertThat(list.getScrollableTracksViewportWidth()).as("narrow: the list keeps its width").isFalse();
            assertThat(list.getWidth()).as("narrow: the name is whole, past the edge").isGreaterThan(sp.getViewport().getWidth());

            SwingUtilities.invokeAndWait(() -> {
                sp.setSize(900, 300);
                sp.doLayout();
                sp.getViewport().doLayout();
            });
            assertThat(list.getScrollableTracksViewportWidth()).as("wide: the list fills the tab").isTrue();
            assertThat(list.getWidth()).isEqualTo(sp.getViewport().getWidth());
        }
    }

    private static <T extends Component> T search(final Component root, final Class<T> type, final Predicate<T> match) {
        if (type.isInstance(root) && match.test(type.cast(root))) {
            return type.cast(root);
        }
        if (root instanceof Container c) {
            for (final Component child : c.getComponents()) {
                final T t = search(child, type, match);
                if (t != null) {
                    return t;
                }
            }
        }
        return null;
    }
}
