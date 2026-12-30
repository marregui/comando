package dev.marregui.comando.ui.panels.sessions;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.model.LinearTickets;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.action.ToolButton;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.layout.EmptyText;
import dev.marregui.comando.ui.kit.tabs.TabStrip;
import dev.marregui.comando.ui.kit.theme.FocusRing;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.vcs.OpenedFiles;
import dev.marregui.comando.ui.panels.files.FilesShelf;
import dev.marregui.comando.ui.panels.files.FilesTab;
import dev.marregui.comando.ui.panels.files.FolderWatch;

/**
 * The left column, three tabs in one row of icons: Sessions (every session as one row, its state icon and its name,
 * the rest in its card and its menu; under them, the panels of comando's own that belong to no session:
 * {@link PanelsWithoutSession}), Kit and Brain (the folders the user chose, as trees, each tab the
 * folders its {@link FilesShelf} holds, the scratchpad in the Brain tab: {@link FilesTab}; records 152, 200).
 * Connections are not here: the connection dialog lists and manages them (record 201).
 * No tab has a bar of buttons: a tab's menu adds (and, for sessions, imports and sorts), and a row's menu edits,
 * clones and removes, through {@link ResourceActions}.
 * Double-click on a session opens it in a panel ({@link Intent.OpenSession}). A session row has
 * the state icon, which a click starts or stops, the name,
 * the ⓘ that shows its card, and everything else in the row's menu. Sessions are
 * grouped by what they want from the user ({@link Attention}, record 136), a heading in the first row of each group
 * that has any; within a group they are listed running first, then by name, until the user drags one: from then on in
 * the order the user left them, until the tab menu's Sort. A drag orders a group: a drop in another group is ignored.
 * Each list's band is on the focused panel's row: its session, or the panel itself among those without
 * a session, and on no row of a list that has none. The Sessions tab selects several rows as Finder does, ⇧ for a
 * range and ⌘ for one more: a right click inside a selection of several opens the menu that acts on all of them
 * ({@link SessionGroupMenu}), one outside it selects that row alone and opens its own menu, and ⌘C copies the details
 * of every session selected. Hidden, the column collapses to a rail: its first button shows it again at its width,
 * and one button per tab, in the tabs' icons, shows it at that tab.
 */
public final class SessionsSidebar {

    public static final int SESSIONS = 0;
    public static final int KIT = 1;
    public static final int BRAIN = 2;

    /** The icon of a session's Model menu and of its choices, in every menu that offers them. */
    static final String MODEL_ICON = "settings";
    /** The icon of a session's Effort menu and of its choices. */
    static final String EFFORT_ICON = "thinking";
    /**
     * The wait before the card follows the pointer onto another row: long enough for the pointer to cross the next
     * row's edge on its way into the card shown, which hangs just under its row.
     */
    static final int FOLLOW_MILLIS = 150;
    /**
     * How far the card beside the rows reaches back over them: the widest row's right padding, so the pointer leaving
     * the card toward the names lands on a row, never on a gap between the two.
     */
    static final int OVERLAP = 4;
    /**
     * A row's own border, as {@link IconRow} sets it; the renderer puts it back on a row that stops opening a group.
     */
    static final Border ROW_BORDER = BorderFactory.createEmptyBorder(3, 4, 3, 4);

    /** Panel texts kept nowhere, for a sidebar built without the store. */
    private static final PanelTexts NO_TEXTS = new PanelTexts() {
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

    private static final String SORT_TIP = "Sort: running first, then by name";

    private final IntentSink intents;
    private final Dialogs dialogs;
    private final DefaultListModel<SessionState> sessionModel = new DefaultListModel<>();
    private final SessionList sessions = new SessionList(sessionModel, this::drop);
    private final ResourceActions<SessionState> sessionActions;
    private final PanelsWithoutSession loosePanels;
    private final TabStrip tabs = new TabStrip("Sidebar");
    /** The Kit and Brain tabs, in that order, from {@link #KIT}; the Kit's holds the kit's jobs. */
    private final List<FilesTab> folderTabs;
    private final FilesTab files;
    private final JPanel rail;
    private final JPanel root = new JPanel(new BorderLayout());
    private final SessionGroups groups = new SessionGroups();
    private final SessionRows rowViews;
    private final SessionRowCard card;
    private final SessionMenu menus;

    /** Where copied details go; the system clipboard, or a test's list. */
    Consumer<String> clipboard =
            text -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
    /** The time groups are read at; the system's, or a test's. */
    LongSupplier clock = System::currentTimeMillis;

    /** Adds the window's own commands to a tab's menu, before Hide the sidebar. */
    private BiConsumer<Integer, JPopupMenu> moreForTab = (_, _) -> {
    };
    private AppState state;
    /** The state last drawn whole; null before the first draw. */
    private AppState drawn;
    /** The sessions are listed in their stored order, which a drag sets, rather than running first, then by name. */
    private boolean manualOrder;
    /** The focus the bands were last put on; null before the first render. */
    private Focus bandsFocus;
    /**
     * Whether the pointer is on the session list: a session that starts or stops keeps its row until the pointer
     * leaves, so the row under it is still the one it was on and a second click does not land on another session
     * (record 90).
     */
    private boolean pointerOnList;
    /** The groups of the rows as last listed, top down. */
    private List<Attention> shownGroups = List.of();
    /** Shows a session's report: a double click on a To read row asks for it. */
    private Consumer<String> onReport = _ -> { };

    /** {@code toggle} hides or shows the sidebar, as ⌘B does; the owner calls {@link #show}. */
    public SessionsSidebar(final IntentSink intents, final Dialogs dialogs, final PanelTexts texts,
            final Runnable toggle) {
        this(intents, dialogs, texts, toggle, ResourceActions.Questions.MODAL);
    }

    SessionsSidebar(final IntentSink intents, final Dialogs dialogs, final Runnable toggle) {
        this(intents, dialogs, NO_TEXTS, toggle, ResourceActions.Questions.MODAL);
    }

    SessionsSidebar(final IntentSink intents, final Dialogs dialogs, final Runnable toggle,
            final ResourceActions.Questions questions) {
        this(intents, dialogs, NO_TEXTS, toggle, questions);
    }

    /**
     * {@code toggle} hides or shows the sidebar, as ⌘B does; {@code questions} asks before a panel is removed or a file
     * is moved to the Trash.
     */
    public SessionsSidebar(final IntentSink intents, final Dialogs dialogs, final PanelTexts texts,
            final Runnable toggle, final ResourceActions.Questions questions) {
        this.intents = intents;
        this.dialogs = dialogs;
        EmptyText.over(sessions,
                "No sessions yet. Right-click the tab to add one or import stored Claude Code conversations.");
        this.rowViews = new SessionRows(sessions, groups, () -> state);
        this.card = new SessionRowCard(sessions, () -> state != null);
        this.menus = new SessionMenu(intents, dialogs, texts, () -> state, this::copyDetails, this::cloneSession,
                this::removeSession);
        this.loosePanels = new PanelsWithoutSession(intents, texts, dialogs::newSession, questions);
        sessions.getAccessibleContext().setAccessibleName("Sessions");
        sessions.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        sessions.setCellRenderer((l, s, index, selected, _) -> rowViews.component(l, s, index, selected));
        sessions.setTransferHandler(new SessionCopy(sessions, this::details));
        sessions.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                final SessionState s = SessionList.at(sessions, e);
                if (s == null || !SwingUtilities.isLeftMouseButton(e)) {
                    return;
                }
                final Optional<SessionRow.Control> control = sessions.control(s, e);
                // a ⇧ or ⌘ click picks the row, wherever on it, as it starts no drag: it never starts, stops or opens
                if (SessionList.extendsSelection(e)) {
                    return;
                }
                if (control.isPresent()) {
                    if (e.getClickCount() == 1) {
                        act(s, control.get());
                    }
                } else if (e.getClickCount() == 2) {
                    // a click on the name selects; its card is the ⓘ's, so a double click acts with no card first
                    card.leave();
                    if (Attention.of(state, s, clock.getAsLong()) == Attention.TO_READ) {
                        onReport.accept(s.name());
                    }
                    intents.dispatch(new Intent.OpenSession(s.name(), state.focused(), PanelId.random()));
                }
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                popup(e);
            }

            @Override
            public void mouseEntered(final MouseEvent e) {
                pointerOnList = true;
            }

            @Override
            public void mouseExited(final MouseEvent e) {
                pointerOnList = false;
                rowViews.hover(-1);
                card.restOn(null);
                // the order held while the pointer was on the list takes effect now
                if (state != null) {
                    showSessions(grouped(state));
                }
            }

            @Override
            public void mousePressed(final MouseEvent e) {
                // a press acts on the row: its click decides the card
                card.stopWait();
                popup(e);
            }

            private void popup(final MouseEvent e) {
                final SessionState s = SessionList.at(sessions, e);
                if (e.isPopupTrigger() && s != null) {
                    card.leave(); // the menu, not the card
                    rowMenu(sessions.locationToIndex(e.getPoint())).show(sessions, e.getX(), e.getY());
                }
            }
        });
        sessions.addMouseMotionListener(new MouseAdapter() {
            @Override
            public void mouseMoved(final MouseEvent e) {
                final SessionState s = SessionList.at(sessions, e);
                rowViews.hover(s == null ? -1 : sessions.locationToIndex(e.getPoint()));
                final boolean onControl = s != null && sessions.control(s, e).isPresent();
                sessions.setCursor(onControl ? Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) : null);
                // over a row's text its card, once an ⓘ opened one; over a control the control's own tip
                card.restOn(s == null || onControl ? null : s.name());
            }
        });
        // one watch for the two: the intent that reads the open folders names all of them (record 152)
        final FolderWatch watch = new FolderWatch(intents);
        final List<FilesTab> made = new ArrayList<>();
        for (final FilesShelf shelf : FilesShelf.values()) {
            final FilesTab t = new FilesTab(intents, shelf, watch.part(), dialogs::openFile, dialogs::editFile,
                    questions);
            t.name(shelf.title());
            t.onFileMenu(menus::addFileItems);
            made.add(t);
        }
        folderTabs = List.copyOf(made);
        files = folderTabs.get(FilesShelf.KIT.ordinal());
        sessionActions = new ResourceActions<>(sessions,
                ResourceActions.Rows.of(SessionKind.INSTANCE, SessionState::name, SessionState::status, "Stop",
                        () -> state),
                dialogs.sessions(), name -> intents.dispatch(new Intent.RemoveSession(name)), questions);
        order(false);
        // one row of icons: the resources, then the documents; a click moves nothing. No bar of
        // buttons: a tab's menu adds, a row's menu edits, clones and removes. A session and its own panel are one row,
        // so the panels have no tab of their own: those without a session sit under the sessions (record 91)
        final JPanel sessionsTab = section(new JScrollPane(sessions));
        sessionsTab.add(loosePanels.component(), BorderLayout.SOUTH);
        tabs.add("Sessions", "session", "Claude Code sessions and panels; right-click to add, import or sort",
                sessionsTab);
        // the sidebar's look (record 98): the transcript's ground, ivory names, the tint for headers and the selection
        SidebarLook.list(sessions);
        for (final FilesShelf shelf : FilesShelf.values()) {
            tabs.add(shelf.title(), shelf.icon(), shelf.tip(), section(folderTabs.get(shelf.ordinal()).component()));
        }
        tabs.trailing(ToolButton.of("more", KeyText.of("Hide the sidebar (⌘B)"), toggle));
        tabs.onMenu((tab, e) -> tabMenu(tab).show(e.getComponent(), e.getX(), e.getY()));
        rail = SidebarRail.of(toggle, this::selectTab);
        root.add(tabs.component(), BorderLayout.CENTER);
        root.add(rail, BorderLayout.WEST);
    }

    /** {@code tab} when it is a folder tab (Kit, Brain), else the Kit tab: where a look at the files goes. */
    public static int folderTab(final int tab) {
        return tab == BRAIN ? BRAIN : KIT;
    }

    /** The tabs, or the rail while hidden; the owner sizes it to {@link #railWidth} then. */
    public JComponent component() {
        return root;
    }

    public boolean isShown() {
        return tabs.component().isVisible();
    }

    /** Shows the tabs, or hides them behind the rail. */
    public void show(final boolean shown) {
        tabs.component().setVisible(shown);
        rail.setVisible(!shown);
        root.revalidate();
        root.repaint();
    }

    /** The tab in front: {@link #SESSIONS}, {@link #KIT} or {@link #BRAIN}. */
    public int selectedTab() {
        return tabs.selectedIndex();
    }

    public void selectTab(final int tab) {
        tabs.select(tab);
    }

    /** A folder as read, for the folder tab that holds it; a later read keeps the tree as the user left it. */
    public void showFolder(final FolderRoot folder, final ViewSpec.TreeNode tree) {
        folderTabs.forEach(t -> t.show(folder, tree));
    }

    /**
     * Shows {@code file} in the folder tab whose folder holds it most closely, in front, its folders open and the file
     * selected (records 119, 152); one no tab holds is told in the Kit tab.
     */
    public void revealFile(final Path file) {
        int best = 0;
        for (int i = 1; i < folderTabs.size(); i++) {
            if (folderTabs.get(i).holds(file) > folderTabs.get(best).holds(file)) {
                best = i;
            }
        }
        selectTab(KIT + best);
        folderTabs.get(best).reveal(file);
    }

    /** Brings the Sessions tab to the front with session {@code name} selected and in view (record 119). */
    public void revealSession(final String name) {
        selectTab(SESSIONS);
        for (int i = 0; i < sessionModel.size(); i++) {
            if (sessionModel.get(i).name().equals(name)) {
                sessions.setSelectedIndex(i);
                sessions.ensureIndexIsVisible(i);
                sessions.requestFocusInWindow();
                return;
            }
        }
    }

    /** The kit's root and its newer release, "" when none: the Kit tab's KIT row says it (record 119). */
    public void kitRelease(final Path dir, final String newer) {
        folderTabs.forEach(t -> t.kitRelease(dir, newer));
    }

    /** The watched git repositories as read: the folder tabs colour their files. */
    public void showRepos(final List<RepoStatus> repos) {
        folderTabs.forEach(t -> t.showRepos(repos));
    }

    /** The files the user opens: a new file opened once is no longer marked in the folder tabs. */
    public void watchOpened(final OpenedFiles opened) {
        folderTabs.forEach(t -> t.watchOpened(opened));
    }

    /** Adds the window's own commands to each tab's menu: {@code more} gets the tab and the menu built so far. */
    public void onTabMenu(final BiConsumer<Integer, JPopupMenu> more) {
        moreForTab = more;
    }

    /** What a folder row's menu in the folder tabs gains from the window, after its own items. */
    public void onFolderMenu(final BiConsumer<FolderRoot, JPopupMenu> extra) {
        folderTabs.forEach(t -> t.onFolderMenu(extra));
    }

    /** What runs the folder tabs' moves to the Trash; see {@link FilesTab#onTrash}. */
    public void onTrash(final BiConsumer<List<Path>, Runnable> before) {
        folderTabs.forEach(t -> t.onTrash(before));
    }

    /** The kit's jobs as read, on the Kit tab's Jobs row; {@link KitJobs#NONE} takes the row away. */
    public void showJobs(final KitJobs jobs) {
        files.showJobs(jobs);
    }

    /** What the Jobs row does: open the window that edits the jobs; apply what the scheduler has not taken yet. */
    public void onJobs(final Runnable configure, final Runnable apply) {
        files.onJobs(configure, apply);
    }

    /** The Kit tab's body, where the kit's jobs show: a timer it owns ticks only while the tab shows. */
    public JComponent kitComponent() {
        return files.component();
    }

    /** Puts the keyboard in the filter of the folder tab in front, the Kit tab's when none is. */
    public void focusFilesFilter() {
        folderTabs.get(folderTab(selectedTab()) - KIT).filter().requestFocusInWindow();
    }

    /** The width the hidden sidebar takes: the rail's. */
    public int railWidth() {
        return rail.getPreferredSize().width;
    }

    /** Shows the sessions and folders; draws nothing while every part of the state it reads is as last drawn. */
    public void render(final AppState s) {
        final AppState before = drawn;
        state = s;
        if (before != null && before.sessions() == s.sessions() && before.panels() == s.panels()
                && before.closed() == s.closed() && before.focused() == s.focused()
                && before.approvals() == s.approvals() && before.folders() == s.folders()) {
            return;
        }
        showSessions(pointerOnList ? heldRows(s) : grouped(s));
        rowViews.render(s);
        loosePanels.render(s);
        followFocus(s);
        folderTabs.forEach(t -> t.render(s));
        drawn = s;
    }

    /** Once a second: a session whose reading turn never came moves to To read with no state change to say so. */
    public void tick() {
        if (state != null && !pointerOnList) {
            showSessions(grouped(state));
        }
    }

    /** What a double click on a To read row asks for besides the open: {@code report} shows that session's report. */
    public void onReport(final Consumer<String> report) {
        onReport = report;
    }

    /** Whether the order a drag set stands, not running first, then by name; the owner keeps it across restarts. */
    public boolean manualOrder() {
        return manualOrder;
    }

    /** Lists the sessions in their stored order, or running first, then by name. */
    public void manualOrder(final boolean manual) {
        order(manual);
    }

    /** The workspace's card, which the session rows show in place of a tooltip. */
    public void cards(final Cards c) {
        card.cards(c);
    }

    /** Puts {@code s}'s details on the clipboard: the session's menu's Copy details, and the palette's. */
    public void copyDetails(final SessionState s) {
        clipboard.accept(details(s));
    }

    /** Opens the session dialog on an unsaved copy of {@code s}: the session's menu's Clone…, and the palette's. */
    public void cloneSession(final SessionState s) {
        dialogs.sessions().cloneOf(s.name());
    }

    /** Asks, then removes {@code s} with its own panel: the session's menu's Remove…, and the palette's. */
    public void removeSession(final SessionState s) {
        sessionActions.remove(s);
    }

    public JPopupMenu sessionMenu(final SessionState s) {
        return menus.menu(s);
    }

    /** The Kit and Brain tabs, in that order. */
    @TestOnly
    public List<FilesTab> folderTabs() {
        return folderTabs;
    }

    /**
     * What a tab's header offers on a right click: the tab's own actions (a new session, importing
     * conversations, sorting the sessions while a drag ordered them by hand), then the window's commands for it, with
     * their keys (a new or reopened panel; the folder tabs' two configuration windows). Hiding the sidebar is ⌘B or ⋯.
     */
    JPopupMenu tabMenu(final int tab) {
        final JPopupMenu menu = new JPopupMenu();
        switch (tab) {
            case SESSIONS -> {
                menu.add(IconMenus.item("New session…", "add", sessionActions::addNew));
                menu.add(IconMenus.item("Import stored conversations…", "import", dialogs::importSessions));
                final JMenuItem sorting = IconMenus.item(SORT_TIP, "sort", () -> order(false));
                sorting.setEnabled(manualOrder); // sorted already: nothing to do until a drag orders them by hand
                menu.add(sorting);
            }
            default -> {
            }
        }
        moreForTab.accept(tab, menu);
        return menu;
    }

    /** The panels without a session under the sessions; for tests. */
    PanelsWithoutSession loosePanels() {
        return loosePanels;
    }

    /** {@code rows} group by group, their order kept within each. */
    @TestOnly
    static List<SessionState> grouped(final List<SessionState> rows, final Map<String, Attention> groups) {
        return SessionGroups.grouped(rows, groups);
    }

    /**
     * {@code stored} in the order of {@code shown}, the rows as they are: each kept session where it is, with its new
     * state; a new session last; a removed one gone.
     */
    @TestOnly
    static List<SessionState> held(final List<SessionState> shown, final List<SessionState> stored) {
        return SessionGroups.held(shown, stored);
    }

    /**
     * The session at {@code from} dropped into the gap before {@code gap} (the list's size for after the last): it
     * moves beside the row of its group it now touches, the other sessions keep their order, grouped or not, and the
     * user's order stands from then on. A gap with no row of the session's group beside it is ignored: what a session
     * wants of the user decides its group, not a drag.
     */
    void drop(final int from, final int gap) {
        if (from < 0 || from >= sessionModel.size() || gap < 0 || gap > sessionModel.size() || gap == from
                || gap == from + 1) {
            return;
        }
        final List<SessionState> shown = new ArrayList<>(Collections.list(sessionModel.elements()));
        if (!groups.inGroup(shown, from, gap)) {
            return;
        }
        final List<String> order = new ArrayList<>(SessionGroups.ordered(state.sessions(),
                manualOrder).stream().map(SessionState::name).toList());
        final SessionState moved = shown.remove(from);
        final int at = gap > from ? gap - 1 : gap;
        shown.add(at, moved);
        order.remove(moved.name());
        final boolean before = at + 1 < shown.size() && groups.group(shown.get(at + 1)) == groups.group(moved);
        order.add(before ? Math.max(0, order.indexOf(shown.get(at + 1).name()))
                : order.indexOf(shown.get(at - 1).name()) + 1, moved.name());
        order(true);
        // shown at once; the stored order follows when the state comes back
        ListSelections.sync(sessionModel, shown, sessions);
        sessions.setSelectedValue(moved, true);
        intents.dispatch(new Intent.OrderSessions(order));
    }

    /** Turns the wheel once, as the timer's tick does; for tests. */
    @TestOnly
    void spinRows() {
        rowViews.spin();
    }

    /** Where a row's control is, in the list's coordinates; for tests. */
    @TestOnly
    Rectangle controlBounds(final int index, final SessionRow.Control control) {
        return sessions.layOut(sessionModel.get(index), index).bounds(sessions.getCellBounds(index, index), control);
    }

    /** One item per model, the session's own checked; a choice applies now to a running session and is saved. */
    List<JMenuItem> modelItems(final SessionState s) {
        return modelItems(s, intents);
    }

    List<JMenuItem> effortItems(final SessionState s) {
        return effortItems(s, intents);
    }

    /** The model menu's items, the sidebar's and the session bar's. */
    static List<JMenuItem> modelItems(final SessionState s, final IntentSink intents) {
        return modelChoices(List.of(s), intents);
    }

    /** The effort menu's items, the sidebar's and the session bar's. */
    static List<JMenuItem> effortItems(final SessionState s, final IntentSink intents) {
        return effortChoices(List.of(s), intents);
    }

    /**
     * One item per model of each engine {@code sessions} run, one session's or a selection's: a model is checked when
     * every session on its engine runs it, and a choice sets it on each of those that runs another.
     */
    static List<JMenuItem> modelChoices(final List<SessionState> sessions, final IntentSink intents) {
        return SessionMenu.modelChoices(sessions, intents);
    }

    /**
     * One item per effort for {@code sessions}, one session's or a selection's: an effort is checked when every one of
     * them runs at it, and a choice sets it on each of them that runs at another.
     */
    static List<JMenuItem> effortChoices(final List<SessionState> sessions, final IntentSink intents) {
        return SessionMenu.effortChoices(sessions, intents);
    }

    /**
     * Where a card beside {@code list}'s rows starts, in its coordinates: after the widest row's icon, name and marks,
     * reaching {@link #OVERLAP} back over them, and within the rows shown.
     */
    int beside(final JList<?> list) {
        return card.beside(list);
    }

    /** Shows the card of the row the pointer rests on now, without the wait. */
    @TestOnly
    void showCardNow() {
        card.showNow();
    }

    /** The name of the session row whose card waits or shows; for tests. */
    @TestOnly
    String cardRow() {
        return card.cardRow();
    }

    /** Whether the card follows the pointer onto other rows' names; for tests. */
    @TestOnly
    boolean following() {
        return card.following();
    }

    /**
     * The menu a right click on row {@code index} opens, as Finder's: inside a selection of several sessions the menu
     * that acts on all of them, the selection kept; elsewhere that row alone is selected and its session's own menu
     * opens.
     */
    JPopupMenu rowMenu(final int index) {
        final List<SessionState> selected = sessions.getSelectedValuesList();
        if (selected.size() > 1 && sessions.isSelectedIndex(index)) {
            return SessionGroupMenu.menu(selected, state, intents);
        }
        sessions.setSelectedIndex(index);
        return sessionMenu(sessionModel.get(index));
    }

    /** A tab's content, filling it, on the sidebar's ground; a name wider than the tab scrolls into view. */
    private static JPanel section(final JComponent content) {
        if (content instanceof JScrollPane sp) {
            sp.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
            FocusRing.install(sp);
            SidebarLook.ground(sp);
        }
        final JPanel p = new JPanel(new BorderLayout());
        SidebarLook.ground(p);
        p.add(content, BorderLayout.CENTER);
        return p;
    }

    private void order(final boolean manual) {
        manualOrder = manual;
        if (state != null) {
            showSessions(grouped(state));
        }
    }

    /** {@code s}'s sessions as the list shows them, each put in the group it belongs to now. */
    private List<SessionState> grouped(final AppState s) {
        return groups.grouped(s, manualOrder, clock.getAsLong());
    }

    /** {@code s}'s sessions in the rows held under the pointer: each in its group as shown, a new one in its own. */
    private List<SessionState> heldRows(final AppState s) {
        final long nowMillis = clock.getAsLong();
        return groups.held(s, Collections.list(sessionModel.elements()), nowMillis);
    }

    /**
     * Lists {@code rows}. A heading is part of its row's height, which the list measures again only when its model
     * changes: a heading that moved with no row changing says so.
     */
    private void showSessions(final List<SessionState> rows) {
        ListSelections.sync(sessionModel, rows, sessions);
        final List<Attention> now = rows.stream().map(groups::group).toList();
        if (!now.equals(shownGroups)) {
            shownGroups = now;
            if (!rows.isEmpty()) {
                sessionModel.set(0, rows.getFirst());
            }
        }
    }

    /** What a session's copy puts on the clipboard. */
    private String details(final SessionState s) {
        return SessionRow.details(s, System.currentTimeMillis(),
                state == null ? "" : SessionRow.newestCli(state.sessions(), s));
    }

    /** What a click on a row's control does. */
    private void act(final SessionState s, final SessionRow.Control control) {
        switch (control) {
            case POWER -> intents.dispatch(
                    s.status().isUsable() ? new Intent.StopSession(s.name()) : new Intent.StartSession(s.name()));
            case INFO -> card.open(s.name());
        }
    }

    /**
     * Puts each list's band on the focused panel's row when the focus, or what that panel is bound to, changes; a row
     * selected by hand keeps the band until then. A band is the list's selection, so moving it dispatches nothing.
     */
    private void followFocus(final AppState s) {
        final PanelState p = s.focusedPanel();
        final Focus now = new Focus(p.id(), p.session());
        if (now.equals(bandsFocus)) {
            return;
        }
        bandsFocus = now;
        ListSelections.band(sessions, x -> x.name().equals(now.session()));
        ListSelections.band(loosePanels.list(), r -> r.panel().id().equals(now.panel()));
    }

    /** What the sidebar's buttons open. */
    public interface Dialogs {
        /** The session dialog, on a new session, a stored one or an unsaved copy of one. */
        ResourceActions.Editor sessions();

        void importSessions();

        /** Opens a file in a panel, or brings forward the panel that has it. */
        void openFile(Path file);

        /** As {@link #openFile}, a file not open yet in a new floating window. */
        default void openInWindow(final Path file) {
            openFile(file);
        }

        /** Closes a panel as its tab does: asks first when its shell runs a program. */
        default void closePanel(final PanelId panel) {
        }

        /** The session dialog on a new session named {@code name}: "New session ‹title›…" of a panel without one. */
        default void newSession(final String name) {
        }

        /** As {@link #openFile}, showing the file's text to edit rather than rendered. */
        default void editFile(final Path file) {
            openFile(file);
        }
    }

    /**
     * The card a session row shows in place of a tooltip: the workspace's, the one a tab shows. {@code show} puts it
     * under {@code row}, a rectangle of {@code over}, or beside the rows with its left edge at {@code beside}, in the
     * same coordinates; {@code left} says the pointer left the row, so the card closes unless the pointer goes on into
     * it.
     */
    public interface Cards {
        Cards NONE = new Cards() {
            @Override
            public void show(final String session, final JComponent over, final Rectangle row) {
            }

            @Override
            public void left() {
            }
        };

        void show(String session, JComponent over, Rectangle row);

        /** The Linear site ticket ids link to, as the window learnt it; {@link LinearTickets.Site#NONE} until then. */
        default LinearTickets.Site linearSite() {
            return LinearTickets.Site.NONE;
        }

        /** As {@link #show(String, JComponent, Rectangle)}, beside the rows from {@code beside} when there is room. */
        default void show(final String session, final JComponent over, final Rectangle row, final int beside) {
            show(session, over, row);
        }

        /**
         * A card of facts not this window's own, another instance's or one of its sessions' (record 124):
         * {@code title}, the {@code facts} as label and value, then under {@code heading} the {@code text} when there
         * is any; under {@code row}, a rectangle of {@code over}, or beside the rows from {@code beside}. Known by
         * {@code key}.
         */
        default void showFacts(
                final String key,
                final String title,
                final List<Map.Entry<String, String>> facts,
                final String heading,
                final String text,
                final JComponent over,
                final Rectangle row,
                final int beside) {
        }

        /** New facts and text for the card {@link #showFacts} shows under {@code key}, while it shows. */
        default void updateFacts(
                final String key,
                final String title,
                final List<Map.Entry<String, String>> facts,
                final String heading,
                final String text) {
        }

        /** Whether the card {@link #showFacts} showed under {@code key} still shows. */
        default boolean showing(final String key) {
            return false;
        }

        /** The pointer is back on what the card shown hangs under: it stays. */
        default void stay() {
        }

        void left();

        /**
         * {@code r} hears a row's card close: with the point on the screen the pointer left the card for, or null when
         * it closed otherwise (its ✕, a click on it, the pointer off its row).
         */
        default void onClose(final Consumer<Point> r) {
        }
    }

    /** The focused panel and its session: what the bands stand on. */
    private record Focus(PanelId panel, String session) {
    }
}
