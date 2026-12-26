package dev.marregui.comando.ui.kit.text;

import java.util.List;
import javax.swing.text.BadLocationException;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.fife.ui.rtextarea.RTextScrollPane;

import dev.marregui.comando.ui.kit.theme.Theme;

/** A unified diff of two texts with added and removed lines highlighted. */
public final class DiffPane {

    /**
     * How long the diff may take on the EDT, in milliseconds, before the text is shown as replaced whole. Chosen, not
     * measured: a pause that short is not noticed.
     */
    private static final long DIFF_MILLIS = 50;

    private final RSyntaxTextArea area = Editors.viewer("");
    private final RTextScrollPane scroll = Editors.scroll(area, false);

    public DiffPane() {
        area.setHighlightCurrentLine(false);
    }

    public RTextScrollPane component() {
        return scroll;
    }

    public RSyntaxTextArea area() {
        return area;
    }

    /**
     * Shows the diff of {@code before} and {@code after}, or "(no changes)" when they are equal; two long texts with
     * little in common are shown as one replaced by the other, and a last line says so.
     */
    public void show(final String path, final String before, final String after) {
        final Diffs.Unified diff = Diffs.unified(path, before, after, DIFF_MILLIS);
        final List<String> lines = diff.lines();
        final StringBuilder text = new StringBuilder();
        for (final String l : lines) {
            text.append(l).append('\n');
        }
        if (lines.isEmpty()) {
            text.append("(no changes)\n");
        }
        if (!diff.note().isEmpty()) {
            text.append('(').append(diff.note()).append(")\n");
        }
        area.setText(text.toString());
        area.removeAllLineHighlights();
        for (int i = 0; i < lines.size(); i++) {
            final String l = lines.get(i);
            try {
                if (Diffs.isAdded(i, l)) {
                    area.addLineHighlight(i, Theme.content().added);
                } else if (Diffs.isRemoved(i, l)) {
                    area.addLineHighlight(i, Theme.content().removed);
                }
            } catch (final BadLocationException e) {
                throw new IllegalStateException(e);
            }
        }
        area.setCaretPosition(0);
    }
}
