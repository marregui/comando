package dev.marregui.comando.ui.panels.editor;

import java.awt.Rectangle;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultHighlighter;
import javax.swing.text.Highlighter;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;

import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.text.HitMarks;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;

/**
 * Marks a search's hits in the panel's text (record 141), the current one brighter with the caret on it, scrolled to
 * the middle of the view once the text is laid out. EDT only.
 */
final class TextHits {

    private final CommandEditor editor;
    private final Highlighter.HighlightPainter hitPainter =
            new DefaultHighlighter.DefaultHighlightPainter(Theme.FIND_MATCH);
    private final Highlighter.HighlightPainter currentHitPainter =
            new DefaultHighlighter.DefaultHighlightPainter(Theme.FIND_CURRENT);
    /** The highlights of the hits marked, taken off as the text changes. EDT only. */
    private final List<Object> hitTags = new ArrayList<>();
    /** The marks shown, start and end each, in the text's order. EDT only. */
    private List<int[]> hitMarks = List.of();
    /** Where the current hit's mark starts; -1 for none. EDT only. */
    private int currentHit = -1;
    /** Where the caret was put for the current hit, scrolled to the middle once laid out; -1 for none. EDT only. */
    private int hitCaret = -1;
    /** The current hit waits for the text to be laid out to come to the middle of the view. EDT only. */
    private boolean hitWaits;
    /** The text shows a search's hits: a Markdown document shows its text, where they are marked. EDT only. */
    private boolean showsHits;

    TextHits(final CommandEditor editor) {
        this.editor = editor;
    }

    /**
     * Marks {@code marks} in the text, the current one brighter with the caret on it and scrolled to the middle; the
     * marks before go. Once they are marked, and before the caret moves, {@code showText} has the panel show its text
     * when it shows hits.
     */
    void show(final HitMarks marks, final Runnable showText) {
        clear();
        final Map<Integer, Integer> ends = new TreeMap<>();
        int caret = -1;
        for (int i = 0; i < marks.hits().size(); i++) {
            final HitMarks.Hit hit = marks.hits().get(i);
            final String line = lineText(hit.line());
            if (line == null) {
                // a hit on the file's name, or on a line the text no longer has: the file's top
                if (i == marks.current()) {
                    caret = 0;
                }
                continue;
            }
            final int lineStart = lineStart(hit.line());
            final List<Integer> starts = hit.startsIn(line);
            for (final int start : starts) {
                ends.put(lineStart + start, lineStart + start + hit.match().length());
            }
            if (i == marks.current()) {
                currentHit = starts.isEmpty() ? -1 : lineStart + hit.nearestIn(line, starts);
                caret = starts.isEmpty() ? lineStart : currentHit;
                showsHits = true;
            }
        }
        final Highlighter highlighter = editor.area().getHighlighter();
        final List<int[]> made = new ArrayList<>();
        try {
            for (final Map.Entry<Integer, Integer> e : ends.entrySet()) {
                final Highlighter.HighlightPainter painter = e.getKey() == currentHit ? currentHitPainter : hitPainter;
                hitTags.add(highlighter.addHighlight(e.getKey(), e.getValue(), painter));
                made.add(new int[]{e.getKey(), e.getValue()});
            }
        } catch (final BadLocationException e) {
            throw new IllegalStateException("a mark lies on a line of the text", e);
        }
        hitMarks = List.copyOf(made);
        showsHits |= !made.isEmpty();
        if (showsHits) {
            showText.run();
        }
        if (caret >= 0) {
            editor.area().setCaretPosition(caret);
            hitCaret = caret;
            // once the caret has scrolled itself into view and the text card is laid out
            Edt.later(this::centre);
        }
    }

    void clear() {
        if (hitTags.isEmpty() && hitCaret < 0) {
            return;
        }
        final Highlighter highlighter = editor.area().getHighlighter();
        for (final Object tag : hitTags) {
            highlighter.removeHighlight(tag);
        }
        hitTags.clear();
        hitMarks = List.of();
        currentHit = -1;
        hitCaret = -1;
        hitWaits = false;
    }

    /** The marks of the hits shown, start and end each, in the text's order. */
    List<int[]> marks() {
        return hitMarks;
    }

    /** Where the current hit's mark starts, -1 for none. */
    int current() {
        return currentHit;
    }

    /** Whether the text shows a search's hits, since the first that was marked. */
    boolean shown() {
        return showsHits;
    }

    /** The text was laid out: the current hit that waited for it comes to the middle of the view. */
    void laidOut() {
        if (hitWaits) {
            centre();
        }
    }

    /**
     * Scrolls the current hit to the middle of the view; a text not laid out yet does it once it is. A hit on the
     * file's name shows its top.
     */
    private void centre() {
        hitWaits = false;
        if (hitCaret < 0) {
            return;
        }
        final RSyntaxTextArea area = editor.area();
        final JViewport port = (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, area);
        if (port == null || port.getExtentSize().height <= 0) {
            hitWaits = true;
            return;
        }
        try {
            final Rectangle2D at = area.modelToView2D(Math.min(hitCaret, area.getDocument().getLength()));
            if (at == null) {
                hitWaits = true;
                return;
            }
            final int height = port.getExtentSize().height;
            area.scrollRectToVisible(new Rectangle(0, Math.max(0, (int) at.getY() - height / 2), 1, height));
        } catch (final BadLocationException _) {
            // the offset is clamped to the text
        }
    }

    /** The text of line {@code number}, from 1, without its line end; null for a line the text does not have. */
    private String lineText(final int number) {
        final RSyntaxTextArea area = editor.area();
        if (number <= 0 || number > area.getLineCount()) {
            return null;
        }
        try {
            final int start = area.getLineStartOffset(number - 1);
            final String text = area.getText(start, area.getLineEndOffset(number - 1) - start);
            return text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
        } catch (final BadLocationException e) {
            throw new IllegalStateException("the line is in the text", e);
        }
    }

    private int lineStart(final int number) {
        try {
            return editor.area().getLineStartOffset(number - 1);
        } catch (final BadLocationException e) {
            throw new IllegalStateException("the line is in the text", e);
        }
    }
}
