package dev.marregui.comando.ui.panels;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JTabbedPane;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.panels.editor.EditorPanel;
import dev.marregui.comando.ui.panels.sessions.TabStatus;

/**
 * A tab's menu and the closes it makes: it, the others, or those to its right or its left, which keep the tabs waiting
 * for the user and those whose shell runs a program, and say what they did in one notice once their tabs are gone.
 */
final class TabMenu {

    private final IntentSink intents;
    /** The tabs a menu's close closes, which post no notice each, and the one notice once they are gone. EDT only. */
    private final Set<PanelId> bulkClosing = new HashSet<>();
    private String bulkSummary;

    TabMenu(final IntentSink intents) {
        this.intents = intents;
    }

    /**
     * See {@link Workspace#tabMenu(JTabbedPane, int)}: {@code side} is the partition's strip, null when there is none;
     * {@code close} closes one tab as its close button does, {@code closeTabs} several; {@code floater} moves a panel
     * to a floating window of its own, null when there are none, and {@code floating} says the strip is such a
     * window's.
     */
    JPopupMenu menu(final JTabbedPane strip,
                    final int index,
                    final JTabbedPane side,
                    final Consumer<PanelId> close,
                    final BiConsumer<PanelId, List<PanelId>> closeTabs,
                    final Consumer<PanelId> floater,
                    final boolean floating) {
        final PanelId clicked = ((EditorPanel) strip.getComponentAt(index)).panel().id();
        final int n = strip.getTabCount();
        final List<PanelId> others = ids(strip, 0, n, index);
        final List<PanelId> right = ids(strip, index + 1, n, -1);
        final List<PanelId> left = ids(strip, 0, index, -1);
        final JPopupMenu menu = new JPopupMenu();
        menu.add(menuItem("Close", "close", true, () -> close.accept(clicked)));
        menu.addSeparator();
        menu.add(menuItem("Close others", "close", !others.isEmpty(), () -> closeTabs.accept(clicked, others)));
        menu.add(menuItem("Close to the right", "close", !right.isEmpty(), () -> closeTabs.accept(clicked, right)));
        menu.add(menuItem("Close to the left", "close", !left.isEmpty(), () -> closeTabs.accept(clicked, left)));
        if (side != null || floater != null) {
            menu.addSeparator();
        }
        if (floater != null) {
            // the last panel of the main tabs stays there, and one alone in its floating window has a window of its own
            menu.add(menuItem("Float in a new window", "open-file", strip == side || n > 1,
                    () -> floater.accept(clicked)));
        }
        if (floating) {
            menu.add(menuItem("Return to main window", "move-main", true,
                    () -> intents.dispatch(new Intent.PlacePanel(clicked, false))));
        } else if (side != null) {
            if (strip == side) {
                menu.add(menuItem("Move to the main tabs", "move-main", true,
                        () -> intents.dispatch(new Intent.PlacePanel(clicked, false))));
            } else {
                menu.add(menuItem("Move to the right side", "move-side", n > 1,
                        () -> intents.dispatch(new Intent.PlacePanel(clicked, true))));
            }
        }
        return menu;
    }

    /**
     * See {@link Workspace#closeTabs}: of {@code ids}, those {@code open} close unless their {@code status} is
     * {@link TabStatus#NEEDS_YOU} or their shell {@code runsProgram}.
     */
    void close(final PanelId keep,
               final List<PanelId> ids,
               final Predicate<PanelId> open,
               final Function<PanelId, TabStatus> status,
               final Predicate<PanelId> runsProgram) {
        intents.dispatch(new Intent.FocusPanel(keep));
        int waiting = 0;
        int running = 0;
        final List<PanelId> closing = new ArrayList<>(ids.size());
        for (final PanelId id : ids) {
            if (!open.test(id)) {
                continue;
            }
            if (status.apply(id) == TabStatus.NEEDS_YOU) {
                waiting++;
            } else if (runsProgram.test(id)) {
                running++;
            } else {
                closing.add(id);
            }
        }
        final List<String> parts = new ArrayList<>(3);
        if (!closing.isEmpty()) {
            parts.add("Closed " + closing.size() + (closing.size() == 1 ? " tab" : " tabs")
                    + KeyText.of("; ⌘⇧T or the Sessions tab reopens them"));
        }
        if (waiting + running > 0) {
            final List<String> why = new ArrayList<>(2);
            if (waiting > 0) {
                why.add(waiting + " waiting for you");
            }
            if (running > 0) {
                why.add(running + " running a program in the shell");
            }
            final int kept = waiting + running;
            parts.add((closing.isEmpty() ? "Kept " : "kept ") + kept + (kept == 1 ? " tab open: " : " tabs open: ")
                    + String.join(", ", why));
        }
        if (parts.isEmpty()) {
            return;
        }
        final String summary = String.join("; ", parts);
        if (closing.isEmpty()) {
            intents.dispatch(new Intent.Notify(Notice.Level.INFO, summary, false));
            return;
        }
        bulkClosing.clear();
        bulkClosing.addAll(closing);
        bulkSummary = summary;
        closing.forEach(id -> intents.dispatch(new Intent.ClosePanel(id)));
    }

    /** Whether {@code id} closes with a menu's close, whose one notice says so. */
    boolean closing(final PanelId id) {
        return bulkClosing.contains(id);
    }

    /** A menu's close is done once none of its tabs is among {@code open}: its one notice now. */
    void closed(final List<PanelId> open) {
        if (bulkSummary != null && bulkClosing.stream().noneMatch(open::contains)) {
            intents.dispatch(new Intent.Notify(Notice.Level.INFO, bulkSummary, false));
            bulkSummary = null;
            bulkClosing.clear();
        }
    }

    private static JMenuItem menuItem(final String text, final String icon, final boolean enabled, final Runnable run) {
        final JMenuItem item = IconMenus.item(text, icon, run);
        item.setEnabled(enabled);
        return item;
    }

    /**
     * The panels of {@code strip}'s tabs from {@code from} to {@code to}, not included, leaving out the tab at
     * {@code skip}, and the partition's views.
     */
    private static List<PanelId> ids(final JTabbedPane strip, final int from, final int to, final int skip) {
        final List<PanelId> out = new ArrayList<>(Math.max(0, to - from));
        for (int i = from; i < to; i++) {
            if (i != skip && strip.getComponentAt(i) instanceof EditorPanel v) {
                out.add(v.panel().id());
            }
        }
        return out;
    }
}
