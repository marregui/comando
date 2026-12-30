package dev.marregui.comando.ui.panels.sessions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.panels.editor.EditorPanel;

/**
 * Builds a session's own menu, the one its row's right click and the palette open, and the Model and Effort choices
 * every menu that offers them shows, and the items that say which window a session's or a file's panel is in.
 */
final class SessionMenu {

    private final IntentSink intents;
    private final SessionsSidebar.Dialogs dialogs;
    /** The panels' texts, which a session's menu has the session rewrite. */
    private final PanelTexts texts;
    /** The state as last rendered, read when the menu is built and again when Open in a panel is clicked. */
    private final Supplier<AppState> state;
    /** Puts a session's details on the clipboard. */
    private final Consumer<SessionState> copy;
    /** Opens the session dialog on an unsaved copy of a session. */
    private final Consumer<SessionState> clone;
    /** Asks, then removes a session with its own panel. */
    private final Consumer<SessionState> remove;

    SessionMenu(
            final IntentSink intents,
            final SessionsSidebar.Dialogs dialogs,
            final PanelTexts texts,
            final Supplier<AppState> state,
            final Consumer<SessionState> copy,
            final Consumer<SessionState> clone,
            final Consumer<SessionState> remove
    ) {
        this.intents = intents;
        this.dialogs = dialogs;
        this.texts = texts;
        this.state = state;
        this.copy = copy;
        this.clone = clone;
        this.remove = remove;
    }

    /**
     * One item per model of each engine {@code sessions} run, one session's or a selection's, as a conversation stays
     * with its engine (ADR 0197): a model is checked when every session on its engine runs it, and a choice sets it
     * on each of those that runs another.
     */
    static List<JMenuItem> modelChoices(final List<SessionState> sessions, final IntentSink intents) {
        final List<JMenuItem> items = new ArrayList<>();
        for (final Engine engine : Engine.values()) {
            final List<SessionState> own = sessions.stream().filter(s -> SessionRow.engine(s) == engine).toList();
            if (!own.isEmpty()) {
                items.addAll(choices(engine.models(), SessionsSidebar.MODEL_ICON, own, SessionRow::modelName,
                        (s, m) -> new Intent.SetSessionModel(s.name(), m), intents));
            }
        }
        return items;
    }

    /**
     * One item per effort for {@code sessions}, one session's or a selection's: an effort is checked when every one of
     * them runs at it, and a choice sets it on each of them that runs at another.
     */
    static List<JMenuItem> effortChoices(final List<SessionState> sessions, final IntentSink intents) {
        return choices(SessionSpec.EFFORTS, SessionsSidebar.EFFORT_ICON, sessions, SessionRow::effortName,
                (s, e) -> new Intent.SetSessionEffort(s.name(), e), intents);
    }

    JPopupMenu menu(final SessionState s) {
        final JPopupMenu m = new JPopupMenu();
        // the session runs its checkpoint: what acts on it waits, but a stop or an interrupt (record 130)
        final boolean free = !s.isCheckpointing();
        m.add(IconMenus.item("Open in a panel", "claude",
                () -> intents.dispatch(new Intent.OpenSession(s.name(), state.get().focused(), PanelId.random()))));
        addWindowItems(m, state.get().homePanel(s.name()),
                () -> intents.dispatch(new Intent.OpenSession(s.name(), state.get().focused(), PanelId.random(),
                        PanelId.random().value())));
        m.addSeparator();
        if (s.status().isUsable()) {
            m.add(IconMenus.item("Stop", "stop", () -> intents.dispatch(new Intent.StopSession(s.name()))));
            if (s.isBusy()) {
                m.add(IconMenus.item("Interrupt the turn", "interrupt",
                        () -> intents.dispatch(new Intent.InterruptSession(s.name()))));
            }
        } else {
            m.add(IconMenus.item("Start", "play", () -> intents.dispatch(new Intent.StartSession(s.name()))))
                    .setEnabled(SessionBar.canStart(s));
        }
        if (SessionBar.showsFresh(s)) {
            m.add(tipped(IconMenus.item("Start a new conversation", "fresh",
                            () -> intents.dispatch(new Intent.StartFresh(s.name()))),
                    SessionRow.freshTip(s))).setEnabled(SessionBar.canStartFresh(s));
        }
        // the session bar's three buttons, enabled as there
        if (SessionBar.showsReflect(s)) {
            final String reflect = s.reflection().due() ? "Reflect, due" : "Reflect";
            m.add(tipped(IconMenus.item(reflect, SessionBar.reflectIconName(s),
                    () -> intents.dispatch(SessionBar.reflectIntent(s))), SessionBar.reflectTip(s)))
                    .setEnabled(SessionBar.canReflect(s));
        }
        // a stopped session starts for them, as for a prompt; greyed while it stops or runs its checkpoint
        m.add(tipped(IconMenus.item("Compact the conversation", "compact",
                () -> intents.dispatch(SessionBar.compactIntent(s))), SessionRow.COMPACT_TIP))
                .setEnabled(SessionBar.canCompact(s));
        m.add(tipped(IconMenus.item("Clear the conversation", "clear-conversation",
                () -> intents.dispatch(SessionBar.clearIntent(s))), SessionBar.clearTip(s)))
                .setEnabled(SessionBar.canClear(s));
        rewriteItem(s, state.get()).ifPresent(m::add);
        m.addSeparator();
        // the menus name what the session runs at, as the row's chips did (record 89)
        final JMenu models = IconMenus.submenu("Model: " + SessionRow.modelName(s), SessionsSidebar.MODEL_ICON);
        models.setToolTipText(SessionRow.modelTip(s));
        modelChoices(List.of(s), intents).forEach(models::add);
        models.setEnabled(free);
        m.add(models);
        final JMenu efforts = IconMenus.submenu("Effort: " + SessionRow.effortName(s), SessionsSidebar.EFFORT_ICON);
        efforts.setToolTipText(SessionRow.effortTip(s));
        effortChoices(List.of(s), intents).forEach(efforts::add);
        efforts.setEnabled(free);
        m.add(efforts);
        m.addSeparator();
        m.add(IconMenus.item("Copy details", "copy", () -> copy.accept(s)));
        m.addSeparator();
        m.add(IconMenus.item("Edit…", "edit", () -> dialogs.sessions().edit(s.name()))).setEnabled(free);
        m.add(IconMenus.item("Clone…", "copy", () -> clone.accept(s)));
        m.add(IconMenus.item("Remove…", "close", () -> remove.accept(s))).setEnabled(free);
        return m;
    }

    /** Adds to {@code file}'s menu in a folder tab the window items of the panel that has it open. */
    void addFileItems(final Path file, final JPopupMenu m) {
        addWindowItems(m, state.get().panels().stream()
                .filter(p -> texts.file(p.id()).filter(f -> PanelTexts.samePath(f, file)).isPresent())
                .findFirst(), () -> dialogs.openInWindow(file));
    }

    private static JMenuItem tipped(final JMenuItem i, final String tip) {
        i.setToolTipText(Plain.text(tip));
        return i;
    }

    private static List<JMenuItem> choices(
            final List<String> values,
            final String icon,
            final List<SessionState> sessions,
            final Function<SessionState, String> current,
            final BiFunction<SessionState, String, Intent> set,
            final IntentSink intents
    ) {
        // a session already at the value is left alone: a running one would spend a turn on the same /model or /effort
        return values.stream().map(v -> choice(v, icon,
                !sessions.isEmpty() && sessions.stream().allMatch(s -> v.equals(current.apply(s))),
                () -> sessions.stream().filter(s -> !v.equals(current.apply(s)))
                        .forEach(s -> intents.dispatch(set.apply(s, v)))))
                .toList();
    }

    /**
     * A choice with its submenu's icon, as every menu item has one (record 156); checked when it is the current one.
     */
    private static JMenuItem choice(final String text, final String icon, final boolean current, final Runnable r) {
        final JCheckBoxMenuItem i = new JCheckBoxMenuItem(text, Icons.get(icon), current);
        i.addActionListener(_ -> r.run());
        return i;
    }

    /**
     * Adds what a menu offers for the window of its panel, {@code open}: none open, a new window for it; in the main
     * window, a move to a new one; floating, the way back; open anywhere, its close. What the reducer would refuse for
     * the last panel of the main tabs is disabled.
     */
    private void addWindowItems(final JPopupMenu m, final Optional<PanelState> open, final Runnable openInWindow) {
        if (open.isEmpty()) {
            m.add(IconMenus.item("Open in a new window", "open-file", openInWindow));
            return;
        }
        final PanelId id = open.get().id();
        final boolean floating = !open.get().window().isEmpty();
        final Intent move = floating ? new Intent.PlacePanel(id, false)
                : new Intent.FloatPanel(id, PanelId.random().value());
        m.add(IconMenus.item(floating ? "Return to main window" : "Float in a new window",
                floating ? "move-main" : "open-file", () -> intents.dispatch(move)))
                .setEnabled(Reducer.refusal(state.get(), move).isEmpty());
        m.add(IconMenus.item("Close panel", "close", () -> dialogs.closePanel(id)))
                .setEnabled(Reducer.refusal(state.get(), new Intent.ClosePanel(id)).isEmpty());
    }

    /**
     * Has the running session rewrite its panel's whole text as a professional Markdown document, put in place of the
     * text: the focused panel when it is the session's, else the first of its panels. None for a session without an
     * open panel; disabled while that panel's text is blank or the session runs its checkpoint.
     */
    private Optional<JMenuItem> rewriteItem(final SessionState s, final AppState state) {
        final List<PanelState> bound = state.panelsBoundToSession(s.name());
        if (bound.isEmpty()) {
            return Optional.empty();
        }
        final PanelState panel = bound.stream().filter(p -> p.id().equals(state.focused())).findFirst()
                .orElse(bound.getFirst());
        final String text = texts.load(panel.id());
        final JMenuItem i = IconMenus.item(Plain.text("Rewrite " + panel.title() + " as a document"),
                "markdown", () -> {
            final String now = texts.load(panel.id());
            if (!now.isBlank()) {
                intents.dispatch(
                        new Intent.RunText(panel.id(), EditorPanel.polishPrompt(panel.title(), now), Target.CLAUDE));
            }
        });
        i.setToolTipText(EditorPanel.POLISH_TIP);
        i.setEnabled(!text.isBlank() && !s.isCheckpointing());
        return Optional.of(i);
    }
}
