package dev.marregui.comando.ui.shell;

import java.nio.file.Path;
import java.util.function.Supplier;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.view.DayIndex;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;

/**
 * The kit's day index regenerated before a panel shows it (Miguel, 2026-12-11): the tool rewrites the file, the store
 * looks at the panels' files, and only then does the panel come forward or back, so it loads the new text once rather
 * than the old text and then the new. When the file cannot be regenerated, it opens as it is and a notice says why.
 */
final class IndexFirst {

    private final Supplier<DayIndex> index;
    private final IntentSink intents;
    private final PanelTexts texts;

    IndexFirst(final Supplier<DayIndex> index, final IntentSink intents, final PanelTexts texts) {
        this.index = index;
        this.intents = intents;
        this.texts = texts;
    }

    /**
     * Runs {@code then} on the EDT once {@code file} was regenerated and the panels' files were looked at, the panel
     * on it having taken the new text; at once, on the caller's thread, for a file that is no index. EDT only.
     */
    void open(final Path file, final Runnable then) {
        // the name alone decides here: which day folder is the newest is read off the EDT, in the errand
        if (file.getFileName() == null || !DayIndex.NAME.equals(file.getFileName().toString())) {
            then.run();
            return;
        }
        UiErrands.start("day-index", () -> {
            if (regenerate(file)) {
                // the store reports the new text to the panel on the EDT before this check completes: what runs
                // after it on the EDT finds the panel's text replaced
                texts.checkNow().whenComplete((_, _) -> Edt.later(then));
            } else {
                Edt.later(then);
            }
        });
    }

    /**
     * Regenerates {@code file} when it is the kit's newest day index; one that cannot be is told in a notice. Off the
     * EDT: the tool may take seconds.
     *
     * @return whether {@code file} is the day index, regenerated or not
     */
    boolean regenerate(final Path file) {
        final DayIndex day = index.get();
        if (!day.regenerates(file)) {
            return false;
        }
        final String why = day.regenerate(file);
        if (!why.isEmpty()) {
            intents.dispatch(new Intent.Notify(Notice.Level.WARN, DayIndex.notice(file, why), false));
        }
        return true;
    }

    /** The day index the side pane opens through. */
    DayIndex index() {
        return index.get();
    }
}
