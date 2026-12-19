package dev.marregui.comando.ui.panels;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.panels.editor.EditorPanel;

/**
 * Asks for what a panel shows that wait for the panel to show: its file's text to edit, a heading or a log entry to
 * scroll to, and what runs with the panel. An open panel takes its ask now; one that opens or reopens takes it at the
 * render that shows it. Called on the EDT.
 */
final class WhenShown {

    /**
     * Asks waiting for a panel to show, at most: one per file being opened or previewed, and the user starts a few at
     * a time; past this many, the oldest are of panels replaced before they showed.
     */
    private static final int WAITING_KEPT = 16;

    private final PanelTexts texts;
    /** The open panels by id, the workspace's own map: read, never changed here. */
    private final Map<PanelId, EditorPanel> panels;
    /** Files asked for to edit: the panel that holds one, now or once it opens, shows its text rather than rendered. */
    private final Set<Path> toEdit = new HashSet<>();
    /** Files a link opens at one of their headings, with the heading, until their panel shows. EDT only. */
    private final Map<Path, String> toHeading = new HashMap<>();
    /** Log files whose panel shows an entry, by its time, at the render that shows the panel. */
    private final Map<Path, Long> toEntry = new HashMap<>();
    /**
     * What runs with a panel once it shows, by its id, the latest ask for a panel replacing the one before; at most
     * {@link #WAITING_KEPT}, the oldest let go, since a panel replaced before it showed never shows. EDT only.
     */
    private final Map<PanelId, Consumer<EditorPanel>> toRun = new LinkedHashMap<>();

    WhenShown(final PanelTexts texts, final Map<PanelId, EditorPanel> panels) {
        this.texts = texts;
        this.panels = panels;
    }

    /** See {@link Workspace#editWhenOpen}. */
    void edit(final Path file) {
        for (final Map.Entry<PanelId, EditorPanel> e : panels.entrySet()) {
            if (texts.file(e.getKey()).map(f -> PanelTexts.samePath(f, file)).orElse(false)) {
                e.getValue().edit();
                return;
            }
        }
        toEdit.add(file);
    }

    /** See {@link Workspace#whenShown}. */
    void run(final PanelId id, final Consumer<EditorPanel> then) {
        final EditorPanel shownNow = panels.get(id);
        if (shownNow != null) {
            toRun.remove(id);
            then.accept(shownNow);
            return;
        }
        toRun.remove(id);
        toRun.put(id, then);
        while (toRun.size() > WAITING_KEPT) {
            toRun.remove(toRun.keySet().iterator().next());
        }
    }

    /** See {@link Workspace#headingWhenOpen}. */
    void heading(final Path file, final String heading) {
        for (final Map.Entry<PanelId, EditorPanel> e : panels.entrySet()) {
            if (texts.file(e.getKey()).map(f -> PanelTexts.samePath(f, file)).orElse(false)) {
                e.getValue().showHeading(heading);
                return;
            }
        }
        toHeading.put(file, heading);
    }

    /** See {@link Workspace#entryWhenOpen}. */
    void entry(final Path file, final long atMillis) {
        for (final Map.Entry<PanelId, EditorPanel> e : panels.entrySet()) {
            if (texts.file(e.getKey()).map(f -> PanelTexts.samePath(f, file)).orElse(false)) {
                e.getValue().showLogEntry(atMillis);
                return;
            }
        }
        toEntry.put(file, atMillis);
    }

    /** {@code view}, rendered with {@code file}, takes the asks waiting for its file: to edit, a heading, an entry. */
    void takeFile(final Path file, final EditorPanel view) {
        if (file != null && toEdit.removeIf(f -> PanelTexts.samePath(f, file))) {
            view.edit();
        }
        final String heading = file == null ? null : takeHeading(file);
        if (heading != null) {
            view.showHeading(heading);
        }
        if (file != null && !toEntry.isEmpty()) {
            for (final Iterator<Map.Entry<Path, Long>> it = toEntry.entrySet().iterator(); it.hasNext(); ) {
                final Map.Entry<Path, Long> e = it.next();
                if (PanelTexts.samePath(e.getKey(), file)) {
                    it.remove();
                    view.showLogEntry(e.getValue());
                }
            }
        }
    }

    /** Runs what waits for the panel {@code id}, now that {@code view} shows it. */
    void runWhenShown(final PanelId id, final EditorPanel view) {
        final Consumer<EditorPanel> then = toRun.remove(id);
        if (then != null) {
            then.accept(view);
        }
    }

    private String takeHeading(final Path file) {
        for (final Iterator<Map.Entry<Path, String>> it = toHeading.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<Path, String> e = it.next();
            if (PanelTexts.samePath(e.getKey(), file)) {
                it.remove();
                return e.getValue();
            }
        }
        return null;
    }
}
