package dev.marregui.comando.ui.panels;

import java.awt.Font;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.swing.Icon;
import javax.swing.JLabel;
import javax.swing.JTabbedPane;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.async.ShownTimer;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.icon.SpinnerIcon;
import dev.marregui.comando.ui.kit.overlay.LockVeil;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.sessions.SessionIcons;
import dev.marregui.comando.ui.panels.sessions.TabStatus;
import dev.marregui.comando.ui.panels.views.TabLook;

/**
 * What each panel's tab shows of its panel: its {@link TabStatus} as its one icon, the wheel that turns while a tab
 * works, its title greyed while its session runs its checkpoint, the preview's italics, and its tooltip. A query that
 * ends while another tab is in front keeps its outcome until the user looks at the tab.
 */
final class TabStatuses {

    /** The preview tab's close tooltip: it is never reopened, so it offers no ⌘⇧T (record 141). */
    private static final String PREVIEW_CLOSE_TIP = KeyText.of("Close the preview (⌘W)");

    private final JTabbedPane tabs;
    private final PanelTexts texts;
    private final LongSupplier clock;
    /** Whether each panel's query ran when last rendered; a change to false is an outcome. */
    private final Map<PanelId, Boolean> lastActive = new HashMap<>();
    /** Panels whose query ended while another tab was in front, until the user looks at them. */
    private final Set<PanelId> unseen = new HashSet<>();
    /** The panels whose tab title is greyed: their session runs its checkpoint (record 130). */
    private final Set<PanelId> dimmed = new HashSet<>();
    private final Map<PanelId, TabStatus> statuses = new HashMap<>();
    /** What each tab's tooltip would say, which its card shows. EDT only. */
    private final Map<PanelId, String> tips = new HashMap<>();
    /** One wheel for every spinning tab; the timer turns it and repaints only the spinning tabs' bounds. */
    private final SpinnerIcon spinner = new SpinnerIcon(16);
    private final ShownTimer spin;
    /** The right-hand partition's strip and the floating windows', whose spinning tabs turn too. */
    private final List<JTabbedPane> others = new ArrayList<>();
    private Runnable attention = () -> {
    };

    TabStatuses(final JTabbedPane tabs, final PanelTexts texts, final LongSupplier clock) {
        this.tabs = tabs;
        this.texts = texts;
        this.clock = clock;
        this.spin = SpinnerIcon.timer(tabs, this::spinTabs);
    }

    /** Another strip that holds panels, beside the main tabs. */
    void add(final JTabbedPane strip) {
        others.add(strip);
    }

    /** A strip is gone, its floating window closed. */
    void drop(final JTabbedPane strip) {
        others.remove(strip);
    }

    void onAttention(final Runnable run) {
        attention = run;
    }

    /**
     * The status, icon, title mark and tooltip of {@code view}'s tab in {@code strip}, for {@code p} in {@code s}. The
     * preview tab's title is in italics, on a label of its own, since a tab's font is the strip's; outside the
     * main tabs the tooltip is the tab's own, the hover card being theirs. True when the tooltip, which the card shows,
     * changed.
     */
    boolean refresh(final PanelState p, final AppState s, final EditorPanel view, final JTabbedPane strip) {
        final TabStatus status = track(p, s);
        final int at = strip.indexOfComponent(view);
        final String title = Workspace.title(p);
        if (!strip.getTitleAt(at).equals(title)) {
            strip.setTitleAt(at, title);
        }
        // at rest, a session's tab shows whether its session is connected, as its row in the sidebar does (record 89)
        final Icon icon = status == TabStatus.IDLE
                ? s.session(p.session()).map(x -> Icons.get(SessionIcons.of(x))).orElse(icon(status))
                : icon(status);
        if (strip.getIconAt(at) != icon) {
            strip.setIconAt(at, icon);
        }
        // its session runs its checkpoint: the title greys with the panel, the tab still opens it (record 130)
        final boolean locked = s.session(p.session()).map(SessionState::isCheckpointing).orElse(false);
        if (locked ? dimmed.add(p.id()) : dimmed.remove(p.id())) {
            strip.setForegroundAt(at, locked ? LockVeil.dimmed() : null);
        }
        // the preview tab is never reopened, so its close button does not offer ⌘⇧T
        final String closeTip = p.preview() ? PREVIEW_CLOSE_TIP : null;
        if (!Objects.equals(view.getClientProperty(TabLook.CLOSE_TIP), closeTip)) {
            view.putClientProperty(TabLook.CLOSE_TIP, closeTip);
        }
        if (p.preview()) {
            final JLabel label = strip.getTabComponentAt(at) instanceof JLabel l ? l : new JLabel();
            final Font italic = strip.getFont().deriveFont(Font.ITALIC);
            if (!italic.equals(label.getFont())) {
                label.setFont(italic);
            }
            label.setText(title);
            label.setIcon(icon);
            label.setForeground(locked ? LockVeil.dimmed() : null);
            if (strip.getTabComponentAt(at) != label) {
                strip.setTabComponentAt(at, label);
            }
        } else if (strip.getTabComponentAt(at) != null) {
            strip.setTabComponentAt(at, null);
        }
        final String tip = tooltip(p, s, status);
        if (strip != tabs) {
            strip.setToolTipTextAt(at, tip);
        }
        return !tip.equals(tips.put(p.id(), tip));
    }

    /** A tab put in again has the strip's colour: its grey, if any, is set again at its refresh. */
    void reinserted(final PanelId id) {
        dimmed.remove(id);
    }

    /** Forgets the removed panel {@code id}. */
    void forget(final PanelId id) {
        lastActive.remove(id);
        unseen.remove(id);
        dimmed.remove(id);
        statuses.remove(id);
        tips.remove(id);
    }

    /** The status {@code id}'s tab shows, {@link TabStatus#NONE} when it has none. */
    TabStatus status(final PanelId id) {
        return statuses.getOrDefault(id, TabStatus.NONE);
    }

    Map<PanelId, TabStatus> statuses() {
        return Map.copyOf(statuses);
    }

    void spinWhileWorking() {
        spin.want(statuses.containsValue(TabStatus.WORKING));
    }

    boolean spinning() {
        return spin.running();
    }

    boolean spinWanted() {
        return spin.wanted();
    }

    /** The title, the connection, and the session unless the title names it already (a session's own panel). */
    private static String tooltip(final PanelState p) {
        return p.title() + (p.connection().isEmpty() ? "" : " · " + p.connection())
                + (p.session().isEmpty() || p.session().equals(p.title()) ? "" : " · " + p.session());
    }

    /** One step of the wheel; the spinning tabs are repainted where they are, the editors below are not touched. */
    private void spinTabs() {
        spinner.advance();
        spinTabs(tabs);
        others.forEach(this::spinTabs);
    }

    private void spinTabs(final JTabbedPane strip) {
        for (int i = 0; i < strip.getTabCount(); i++) {
            if (strip.getIconAt(i) == spinner) {
                final Rectangle r = strip.getUI().getTabBounds(strip, i);
                if (r != null) {
                    strip.repaint(r);
                }
            }
        }
    }

    /**
     * The tab's status now. A session's outcome is marked on the session itself, by the reducer (record 136). A query
     * that ends while another panel is in front marks the panel until the user looks at it; a query that starts again
     * drops the mark, its outcome is superseded. A tab that comes to need the user asks the desktop for attention, once
     * per change.
     */
    private TabStatus track(final PanelState p, final AppState s) {
        final PanelId id = p.id();
        final boolean active = s.runOf(id).map(r -> r.status().isActive()).orElse(false);
        final Boolean before = lastActive.put(id, active);
        if (id.equals(s.focused()) || (active && before != null && !before)) {
            unseen.remove(id);
        } else if (before != null && before && !active) {
            unseen.add(id);
        }
        final TabStatus status = TabStatus.of(p, s, unseen.contains(id), clock.getAsLong());
        final TabStatus was = statuses.put(id, status);
        if (status.wantsAttention() && status != was) {
            attention.run();
        }
        return status;
    }

    private Icon icon(final TabStatus status) {
        return switch (status) {
            case NEEDS_YOU -> Icons.get("question");
            case ERROR -> Icons.get("error");
            case DONE -> Icons.get("check");
            case WORKING -> spinner;
            case WAITING -> Icons.get("hourglass");
            case IDLE -> Icons.get("claude");
            case NONE -> Icons.get("file");
        };
    }

    private String tooltip(final PanelState p, final AppState s, final TabStatus status) {
        return Plain.text(tooltip(p) + texts.file(p.id()).map(f -> " · " + Labels.shortPath(f.toString())).orElse("")
                + TabStatus.describe(p, s, status, System.currentTimeMillis()));
    }
}
