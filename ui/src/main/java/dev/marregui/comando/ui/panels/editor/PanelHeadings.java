package dev.marregui.comando.ui.panels.editor;

import java.awt.Point;
import java.awt.geom.Rectangle2D;
import java.util.function.BooleanSupplier;
import javax.swing.JScrollPane;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;

import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;

/**
 * Takes a panel to one of its headings: the preview scrolls it to the top, now when its page is shown and laid out,
 * else once it is; the text puts its line at the top. EDT only.
 */
final class PanelHeadings {

    private final CommandEditor editor;
    private final HtmlPane rendered;
    private final JScrollPane renderedScroll;
    private final BooleanSupplier previewing;
    /** A heading the preview scrolls to once it is laid out; null when none waits. */
    private String pendingHeading;
    /** The page asked for is not shown yet, so the heading may not be in the one on screen. */
    private boolean pageAwaited;

    PanelHeadings(
            final CommandEditor editor,
            final HtmlPane rendered,
            final JScrollPane renderedScroll,
            final BooleanSupplier previewing
    ) {
        this.editor = editor;
        this.rendered = rendered;
        this.renderedScroll = renderedScroll;
        this.previewing = previewing;
    }

    /**
     * Goes to {@code section}: the preview scrolls its heading to the top, the text puts its line at the top with the
     * caret at its start; the keyboard goes there.
     */
    void goTo(final MarkdownHtml.Section section) {
        if (previewing.getAsBoolean()) {
            show(section.id());
            rendered.requestFocusInWindow();
            return;
        }
        final RSyntaxTextArea area = editor.area();
        try {
            final int at = area.getLineStartOffset(Math.min(section.line(), Math.max(0, area.getLineCount() - 1)));
            area.setCaretPosition(at);
            final Rectangle2D r = area.modelToView2D(at);
            if (r != null && SwingUtilities.getAncestorOfClass(JViewport.class, area) instanceof JViewport port) {
                final int max = Math.max(0, area.getHeight() - port.getExtentSize().height);
                port.setViewPosition(new Point(port.getViewPosition().x, Math.min(max, (int) r.getY())));
            }
        } catch (final BadLocationException _) {
            return;
        }
        area.requestFocusInWindow();
    }

    /**
     * Scrolls the preview to the heading whose id is {@code fragment}: now when it is laid out, else once it is. A
     * panel showing its text, not the preview, stays as it is.
     */
    void show(final String fragment) {
        if (!previewing.getAsBoolean()) {
            return;
        }
        pendingHeading = fragment;
        laidOut();
    }

    /** The preview was laid out: the heading waiting for it scrolls to the top. */
    void laidOut() {
        if (pendingHeading == null || pageAwaited || !previewing.getAsBoolean() || renderedScroll.getHeight() <= 0) {
            return;
        }
        final String heading = pendingHeading;
        pendingHeading = null;
        rendered.scrollToHeading(heading);
    }

    /** The preview's page is being rendered: a heading asked for waits until {@link #pageShown}. */
    void awaitPage() {
        pageAwaited = true;
    }

    /** The preview shows the page rendered: a heading waiting for it scrolls to the top once it is laid out. */
    void pageShown() {
        pageAwaited = false;
        laidOut();
    }

    /** The text shows: no heading waits for the preview. */
    void forget() {
        pendingHeading = null;
        pageAwaited = false;
    }
}
