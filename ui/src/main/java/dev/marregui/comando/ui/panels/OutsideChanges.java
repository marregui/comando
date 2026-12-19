package dev.marregui.comando.ui.panels;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.panels.editor.EditorPanel;

/**
 * What a panel does when its file changes or is deleted outside comando: it shows the new text, or it is removed, and
 * says so; unless edits not yet saved would be lost, or the panel is a session's own.
 */
final class OutsideChanges {

    private final IntentSink intents;
    private final PanelTexts texts;
    /** The open panels by id, the workspace's own map: read, never changed here. */
    private final Map<PanelId, EditorPanel> panels;
    /** The state last rendered; null before the first render. */
    private final Supplier<AppState> state;
    /** Panels removed because their file was deleted outside comando, with the file's name. EDT only. */
    private final Map<PanelId, String> deletedFiles = new HashMap<>();

    OutsideChanges(final IntentSink intents,
                   final PanelTexts texts,
                   final Map<PanelId, EditorPanel> panels,
                   final Supplier<AppState> state) {
        this.intents = intents;
        this.texts = texts;
        this.panels = panels;
        this.state = state;
    }

    /** See {@link Workspace#takeOutside}. */
    void takeOutside(final PanelTexts.Outside change) {
        final EditorPanel view = panels.get(change.panel());
        if (view == null || !change.take().getAsBoolean() || view.editor().text().equals(change.text())) {
            return;
        }
        view.reload(change.text());
        if (!view.isLog()) {
            // a log grows all the time: following it is what the panel is for, not news
            intents.dispatch(new Intent.Notify(Notice.Level.INFO, "Reloaded " + change.file()
                    + ": it changed outside comando", false));
        }
    }

    /** See {@link Workspace#closeDeleted}. */
    void closeDeleted(final PanelTexts.Deleted deleted) {
        if (!deleted.remove().getAsBoolean()) {
            intents.dispatch(new Intent.Notify(Notice.Level.INFO, deleted.file()
                    + " was deleted outside comando; the panel's unsaved edits write it again", false));
            return;
        }
        // a session's own panel is the session (record 88): removing it would remove and stop the session, so its text,
        // still in the editor or the store, is written again instead
        final AppState shown = state.get();
        final Optional<PanelState> own = shown == null ? Optional.empty()
                : shown.panel(deleted.panel()).or(() -> shown.closedPanel(deleted.panel()))
                .filter(p -> !p.document() && shown.session(p.session()).isPresent());
        if (own.isPresent()) {
            final EditorPanel view = panels.get(deleted.panel());
            texts.changed(deleted.panel(), view != null ? view.editor().text() : texts.load(deleted.panel()));
            intents.dispatch(new Intent.Notify(Notice.Level.INFO, deleted.file()
                    + " was deleted outside comando; it is session " + own.get().session()
                    + "'s own panel, so its text is written again", false));
            return;
        }
        if (panels.containsKey(deleted.panel())) {
            deletedFiles.put(deleted.panel(), deleted.file());
        } else if (shown != null && shown.closedPanel(deleted.panel()).isPresent()) {
            intents.dispatch(new Intent.Notify(Notice.Level.INFO, deleted.file()
                    + " was deleted outside comando; its closed panel is removed", false));
        } else {
            return;
        }
        intents.dispatch(new Intent.RemovePanel(deleted.panel()));
    }

    /** The name of {@code id}'s file when the panel goes because the file was deleted outside comando, else null. */
    String takeDeleted(final PanelId id) {
        return deletedFiles.remove(id);
    }
}
