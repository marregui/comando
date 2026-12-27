package dev.marregui.comando.ui.widgets.approval;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.Scrollable;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.PermissionRules;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.contract.Widget;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.ShownTimer;
import dev.marregui.comando.ui.kit.format.Json;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.overlay.Overlay;
import dev.marregui.comando.ui.kit.text.Editors;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.FocusRing;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * Every pending approval of every session as a card. The keys act while the focus is anywhere in a card: Enter or A
 * gives the primary answer, S allows for the session, L twice always allows (only where the rule may be saved; edits
 * and MCP tools are allowed for the session only), D or Escape denies (with the note, if typed), Up and Down move
 * between cards. In a text field of the card the letters type; Enter in the note denies with the note when it holds
 * text and gives the primary answer when it is empty, the menu key with Enter denies with the note, Escape returns to
 * the card. A question's Other answer is a plain text box in the editors' font ({@link Editors#plain}), 120 characters
 * wide: Enter starts a line, no key in it answers (the Answer button does), Escape returns to the card; it holds
 * nothing once the card is answered. Questions show their options with descriptions; a plan shows rendered; an edit
 * shows its diff; a Write shows the file's text and its line count, as the transcript's card does.
 *
 * <p>One queue for the window, in two groups (record 131): this session's cards, the focused panel's session's, under
 * its name, first; then the other sessions' cards under each session's name, the session with the oldest card first.
 * Within a group the oldest comes first. Up and Down follow that order.</p>
 *
 * <p>Each time the inbox comes forward ({@link #shown}) it shows its top, this session's oldest request first, unless
 * the keyboard is in a card. A request arriving while it is in front moves nothing.</p>
 *
 * <p>When the card that holds the keyboard leaves because the user answered it here, the keyboard moves to the
 * card that took its place. When it leaves for any other reason (withdrawn by Claude Code, its session ended), the
 * keyboard goes to the inbox itself, which has no answer keys: what the user was typing answers nothing.</p>
 */
public final class ApprovalInbox implements Widget<ApprovalInbox.Queue> {

    /** How long a first L waits for the second. Chosen, not measured: time to read the rule the card then shows. */
    static final long CONFIRM_MILLIS = 3_000;
    /** How often the ages are read again. Chosen, not measured: they are shown in minutes, so half of one is off. */
    private static final int AGE_TICK_MILLIS = 30_000;
    /** The length of a command's description in a card's head, as long as the summary that stands in for it. */
    private static final int TITLE_CHARS = 160;
    private static final String EMPTY = "No approvals waiting. Permission requests from every session arrive here.";

    private final WidgetContext context;
    /** The time the ages are read at, in milliseconds since the epoch. */
    private final LongSupplier clock;
    /** The monotonic time, in nanoseconds, the wait for a second L is measured on. */
    private final LongSupplier nanos;
    private final Focus focus;
    private final BiFunction<String, Function<String, String>, PermissionRules.Rules> ruleSource;
    private final JPanel list = new ListPanel();
    private final JScrollPane scroll = new JScrollPane(list);
    private final Overlay overlay = new Overlay(scroll);
    private final Map<Long, ApprovalCard> cards = new LinkedHashMap<>();
    /** The cards in view order: this session's, the other sessions', each group oldest first. */
    private final List<ApprovalCard> order = new ArrayList<>();
    /** The session names over the groups, by group and name, kept while their group is shown. */
    private final Map<String, JLabel> names = new LinkedHashMap<>();
    private final JLabel thisSession = section("This session");
    private final JLabel otherSessions = section("Other sessions");
    /** The approvals the user answered in this inbox whose cards are still shown. */
    private final Set<Long> answered = new HashSet<>();
    private final ShownTimer ages = new ShownTimer(overlay, AGE_TICK_MILLIS, this::tick);

    public ApprovalInbox(final WidgetContext context) {
        this(context, System::currentTimeMillis, System::nanoTime, Focus.WINDOW, PermissionRules::rules);
    }

    ApprovalInbox(final WidgetContext context, final LongSupplier clock, final Focus focus) {
        this(context, clock, focus, PermissionRules::rules);
    }

    ApprovalInbox(final WidgetContext context, final LongSupplier clock, final Focus focus,
                  final BiFunction<String, Function<String, String>, PermissionRules.Rules> ruleSource) {
        this(context, clock, System::nanoTime, focus, ruleSource);
    }

    ApprovalInbox(final WidgetContext context, final LongSupplier clock, final LongSupplier nanos,
                  final Focus focus,
                  final BiFunction<String, Function<String, String>, PermissionRules.Rules> ruleSource) {
        this.context = context;
        this.clock = clock;
        this.nanos = nanos;
        this.focus = focus;
        this.ruleSource = ruleSource;
        list.setName("inbox");
        // where the keyboard goes when the card holding it is withdrawn: no answer keys here
        list.setFocusable(true);
        list.setLayout(new BoxLayout(list, BoxLayout.Y_AXIS));
        list.setBorder(BorderFactory.createEmptyBorder(Theme.PAD, Theme.PAD, Theme.PAD, Theme.PAD));
        FocusRing.install(scroll);
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        overlay.showEmpty(EMPTY);
    }

    @Override
    public JComponent component() {
        return overlay;
    }

    @Override
    public void render(final Queue queue) {
        final List<ApprovalCard> before = new ArrayList<>(order);
        final Set<Long> answeredHere = new HashSet<>(answered);
        final ApprovalCard holding = cardOf(focus.owner());
        final Set<Long> ids = new HashSet<>();
        for (final Approval a : queue.approvals()) {
            ids.add(a.id());
            cards.computeIfAbsent(a.id(), _ -> new ApprovalCard(a, this, ruleSource));
        }
        cards.values().removeIf(c -> !ids.contains(c.approval().id()));
        answered.retainAll(ids);
        lay(queue);
        if (cards.isEmpty()) {
            overlay.showEmpty(EMPTY);
        } else {
            overlay.showContent();
        }
        ages.want(!cards.isEmpty());
        list.revalidate();
        list.repaint();
        if (holding != null && !cards.containsValue(holding)) {
            if (answeredHere.contains(holding.approval().id())) {
                final ApprovalCard next = successor(before, holding);
                if (next != null) {
                    focus.request(next);
                }
            } else {
                // withdrawn while the user worked in it: the next key must not answer a card the user never looked at
                focus.request(list);
            }
        }
    }

    @Override
    public void unmount() {
        ages.stop();
    }

    /**
     * The inbox came forward: it shows its top, so the first request is the first thing read; again once the cards are
     * laid out, as a card's text, set as it is built, can scroll its viewport. Nothing moves while the keyboard is in a
     * card: the user is answering it.
     */
    public void shown() {
        if (holdsFocus()) {
            return;
        }
        toTop();
        Edt.later(() -> {
            if (!holdsFocus()) {
                toTop();
            }
        });
    }

    /**
     * Moves the keyboard focus to the first card: this session's oldest, else the oldest of the session next in line.
     */
    public void focusFirst() {
        if (!order.isEmpty()) {
            focus.request(order.getFirst());
        }
    }

    /** Whether the keyboard focus is inside a card, where the card's keys take precedence over window-wide ones. */
    public boolean holdsFocus() {
        return cardOf(focus.owner()) != null;
    }

    /** The scroll position, for tests. */
    @TestOnly
    int scrollTop() {
        return scroll.getViewport().getViewPosition().y;
    }

    /** Refreshes each card's age. */
    void tick() {
        final long nowMillis = clock.getAsLong();
        for (final ApprovalCard c : cards.values()) {
            c.tick(nowMillis);
        }
    }

    @TestOnly
    boolean ticking() {
        return ages.running();
    }

    /** For tests: whether waiting cards want their ages ticked, shown or not. */
    @TestOnly
    boolean ageWanted() {
        return ages.wanted();
    }

    void neighbour(final ApprovalCard from, final int step) {
        final int i = order.indexOf(from) + step;
        if (i >= 0 && i < order.size()) {
            focus.request(order.get(i));
        }
    }

    void answer(final Approval a, final ApprovalDecision d) {
        answered.add(a.id());
        context.intents().dispatch(new Intent.ApprovalAnswered(a.id(), d));
    }

    /** The time by the inbox's clock, in milliseconds since the epoch. */
    long nowMillis() {
        return clock.getAsLong();
    }

    /** The monotonic time, in nanoseconds: only the difference of two readings means anything. */
    long nowNanos() {
        return nanos.getAsLong();
    }

    /** Moves the keyboard to {@code card}. */
    void focusOn(final ApprovalCard card) {
        focus.request(card);
    }

    /**
     * When the request was asked and how long ago: "asked 13:25 · now", "asked 13:25 · 2 min ago"; empty when unknown.
     */
    static String age(final long createdMillis, final long nowMillis) {
        final String ago = Labels.ago(createdMillis, nowMillis);
        if (ago.isEmpty()) {
            return ago;
        }
        return "asked " + Labels.startedAt(createdMillis, nowMillis, ZoneId.systemDefault()) + " · "
                + (ago.equals("now") ? ago : ago + " ago");
    }

    static String title(final Approval a) {
        return switch (a.kind()) {
            case QUESTION -> "asks";
            case PLAN -> "presents a plan";
            case SQL_WRITE -> {
                // the connection the statement would change is part of the question, not only of the status bar
                final String connection = Json.parse(a.inputJson()).path("connection").asString("");
                yield connection.isEmpty() ? "wants to run a statement" : "wants to run a statement on " + connection;
            }
            case CONNECTION -> "wants to change connection " + a.summary();
            case TERMINAL -> "wants to type into the Terminal of " + a.summary();
            case TOOL -> toolTitle(a, Json.parse(a.inputJson()));
        };
    }

    /** {@code items} by session, each oldest first as given, the session with the oldest item first. */
    private static <T> Map<String, List<T>> bySession(
            final List<T> items,
            final Function<T, String> session,
            final ToLongFunction<T> created
    ) {
        final Map<String, List<T>> groups = new LinkedHashMap<>();
        for (final T t : items) {
            groups.computeIfAbsent(session.apply(t), _ -> new ArrayList<>()).add(t);
        }
        final List<Map.Entry<String, List<T>>> sorted = new ArrayList<>(groups.entrySet());
        sorted.sort(
                Comparator.comparingLong(e -> e.getValue().stream().mapToLong(created).min().orElse(Long.MAX_VALUE)));
        final Map<String, List<T>> out = new LinkedHashMap<>();
        for (final Map.Entry<String, List<T>> e : sorted) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** A group's header, as the sidebar's and the folder tabs'. */
    private static JLabel section(final String text) {
        final JLabel l = SidebarLook.header(text);
        l.setName("section");
        l.setBorder(BorderFactory.createEmptyBorder(Theme.SPACE_M, 0, Theme.SPACE_XS, 0));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    /** What the tool call {@code a} wants, each thing said once: a file by its path, a command by itself. */
    private static String toolTitle(final Approval a, final JsonNode in) {
        final String tool = a.toolName();
        final String path = switch (tool) {
            case "Write", "Edit", "MultiEdit" -> in.path("file_path").asString("").strip();
            case "NotebookEdit" -> in.path("notebook_path").asString("").strip();
            default -> "";
        };
        if (!path.isEmpty()) {
            return (tool.equals("Write") ? "wants to write " : "wants to edit ") + Labels.shortPath(path);
        }
        if (tool.equals("Bash")) {
            // the command, never the description: it is what runs, and the agent's own words about it could be wrong
            return "wants to run: " + Clip.keepStart(a.summary(), TITLE_CHARS);
        }
        final String rest = withoutToolWord(tool, a.summary());
        return "wants to use " + tool + (rest.isEmpty() ? "" : ": " + Labels.shortPath(rest));
    }

    /** {@code summary} without its first word when the tool's name ends in it: "Read /a", "Fetch https://a.org". */
    private static String withoutToolWord(final String tool, final String summary) {
        final int space = summary.indexOf(' ');
        final String first = space < 0 ? summary : summary.substring(0, space);
        if (first.isEmpty() || !tool.endsWith(first)) {
            return summary;
        }
        return space < 0 ? "" : summary.substring(space + 1);
    }

    /**
     * Lays the groups out in order. A component that stays is never taken out of the list, only moved within it, so
     * the card the keyboard is in keeps it while cards above it or of other groups come and go; what is no longer shown
     * goes.
     */
    private void lay(final Queue queue) {
        final List<Component> want = new ArrayList<>();
        final Set<String> named = new HashSet<>();
        order.clear();
        final String own = queue.session();
        final List<Approval> mine = queue.approvals().stream()
                .filter(a -> !own.isEmpty() && a.session().equals(own)).toList();
        if (!mine.isEmpty()) {
            want.add(thisSession);
            want.add(name("this", own, named));
            for (final Approval a : mine) {
                place(cards.get(a.id()), want);
            }
        }
        final Map<String, List<Approval>> others =
                bySession(queue.approvals().stream().filter(a -> own.isEmpty() || !a.session().equals(own)).toList(),
                Approval::session, Approval::createdMillis);
        if (!others.isEmpty()) {
            otherSessions.setText(own.isEmpty() ? "SESSIONS" : "OTHER SESSIONS");
            want.add(otherSessions);
            for (final Map.Entry<String, List<Approval>> e : others.entrySet()) {
                want.add(name("other", e.getKey(), named));
                for (final Approval a : e.getValue()) {
                    place(cards.get(a.id()), want);
                }
            }
        }
        names.keySet().retainAll(named);
        // what is no longer shown goes first; then each component is put in its place without leaving the list:
        // list.add would take a child out and put it back, and a focus owner taken out passes the keyboard on
        final Set<Component> shown = Collections.newSetFromMap(new IdentityHashMap<>());
        shown.addAll(want);
        for (int i = list.getComponentCount() - 1; i >= 0; i--) {
            if (!shown.contains(list.getComponent(i))) {
                list.remove(i);
            }
        }
        for (int i = 0; i < want.size(); i++) {
            final Component c = want.get(i);
            if (i < list.getComponentCount() && list.getComponent(i) == c) {
                continue;
            }
            if (c.getParent() == list) {
                // moved within the list: no removeNotify, the focus stays
                list.setComponentZOrder(c, i);
            } else {
                // new to the list: added, as it holds no focus yet (setComponentZOrder refuses a component of no
                // window)
                list.add(c, i);
            }
        }
    }

    private void place(final ApprovalCard c, final List<Component> want) {
        order.add(c);
        want.add(c);
        want.add(c.gap());
    }

    /** The session's name over a group, the same label while the group stays. */
    private JLabel name(final String group, final String session, final Set<String> named) {
        final String key = group + "\n" + session;
        named.add(key);
        return names.computeIfAbsent(key, _ -> {
            final JLabel l = Plain.only(new JLabel(session.isEmpty() ? "comando" : session));
            l.setName("session");
            l.setFont(l.getFont().deriveFont(Font.BOLD));
            l.setBorder(BorderFactory.createEmptyBorder(Theme.SPACE_XS, 0, Theme.SPACE_XS, 0));
            l.setAlignmentX(Component.LEFT_ALIGNMENT);
            return l;
        });
    }

    private void toTop() {
        scroll.getViewport().setViewPosition(new Point(0, 0));
    }

    /** The card that took the place of {@code gone} in view order: the next remaining one, else the previous one. */
    private ApprovalCard successor(final List<ApprovalCard> before, final ApprovalCard gone) {
        final int at = before.indexOf(gone);
        for (int i = at + 1; i < before.size(); i++) {
            if (cards.containsValue(before.get(i))) {
                return before.get(i);
            }
        }
        for (int i = at - 1; i >= 0; i--) {
            if (cards.containsValue(before.get(i))) {
                return before.get(i);
            }
        }
        return null;
    }

    private ApprovalCard cardOf(final Component c) {
        for (Component x = c; x != null; x = x.getParent()) {
            if (x instanceof ApprovalCard card && cards.containsValue(card)) {
                return card;
            }
        }
        return null;
    }

    /**
     * What the inbox shows.
     *
     * @param approvals every session's waiting requests, oldest first
     * @param session   the focused panel's session, whose cards come first; empty when the panel has none
     */
    public record Queue(List<Approval> approvals, String session) {
        public Queue {
            approvals = List.copyOf(approvals);
            session = session == null ? "" : session;
        }
    }

    /** Where the keyboard focus is and how to move it: the window's focus manager, or a fake in tests. */
    interface Focus {
        Focus WINDOW = new Focus() {
            @Override
            public Component owner() {
                return KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            }

            @Override
            public void request(final Component c) {
                c.requestFocusInWindow();
            }
        };

        Component owner();

        void request(Component c);
    }

    private static final class ListPanel extends JPanel implements Scrollable {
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
            return Math.max(24, visible.height - 48);
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}
