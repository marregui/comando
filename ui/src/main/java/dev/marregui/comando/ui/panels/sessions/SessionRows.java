package dev.marregui.comando.ui.panels.sessions;

import java.awt.Component;
import java.awt.Point;
import java.awt.Rectangle;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import javax.swing.JList;

import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.async.ShownTimer;
import dev.marregui.comando.ui.kit.icon.SpinnerIcon;



/**
 * Paints the session list's rows: one row component per session, the ⓘ on the row the pointer is over, the heading on
 * the first row of each group, and the working sessions' icon turning while any session works.
 */
final class SessionRows {

    private final SessionList list;
    private final SessionGroups groups;
    /** The state as last rendered; null before the first render. */
    private final Supplier<AppState> state;
    /**
     * One row component per session: a row's HTML label is parsed again only when its own text changes, where one
     * shared renderer, filled with each row in turn, parsed every row on every paint of the list.
     */
    private final Map<String, SessionRow> rows = new HashMap<>();
    /**
     * The working sessions' icon, one for every row, turned while any session works; each turn repaints only the
     * working rows' icons in view, as the tabs' wheel does: repainting the whole list 12 times a second held the EDT on
     * the Java2D render lock for up to 7 % of the time while sessions worked.
     */
    private final SpinnerIcon spinner = new SpinnerIcon(16);
    private final ShownTimer spin;
    /** The row the pointer is over, drawn with its ⓘ; -1 for none. */
    private int hovered = -1;
    /**
     * The newest CLI version of each engine the rows are painted against: worked out once per render, not once per row
     * of each paint, which the spinner repeats 12 times a second while a session works.
     */
    private Map<Engine, String> paintedNewestCli = Map.of();

    SessionRows(final SessionList list, final SessionGroups groups, final Supplier<AppState> state) {
        this.list = list;
        this.groups = groups;
        this.state = state;
        this.spin = SpinnerIcon.timer(list, this::spin);
    }

    /** The list's cell renderer, focus or not. */
    Component component(
            final JList<? extends SessionState> l,
            final SessionState s,
            final int index,
            final boolean selected
    ) {
        final AppState now = state.get();
        final SessionRow r = row(s).show(s, now != null && now.homePanel(s.name()).isPresent(),
                boundToFocused(s),
                now == null ? 0 : now.pendingApprovals(s.name()), selected,
                selected ? l.getSelectionBackground() : l.getBackground(),
                selected ? l.getSelectionForeground() : l.getForeground(),
                paintedNewestCli.getOrDefault(SessionRow.engine(s), ""));
        r.hovered(index == hovered);
        final Attention group = groups.group(s);
        r.setBorder(groups.opensGroup(list.getModel(), index) ? groups.headed(group) : SessionsSidebar.ROW_BORDER);
        r.getAccessibleContext().setAccessibleDescription(SessionGroups.heading(group));
        return r;
    }

    /**
     * The rows for {@code s}, just rendered: the icon turns while a session works; a session reporting a newer CLI
     * version changes the other rows too, theirs older now; a removed session's row goes.
     */
    void render(final AppState s) {
        spin.want(s.sessions().stream().anyMatch(SessionState::isBusy));
        final Map<Engine, String> newest = newestCli(s);
        if (!newest.equals(paintedNewestCli)) {
            paintedNewestCli = newest;
            list.repaint();
        }
        rows.keySet().retainAll(s.sessions().stream().map(SessionState::name).toList());
    }

    /**
     * The row the pointer is over is now {@code now} (-1 for none): both it and the one it was over repaint, the ⓘ
     * moving from one to the other.
     */
    void hover(final int now) {
        if (hovered != now) {
            for (final int i : new int[] {hovered, now}) {
                if (i >= 0 && i < list.getModel().getSize()) {
                    final Rectangle r = list.getCellBounds(i, i);
                    if (r != null) {
                        list.repaint(r);
                    }
                }
            }
        }
        hovered = now;
    }

    /** Turns the wheel once and repaints the working rows' icons in view: the timer's tick. */
    void spin() {
        spinner.advance();
        final Rectangle view = list.getVisibleRect();
        final int first = list.locationToIndex(view.getLocation());
        if (first < 0) {
            return;
        }
        final int last = list.locationToIndex(new Point(view.x, view.y + view.height - 1));
        for (int i = first; i <= last && i < list.getModel().getSize(); i++) {
            final SessionState s = list.getModel().getElementAt(i);
            if (s.isBusy()) {
                final Rectangle cell = list.getCellBounds(i, i);
                final Rectangle icon = list.layOut(s, i).bounds(cell, SessionRow.Control.POWER);
                list.repaint(icon.isEmpty() ? cell : icon);
            }
        }
    }

    /** The newest CLI version a running session of each engine reported; an engine none has reported is absent. */
    private static Map<Engine, String> newestCli(final AppState s) {
        final Map<Engine, String> newest = new EnumMap<>(Engine.class);
        for (final Engine e : Engine.values()) {
            final String v = SessionRow.newestCli(s.sessions(), e);
            if (!v.isEmpty()) {
                newest.put(e, v);
            }
        }
        return newest;
    }

    private SessionRow row(final SessionState s) {
        return rows.computeIfAbsent(s.name(), name -> {
            final SessionRow r = new SessionRow();
            r.working(spinner);
            return r;
        });
    }

    private boolean boundToFocused(final SessionState s) {
        final AppState now = state.get();
        return now != null && now.focusedPanel().session().equals(s.name());
    }
}
