package dev.marregui.comando.ui.panels.editor;

import java.awt.Dimension;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.HierarchyEvent;
import java.awt.geom.Rectangle2D;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;

import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.overlay.Flash;
import dev.marregui.comando.ui.kit.text.LogLines;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;

/**
 * Moves a log's view in its panel: it keeps the view at the log's end as the log grows, until the reader scrolls up,
 * and brings a log entry asked for into view once the text holds it. EDT only.
 */
final class LogView {

    private final CommandEditor editor;
    /** Whether the panel holds a log now. */
    private final BooleanSupplier isLog;
    /**
     * A log's view shows its end, so what is appended keeps it there: true when it opens, then as the reader leaves it,
     * scrolled up to read, or brings it back to the end. Read and written on the EDT.
     */
    private boolean followsEnd = true;
    /** The view moves because a reload moves it, not the reader: {@link #followsEnd} stays as it was. */
    private boolean reloading;
    /** The log's viewport, watched once the panel holds a log. */
    private JViewport watched;
    /** The log entry's time to scroll to once the text holds it, {@link Long#MIN_VALUE} when none waits. EDT only. */
    private long pendingEntry = Long.MIN_VALUE;
    /** When that wait ends, on {@link System#nanoTime}'s clock. */
    private long pendingEntryUntilNanos;

    LogView(final CommandEditor editor, final BooleanSupplier isLog) {
        this.editor = editor;
        this.isLog = isLog;
    }

    /** A log was opened in the panel: the caret goes to its end, which the view follows from now. */
    void opened() {
        followEnd();
        followsEnd = true;
        watchView();
    }

    /** Whether new lines keep the log's view at its end. */
    boolean followsEnd() {
        return followsEnd;
    }

    /**
     * A log is a live view of its file: what was appended is added at the end, and the reader's caret, selection and
     * scroll stay as they were; while the view shows the end it stays at the end. A file that did not grow from the
     * text shown (rolled over, truncated) replaces it.
     */
    void reload(final String text) {
        final RSyntaxTextArea area = editor.area();
        final boolean follow = followsEnd;
        final boolean selecting = area.getSelectionStart() != area.getSelectionEnd();
        reloading = true;
        try {
            final String shown = editor.text();
            if (text.length() >= shown.length() && text.startsWith(shown)) {
                if (text.length() > shown.length()) {
                    editor.grow(text.substring(shown.length()));
                }
            } else {
                editor.reload(text);
            }
            if (follow) {
                if (!selecting) {
                    followEnd();
                }
                showEnd();
            }
        } finally {
            reloading = false;
        }
    }

    /** Shows the entry written at {@code atMillis} once the text holds it, waiting at most {@code waitMillis}. */
    void showEntry(final long atMillis, final long waitMillis) {
        pendingEntry = atMillis;
        pendingEntryUntilNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        showPendingEntry();
    }

    void showPendingEntry() {
        if (pendingEntry == Long.MIN_VALUE) {
            return;
        }
        if (System.nanoTime() - pendingEntryUntilNanos > 0) {
            pendingEntry = Long.MIN_VALUE;
            return;
        }
        final RSyntaxTextArea area = editor.area();
        final JViewport port = (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, area);
        if (port == null || port.getHeight() <= 0) {
            return;
        }
        final int at = LogLines.offsetOf(editor.text(), pendingEntry);
        if (at < 0) {
            return;
        }
        pendingEntry = Long.MIN_VALUE;
        area.setCaretPosition(at);
        try {
            final Rectangle2D line = area.modelToView2D(at);
            final int height = port.getExtentSize().height;
            area.scrollRectToVisible(new Rectangle(0, Math.max(0, (int) line.getY() - height / 3), 1, height));
        } catch (final BadLocationException _) {
            return; // the offset was just found in this text
        }
        Flash.line(area, at);
    }

    private void followEnd() {
        editor.area().setCaretPosition(editor.area().getDocument().getLength());
    }

    /** Scrolls the log's view to its last line, the caret and the selection left where they are. */
    private void showEnd() {
        final JViewport v = viewport();
        if (v == null || v.getView() == null) {
            return;
        }
        // the text grew: the view takes its new height now, laid out directly (validate waits for a window on screen)
        v.doLayout();
        final int bottom = Math.max(0, v.getView().getHeight() - v.getExtentSize().height);
        if (v.getViewPosition().y != bottom) {
            v.setViewPosition(new Point(v.getViewPosition().x, bottom));
        }
    }

    /** Whether the view shows the text's last line. */
    private boolean viewAtEnd(final JViewport v) {
        final Rectangle seen = v.getViewRect();
        return seen.y + seen.height >= v.getView().getHeight() - editor.area().getLineHeight();
    }

    private JViewport viewport() {
        return (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, editor.area());
    }

    /**
     * Watches the log's view: the reader scrolling up stops the following, back to the end resumes it; a log that
     * comes back to the front while following shows its end, as it grew while hidden.
     */
    private void watchView() {
        final JViewport v = viewport();
        if (v == null || v == watched) {
            return;
        }
        watched = v;
        final Dimension[] extent = {v.getExtentSize()};
        v.addChangeListener(_ -> {
            final Dimension now = v.getExtentSize();
            // laid out with a size: a tab never shown has none, and nothing scrolls it
            if (reloading || !isLog.getAsBoolean() || now.height <= 0) {
                return;
            }
            if (!now.equals(extent[0])) {
                // the view was resized or laid out, not scrolled: a log that follows its end shows it again
                extent[0] = now;
                if (followsEnd) {
                    Edt.later(this::showEndFollowing);
                }
                return;
            }
            followsEnd = viewAtEnd(v);
        });
        editor.area().addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && editor.area().isShowing()
                    && isLog.getAsBoolean() && followsEnd) {
                Edt.later(this::showEndFollowing);
            }
        });
    }

    /** Shows the end of a log that still follows it, without the move counting as the reader's. */
    private void showEndFollowing() {
        if (!followsEnd || !isLog.getAsBoolean()) {
            return;
        }
        reloading = true;
        try {
            showEnd();
        } finally {
            reloading = false;
        }
    }
}
