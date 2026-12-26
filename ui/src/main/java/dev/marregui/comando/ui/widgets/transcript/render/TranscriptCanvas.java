package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import javax.swing.AbstractAction;
import javax.swing.JComponent;
import javax.swing.JViewport;
import javax.swing.KeyStroke;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;
import javax.swing.ToolTipManager;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.kit.async.ShownTimer;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * The transcript painted directly: one {@link Item} per block, the whole conversation. Only a window of pixels around
 * the view is laid out, once per width and style and again when its block changes; an item far from the view lets its
 * layout go and keeps its height. Painting visits only the items that intersect the clip. Find, select-all and copy
 * read the blocks' text and lay out nothing ({@link Item#findTexts}). Text can
 * be selected across blocks with the mouse and copied; links open through a callback; tool cards, thinking,
 * notes and hook groups open and close with a click on their header. A turn that ended with a report folds what it did
 * before the report to one row, which opens and closes the same way.
 */
public final class TranscriptCanvas extends JComponent implements Scrollable, Marks {

    /** The scheme of a sub-agent card's header link to its stored conversation: {@code subagent:<toolUseId>}. */
    public static final String SUBAGENT_SCHEME = "subagent:";

    /** How long a sub-agent launched into the background counts as working before the session lists it. */
    static final long LAUNCH_GRACE_MILLIS = 10_000;

    /** The left margin of every top-level item. */
    static final int PAD_X = Theme.PAD * 2;

    private final List<Item> items = new ArrayList<>();
    /**
     * The item of each block, by transcript index; a gap holds null. A list, not a map by boxed index: the widget asks
     * for every block on each render, and boxing an index past 127 allocated per block per render (run 8, 2026-11-03:
     * up to 766 MB an hour, a quarter of comando's allocation, growing with the transcript).
     */
    private final List<Item> byIndex = new ArrayList<>();
    /** The card, hook group or turn's steps each nested item sits in. */
    private final Map<Item, Item> parentOf = new IdentityHashMap<>();
    /** Repaints running cards' elapsed time once a second while one runs and the canvas is on screen. */
    private final ShownTimer ticker = new ShownTimer(this, 1000, this::tick);
    /** The cards by id, what they run, and the approvals that hold them up. */
    private final AgentTracker agents =
            new AgentTracker(this::nowMillis, parentOf::get, this::runningChanged, this::repaint);
    private final Consumer<String> links;
    private final Consumer<String> clipboard;
    /** Find: its matches, the current one, and the items it opened. */
    private final Finder finder = new Finder(new FindHost());
    /** Where the items sit: laid out near the view, estimated far from it. */
    private final LazyLayout layout = new LazyLayout(this, items, new LayoutHost());
    private final TextSelection selection = new TextSelection(items, parentOf, layout, finder);
    private final StepFolding folding = new StepFolding(items, parentOf, layout, selection, finder, this::restructured);

    /** How many indexes hold an item. */
    private int held;
    private LongSupplier clock = System::currentTimeMillis;
    /** Counts changes of blocks, folds and style: a find's matches counted before the last one are counted again. */
    private long version;
    private Style style;
    /** Whether {@link #style} is to be made again for the zoom and tint before it is read. */
    private boolean styleStale = true;
    private int zoom;
    /**
     * The top-level item being painted, -1 outside a paint: the item whose boxes {@link #selection(TextBox)} asks
     * about.
     */
    private int painting = -1;
    private String pressedLink;
    /** The clicks of the press on {@link #pressedLink}: a double click follows a link, as everywhere in comando. */
    private int pressedClicks;
    /** Stops hearing the tint chosen; set while the canvas is in a window. */
    private Runnable stopHearingTint;

    public TranscriptCanvas(final Consumer<String> links) {
        this(links, TranscriptCanvas::copyText);
    }

    TranscriptCanvas(final Consumer<String> links, final Consumer<String> clipboard) {
        this.links = links;
        this.clipboard = clipboard;
        setFocusable(true);
        setOpaque(false);
        final MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                pressed(e);
            }

            @Override
            public void mouseDragged(final MouseEvent e) {
                dragged(e);
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                released();
            }

            @Override
            public void mouseMoved(final MouseEvent e) {
                moved(e);
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        // no text of its own: getToolTipText(MouseEvent) answers at each point, null where nothing has a tooltip
        ToolTipManager.sharedInstance().registerComponent(this);
        final int menu = Platform.menuShortcutMask();
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_C, menu), "copy-selection");
        getActionMap().put("copy-selection", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                final String s = selectionText();
                if (!s.isEmpty()) {
                    clipboard.accept(s);
                }
            }
        });
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_A, menu), "select-all");
        getActionMap().put("select-all", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                selectAll();
            }
        });
    }

    public void clear() {
        layout.clear();
        items.clear();
        byIndex.clear();
        held = 0;
        agents.clear();
        parentOf.clear();
        folding.clear();
        updateTicker();
        clearSelection();
        // another session's blocks: the next find, even with the text the find bar kept, is a new one that opens the
        // closed cards holding it
        finder.reset();
        restructured();
    }

    /**
     * Adds the block at transcript index {@code index}; a sub-agent's block goes inside its call's card, and a hook
     * note right after another joins its group.
     */
    public void append(final int index, final Block b) {
        final Item item = switch (b) {
            case Block.ToolCall call -> agents.newCard(call, index);
            case Block.Note n when n.kind() == Block.NoteKind.HOOK -> new Items.NoteItem(n, true);
            case Block.Note _, Block.UserPrompt _, Block.AssistantText _, Block.Thinking _, Block.TurnEnd _ ->
                    Items.of(b);
        };
        hold(index, item);
        if (item instanceof Items.ToolItem card) {
            agents.added(card);
        }
        final Items.ToolItem parent = b.parent().isEmpty() ? null : agents.card(b.parent());
        final List<Item> siblings = parent != null ? parent.children() : items;
        Item shown = item;
        if (item instanceof Items.NoteItem hook && hook.isHook()) {
            if (!siblings.isEmpty() && siblings.getLast() instanceof Items.HookGroupItem group) {
                group.add(hook);
                parentOf.put(hook, group);
                invalidateAncestors(parentOf.get(group));
                restructured();
                return;
            }
            final Items.HookGroupItem group = new Items.HookGroupItem(hook);
            parentOf.put(hook, group);
            shown = group;
        }
        // thinking says only that something takes time: it shows until the next item in its list takes its place
        while (!(shown instanceof Items.ThinkingItem) && !siblings.isEmpty()
                && siblings.getLast() instanceof Items.ThinkingItem thought) {
            if (parent != null) {
                parent.removeLastChild();
            } else {
                items.removeLast();
            }
            parentOf.remove(thought);
            if (selection.selects(thought)) {
                clearSelection();
            }
            thought.discard(); // it stays in byIndex for its block; its layout goes with it
        }
        if (parent != null) {
            parent.addChild(shown);
            parentOf.put(shown, parent);
            invalidateAncestors(parent);
            if (item instanceof Items.ToolItem card) {
                agents.nested(parent, card);
            }
        } else {
            items.add(shown);
            if (shown instanceof Items.TurnItem turn) {
                folding.turnEnded(turn);
            }
        }
        agents.appended();
        restructured();
    }

    /** The writer replaced the block at {@code index}. */
    public void update(final int index, final Block b) {
        final Item item = itemOf(index);
        if (item == null || item.block == b) {
            return;
        }
        item.update(b);
        invalidateAncestors(parentOf.get(item));
        if (item instanceof Items.ToolItem card) {
            agents.updated(card);
        }
        restructured();
    }

    /**
     * The session's open background tasks, from Claude Code's task list: a card whose result launched one of its
     * {@code local_agent} tasks reads as running in the background until the task leaves the list.
     */
    public void setBackgroundTasks(final List<BackgroundTask> tasks) {
        agents.setBackgroundTasks(tasks);
    }

    /** Runs when the running sub-agents change without a block change: a launch's grace ending, a task list. */
    public void onAgentsChanged(final Runnable listener) {
        agents.onAgentsChanged(listener);
    }

    /** The running top-level sub-agent cards, in the order they started. */
    public List<RunningAgent> runningAgents() {
        return agents.runningAgents();
    }

    @TestOnly
    public boolean isCardOpen(final String toolUseId) {
        final Items.ToolItem card = agents.card(toolUseId);
        return card != null && card.isOpen();
    }

    /**
     * Opens the card {@code toolUseId} and the cards around it, and scrolls its top-level item to the top of the view,
     * or the step it sits in when that item is a turn's steps; false when there is no such card.
     */
    public boolean reveal(final String toolUseId) {
        final Items.ToolItem card = agents.card(toolUseId);
        if (card == null) {
            return false;
        }
        for (Item i = card; i != null; i = parentOf.get(i)) {
            if (i.fold() != null && !i.fold().isOpen()) {
                i.toggle();
                invalidateAncestors(parentOf.get(i));
            }
        }
        Item top = card;
        Item step = card;
        while (parentOf.get(top) != null) {
            step = top;
            top = parentOf.get(top);
        }
        final int index = items.indexOf(top);
        if (index < 0) {
            return false;
        }
        restructured();
        layout.ensureLaidOut();
        int y = layout.top(index);
        if (top instanceof Items.StepsItem fold) {
            layout.layOut(index);
            y = layout.top(index) + fold.topOf(step);
        }
        if (getParent() instanceof JViewport v) {
            v.setViewSize(new Dimension(Math.max(getWidth(), 1), layout.total()));
        }
        final Rectangle visible = getVisibleRect();
        scrollRectToVisible(new Rectangle(0, y, 1, Math.max(1, visible.height)));
        repaint();
        return true;
    }

    public Block blockAt(final int index) {
        final Item item = itemOf(index);
        return item == null ? null : item.block;
    }

    public int itemCount() {
        return held;
    }

    /**
     * The approval cards that hold up this session's tool calls. A card whose {@code toolUseId} names a running
     * call marks that call; one without an id marks the last running call of its tool, by plain name or as an
     * MCP tool ({@code mcp__server__name}).
     */
    public void setWaiting(final List<Approval> approvals) {
        agents.setWaiting(approvals);
    }

    /**
     * The status a card shows beside its title ({@code running · 12 s}, the wait for an approval); empty when done or
     * unknown.
     */
    @TestOnly
    public String cardStatus(final String toolUseId) {
        final Items.ToolItem card = agents.card(toolUseId);
        return card == null ? "" : card.statusText(nowMillis());
    }

    /** Whether some card runs, so the elapsed-time repaint has work while the canvas is on screen. */
    @TestOnly
    public boolean hasRunningCards() {
        return agents.hasRunning();
    }

    @Override
    public long nowMillis() {
        return clock.getAsLong();
    }

    public void setZoom(final int steps) {
        zoom = steps;
        styleStale = true;
        layout.restructure();
        clearSelection();
        changed();
    }

    public int zoom() {
        return zoom;
    }

    /**
     * Another tint was chosen: every item is laid out and painted again in it now, as after a zoom change; the
     * selection goes, as its boxes are made again. Runs on its own while the canvas is in a window.
     */
    public void restyle() {
        setZoom(zoom);
    }

    @Override
    public void addNotify() {
        super.addNotify();
        stopHearingTint = Theme.onTint(this::restyle);
    }

    @Override
    public void removeNotify() {
        if (stopHearingTint != null) {
            stopHearingTint.run();
            stopHearingTint = null;
        }
        super.removeNotify();
    }

    /**
     * Lays out at width {@code w}. Changed items and items near the viewport are laid out now; items far from it get
     * an estimated height and the idle pass lays them out later, keeping the view where it was: after a width or style
     * change, and for blocks never laid out (a session's history when the view is rebuilt). Cost per call is bounded
     * by what is visible, not by the session length.
     */
    public void ensureLayout(final int w) {
        layout.ensureLayout(w);
    }

    /**
     * Lays out every item exactly at width {@code w}; for measurements and tests, as nothing in the window needs it.
     */
    public void layoutFully(final int w) {
        layout.layoutFully(w);
    }

    /** Runs the idle pass over the window around the view at once; for measurements and tests. */
    public void refineAll() {
        layout.refineAll();
    }

    public boolean isEstimated() {
        return layout.isEstimated();
    }

    /** Over a prompt's or a turn end's time, the whole time: its date, seconds and zone. */
    @Override
    public String getToolTipText(final MouseEvent e) {
        final int i = layout.firstAt(e.getY());
        return i < items.size() && e.getY() >= layout.top(i) && items.get(i).laidOut()
                ? items.get(i).hoverAt(e.getX() - PAD_X, e.getY() - layout.top(i)) : null;
    }

    @Override
    public Dimension getPreferredSize() {
        final int w = layout.viewportWidth();
        if (w <= 0) {
            return new Dimension(400, 100);
        }
        ensureLayout(w);
        return new Dimension(w, layout.total());
    }

    /** Asked while painting, of a box of the item being painted; outside a paint nothing, unless all selected. */
    @Override
    public int[] selection(final TextBox box) {
        return selection.range(painting, box);
    }

    @Override
    public List<int[]> finds(final TextBox box) {
        return finder.finds(box);
    }

    @Override
    public int currentFind(final TextBox box) {
        return finder.currentFind(box);
    }

    @Override
    public Component component() {
        return this;
    }

    public void clearSelection() {
        selection.clear();
    }

    /** Selects every box of the conversation, laying out none; the view and its layout stay as they are. */
    public void selectAll() {
        if (items.isEmpty()) {
            return;
        }
        selection.selectAll();
        repaint();
    }

    /**
     * The selected text; boxes are joined by newlines. Empty when nothing is selected. After select-all, the text of
     * every box as the blocks give it ({@link Item#findTexts}), so copying all lays out nothing.
     */
    public String selectionText() {
        return selection.text();
    }

    /**
     * Finds {@code text}, opening the closed items that hold it; returns the number of matches. A new text first
     * closes what the previous one opened.
     */
    public int find(final String text, final boolean forward) {
        return finder.find(text, forward);
    }

    /**
     * The next find of a new text starts where the current match begins, so typing on keeps the match under the
     * reader's eye rather than going back to the first in the transcript.
     */
    public void rewindFind() {
        finder.rewind();
    }

    /**
     * Ends the find: the items it opened close again, except those the user toggled since and the item holding the
     * current match, with the cards around it.
     */
    public void clearFind() {
        finder.clear();
    }

    /**
     * All blocks as Markdown, in order: prompts quoted, text as written, a tool call as its summary line with its
     * input and result fenced, notes in italics, each turn's duration as an italic footer; thinking stays out.
     */
    public String markdown() {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0, n = items.size(); i < n; i++) {
            final String m = items.get(i).markdown();
            if (!m.isEmpty()) {
                sb.append(m).append("\n\n");
            }
        }
        return sb.toString();
    }

    @TestOnly
    public int contentHeight() {
        return layout.total();
    }

    /**
     * The top of the nearest top-level user prompt above {@code y} ({@code forward} false) or below it, by the
     * positions as laid out now; -1 when there is none that way.
     */
    public int promptTop(final int y, final boolean forward) {
        layout.ensureLaidOut();
        int found = -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i) instanceof Items.PromptItem) {
                if (forward && layout.top(i) > y) {
                    return layout.top(i);
                }
                if (!forward && layout.top(i) < y) {
                    found = layout.top(i);
                }
            }
        }
        return found;
    }

    /** The top of the last turn's report as laid out now, -1 when that turn ended with none. */
    public int reportTop() {
        layout.ensureLaidOut();
        boolean ended = false;
        for (int i = items.size() - 1; i >= 0; i--) {
            final Item item = items.get(i);
            if (item instanceof Items.TextItem text && text.isReport()) {
                return layout.top(i);
            }
            if (ended && (item instanceof Items.TurnItem || item instanceof Items.PromptItem)) {
                return -1; // the turn before: its report is not what the last turn came to
            }
            ended |= item instanceof Items.TurnItem;
        }
        return -1;
    }

    @Override
    public Dimension getPreferredScrollableViewportSize() {
        return getPreferredSize();
    }

    @Override
    public int getScrollableUnitIncrement(final Rectangle visible, final int orientation, final int direction) {
        return 24;
    }

    @Override
    public int getScrollableBlockIncrement(final Rectangle visible, final int orientation, final int direction) {
        return Math.max(visible.height - 48, 24);
    }

    @Override
    public boolean getScrollableTracksViewportWidth() {
        return true;
    }

    @Override
    public boolean getScrollableTracksViewportHeight() {
        return false;
    }

    @Override
    protected void paintComponent(final Graphics g0) {
        // in a viewport the canvas sits at minus the view's y, and g0 was translated by it before this paint began
        final int paintedAt = getY();
        ensureLayout(getWidth());
        final Graphics2D g = (Graphics2D) g0.create();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            // the whole canvas when no clip is set
            final Rectangle clip = g.getClipBounds(new Rectangle(0, 0, getWidth(), getHeight()));
            layout.layoutVisible(clip);
            final int moved = getY() - paintedAt;
            if (moved != 0) {
                // a layout moved the view to keep the step in view in place, and g still draws where the view was:
                // the frame draws where the view is now, as the repaint the move asked for will
                g.translate(0, moved);
                clip.translate(0, -moved);
            }
            selection.ensurePlaced();
            for (int i = layout.firstAt(clip.y); i < items.size(); i++) {
                final int top = layout.top(i);
                if (top > clip.y + clip.height) {
                    break;
                }
                final Item item = items.get(i);
                if (!item.laidOut()) {
                    continue; // estimated past the visible pass; the idle pass lays it out and repaints
                }
                painting = i;
                item.paint(g, PAD_X, top, clip, this);
            }
        } finally {
            painting = -1;
            g.dispose();
        }
        layout.afterPaint(getVisibleRect());
    }

    /** The tool calls nested in the card {@code toolUseId}, at any depth; -1 when there is no such card. For tests. */
    int toolCount(final String toolUseId) {
        final Items.ToolItem card = agents.card(toolUseId);
        return card == null ? -1 : card.toolCount();
    }

    /** The latest tool call nested in the card {@code toolUseId}, as its status shows it. For tests. */
    String lastTool(final String toolUseId) {
        final Items.ToolItem card = agents.card(toolUseId);
        return card == null ? "" : card.lastTool();
    }

    /**
     * The top of the top-level item holding the card {@code toolUseId}; -1 when there is none or it has no position.
     * For tests.
     */
    int topOf(final String toolUseId) {
        Item item = agents.card(toolUseId);
        if (item == null) {
            return -1;
        }
        while (parentOf.get(item) != null) {
            item = parentOf.get(item);
        }
        return layout.topOrNone(items.indexOf(item));
    }

    /**
     * The link at {@code (x, y)}, in a card's header or in its text, as a double click there follows; null when none;
     * for tests.
     */
    String linkAt(final int x, final int y) {
        final int i = layout.firstAt(y);
        if (i < items.size() && y >= layout.top(i) && items.get(i).laidOut()) {
            final String header = items.get(i).headerLinkAt(x - PAD_X, y - layout.top(i));
            if (header != null) {
                return header;
            }
        }
        final int k = selection.boxAt(x, y, false);
        if (k < 0) {
            return null;
        }
        final Placed p = selection.placedAt(k);
        return !p.contains(x, y) ? null : p.box().linkAt(x - p.x(), y - p.y());
    }

    /** The item of the block at {@code index}; for tests. */
    @TestOnly
    Item itemAt(final int index) {
        return itemOf(index);
    }

    /** The top-level items in order; for tests. */
    @TestOnly
    List<Item> topLevel() {
        return Collections.unmodifiableList(items);
    }

    /** For tests: whether the elapsed-time repaint runs. */
    @TestOnly
    boolean ticking() {
        return ticker.running();
    }

    /** For tests: the clock running cards are timed by. */
    void clock(final LongSupplier millis) {
        clock = millis;
    }

    /** Whether the idle pass is scheduled to run; for tests. */
    boolean refining() {
        return layout.refining();
    }

    /** The find's matches as {@code [top-level item, box within it, offset]}, in reading order; for tests. */
    @TestOnly
    List<int[]> findMatches() {
        return finder.matches();
    }

    /** The top of the current match in the canvas, -1 when there is none; for tests. */
    int currentMatchY() {
        return finder.currentMatchY();
    }

    /** The top of the top-level item {@code item} as laid out now, -1 when it is not one; for tests. */
    int topOf(final Item item) {
        return layout.topOrNone(items.indexOf(item));
    }

    private static void copyText(final String text) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
    }

    private Item itemOf(final int index) {
        return index >= 0 && index < byIndex.size() ? byIndex.get(index) : null;
    }

    private void hold(final int index, final Item item) {
        while (byIndex.size() < index) {
            byIndex.add(null);
        }
        if (index == byIndex.size()) {
            byIndex.add(item);
            held++;
        } else if (byIndex.set(index, item) == null) {
            held++;
        }
    }

    private void updateTicker() {
        ticker.want(agents.hasRunning());
    }

    private void runningChanged(final Items.ToolItem card) {
        updateTicker();
        folding.runningChanged(card);
    }

    private void tick() {
        if (!agents.hasRunning()) {
            return;
        }
        agents.tick();
        repaint();
    }

    private void invalidateAncestors(Item p) {
        for (; p != null; p = parentOf.get(p)) {
            p.invalidate();
        }
    }

    private void changed() {
        version++;
        selection.unplace();
        revalidate();
        repaint();
    }

    /** Blocks or folds changed: what they touch lays out again. */
    private void restructured() {
        layout.restructure();
        changed();
    }

    private Style style() {
        if (styleStale) {
            style = Style.of(zoom);
            styleStale = false;
        }
        return style;
    }

    private void pressed(final MouseEvent e) {
        requestFocusInWindow();
        if (!SwingUtilities.isLeftMouseButton(e)) {
            return;
        }
        final int i = layout.firstAt(e.getY());
        if (i < items.size() && e.getY() >= layout.top(i) && items.get(i).laidOut()) {
            final Items.NoteItem note = diagnosticsAt(i, e);
            if (note != null) {
                clearSelection();
                clipboard.accept(note.diagnosticsText());
                repaint();
                return;
            }
            final String link = items.get(i).headerLinkAt(e.getX() - PAD_X, e.getY() - layout.top(i));
            if (link != null) {
                // followed on the double click's release, as a link in text is
                clearSelection();
                pressedLink = link;
                pressedClicks = e.getClickCount();
                repaint();
                return;
            }
            final Item toggle = items.get(i).toggleAt(e.getX() - PAD_X, e.getY() - layout.top(i));
            if (toggle != null && toggle.toggle()) {
                invalidateAncestors(parentOf.get(toggle));
                restructured();
                return;
            }
        }
        final int k = selection.boxAt(e.getX(), e.getY(), true);
        pressedLink = null;
        if (k < 0) {
            clearSelection();
            repaint();
            return;
        }
        final Placed p = selection.placedAt(k);
        pressedLink = p.contains(e.getX(), e.getY()) ? p.box().linkAt(e.getX() - p.x(), e.getY() - p.y()) : null;
        pressedClicks = e.getClickCount();
        selection.endAll(); // whatever this press selects replaces select-all
        if (e.getClickCount() == 2 && pressedLink != null) {
            // a link's double click follows it (record 94): no word to select
            clearSelection();
        } else if (e.getClickCount() == 2) {
            selection.selectWord(k, p.box().indexAt(e.getX() - p.x(), e.getY() - p.y()));
        } else if (e.isShiftDown() && selection.started()) {
            selection.extend(k, p.box().indexAt(e.getX() - p.x(), e.getY() - p.y()));
        } else {
            selection.start(k, p.box().indexAt(e.getX() - p.x(), e.getY() - p.y()));
        }
        repaint();
    }

    private void dragged(final MouseEvent e) {
        if (!selection.started()) {
            return;
        }
        final int k = selection.boxAt(e.getX(), e.getY(), true);
        if (k >= 0) {
            final Placed p = selection.placedAt(k);
            selection.extend(k, p.box().indexAt(e.getX() - p.x(), e.getY() - p.y()));
            pressedLink = null;
            repaint();
        }
        scrollRectToVisible(new Rectangle(e.getX(), e.getY(), 1, 1));
    }

    private void released() {
        if (pressedLink != null && pressedClicks == 2 && selection.collapsed()) {
            final String href = pressedLink;
            pressedLink = null;
            links.accept(href);
        }
    }

    private Items.NoteItem diagnosticsAt(final int index, final MouseEvent e) {
        return items.get(index) instanceof Items.NoteItem note
                && note.copyDiagnosticsAt(e.getX() - PAD_X, e.getY() - layout.top(index)) ? note : null;
    }

    private void moved(final MouseEvent e) {
        final int i = layout.firstAt(e.getY());
        if (i < items.size() && e.getY() >= layout.top(i) && items.get(i).laidOut()
                && (diagnosticsAt(i, e) != null
                || items.get(i).toggleAt(e.getX() - PAD_X, e.getY() - layout.top(i)) != null)) {
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            return;
        }
        final int k = selection.boxAt(e.getX(), e.getY(), false);
        if (k < 0) {
            setCursor(Cursor.getDefaultCursor());
            return;
        }
        final Placed p = selection.placedAt(k);
        if (p.box().linkAt(e.getX() - p.x(), e.getY() - p.y()) != null) {
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        } else {
            setCursor(Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR));
        }
    }

    /**
     * A running top-level sub-agent: its card's tool-use id, its description, when the canvas first saw it running, and
     * the id of its background task when it was launched into the background (else empty).
     */
    public record RunningAgent(String toolUseId, String description, long startedMillis, String agentId) {
    }

    /** What a find needs from the canvas. */
    private final class FindHost implements Finder.Host {

        @Override
        public List<Item> items() {
            return items;
        }

        @Override
        public Item parentOf(final Item item) {
            return parentOf.get(item);
        }

        /**
         * Lays out the item alone if it is not, at the width the rest has; the window around the view stays as it is.
         */
        @Override
        public List<Placed> place(final int index) {
            layout.ensureLaidOut();
            layout.layOut(index);
            final List<Placed> out = new ArrayList<>();
            items.get(index).collect(PAD_X, layout.top(index), out);
            return out;
        }

        @Override
        public long version() {
            return version;
        }

        @Override
        public void foldChanged(final Item item) {
            item.foldChanged();
            invalidateAncestors(parentOf.get(item));
            layout.restructure();
        }

        @Override
        public void structureChanged() {
            restructured();
        }

        @Override
        public void scrollTo(final int y) {
            final int total = layout.total();
            if (getParent() instanceof JViewport v && getHeight() != total) {
                v.setViewSize(new Dimension(Math.max(getWidth(), 1), total)); // a match past the old size is reachable
            }
            final Rectangle visible = getVisibleRect();
            scrollRectToVisible(new Rectangle(0, Math.max(0, y - visible.height / 3), 1, visible.height / 2));
        }

        @Override
        public void repaint() {
            TranscriptCanvas.this.repaint();
        }
    }

    /** What the layout needs from the canvas. */
    private final class LayoutHost implements LazyLayout.Host {

        @Override
        public Style style() {
            return TranscriptCanvas.this.style();
        }

        @Override
        public void unplace() {
            selection.unplace();
        }

        @Override
        public void released() {
            // the placed boxes, the selection's places among them and the find's marks name boxes: they go until the
            // next paint places again
            selection.unplace();
            finder.startPlacing();
        }

        @Override
        public boolean selects(final Item item) {
            return selection.selects(item);
        }
    }
}
