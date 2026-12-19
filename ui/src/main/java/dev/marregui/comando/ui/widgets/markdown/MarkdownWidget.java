package dev.marregui.comando.ui.widgets.markdown;

import java.awt.Point;
import java.nio.file.Files;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;

import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.Widget;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Copyable;
import dev.marregui.comando.ui.contract.capability.Exportable;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.theme.FocusRing;
import dev.marregui.comando.ui.kit.theme.Theme;

/** A Markdown view, rendered: a document or notes Claude places. */
public final class MarkdownWidget implements Widget<ViewSpec.Markdown>, Copyable, Exportable {

    private final HtmlPane pane = new HtmlPane();
    private final JScrollPane scroll = new JScrollPane(pane);
    private String markdown = "";
    /** The file the Markdown shown was read from; empty for none. */
    private String file = "";

    public MarkdownWidget() {
        pane.setBorder(BorderFactory.createEmptyBorder(Theme.PAD, Theme.PAD, Theme.PAD, Theme.PAD));
        FocusRing.install(scroll);
        Capabilities.mark(scroll, this);
    }

    @Override
    public JComponent component() {
        return scroll;
    }

    /**
     * Shows the Markdown at its top. A render of the same document grown or edited in place (a view refreshed while it
     * is followed: the same first {@link #SAME_START} characters) keeps the reader where it was, or at the end when it
     * was at the end; so does the same file read again after it changed on disk. Another document under the same view
     * starts at its top.
     */
    @Override
    public void render(final ViewSpec.Markdown view) {
        final boolean sameFile = !view.file().isEmpty() && view.file().equals(file);
        final boolean first = !sameFile && !sameDocument(markdown, view.markdown());
        final JScrollBar bar = scroll.getVerticalScrollBar();
        final boolean atEnd = bar.getValue() + bar.getVisibleAmount() >= bar.getMaximum() - 4 && bar.getValue() > 0;
        final Point at = scroll.getViewport().getViewPosition();
        markdown = view.markdown();
        file = view.file();
        pane.setMarkdown(markdown);
        if (first) {
            pane.setCaretPosition(0);
            scroll.getViewport().setViewPosition(new Point(0, 0)); // the caret's own scroll stops at the border
            return;
        }
        SwingUtilities.invokeLater(() -> {
            scroll.validate();
            if (atEnd) {
                bar.setValue(bar.getMaximum());
            } else {
                scroll.getViewport().setViewPosition(at);
            }
        });
    }

    static final int SAME_START = 200;

    private static boolean sameDocument(final String before, final String after) {
        if (before.isEmpty()) {
            return false;
        }
        final int n = Math.min(SAME_START, Math.min(before.length(), after.length()));
        return before.regionMatches(0, after, 0, n);
    }

    @Override
    public String copyText() {
        final String selected = pane.getSelectedText();
        return selected != null ? selected : markdown;
    }

    /** A selection is part of the markdown, so there is something to copy when the markdown is not empty. */
    @Override
    public boolean canCopy() {
        return !markdown.isEmpty();
    }

    @Override
    public String exportName() {
        return "view.md";
    }

    @Override
    public Export prepare() {
        final String text = markdown;
        return file -> Files.writeString(file, text);
    }
}
