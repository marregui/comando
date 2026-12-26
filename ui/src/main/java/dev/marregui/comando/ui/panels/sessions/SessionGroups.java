package dev.marregui.comando.ui.panels.sessions;

import java.awt.Component;
import java.awt.Graphics;
import java.awt.Insets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.ListModel;
import javax.swing.border.AbstractBorder;
import javax.swing.border.Border;

import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * The session rows' groups ({@link Attention}, record 136) and their order: each session in the group it belongs to,
 * running first, then by name, or as a drag left them, held as shown while the pointer is on the list; and the
 * heading the first row of each group wears.
 */
final class SessionGroups {

    /** The group each session is listed in; held with the rows while the pointer is on the list. */
    private final Map<String, Attention> groups = new HashMap<>();
    private final Map<Attention, Border> headed = new EnumMap<>(Attention.class);

    /** {@code rows} group by group, their order kept within each. */
    static List<SessionState> grouped(final List<SessionState> rows, final Map<String, Attention> groups) {
        return rows.stream().sorted(Comparator.comparing((SessionState x) -> groups.get(x.name()))).toList();
    }

    /** What the list calls {@code group}. */
    static String heading(final Attention group) {
        return switch (group) {
            case NEEDS_YOU -> "Needs you";
            case WORKING -> "Working";
            case TO_READ -> "To read";
            case IDLE -> "Idle";
        };
    }

    /**
     * {@code stored} in the order of {@code shown}, the rows as they are: each kept session where it is, with its new
     * state; a new session last; a removed one gone.
     */
    static List<SessionState> held(final List<SessionState> shown, final List<SessionState> stored) {
        final Map<String, SessionState> byName = new LinkedHashMap<>();
        stored.forEach(x -> byName.put(x.name(), x));
        final List<SessionState> out = new ArrayList<>();
        for (final SessionState x : shown) {
            final SessionState now = byName.remove(x.name());
            if (now != null) {
                out.add(now);
            }
        }
        out.addAll(byName.values());
        return out;
    }

    /** {@code stored} as the list shows it: as stored, or running first, then by name. */
    static List<SessionState> ordered(final List<SessionState> stored, final boolean manual) {
        return manual ? stored : stored.stream()
                .sorted(Comparator.comparing((SessionState x) -> !x.status().isUsable())
                        .thenComparing(SessionState::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /** {@code s}'s sessions as the list shows them, each put in the group it belongs to at {@code nowMillis}. */
    List<SessionState> grouped(final AppState s, final boolean manual, final long nowMillis) {
        groups.clear();
        s.sessions().forEach(x -> groups.put(x.name(), Attention.of(s, x, nowMillis)));
        return grouped(ordered(s.sessions(), manual), groups);
    }

    /**
     * {@code s}'s sessions in the rows {@code shown}, held under the pointer: each in its group as shown, a new one in
     * the group it belongs to at {@code nowMillis}.
     */
    List<SessionState> held(final AppState s, final List<SessionState> shown, final long nowMillis) {
        groups.keySet().retainAll(s.sessions().stream().map(SessionState::name).toList());
        s.sessions().forEach(x -> groups.computeIfAbsent(x.name(), _ -> Attention.of(s, x, nowMillis)));
        return held(shown, s.sessions());
    }

    Attention group(final SessionState s) {
        return groups.getOrDefault(s.name(), Attention.IDLE);
    }

    /** Whether the row at {@code index} of {@code rows} is the first of its group, and so holds the group's heading. */
    boolean opensGroup(final ListModel<SessionState> rows, final int index) {
        return index <= 0 || group(rows.getElementAt(index - 1)) != group(rows.getElementAt(index));
    }

    /** The border of the row that opens {@code group}. */
    Border headed(final Attention group) {
        return headed.computeIfAbsent(group, g -> BorderFactory.createCompoundBorder(new GroupHeading(heading(g)),
                SessionsSidebar.ROW_BORDER));
    }

    /** Whether a row of {@code from}'s group sits beside {@code gap}, a gap not next to {@code from} itself. */
    boolean inGroup(final List<SessionState> shown, final int from, final int gap) {
        final Attention group = group(shown.get(from));
        return gap > 0 && group(shown.get(gap - 1)) == group || gap < shown.size() && group(shown.get(gap)) == group;
    }

    /**
     * The first row of a group wears its heading as a border above its own: the list keeps one row per session, so its
     * indexes, the hit tests and the drag know nothing of headings. Painted as the sidebar's other group headers.
     */
    static final class GroupHeading extends AbstractBorder {
        private final JLabel label;

        GroupHeading(final String text) {
            label = SidebarLook.header(text);
        }

        @Override
        public Insets getBorderInsets(final Component c, final Insets insets) {
            insets.set(label.getPreferredSize().height, 0, 0, 0);
            return insets;
        }

        @Override
        public void paintBorder(
                final Component c,
                final Graphics g,
                final int x,
                final int y,
                final int w,
                final int h
        ) {
            final int height = label.getPreferredSize().height;
            g.setColor(Theme.ground());
            g.fillRect(x, y, w, height);
            label.setSize(w, height);
            final Graphics at = g.create(x, y, w, height);
            try {
                label.paint(at);
            } finally {
                at.dispose();
            }
        }
    }
}
