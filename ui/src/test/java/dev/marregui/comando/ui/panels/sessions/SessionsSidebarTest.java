package dev.marregui.comando.ui.panels.sessions;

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
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Versions;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.panels.editor.EditorPanel;

import static org.assertj.core.api.Assertions.assertThat;

/// [SessionsSidebar] and its rows ([SessionRow]; [ConnectionRow], the connections' dialog's): three tabs: sessions,
/// the kit and the brain; the connections are listed in their dialog (record 201).
/// - the column is three icon tabs in one row, exactly Sessions, Kit and Brain, and hides to a rail whose buttons show
///   it again
/// - a folder tab shows one row per folder and opens a file with a double click
/// - a state change that touches nothing the sidebar lists does not group its sessions again
/// - a session row's state icon connects, its name opens, its ⓘ shows the card, its menu holds the session's commands
/// - several sessions are selected at once: a render keeps them, a right click inside them opens the group's menu, ⇧
///   and ⌘ presses pick rows and start no drag, ⌘C copies each one's details
/// - every item of the session and tab menus has an icon
/// - tab menus add; row menus edit, clone and remove, with no bar of buttons
/// - sessions list running first, then by name, until a drag orders them; a started row stays put under the pointer
/// - a row is one line: the state icon, the name dimmed while its own panel is closed, approvals, context and CLI
///   version
/// - a connection row in the dialog's list matches a session row; its details hide the password
/// - the band follows the focused panel: its session, the panel itself in the panels without a session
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

    /// Exactly the Sessions, Kit and Brain tabs sit in one row as icons named by tooltip, packed under 280 px, with no
    /// Connections tab (the connections are in their dialog, record 201), no Panels tab and no Scratchpad tab (the
    /// scratchpad is in the Brain tab, record 200); the hide button is on every tab, hiding leaves a 16–40 px rail
    /// whose buttons show the sidebar, at a given tab for the per-tab ones.
    @Test
    void theColumnIsExactlySessionsKitAndBrainInOneRowAndHidesToARailWhoseButtonTogglesItBack() throws Exception {
        final AtomicInteger toggles = new AtomicInteger();
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> s[0] = new SessionsSidebar(_ -> {
        }, NO_DIALOGS, toggles::incrementAndGet));
        final SessionsSidebar sidebar = s[0];
        final List<String> order = List.of("Sessions", "Kit", "Brain");
        final List<String> headers = new ArrayList<>();
        // every tab header, in the strip's order: the walk matches none, so it visits them all
        SwingUtilities.invokeAndWait(() -> search(sidebar.component(), JToggleButton.class, b -> {
            if ("tab".equals(b.getClientProperty("JButton.buttonType"))) {
                headers.add(b.getAccessibleContext().getAccessibleName());
            }
            return false;
        }));
        assertThat(headers).as("the tab list").containsExactlyElementsOf(order);
        assertThat(search(sidebar.component(), AbstractButton.class,
                b -> "Show the sidebar at Scratchpad".equals(b.getAccessibleContext().getAccessibleName())))
                .as("no Scratchpad button on the rail").isNull();
        assertThat(search(sidebar.component(), AbstractButton.class,
                b -> "Show the sidebar at Connections".equals(b.getAccessibleContext().getAccessibleName())))
                .as("no Connections button on the rail").isNull();
        assertThat(search(sidebar.component(), JList.class,
                l -> "Connections".equals(l.getAccessibleContext().getAccessibleName())))
                .as("no list of connections in the sidebar").isNull();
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
        assertThat(at.get("Brain").x + at.get("Brain").width).as("three icons in a narrow sidebar")
                .isLessThan(280);
        for (final String t : order) {
            final JToggleButton h = header(sidebar, t);
            assertThat(h.getToolTipText()).as(t + " is named by its tooltip").startsWith(t + ": ")
                    .hasSizeLessThanOrEqualTo(80);
            assertThat(h.getAccessibleContext().getAccessibleName()).isEqualTo(t);
        }

        assertThat(search(sidebar.component(), JToggleButton.class,
                b -> "Panels".equals(b.getAccessibleContext().getAccessibleName())))
                .as("no Panels tab: a session and its panel are one row (record 91)").isNull();
        for (final int tab : new int[] {SessionsSidebar.SESSIONS, SessionsSidebar.KIT, SessionsSidebar.BRAIN}) {
            SwingUtilities.invokeAndWait(() -> sidebar.selectTab(tab));
            assertThat(sidebar.selectedTab()).isEqualTo(tab);
            assertThat(header(sidebar, order.get(tab)).isSelected()).as("tab " + tab + " is " + order.get(tab))
                    .isTrue();
        }
        SwingUtilities.invokeAndWait(() -> header(sidebar, "Kit").doClick());
        assertThat(sidebar.selectedTab()).as("a click selects").isEqualTo(SessionsSidebar.KIT);

        final AbstractButton hide = button(sidebar.component(), KeyText.of("Hide the sidebar (⌘B)"));
        final AbstractButton show = button(sidebar.component(), KeyText.of("Show the sidebar (⌘B)"));
        assertThat(sidebar.isShown()).isTrue();
        assertThat(shows(show, sidebar.component())).as("no rail beside the tabs").isFalse();
        for (final int tab : new int[] {SessionsSidebar.SESSIONS, SessionsSidebar.KIT, SessionsSidebar.BRAIN}) {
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
            assertThat(shows(button(sidebar.component(), "Show the sidebar at " + t), sidebar.component()))
                    .as(t + " on the rail").isTrue();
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
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "spec", "", "")), List.of(),
                List.of(),
                List.of(new FolderRoot("Scratchpad", "/s", "", List.of()),
                        new FolderRoot("Notes", "/n", "", List.of())));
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
        assertThat(intents).last()
                .isEqualTo(new Intent.WatchFolders(List.of("Scratchpad"), Map.of("Scratchpad", List.of())));

        final ViewSpec.TreeNode doc = new ViewSpec.TreeNode("READ-01-X.md", "1 kB",
                "comando-file:/s/2026-10-14/READ-01-X.md#0", List.of());
        final ViewSpec.TreeNode read = new ViewSpec.TreeNode("Scratchpad", "/s", List.of(
                new ViewSpec.TreeNode("2026-10-14", "1 entry", List.of(doc)),
                new ViewSpec.TreeNode("PLAN.md", "2 kB", "comando-file:/s/PLAN.md#0", List.of())));
        SwingUtilities.invokeAndWait(() -> sidebar.showFolder(state.folder("Scratchpad").orElseThrow(), read));
        assertThat(tree.getRowCount()).as("Scratchpad, its day open with its file, PLAN.md, Notes").isEqualTo(5);

        SwingUtilities.invokeAndWait(() -> {
            tree.setSize(260, 400);
            tree.doLayout();
            final Rectangle row = tree.getRowBounds(2);
            tree.dispatchEvent(new MouseEvent(tree, MouseEvent.MOUSE_CLICKED, 0, 0, row.x + 4, row.y + row.height / 2,
                    1, false,
                    MouseEvent.BUTTON1));
        });
        assertThat(opened).as("one click selects, opens nothing").isEmpty();
        SwingUtilities.invokeAndWait(() -> {
            final Rectangle row = tree.getRowBounds(2);
            tree.dispatchEvent(new MouseEvent(tree, MouseEvent.MOUSE_CLICKED, 0, 0, row.x + 4, row.y + row.height / 2,
                    2, false,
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
        final SessionState eden =
                SessionState.closed(SessionSpec.fresh("eden", "/w/eden").withModel("opus").withEffort("high"));
        final PanelState panel = new PanelState(new PanelId("p"), "spec", "", "");
        final AppState state = AppState.initial(List.of(panel), List.of(), List.of(eden));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, dialogs, () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final JList<?> list = find(sidebar.component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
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
        assertThat(intents).as("a double click on a control binds nothing")
                .doesNotHaveAnyElementsOfTypes(Intent.BindSession.class, Intent.OpenSession.class);
        intents.clear();
        final Rectangle cell = list.getCellBounds(0, 0);
        click(list, new Rectangle(cell.x + 40, cell.y + 4, 1, 1), 2);
        assertThat(intents).singleElement().isInstanceOfSatisfying(Intent.OpenSession.class, o -> {
            assertThat(o.session()).isEqualTo("eden");
            assertThat(o.target()).isEqualTo(new PanelId("p"));
        });

        intents.clear();
        final List<JMenuItem> models = sidebar.modelItems(eden);
        assertThat(models).extracting(JMenuItem::getText).containsExactly("fable", "opus", "sonnet", "haiku");
        assertThat(models).filteredOn(AbstractButton::isSelected).extracting(JMenuItem::getText)
                .containsExactly("opus");
        SwingUtilities.invokeAndWait(() -> models.getFirst().doClick());
        final List<JMenuItem> efforts = sidebar.effortItems(eden);
        assertThat(efforts).filteredOn(AbstractButton::isSelected).extracting(JMenuItem::getText)
                .containsExactly("high");
        SwingUtilities.invokeAndWait(() -> efforts.getLast().doClick());
        assertThat(intents).containsExactly(new Intent.SetSessionModel("eden", "fable"),
                new Intent.SetSessionEffort("eden", "max"));
    }

    /// There is no button bar over the lists; the tab menu opens the new and import dialogs, a row menu opens edit, and
    /// removing a session sends `RemoveSession`.
    @Test
    void tabMenusAddAndRowMenusEditCloneAndRemoveWithNoBarOfButtons() throws Exception {
        final List<String> opened = new CopyOnWriteArrayList<>();
        final SessionsSidebar.Dialogs dialogs = new Dialogs() {
            @Override
            public ResourceActions.Editor sessions() {
                return recording("session", opened);
            }

            @Override
            public void importSessions() {
                opened.add("import");
            }
        };
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<String> asked = new CopyOnWriteArrayList<>();
        final SessionState eden = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        final ConnectionState local = ConnectionState.closed(ConnectionSpec.questDbDefaults("local"))
                .with(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "local", "")),
                List.of(local), List.of(eden));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, dialogs, () -> {
            }, (_, _, title, options) -> {
                asked.add(title + ": " + List.of(options));
                return 0;
            });
            s[0].render(state);
        });
        final Component root = s[0].component();
        assertThat(search(root, AbstractButton.class,
                b -> b.getToolTipText() != null && b.getToolTipText().contains("selected")))
                .as("no bar of buttons over a list").isNull();
        final SessionsSidebar sidebar = s[0];

        SwingUtilities.invokeAndWait(() -> {
            menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), "New session…").doClick();
            menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), "Import stored conversations…").doClick();
            menuItem(sidebar.sessionMenu(eden), "Edit…").doClick();
        });
        assertThat(opened).containsExactly("new session", "import", "edit session eden");

        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(eden), "Remove…").doClick());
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
        final Map<PanelId, String> texts = new HashMap<>(Map.of(strategy,
                "i am loving comando so far\n\nthe strategy is ..."));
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
        final List<PanelState> panels = List.of(new PanelState(notes, "notes", "", "work"),
                new PanelState(strategy, "strategy", "", "work"),
                new PanelState(other, "other", "", ""));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), store, () -> {
            }, ResourceActions.Questions.MODAL);
            s[0].render(AppState.initial(panels, List.of(), List.of(stopped)));
        });
        final SessionsSidebar sidebar = s[0];
        assertThat(on(() -> itemTexts(sidebar.sessionMenu(stopped))))
                .as("stopped: the session starts to rewrite or clear, as for a prompt")
                .anyMatch(t -> t.startsWith("Rewrite")).contains("Clear the conversation");

        SwingUtilities.invokeAndWait(() ->
                sidebar.render(AppState.initial(panels, List.of(), List.of(running)).withPanels(panels, strategy)));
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
        SwingUtilities.invokeAndWait(() ->
                sidebar.render(AppState.initial(panels, List.of(), List.of(running)).withPanels(panels, other)));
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
        final SessionState other = SessionState.closed(SessionSpec.fresh("other", "/w/other"))
                .withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "work")),
                List.of(), List.of(work, other));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> {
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
        final JList<?> list = find(sidebar.component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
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
                final Component r = ((ListCellRenderer<Object>) list.getCellRenderer()).getListCellRendererComponent(
                        (JList<Object>) list,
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
        assertThat(told).as("in place of the first, which is not told to close")
                .containsExactly("show work " + workRow.y, "show other " + otherRow.y);

        final Rectangle power = bounds(sidebar, SessionRow.Control.POWER);
        click(list, power, 0);
        assertThat(told).as("onto a control: the card is told, and closes unless the pointer goes into it")
                .endsWith("left");
        SwingUtilities.invokeAndWait(() -> closer.getFirst().accept(null));
        assertThat(sidebar.following()).as("closed off the names: it follows no more").isFalse();
        click(list, workName, 0);
        assertThat(sidebar.cardRow()).isEqualTo("work");
        assertThat(told).as("back on a name: nothing without a click").hasSize(3);

        click(list, workInfo, 1);
        click(list, workName, 1);
        click(list, workName, 2);
        assertThat(told).as("a double click opens the session: its card closes")
                .endsWith("show work " + workRow.y, "left");
        assertThat(sidebar.following()).isFalse();

        click(list, workInfo, 1);
        SwingUtilities.invokeAndWait(() -> closer.getFirst().accept(null));
        assertThat(sidebar.following()).as("closed by its ✕ or a click on it").isFalse();
    }

    /// A running session with a focused panel shows its name in the tint; one whose own panel is closed, or that has no
    /// panel, is muted; the row's controls are the state icon and the ⓘ, and the icon's tooltip says what a click does.
    @Test
    void aRowDimsTheNameWhileItsOwnPanelIsNotOpenAndItsStateIconConnects() throws Exception {
        final SessionState eden = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work")).withStatus(Status.OPEN, "");
        final SessionState old = SessionState.closed(SessionSpec.fresh("old", "/w/old"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "work", "", "work"),
                new PanelState(new PanelId("q"), "PLAN.md", "", "work", true)), List.of(), List.of(eden, work, old))
                .withClosed(List.of(new PanelState(new PanelId("e"), "eden", "", "eden")));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> {
            }, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final JList<?> list = find(s[0].component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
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

    /// Each list's band is on the row of the focused panel: its session, even for a document, and the panel itself
    /// among the panels without a session; a list with no such row has no band. Moving it dispatches nothing. A row
    /// selected by hand keeps the band over later renders, until the focus moves or the focused panel is bound to
    /// another session.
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
        final JList<?> panels = s[0].loosePanels().list();
        assertThat(bands(list, panels)).as("from the first render").containsExactly("one", "");

        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(b.id())));
        assertThat(bands(list, panels)).as("the focused panel's session").containsExactly("two", "");
        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(loose.id())));
        assertThat(bands(list, panels)).as("no session, no band").containsExactly("", "loose");
        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(document.id())));
        assertThat(bands(list, panels)).as("a document's session").containsExactly("three", "");

        final AppState back = base.withFocused(a.id());
        SwingUtilities.invokeAndWait(() -> {
            s[0].render(back);
            list.setSelectedIndex(rowIndex(list, "three"));
            s[0].render(back);
        });
        assertThat(bands(list, panels)).as("by hand, the focus unmoved").containsExactly("three", "");
        SwingUtilities.invokeAndWait(() -> s[0].render(base.withFocused(b.id())));
        assertThat(bands(list, panels)).as("the next focus ends it").containsExactly("two", "");
        SwingUtilities.invokeAndWait(() -> {
            list.setSelectedIndex(rowIndex(list, "one"));
            s[0].render(base.withFocused(b.id()));
        });
        assertThat(bands(list, panels)).as("by hand again").containsExactly("one", "");

        final PanelState rebound = new PanelState(b.id(), "b", "other", "three");
        SwingUtilities.invokeAndWait(() -> s[0].render(AppState.initial(List.of(rebound, a), dbs, sessions)));
        assertThat(bands(list, panels)).as("bound to another, the focus unmoved").containsExactly("three", "");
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
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(beta, alpha, gamma));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(intents::add, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final JList<?> list = find(sidebar.component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        final String sortItem = "Sort: running first, then by name";
        assertThat(names(list)).containsExactly("gamma", "Alpha", "beta");
        assertThat(on(() -> menuItem(sidebar.tabMenu(SessionsSidebar.SESSIONS), sortItem).isEnabled()))
                .as("already sorted").isFalse();

        // beta dragged by its text above gamma
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
        });
        final Rectangle from = cell(list, 2);
        final Rectangle to = cell(list, 0);
        SwingUtilities.invokeAndWait(() -> {
            try {
                list.dispatchEvent(mouse(list, MouseEvent.MOUSE_PRESSED, from.x + 60, from.y + 6,
                        MouseEvent.BUTTON1_DOWN_MASK));
            } catch (final HeadlessException _) {
                // the list's own press handler asks the toolkit for the menu key; the row's drag saw the press first
            }
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_DRAGGED, from.x + 60, from.y - 10,
                    MouseEvent.BUTTON1_DOWN_MASK));
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_DRAGGED, to.x + 60, to.y + 2,
                    MouseEvent.BUTTON1_DOWN_MASK));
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
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work").withModel("opus")
                .withEffort("high").resumable("conv-1"))
                .withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "work")),
                List.of(), List.of(work));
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
        assertThat(on(() -> itemTexts(sidebar.sessionMenu(stopped))))
                .as("stopped: a fresh start, and Compact and Clear, which start it")
                .contains("Start a new conversation", "Compact the conversation", "Clear the conversation");
        intents.clear();
        SwingUtilities.invokeAndWait(() -> menuItem(sidebar.sessionMenu(stopped), "Start a new conversation")
                .doClick());
        assertThat(intents).containsExactly(new Intent.StartFresh("work"));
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
        SwingUtilities.invokeAndWait(() -> list.addListSelectionListener(_ -> changes.incrementAndGet()));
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
        // the same events with no key last: they reach the list and drag, so the two before were not lost on the way
        for (final int key : new int[] {MouseEvent.SHIFT_DOWN_MASK, MouseEvent.META_DOWN_MASK, 0}) {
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
            if (key == 0) {
                assertThat(intents).as("a plain press drags").isNotEmpty();
                return;
            }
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

    /// A Codex session's menu offers Codex's models and none of Claude's, the one it reported checked by its family.
    @Test
    void aCodexSessionsMenuOffersCodexModels() throws Exception {
        final SessionState codex = SessionState.closed(SessionSpec.fresh("c", "/w/c").withModel("sol"))
                .withStatus(Status.OPEN, "")
                .withInfo(new SessionInfo("t-1", "gpt-6.2-sol", "/w/c", "0.178.0", "never", List.of()), 1L);
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final List<JMenuItem> models = on(() -> SessionsSidebar.modelItems(codex, intents::add));
        assertThat(models).extracting(JMenuItem::getText).containsExactly("sol", "astra", "luna");
        assertThat(models).filteredOn(AbstractButton::isSelected).extracting(JMenuItem::getText)
                .containsExactly("sol");
        SwingUtilities.invokeAndWait(() -> models.getLast().doClick());
        assertThat(intents).containsExactly(new Intent.SetSessionModel("c", "luna"));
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

    /// Every item of a session's menu, running or stopped, and of the Sessions tab's menu has an icon, the Model and
    /// Effort submenus too.
    @Test
    void everyItemOfTheSessionAndTabMenusHasAnIcon() throws Exception {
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
            menus.put("Sessions tab", sidebar.tabMenu(SessionsSidebar.SESSIONS));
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
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(developer, improvement, goose));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> { }, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final SessionsSidebar sidebar = s[0];
        final JList<?> list = find(sidebar.component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        assertThat(names(list)).containsExactly("comando developer", "comando improvement", "Goose");

        // the second row started with the pointer on the list: it stays second, so the pointer is still on it
        final AppState startedMillis = state.withSessions(List.of(developer, improvement.withStatus(Status.OPEN, ""),
                goose));
        SwingUtilities.invokeAndWait(() -> {
            list.dispatchEvent(mouse(list, MouseEvent.MOUSE_ENTERED, 10, 30, 0));
            sidebar.render(startedMillis);
        });
        assertThat(names(list)).containsExactly("comando developer", "comando improvement", "Goose");
        assertThat(((SessionState) list.getModel().getElementAt(1)).status()).as("with its new state")
                .isEqualTo(Status.OPEN);

        // the pointer leaves: running first
        SwingUtilities.invokeAndWait(() -> list.dispatchEvent(mouse(list, MouseEvent.MOUSE_EXITED, -1, -1, 0)));
        assertThat(names(list)).containsExactly("comando improvement", "comando developer", "Goose");

        assertThat(SessionsSidebar.held(List.of(developer, improvement), List.of(goose, improvement)))
                .as("a removed session goes, a new one comes last").containsExactly(improvement, goose);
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
        final long startedMillis = 1_760_000_000_000L;
        final SessionState running = SessionState.closed(SessionSpec.fresh("eden", "/w/eden").withModel("opus")
                        .resumable("e41164bc-160c-4e3e-b43b-3218489da4e1"))
                .withStatus(Status.OPEN, "").withStarted(startedMillis).withBranch("main")
                .withUsage(0.0, 84_000L, 200_000L, startedMillis);
        final String details = SessionRow.details(running, startedMillis + (3 * 60 + 5) * 60_000L, ZoneOffset.UTC, "");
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
        assertThat(SessionRow.details(SessionState.closed(SessionSpec.fresh("new", "/w/new")), startedMillis,
                ZoneOffset.UTC, ""))
                .contains("Session id: none yet\n", "Status: closed\n", "Context: unknown until a turn ends\n")
                .doesNotContain("Uptime");
    }

    /// The row title is the bold name, muted when its own panel is closed, with waiting approvals counted and the
    /// context in purple when a checkpoint is due; running and stopped rows are one line of equal height with their
    /// state icons, and the power tooltip names the running tool.
    @Test
    void aRowIsOneLineItsStateIconAndTheName() throws Exception {
        final long startedMillis = 1_760_000_000_000L;
        final SessionState running = SessionState.closed(
                SessionSpec.fresh("eden", "/w/eden").resumable("e41164bc-160c-4e3e-b43b-3218489da4e1"))
                .withStatus(Status.OPEN, "").withStarted(startedMillis).withUsage(0.0, 84_000L, 200_000L, startedMillis)
                .withBranch("main");
        assertThat(SessionRow.title(running, true, false, 0, "")).isEqualTo(new IconRow.Title("eden", null, List.of()));
        assertThat(SessionRow.title(running, false, false, 2, ""))
                .as("its own panel not open: dimmed; approvals waiting")
                .isEqualTo(new IconRow.Title("eden", Theme.MUTED, List.of(new IconRow.Mark("⚑2", Theme.ATTENTION))));
        assertThat(SessionRow.title(running.withReflection(new Reflection(true, false)), true, false, 0, "").marks())
                .as("the checkpoint due: the context in purple")
                .containsExactly(new IconRow.Mark("42%", Theme.THINKING));
        final SessionRow[] row = new SessionRow[1];
        final int[] height = new int[3];
        final Icon[] icons = new Icon[2];
        SwingUtilities.invokeAndWait(() -> {
            row[0] = new SessionRow();
            row[0].show(running, true, false, 0, false, Color.BLACK, Color.WHITE, "");
            height[0] = row[0].getPreferredSize().height;
            icons[0] = row[0].stateIcon();
            row[0].show(SessionState.closed(SessionSpec.fresh("new", "/w/new")), false, false, 0, false, Color.BLACK,
                    Color.WHITE, "");
            height[1] = row[0].getPreferredSize().height;
            icons[1] = row[0].stateIcon();
            height[2] = new JLabel("<html>x</html>").getPreferredSize().height;
        });
        System.out.println("session row height: running " + height[0] + " px, stopped " + height[1] + " px, a line "
                + height[2] + " px");
        assertThat(height[0]).isEqualTo(height[1]);
        assertThat(height[0]).as("one line").isLessThan(2 * height[2] + 2);
        assertThat(icons).containsExactly(Icons.get("claude"), Icons.get("claude-off"));
        assertThat(SessionIcons.of(running.withStatus(Status.OPENING, ""))).isEqualTo("claude-starting");
        assertThat(SessionIcons.of(running.withStatus(Status.FAILED, ""))).isEqualTo("claude-failed");
        assertThat(SessionRow.powerTip(running)).isEqualTo("Running; click to stop the session");
        assertThat(SessionRow.powerTip(running.withTurns(1, startedMillis).withActivity("Bash", startedMillis)))
                .isEqualTo("Working: Bash; running; click to stop the session");
    }

    /// Codex keeps its glyph across the same connection states as Claude.
    @Test
    void codexHasAnIconForEveryConnectionState() {
        final SessionState codex = SessionState.closed(SessionSpec.fresh("work", "/w").withModel("sol"));
        assertThat(SessionIcons.of(codex)).isEqualTo("codex-off");
        assertThat(SessionIcons.of(codex.withStatus(Status.OPENING, ""))).isEqualTo("codex-starting");
        assertThat(SessionIcons.of(codex.withStatus(Status.OPEN, ""))).isEqualTo("codex");
        assertThat(SessionIcons.of(codex.withStatus(Status.CLOSING, ""))).isEqualTo("codex-starting");
        assertThat(SessionIcons.of(codex.withStatus(Status.FAILED, ""))).isEqualTo("codex-failed");
    }

    /// A production connection shows a "prod" mark, in the accent colour when focused; the icon follows the state,
    /// details never show the password, and the row the connections' dialog's list paints is as tall as a session row,
    /// with no tooltip: the row does nothing on a click (record 201).
    @Test
    void aConnectionRowIsItsStateIconAndItsNameAsASessionsIs() throws Exception {
        final ConnectionState open = ConnectionState.closed(new ConnectionSpec("live", "db.example", 8812, "qdb",
                "admin", "secret", true))
                .with(Status.OPEN, "");
        assertThat(ConnectionRow.title(open, false))
                .isEqualTo(new IconRow.Title("live", null, List.of(new IconRow.Mark("prod", Theme.DANGER))));
        assertThat(ConnectionRow.title(open, true).nameColor()).as("the focused panel uses it: the accent colour")
                .isEqualTo(Theme.tint().body);
        assertThat(List.of(ConnectionRow.icon(Status.OPEN), ConnectionRow.icon(Status.CLOSED),
                ConnectionRow.icon(Status.OPENING),
                ConnectionRow.icon(Status.FAILED)))
                .containsExactly("database", "database-off", "database-starting", "database-failed");
        assertThat(ConnectionRow.details(open)).as("never the password").doesNotContain("secret")
                .isEqualTo("Connection: live\nHost: db.example:8812\nDatabase: qdb\nUser: admin\nTLS: prefer\nStatus: "
                        + "connected\n"
                        + "Production: Claude's writes are refused\n");

        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "live", "")),
                List.of(open), List.of());
        final int[] height = new int[2];
        final String[] painted = new String[2];
        SwingUtilities.invokeAndWait(() -> {
            final ListCellRenderer<String> renderer = ConnectionRow.renderer(() -> state);
            final Component c = renderer.getListCellRendererComponent(new JList<>(), "live", 0, false, false);
            height[0] = c.getPreferredSize().height;
            painted[0] = ((ConnectionRow) c).titleText();
            painted[1] = String.valueOf(((ConnectionRow) c).power.getToolTipText());
            height[1] = new SessionRow().show(SessionState.closed(SessionSpec.fresh("new", "/w/new")), true, false, 0,
                    false,
                    Color.BLACK, Color.WHITE, "").getPreferredSize().height;
        });
        assertThat(height[0]).as("as tall as a session row").isEqualTo(height[1]);
        assertThat(painted).containsExactly("live prod", "null");
    }

    /// A stopped session's chips read "default"; a running one shows the model as reported and the CLI's effort
    /// setting; the session's own effort takes precedence at once, its own model only once it is stopped; a full model
    /// id asked for is shortened.
    @Test
    void theModelAndEffortChipsSayWhatTheSessionRunsAt() {
        final SessionState stopped = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        assertThat(List.of(SessionRow.modelName(stopped), SessionRow.effortName(stopped)))
                .containsExactly("default", "default");
        assertThat(SessionRow.modelName(SessionState.closed(stopped.spec().withModel("claude-opus-5-5"))))
                .as("a full id asked for, shortened")
                .isEqualTo("opus");
        final SessionState running = stopped.withStatus(Status.OPEN, "")
                .withInfo(new SessionInfo("id", "claude-opus-5-5", "/w", "2.1", "default", List.of(), "high"), 0L);
        assertThat(List.of(SessionRow.modelName(running), SessionRow.effortName(running)))
                .as("as reported, and from Claude Code's settings")
                .containsExactly("opus", "high");
        assertThat(SessionRow.modelTip(running)).startsWith("Model: claude-opus-5-5, as the session reported it");
        assertThat(SessionRow.effortTip(running))
                .isEqualTo("Effort: high, Claude Code's setting for this model; a turn may raise it; click to change");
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
        final SessionState raised = running.withInfo(running.info().ranAt("claude-opus-5-5", "low", true)
                .ranAt("claude-sonnet-5-5", "high", false));
        assertThat(List.of(SessionRow.modelName(raised), SessionRow.effortName(raised)))
                .containsExactly("sonnet", "high");
        assertThat(SessionRow.effortTip(raised))
                .isEqualTo(
                        "Effort: high for the rest of this turn, raised from the session's own low; click to change");
        assertThat(SessionRow.modelTip(raised))
                .isEqualTo("Model: claude-sonnet-5-5 for the rest of this turn, the session's own claude-opus-5-5 "
                        + "after it;"
                + " click to change");

        final SessionState after = raised.withInfo(raised.info().turnEnded());
        assertThat(List.of(SessionRow.modelName(after), SessionRow.effortName(after)))
                .as("the session's own, as its turn started")
                .containsExactly("opus", "low");
        assertThat(SessionRow.effortTip(after))
                .isEqualTo("Effort: low, as the session runs it; a turn may raise it; click to change");
        assertThat(SessionRow.effortName(after.withStatus(Status.CLOSED, ""))).as("stopped: its own setting")
                .isEqualTo("medium");
    }

    /// A running session on an older CLI than another session gets an amber `↑` and a details line saying so; a stopped
    /// one gets none; [Versions#compare] compares numerically and treats empty as oldest.
    @Test
    void aRowSaysWhichCliVersionItRunsAndWhenAnotherSessionRunsANewerOne() {
        final long startedMillis = 1_760_000_000_000L;
        final SessionState older = running("eden", "2.1.302", startedMillis);
        final SessionState newer = running("docs", "2.1.303", startedMillis);
        final SessionState stopped = SessionState.closed(SessionSpec.fresh("new", "/w/new"));
        final String newest = SessionRow.newestCli(List.of(older, newer, stopped), Engine.CLAUDE);
        assertThat(newest).isEqualTo("2.1.303");

        assertThat(SessionRow.title(newer, true, false, 0, newest).marks()).isEmpty();
        assertThat(SessionRow.title(older, true, false, 0, newest).marks())
                .as("started before the update: an amber arrow after the name")
                .containsExactly(new IconRow.Mark("↑", Theme.ATTENTION));
        assertThat(SessionRow.details(older, startedMillis, ZoneOffset.UTC, newest))
                .contains("Claude Code: 2.1.302, older than the 2.1.303 another session runs; start this one again to "
                        + "use it\n");
        assertThat(SessionRow.details(newer, startedMillis, ZoneOffset.UTC, newest)).contains("Claude Code: 2.1.303\n");
        assertThat(SessionRow.title(older.withStatus(Status.CLOSED, ""), true, false, 0, newest).marks())
                .as("a stopped session runs no Claude Code").isEmpty();

        assertThat(Versions.compare("2.1.303", "2.1.302")).isPositive();
        assertThat(Versions.compare("2.2.0", "2.1.303")).isPositive();
        assertThat(Versions.compare("2.1.10", "2.1.9")).as("by number, not text").isPositive();
        assertThat(Versions.compare("", "2.1.303")).isNegative();
        assertThat(SessionRow.newestCli(List.of(), Engine.CLAUDE)).isEmpty();
    }

    /// Each engine has its own version numbers: a Codex session on the newest Codex gets no `↑` beside a Claude session
    /// on a higher-numbered Claude Code, and one on an older Codex gets it against the newest Codex alone.
    @Test
    void aCodexSessionIsComparedOnlyWithOtherCodexSessions() {
        final long startedMillis = 1_760_000_000_000L;
        final SessionState claude = running("eden", "2.1.348", startedMillis);
        final SessionState codexNew = codex(running("sol", "0.178.0", startedMillis));
        final SessionState codexOld = codex(running("luna", "0.177.0", startedMillis));
        final List<SessionState> all = List.of(claude, codexNew, codexOld);
        assertThat(SessionRow.newestCli(all, Engine.CLAUDE)).isEqualTo("2.1.348");
        assertThat(SessionRow.newestCli(all, Engine.CODEX)).isEqualTo("0.178.0");

        final String newestCodex = SessionRow.newestCli(all, Engine.CODEX);
        assertThat(SessionRow.title(codexNew, true, false, 0, newestCodex).marks()).as("the newest Codex").isEmpty();
        assertThat(SessionRow.title(codexOld, true, false, 0, newestCodex).marks()).as("an older Codex")
                .containsExactly(new IconRow.Mark("↑", Theme.ATTENTION));
        final String newestClaude = SessionRow.newestCli(all, Engine.CLAUDE);
        assertThat(SessionRow.title(claude, true, false, 0, newestClaude).marks()).isEmpty();
        assertThat(SessionRow.cliText(codexNew)).isEqualTo("codex 0.178.0");
        assertThat(SessionRow.newestCli(all, codexOld)).as("a session's own engine").isEqualTo("0.178.0");
        assertThat(SessionRow.newestCli(all, claude)).isEqualTo("2.1.348");
        assertThat(SessionRow.details(codexOld, startedMillis, ZoneOffset.UTC, newestCodex))
                .contains("Codex: 0.177.0, older than the 0.178.0 another session runs");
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
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "spec", "", "")), List.of(),
                List.of(busy, idle));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> {
            }, NO_DIALOGS, () -> {
            });
            s[0].render(state);
        });
        final JList<?> list = find(s[0].component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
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

    /// The sidebar paints each row against the newest version of the row's own engine: beside a Claude session on
    /// 2.1.348, the Codex session on the newest Codex has no `↑` and the one on an older Codex has it.
    @Test
    void theSidebarPaintsTheArrowAgainstTheRowsOwnEngine() throws Exception {
        final long startedMillis = 1_760_000_000_000L;
        final SessionState claude = running("eden", "2.1.348", startedMillis);
        final SessionState codexNew = codex(running("sol", "0.178.0", startedMillis));
        final SessionState codexOld = codex(running("luna", "0.177.0", startedMillis));
        final PanelState panel = new PanelState(new PanelId("p"), "main", "", "");
        final AppState state = AppState.initial(List.of(panel), List.of(), List.of(claude, codexNew, codexOld));
        final SessionsSidebar sidebar = sidebar(state, new ArrayList<>());
        final JList<?> list = sessionList(sidebar);
        final List<String> titles = on(() -> titles(list));
        assertThat(titles).containsExactlyInAnyOrder("eden", "sol", "luna ↑");
    }

    /// Each session has its own row component, so drawing another row does not replace it; no label of a row holds
    /// HTML, so no draw parses one.
    @Test
    void eachSessionKeepsItsOwnRowAndNoRowLabelHoldsHtml() throws Exception {
        final SessionState eden = SessionState.closed(SessionSpec.fresh("eden", "/w/eden"));
        final SessionState work = SessionState.closed(SessionSpec.fresh("work", "/w/work")).withStatus(Status.OPEN, "");
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "work")),
                List.of(), List.of(eden, work));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> {
            }, new Dialogs(), () -> {
            });
            s[0].render(state);
        });
        final JList<?> list = find(s[0].component(), JList.class,
                l -> "Sessions".equals(l.getAccessibleContext().getAccessibleName()));
        final Component first = render(list, 0);
        final Component second = render(list, 1);
        assertThat(second).isNotSameAs(first);
        render(list, 0);
        assertThat(render(list, 1)).isSameAs(second);
        for (final Component row : List.of(first, second)) {
            assertThat(search(row, JLabel.class, l -> l.getText() != null && l.getText().startsWith("<html>")))
                    .isNull();
            assertThat(search(row, JLabel.class, l -> l.getClientProperty(BasicHTML.propertyKey) != null)).isNull();
        }
    }

    /// A look at the files (the Files command) stays on the folder tab in front, and goes to the Kit tab from any
    /// other.
    @Test
    void aLookAtTheFilesKeepsTheFolderTabInFrontElseTheKit() {
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.BRAIN)).isEqualTo(SessionsSidebar.BRAIN);
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.KIT)).isEqualTo(SessionsSidebar.KIT);
        assertThat(SessionsSidebar.folderTab(SessionsSidebar.SESSIONS)).isEqualTo(SessionsSidebar.KIT);
    }

    /// A file shown from elsewhere brings to the front the folder tab whose folder holds it most closely: a scratchpad
    /// file and a memory file the Brain tab, a file no tab holds the Kit tab (records 152, 200).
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
        assertThat(shown.values()).containsExactly(SessionsSidebar.BRAIN, SessionsSidebar.BRAIN,
                SessionsSidebar.KIT, SessionsSidebar.KIT);
    }

    /// Each tab's menu lists its own actions first, then the window commands added by the shell; a folder tab has only
    /// the window commands.
    @Test
    void eachTabsMenuOffersItsOwnActionsThenTheWindowsThenHidingTheSidebar() throws Exception {
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> s[0] = new SessionsSidebar(_ -> {
        }, NO_DIALOGS, () -> {
        }));
        final SessionsSidebar sidebar = s[0];
        sidebar.onTabMenu((tab, menu) -> menu.add(new JMenuItem("window command " + tab)));
        final Map<Integer, List<String>> items = new HashMap<>();
        SwingUtilities.invokeAndWait(() -> {
            for (final int tab : new int[] {SessionsSidebar.SESSIONS, SessionsSidebar.KIT, SessionsSidebar.BRAIN}) {
                final List<String> texts = new ArrayList<>();
                for (final Component c : sidebar.tabMenu(tab).getComponents()) {
                    texts.add(c instanceof JMenuItem m ? m.getText() : "—");
                }
                items.put(tab, texts);
            }
        });
        assertThat(items.get(SessionsSidebar.SESSIONS)).containsExactly("New session…", "Import stored conversations…",
                "Sort: running first, then by name", "window command 0");
        for (final int tab : new int[] {SessionsSidebar.KIT, SessionsSidebar.BRAIN}) {
            assertThat(items.get(tab)).as("the configuration windows alone").containsExactly("window command " + tab);
        }
    }

    /// A session's name wider than the sidebar scrolls into view sideways instead of being cut at the edge; while every
    /// name fits, the list fills the tab and shows no scrollbar.
    @Test
    void aNameWiderThanTheSidebarScrollsIntoView() throws Exception {
        final String longName = "a-session-with-a-name-far-wider-than-a-narrow-sidebar";
        final SessionState session = SessionState.closed(SessionSpec.fresh(longName, "/w/eden"));
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "main", "", "")), List.of(),
                List.of(session));
        final SessionsSidebar[] s = new SessionsSidebar[1];
        SwingUtilities.invokeAndWait(() -> {
            s[0] = new SessionsSidebar(_ -> {
            }, NO_DIALOGS, () -> {
            });
            s[0].render(state);
        });
        final Component root = s[0].component();
        final JList<?> list = search(root, JList.class,
                l -> l.getModel().getSize() > 0 && l.getModel().getElementAt(0) instanceof SessionState);
        final JScrollPane sp = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, list);
        assertThat(sp.getHorizontalScrollBarPolicy()).isEqualTo(JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);

        SwingUtilities.invokeAndWait(() -> {
            sp.setSize(120, 300);
            sp.doLayout();
            sp.getViewport().doLayout();
        });
        assertThat(list.getScrollableTracksViewportWidth()).as("narrow: the list keeps its width").isFalse();
        assertThat(list.getWidth()).as("narrow: the name is whole, past the edge")
                .isGreaterThan(sp.getViewport().getWidth());

        SwingUtilities.invokeAndWait(() -> {
            sp.setSize(900, 300);
            sp.doLayout();
            sp.getViewport().doLayout();
        });
        assertThat(list.getScrollableTracksViewportWidth()).as("wide: the list fills the tab").isTrue();
        assertThat(list.getWidth()).isEqualTo(sp.getViewport().getWidth());
    }

    /// The sidebar reads the clock each time it groups the sessions: a notice causes no read, new sessions do.
    @Test
    void aStateChangeItDoesNotListGroupsNothing() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final AppState s = AppState.initial(List.of(new PanelState(new PanelId("a"), "work", "", "work")), List.of(),
                List.of(SessionState.closed(SessionSpec.fresh("work", "/w"))));
        final Notice saved = new Notice(Notice.Level.INFO, "Saved notes", 6L);
        SwingUtilities.invokeAndWait(() -> {
            final SessionsSidebar sidebar = new SessionsSidebar(_ -> {
            }, NO_DIALOGS, () -> {
            });
            sidebar.clock = () -> {
                reads.incrementAndGet();
                return 0L;
            };
            sidebar.render(s);
            final int first = reads.get();
            assertThat(first).as("the first render groups").isPositive();
            sidebar.render(s.withNotices(saved, List.of(saved)));
            assertThat(reads).as("a notice").hasValue(first);
            sidebar.render(s.withSessions(new ArrayList<>(s.sessions())));
            assertThat(reads).as("new sessions").hasValueGreaterThan(first);
        });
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
        throw new AssertionError("no item [text=" + text + ']');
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

    private static SessionState running(final String name, final String cliVersion, final long startedMillis) {
        return SessionState.closed(SessionSpec.fresh(name, "/w/" + name)).withStatus(Status.OPEN, "")
                .withStarted(startedMillis)
                .withInfo(new SessionInfo("id-" + name, "claude-opus-5-5", "/w/" + name, cliVersion, "auto", List.of()),
                        startedMillis);
    }

    /** The line each row of {@code list} shows, top down. */
    private static <T> List<String> titles(final JList<T> list) {
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < list.getModel().getSize(); i++) {
            final T value = list.getModel().getElementAt(i);
            final IconRow row = (IconRow) list.getCellRenderer()
                    .getListCellRendererComponent(list, value, i, false, false);
            out.add(row.titleText());
        }
        return out;
    }

    private static SessionState codex(final SessionState s) {
        return s.withSpec(s.spec().withModel("sol"));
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
        return new MouseEvent(c, id, System.currentTimeMillis(), modifiers, x, y,
                id == MouseEvent.MOUSE_PRESSED || id == MouseEvent.MOUSE_RELEASED ? 1 : 0,
                false, id == MouseEvent.MOUSE_MOVED || id == MouseEvent.MOUSE_DRAGGED ? MouseEvent.NOBUTTON
                        : MouseEvent.BUTTON1);
    }

    private static Component render(final JList<?> list, final int index) throws Exception {
        final Component[] c = new Component[1];
        SwingUtilities.invokeAndWait(() -> {
            list.setSize(260, 400);
            list.doLayout();
            @SuppressWarnings("unchecked")
            final JList<Object> l = (JList<Object>) list;
            c[0] = l.getCellRenderer()
                    .getListCellRendererComponent(l, l.getModel().getElementAt(index), index, false, false);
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
        return (IconRow) l.getCellRenderer()
                .getListCellRendererComponent(l, l.getModel().getElementAt(index), index, false, false);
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

    private static AbstractButton button(final Component root, final String name) {
        return find(root, AbstractButton.class, b -> name.equals(b.getAccessibleContext().getAccessibleName()));
    }

    /** The tab header named {@code title}: by its accessible name, which stays when a narrow row drops its text. */
    private static JToggleButton header(final SessionsSidebar sidebar, final String title) {
        return find(sidebar.component(), JToggleButton.class,
                b -> title.equals(b.getAccessibleContext().getAccessibleName()));
    }

    private static <T extends Component> T find(final Component root, final Class<T> type, final Predicate<T> match) {
        final T found = search(root, type, match);
        assertThat(found).as(type.getSimpleName()).isNotNull();
        return found;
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
        public void openFile(final Path file) {
        }
    }
}
