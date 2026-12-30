package dev.marregui.comando.ui.panels;

import java.awt.Component;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JTabbedPane;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.LinearTickets;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.TopicPort;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.transcript.TopicSource;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.action.PanelNames;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.tabs.MovableTabs;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.BracketBorder;
import dev.marregui.comando.ui.kit.theme.NamedTheme;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.sessions.SessionsSidebar;
import dev.marregui.comando.ui.panels.sessions.TabCard;
import dev.marregui.comando.ui.panels.sessions.TabStatus;
import dev.marregui.comando.ui.panels.theme.ThemeButton;
import dev.marregui.comando.ui.panels.views.TabLook;

/**
 * The open panels as tabs, in state order; the selected tab is the focused panel, and a tab dragged along the row moves
 * its panel. The tabs closed most recently are remembered for ⌘⇧T: a panel of comando's own by its id (the state keeps
 * it, closed), a document by its file. Each tab shows its panel's {@link TabStatus} as its one icon, its title plain: a
 * turn or query that finished (or failed) while another tab was in front keeps its check (or red mark) until the user
 * looks at it; a session waiting for the user keeps its question mark until answered; a running one spins.
 * A tab's menu closes it, the others, or those to its right or its left; such a close keeps the tabs waiting for the
 * user and those whose shell runs a program. A panel whose state names a floating window has its tab in that window's
 * strip, made with its first tab and gone with its last; the shell puts each strip in a window (record 205).
 *
 * <p>A tab shows a {@link TabCard} rather than a tooltip: its status, the Linear tickets its text names, and the
 * panel's topic, a few sentences Haiku wrote on what the panel is about. A topic is read when its card first shows,
 * again when the card shows after what it is read from changed, and whenever the card's button asks; never on a timer.
 * The card closes when the pointer leaves it, or leaves the tab without reaching the card within
 * {@link TabCard#LEAVE_GRACE_MILLIS}.</p>
 */
public final class Workspace {

    static final int CLOSED_KEPT = 10;
    static final int TITLE_CHARS = 32;
    /** How much of the end of a panel's text its topic and tickets are read from. */
    static final int PANEL_TEXT_READ = 4 * TopicSource.MAX_CHARS;
    /** At most this many tickets show on a card. */
    static final int MAX_TICKETS = 3;
    /** How far back a session's conversation is read for Linear's links, which teach the tickets' addresses. */
    static final int LINK_BLOCKS = 300;
    /** The key of a headless session's card: the session's name after it; a panel's card is keyed by the panel's id. */
    static final String SESSION_KEY = "session:";
    /**
     * A card of facts not this window's own (record 124), an instance's or one of its sessions': its owner keeps it
     * current.
     */
    static final String OTHER_KEY = "other:";

    private final IntentSink intents;
    private final PanelTexts texts;
    private final SchemaRegistry schemas;
    private final MovableTabs tabs = named(new MovableTabs(), "workspace");
    private final Map<PanelId, EditorPanel> panels = new LinkedHashMap<>();
    private final Deque<ClosedPanel> closed = new ArrayDeque<>();
    /** The theme chosen, beside New panel (record 104). */
    private final ThemeButton theme = new ThemeButton();
    /** The tab row's right end: the corner's command buttons, the theme's swatch, New panel. */
    private final JPanel trailing = new JPanel(new GridBagLayout());
    /** Each tab's status, icon, title mark and tooltip. */
    private final TabStatuses marks;
    /** The card over the tabs and the sidebar's session rows, and the topics it shows. */
    private final TabCards cards;
    /** A tab's menu, and the closes of several tabs it makes. */
    private final TabMenu menu;
    /** What waits for a panel to show. */
    private final WhenShown asks;
    /** What a panel does when its file changes or goes outside comando. */
    private final OutsideChanges outside;
    private final PanelStrip.Owner strips = new Strips();
    /** The main tabs' strip; its front panel is the focused one. */
    private final PanelStrip main;
    /** Each floating window's strip, by the window's id, in the order they opened. */
    private final Map<String, PanelStrip> floats = new LinkedHashMap<>();

    /** The right-hand partition's strip, where the side panels go; null until {@link #partition} hands it over. */
    private PanelStrip side;
    /** The focused panel at the last render: the partition brings a side panel forward when the focus moves to it. */
    private PanelId focusedBefore;
    /** Whether that panel was in a floating window. */
    private boolean floatedBefore;
    private Consumer<PanelId> closer;
    /** Moves a panel to a floating window of its own; null until the shell, which makes the windows, gives it. */
    private Consumer<PanelId> floater;
    /** Whether a panel's shell runs a program, which closing the panel would end; the shell tells. */
    private Predicate<PanelId> runsProgram = _ -> false;
    /** Opens a file a panel's link names; the shell's own open. */
    private Consumer<Path> opener = _ -> {
    };
    private boolean rendering;
    /** The state last rendered, for a deleted file of a closed panel, which has no tab. EDT only. */
    private AppState shown;

    /** Where a panel's Locate button shows its file, or its session, in the sidebar. */
    private BiConsumer<Path, String> locator = (_, _) -> {
    };

    /** Whether a panel opens with its document's outline (record 113): the user's last choice. */
    private boolean outlineWanted;
    private Consumer<Boolean> outlineKept = _ -> { };

    public Workspace(final IntentSink intents, final PanelTexts texts, final SchemaRegistry schemas) {
        this(intents, texts, schemas, System::currentTimeMillis);
    }

    /** With the clock the tab statuses read; tests set it. */
    Workspace(final IntentSink intents, final PanelTexts texts, final SchemaRegistry schemas,
            final LongSupplier clock) {
        this.intents = intents;
        this.texts = texts;
        this.schemas = schemas;
        this.marks = new TabStatuses(tabs, texts, clock);
        this.cards = new TabCards(tabs, texts, intents, clock, panels, marks::status, () -> shown);
        this.menu = new TabMenu(intents);
        this.asks = new WhenShown(texts, panels);
        this.outside = new OutsideChanges(intents, texts, panels, () -> shown);
        this.closer = id -> intents.dispatch(new Intent.ClosePanel(id));
        texts.onOutsideChange(change -> Edt.later(() -> takeOutside(change)));
        texts.onDeleted(deleted -> Edt.later(() -> closeDeleted(deleted)));
        dress(tabs);
        final JButton add = new JButton(Icons.get("add"));
        add.setToolTipText(KeyText.of("New panel (⌘T)"));
        add.getAccessibleContext().setAccessibleName("New panel");
        add.putClientProperty("JButton.buttonType", "toolBarButton");
        add.addActionListener(_ -> newPanel());
        // the look stretches the trailing component over the space the tabs leave: the buttons sit at its right end,
        // centred in the tabs' height, rather than in the middle of that space; the theme's swatch left of New panel,
        // which keeps the corner (record 104)
        trailing.setOpaque(false);
        final GridBagConstraints at = new GridBagConstraints();
        at.weightx = 1;
        at.anchor = GridBagConstraints.EAST;
        trailing.add(Box.createHorizontalGlue(), at);
        at.weightx = 0;
        at.insets = new Insets(0, 0, 0, Theme.SPACE_XS);
        trailing.add(theme, at);
        at.insets = new Insets(0, 0, 0, Theme.GAP);
        trailing.add(add, at);
        tabs.putClientProperty("JTabbedPane.trailingComponent", trailing);
        cards.listen();
        tabs.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseExited(final MouseEvent e) {
                cards.exited();
            }

            @Override
            public void mousePressed(final MouseEvent e) {
                cards.pressed(e);
            }
        });
        main = new PanelStrip(tabs, intents, strips);
    }

    /**
     * Hands the side panels to {@code pane}'s strip, where they sit before its views, with the main tabs' close button,
     * menu, double click and focus on a press; until then side panels stay in the main tabs. Called once, before the
     * first render.
     */
    public void partition(final SidePane pane) {
        marks.add(pane.strip());
        side = new PanelStrip(pane.strip(), intents, strips);
    }

    public JComponent component() {
        return tabs;
    }

    /** Empties the panel's editor, as its Clear does; nothing for a panel not shown. */
    public void clearText(final PanelId id) {
        final EditorPanel p = panels.get(id);
        if (p != null) {
            p.clearText();
        }
    }

    /** {@code buttons} sit left of the theme's swatch, in their order: the shell, the plots, the embedded server. */
    public void corner(final List<CommandButton> buttons) {
        final GridBagConstraints at = new GridBagConstraints();
        at.anchor = GridBagConstraints.EAST;
        at.insets = new Insets(0, 0, 0, Theme.SPACE_XS);
        for (int i = 0; i < buttons.size(); i++) {
            trailing.add(buttons.get(i), at, 1 + i);
        }
        trailing.revalidate();
    }

    /** {@code chosen} hears the theme picked from the swatch beside New panel. */
    public void onThemeChosen(final Consumer<NamedTheme> chosen) {
        theme.onChosen(chosen);
    }

    /** How a tab's close button closes its panel: the shell asks first when the panel's shell runs a job. */
    public void onClose(final Consumer<PanelId> close) {
        closer = close;
    }

    /** Whether a panel's shell runs a program: a tab closed with others stays open while it does. */
    public void onRunsProgram(final Predicate<PanelId> runs) {
        runsProgram = runs;
    }

    /** How a tab's menu moves its panel to a floating window of its own; without it no menu offers that. */
    public void onFloat(final Consumer<PanelId> toNewWindow) {
        floater = toNewWindow;
    }

    /** Where a panel's Locate button shows its file, or its session, in the sidebar (record 119). */
    public void onLocate(final BiConsumer<Path, String> locate) {
        locator = locate;
    }

    /** How a link followed in a panel's rendered Markdown opens its file. */
    public void onOpenFile(final Consumer<Path> open) {
        opener = open;
    }

    /** Panels open with the outline when {@code wanted}; {@code keep} hears each choice the user makes in a panel. */
    public void outline(final boolean wanted, final Consumer<Boolean> keep) {
        outlineWanted = wanted;
        outlineKept = keep;
    }

    /** The most recently closed panel, removed from the list; empty when none is left. */
    public Optional<ClosedPanel> popClosed() {
        return Optional.ofNullable(closed.pollFirst());
    }

    public boolean hasClosed() {
        return !closed.isEmpty();
    }

    /** What runs when a tab comes to need the user (a request, a failure): the shell asks the desktop for attention. */
    public void onAttention(final Runnable run) {
        marks.onAttention(run);
    }

    /** How the tabs' topics are read, and a session's transcript by name, which a session panel's topic reads. */
    public void topics(final TopicPort port, final Function<String, Transcript> sessions) {
        cards.topics(port, sessions);
    }

    /**
     * The sidebar's session rows show the same card as the tabs: the card of the session's panel (the focused one when
     * it is the session's, else its first), or, for a headless session, a card of its own, read from the end of its
     * conversation. A connection's row shows a card of its facts, without a summary. Shown under {@code row}, a
     * rectangle of {@code over}. Its Linear site is the one the tabs' cards learnt so far, read on the EDT.
     */
    public SessionsSidebar.Cards rowCards() {
        return cards.rowCards();
    }

    /** Where Linear's tickets are found: learnt so far, kept by {@code keep} as more is learnt. */
    public void linear(final LinearTickets.Site known, final Consumer<LinearTickets.Site> keep) {
        cards.linear(known, keep);
    }

    /** Closes the tabs' and the session rows' card, when one shows. */
    public void hideCard() {
        cards.hide();
    }

    /**
     * Refreshes what changes with time alone in every panel, and every tab's status: the elapsed time in a working or
     * waiting tab's tooltip, and the end of the grace a returned background task has to start its reading turn.
     */
    public void tick() {
        if (shown == null) {
            return;
        }
        cards.placeCard();
        for (final PanelState p : shown.panels()) {
            final EditorPanel view = panels.get(p.id());
            if (view != null && holder(view) != null) {
                refreshTab(p, shown, view);
            }
        }
        // a session's uptime and its working time move on
        cards.updateShown();
        marks.spinWhileWorking();
    }

    /**
     * The panel that holds {@code file} shows its text to edit: an open one now, one that opens or reopens at the
     * render that shows it. Called on the EDT.
     */
    public void editWhenOpen(final Path file) {
        asks.edit(file);
    }

    /**
     * Runs {@code then} with the panel {@code id}: now when it shows, else at the render that shows it, in place of
     * what an earlier ask for it would have run (record 141). Called on the EDT.
     */
    public void whenShown(final PanelId id, final Consumer<EditorPanel> then) {
        asks.run(id, then);
    }

    /**
     * Brings {@code id}'s tab forward in the strip that holds it, over a view the user brought forward in the
     * partition; true when that strip is the partition's.
     */
    public boolean bringForward(final PanelId id) {
        final EditorPanel view = panels.get(id);
        final PanelStrip strip = view == null ? null : holder(view);
        if (strip == null) {
            return false;
        }
        strip.bringForward(view);
        return strip == side;
    }

    /**
     * The panel ⌘{@code n} goes to, from 1: the main tabs first, left to right, then the partition's; null past the
     * last (record 141).
     */
    public EditorPanel numbered(final int n) {
        int left = n;
        for (final PanelStrip strip : side == null ? List.of(main) : List.of(main, side)) {
            final JTabbedPane pane = strip.pane();
            for (int i = 0; i < pane.getTabCount() && left > 0; i++) {
                if (pane.getComponentAt(i) instanceof EditorPanel p && --left == 0) {
                    return p;
                }
            }
        }
        return null;
    }

    /**
     * The panel that holds {@code file} scrolls its preview to the heading whose id is {@code heading}: an open one
     * now, one that opens or reopens at the render that shows it. Called on the EDT.
     */
    public void headingWhenOpen(final Path file, final String heading) {
        asks.heading(file, heading);
    }

    /**
     * The panel that holds the log {@code file} shows its entry written at {@code atMillis} (see
     * {@link EditorPanel#showLogEntry}): an open one now, one that opens or reopens at the render that shows it.
     * Called on the EDT.
     */
    public void entryWhenOpen(final Path file, final long atMillis) {
        asks.entry(file, atMillis);
    }

    public void newPanel() {
        intents.dispatch(new Intent.AddPanel(PanelId.random(), ""));
    }

    public void rename(final EditorPanel p) {
        final PanelStrip strip = holder(p);
        PanelNames.rename(p.panel(), strip == null ? tabs : strip.pane(), intents);
    }

    /** The state's focused panel, in the main tabs or the partition; before a render, the main tab in front. */
    public EditorPanel focused() {
        final EditorPanel p = shown == null ? null : panels.get(shown.focused());
        if (p != null) {
            return p;
        }
        return main.front();
    }

    /** The panel in front of the main tabs, as last rendered; the right side's tabs are not among them. */
    public Optional<PanelId> mainFront() {
        return Optional.ofNullable(main.front()).map(v -> v.panel().id());
    }

    /** The tabs of each floating window, by the window's id, as last rendered. */
    public Map<String, JTabbedPane> floats() {
        final Map<String, JTabbedPane> out = new LinkedHashMap<>();
        floats.forEach((window, strip) -> out.put(window, strip.pane()));
        return out;
    }

    /** The panel in front of the floating window {@code window}; empty once it is gone. */
    public Optional<PanelId> front(final String window) {
        return Optional.ofNullable(floats.get(window)).map(PanelStrip::front).map(v -> v.panel().id());
    }

    public EditorPanel panel(final PanelId id) {
        return panels.get(id);
    }

    public List<EditorPanel> panels() {
        return new ArrayList<>(panels.values());
    }

    /** Selects the tab {@code delta} places on, around: in the focused panel's floating window, else the main tabs. */
    public void selectRelative(final int delta) {
        final EditorPanel focused = focused();
        final PanelStrip holding = focused == null ? null : holder(focused);
        final JTabbedPane pane = holding == null || holding == side ? tabs : holding.pane();
        final int n = pane.getTabCount();
        if (n > 0) {
            pane.setSelectedIndex(Math.floorMod(pane.getSelectedIndex() + delta, n));
        }
    }

    public void render(final AppState s) {
        shown = s;
        rendering = true;
        try {
            cards.forgetTopicsOfNewConversations(s);
            final List<PanelId> ids = s.panels().stream().map(PanelState::id).toList();
            removeGone(s, ids);
            // a menu's close is done once none of its tabs is open: its one notice now
            menu.closed(ids);
            final boolean movedIn = placePanels(s);
            dropEmptyFloats();
            bringFocusedForward(s, movedIn);
            // a tab added, moved or removed above may have brought another panel forward
            main.renderFront();
            if (side != null) {
                side.renderFront();
            }
            floats.values().forEach(PanelStrip::renderFront);
            marks.spinWhileWorking();
            cards.placeCard();
            // the card shown follows its session: status, context, model; it closes when its panel or session is gone
            cards.followShown();
        } finally {
            rendering = false;
        }
    }

    /** The menu of the main tab at {@code index}; see {@link #tabMenu(JTabbedPane, int)}. */
    @TestOnly
    JPopupMenu tabMenu(final int index) {
        return tabMenu(tabs, index);
    }

    /**
     * The menu of the panel's tab at {@code index} of {@code strip}: close it, the strip's other panels, or those to
     * its right or its left, in the order shown; then its move to a floating window of its own and to the other strip,
     * once there is a partition, or back to the main window. The tabs each item closes are taken as the menu opens, so
     * a tab that closes while it is open changes nothing. The last panel of the main tabs does not move: the main tabs
     * keep one.
     */
    JPopupMenu tabMenu(final JTabbedPane strip, final int index) {
        return menu.menu(strip, index, side == null ? null : side.pane(), id -> closer.accept(id), this::closeTabs,
                floater, floats.values().stream().anyMatch(f -> f.pane() == strip));
    }

    /**
     * Closes {@code ids} with {@code keep} in front, as their close buttons would, but without asking: a tab waiting
     * for the user stays, so no question is hidden, and so does a tab whose shell runs a program, which closing would
     * end. One notice, once the tabs are gone, says how many closed and what stayed, in place of a notice per tab.
     */
    void closeTabs(final PanelId keep, final List<PanelId> ids) {
        menu.close(keep, ids, panels::containsKey, marks::status, runsProgram);
    }

    /**
     * A panel's file changed outside comando (another editor, Claude's Edit tool): the panel shows the new text,
     * unless it has edits not yet saved, whose save keeps the outside version next to the file.
     */
    void takeOutside(final PanelTexts.Outside change) {
        outside.takeOutside(change);
    }

    /**
     * A panel's file was deleted outside comando: the panel, open or closed, is removed, and leaves nothing for ⌘⇧T;
     * unless edits were typed since the store saw it gone, whose save writes the file again.
     */
    void closeDeleted(final PanelTexts.Deleted deleted) {
        outside.closeDeleted(deleted);
    }

    /**
     * Shows the card of the tab at {@code index}, replacing any card shown; and reads the panel's topic when it has
     * none yet or what it is read from changed. Not over the tab's close button, whose own tooltip shows there: the
     * look puts it on the tab while the pointer is over the button.
     */
    void showCard(final int index) {
        cards.showCard(index);
    }

    /** {@code session}'s card under {@code row}, or beside the rows from {@code beside} when it is not negative. */
    void showSessionCard(final String session, final JComponent over, final Rectangle row, final int beside) {
        cards.showSessionCard(session, over, row, beside);
    }

    /** The panel whose card shows, null when none or a headless session's; for tests. */
    PanelId cardShown() {
        return cards.cardShown();
    }

    TabCard card() {
        return cards.card();
    }

    /** Whether a card waits for the pointer to rest; for tests. */
    boolean hoverWaiting() {
        return cards.hoverWaiting();
    }

    /** The status each open tab shows, by panel; for tests. */
    Map<PanelId, TabStatus> statuses() {
        return marks.statuses();
    }

    boolean spinning() {
        return marks.spinning();
    }

    /** For tests: whether a working tab wants the spinner turned, shown or not. */
    boolean spinWanted() {
        return marks.spinWanted();
    }

    /** The tab's title: plain and clipped; the icon alone carries the status. */
    static String title(final PanelState p) {
        return Plain.text(Clip.keepStart(p.title(), TITLE_CHARS));
    }

    private static MovableTabs named(final MovableTabs tabs, final String name) {
        tabs.setName(name);
        return tabs;
    }

    /** Removes the panels not in {@code ids}, each remembered for a reopen and told in a notice as it closed. */
    private void removeGone(final AppState s, final List<PanelId> ids) {
        for (final PanelId id : new ArrayList<>(panels.keySet())) {
            if (!ids.contains(id)) {
                final EditorPanel gone = panels.remove(id);
                final PanelState was = gone.panel();
                final String deletedFile = outside.takeDeleted(id);
                // the preview tab is a passing look at a file: not reopened, so not in the closed list
                final boolean kept = !was.preview() && s.closedPanel(id).isPresent();
                final boolean document = !was.preview() && was.document();
                if (deletedFile == null && (kept || document)) {
                    closed.addFirst(new ClosedPanel(id, was.title(), was.document(), texts.file(id).orElse(null),
                            was.side()));
                    while (closed.size() > CLOSED_KEPT) {
                        closed.removeLast();
                    }
                }
                marks.forget(id);
                cards.forget(id);
                final PanelStrip strip = holder(gone);
                if (strip != null) {
                    strip.pane().remove(gone);
                }
                gone.editor().unmount();
                if (deletedFile != null) {
                    intents.dispatch(new Intent.Notify(Notice.Level.INFO,
                            "Removed " + was.title() + ": " + deletedFile
                            + " was deleted outside comando", false));
                } else if (menu.closing(id)) {
                    // a menu's close says it once, below
                } else if (kept) {
                    intents.dispatch(new Intent.Notify(Notice.Level.INFO, "Closed " + was.title()
                            + KeyText.of("; ⌘⇧T or the Sessions tab reopens it"), false));
                } else if (document) {
                    intents.dispatch(new Intent.Notify(Notice.Level.INFO,
                            "Closed " + was.title() + KeyText.of(" — ⌘⇧T reopens it"), false));
                }
            }
        }
    }

    /**
     * Adds new panels at their position in their strip, the main tabs, the partition's or a floating window's, and
     * updates titles and bindings; a panel whose strip changed moves to it, the same component with its state. Whether
     * one came into the partition.
     */
    private boolean placePanels(final AppState s) {
        // first out of the strips they leave: a tab still there would shift the others, whose reinsertion moves the
        // strip's front
        for (final PanelState p : s.panels()) {
            final EditorPanel view = panels.get(p.id());
            final PanelStrip was = view == null ? null : holder(view);
            if (was != null && was != stripOf(p)) {
                was.pane().remove(view);
            }
        }
        final Map<PanelStrip, Integer> placed = new HashMap<>();
        boolean movedIn = false;
        for (final PanelState p : s.panels()) {
            final PanelStrip strip = stripOf(p);
            final int i = placed.merge(strip, 1, Integer::sum) - 1;
            EditorPanel view = panels.get(p.id());
            if (view == null) {
                view = new EditorPanel(p, intents, schemas);
                view.editor().load(texts.load(p.id()));
                view.outline(outlineWanted, on -> {
                    outlineWanted = on;
                    outlineKept.accept(on);
                });
                final PanelId id = p.id();
                view.editor().onChange(text -> texts.changed(id, text));
                view.onLocate((f, session) -> locator.accept(f, session));
                // a page shown again after an edit renders the saved file, not the last auto-save
                view.onSaveNow(texts::saveNow);
                view.onOpenFile((f, heading) -> {
                    if (heading != null) {
                        headingWhenOpen(f, heading);
                    }
                    opener.accept(f);
                });
                panels.put(p.id(), view);
                strip.insert(title(p), view, i);
                movedIn |= strip == side;
            } else if (strip.pane().indexOfComponent(view) != i) {
                final PanelStrip was = holder(view);
                final Component front = strip.pane().getSelectedComponent();
                if (was != null) {
                    was.pane().remove(view);
                }
                strip.insert(title(p), view, i);
                if (front != null) {
                    strip.pane().setSelectedComponent(front); // taken out and put in again, it is still the front
                }
                // a tab put in again has the strip's colour: its grey, if any, is set again below
                marks.reinserted(p.id());
                movedIn |= strip == side && was != side;
            }
            refreshTab(p, s, view);
            final Path file = texts.file(p.id()).orElse(null);
            view.file(file, texts.document(p.id()));
            asks.takeFile(file, view);
            if (strip.front() == view || p.id().equals(s.focused())) {
                view.render(p, s);
            } else {
                view.hold(p, s);
            }
            asks.runWhenShown(p.id(), view);
        }
        return movedIn;
    }

    /**
     * Shows the focused panel in the strip that holds it; in the partition only when the focus or the panel moved
     * there, so a view the user brought forward over it stays. The focus a floating window left as its last panel
     * closed goes to the main tab in front, which the state does not know, not to the tab it names.
     */
    private void bringFocusedForward(final AppState s, final boolean movedIn) {
        final EditorPanel focused = panels.get(s.focused());
        final PanelStrip holding = focused == null ? null : holder(focused);
        final boolean floatClosed = floatedBefore && !panels.containsKey(focusedBefore);
        final boolean focusMoved = !s.focused().equals(focusedBefore);
        focusedBefore = s.focused();
        floatedBefore = !s.focusedPanel().window().isEmpty();
        if (floatClosed && holding == main && main.front() != focused) {
            intents.dispatch(new Intent.FocusPanel(main.front().panel().id()));
        } else if (holding != null && (holding != side || movedIn || focusMoved)) {
            holding.bringForward(focused);
        }
    }

    /** Gives a strip of the main tabs' kind its look, its frame and the tabs' drag. */
    private void dress(final MovableTabs pane) {
        TabLook.apply(pane);
        // the region's frame under the console style; none, and no room, under the plain one (record 151)
        pane.setBorder(new BracketBorder());
        // a dragged tab moves its panel to where the tab it lands on sits among all panels, those of other strips
        // included; the render that follows puts the tabs in the state's order
        pane.onMove((from, to) -> intents.dispatch(new Intent.MovePanel(
                ((EditorPanel) pane.getComponentAt(from)).panel().id(), listIndex(pane, to))));
    }

    /** The strip the state puts {@code p} in; a floating window's is made with its first panel. */
    private PanelStrip stripOf(final PanelState p) {
        if (!p.window().isEmpty()) {
            return floats.computeIfAbsent(p.window(), _ -> {
                final MovableTabs pane = named(new MovableTabs(), "float-tabs");
                dress(pane);
                marks.add(pane);
                return new PanelStrip(pane, intents, strips);
            });
        }
        return p.side() && side != null ? side : main;
    }

    /** Forgets the floating windows whose last tab closed or moved away. */
    private void dropEmptyFloats() {
        floats.values().removeIf(strip -> {
            final boolean empty = strip.pane().getTabCount() == 0;
            if (empty) {
                marks.drop(strip.pane());
            }
            return empty;
        });
    }

    /** Where among all panels {@code pane}'s tab at {@code tab} sits: other strips' take places in that order too. */
    private int listIndex(final JTabbedPane pane, final int tab) {
        final int n = pane.getTabCount();
        if (shown == null || n == 0 || !(pane.getComponentAt(Math.clamp(tab, 0, n - 1)) instanceof EditorPanel at)) {
            return tab;
        }
        final List<PanelId> ids = shown.panels().stream().map(PanelState::id).toList();
        return ids.indexOf(at.panel().id());
    }

    /** The strip whose tab holds {@code view}: the main tabs, the partition's or a floating window's; else null. */
    private PanelStrip holder(final EditorPanel view) {
        if (main.holds(view)) {
            return main;
        }
        if (side != null && side.holds(view)) {
            return side;
        }
        return floats.values().stream().filter(f -> f.holds(view)).findFirst().orElse(null);
    }

    /** The tab's status, icon, title mark and tooltip for {@code p} in {@code s}; the card follows a new tooltip. */
    private void refreshTab(final PanelState p, final AppState s, final EditorPanel view) {
        if (marks.refresh(p, s, view, holder(view).pane())) {
            cards.updateCardOf(p.id().value());
        }
    }

    /**
     * A tab as it closed: a panel of comando's own by its id, a document by its file; {@code side} when it closed in
     * the right-hand partition, where it reopens (record 141).
     */
    public record ClosedPanel(PanelId id, String title, boolean document, Path file, boolean side) {
    }

    /** What the strips ask of the workspace; a press or a choice of the user's, never a render. */
    private final class Strips implements PanelStrip.Owner {

        @Override
        public AppState shown() {
            return shown;
        }

        @Override
        public boolean rendering() {
            return rendering;
        }

        @Override
        public void close(final PanelId panel) {
            closer.accept(panel);
        }

        @Override
        public void cameForward(final PanelStrip strip) {
            final EditorPanel front = strip.front();
            if (strip != side && front != null) {
                intents.dispatch(new Intent.FocusPanel(front.panel().id()));
            }
        }

        @Override
        public JPopupMenu menu(final JTabbedPane strip, final int index) {
            return tabMenu(strip, index);
        }

        @Override
        public void rename(final EditorPanel panel) {
            Workspace.this.rename(panel);
        }
    }
}
