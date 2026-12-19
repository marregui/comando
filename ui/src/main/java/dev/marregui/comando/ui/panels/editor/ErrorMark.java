package dev.marregui.comando.ui.panels.editor;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;

/** Underlines in a panel's text where its failed run's error points, once per run. EDT only. */
final class ErrorMark {

    private static final Pattern POSITION = Pattern.compile("Position: (\\d+)");
    private final CommandEditor editor;
    /** The failed run whose error position is underlined, so a re-render does not mark it again. */
    private long errorMarked = -1;

    ErrorMark(final CommandEditor editor) {
        this.editor = editor;
    }

    /** Underlines where {@code run}'s error points, when it failed and was not marked yet. */
    void mark(final Optional<SqlRun> run) {
        run.filter(r -> r.status() == RunStatus.FAILED && r.requestId() != errorMarked).ifPresent(r -> {
            errorMarked = r.requestId();
            final int position = position(r.error());
            if (position > 0) {
                editor.markError(r.sql(), position);
            }
        });
    }

    /** The 1-based position a database error names ("Position: 38"), or 0. */
    static int position(final String error) {
        final Matcher m = POSITION.matcher(error == null ? "" : error);
        if (!m.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (final NumberFormatException e) {
            return 0;
        }
    }
}
