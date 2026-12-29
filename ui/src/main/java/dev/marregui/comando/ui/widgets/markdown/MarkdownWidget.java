package dev.marregui.comando.ui.widgets.markdown;

import java.awt.Point;
import java.nio.file.Files;
import java.util.function.Function;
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
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.MarkdownPage;
import dev.marregui.comando.ui.kit.text.ReadyPage;
import dev.marregui.comando.ui.kit.theme.FocusRing;
import dev.marregui.comando.ui.kit.theme.Theme;

/** A Markdown view, rendered: a document or notes Claude places. */
public final class MarkdownWidget implements Widget<ViewSpec.Markdown>, Copyable, Exportable {

    static final int SAME_START = 200;

    private final HtmlPane pane = new HtmlPane();
    private final JScrollPane scroll = new JScrollPane(pane);

    /** Renders a text, off the EDT; package-visible for tests, which set one that fails. */
    Function<String, MarkdownPage> renderer =
            text -> MarkdownPage.render(text, null, MarkdownHtml.Marks.NONE, MarkdownHtml.Anchors.NONE);

    private String markdown = "";
    /** The file the Markdown shown was read from; empty for none. */
    private String file = "";
    /** Counts the renders asked for; only the newest's page is shown. */
    private long asked;
    /** The next page shown starts at its top: a render that asked for it may be passed over by a newer one. */
    private boolean fromTop;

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
     * starts at its top. Rendering runs off the EDT, and only the newest page is shown. A text whose rendering fails is
     * shown as written, under a line that says so.
     */
    @Override
    public void render(final ViewSpec.Markdown view) {
        final boolean sameFile = !view.file().isEmpty() && view.file().equals(file);
        fromTop |= !sameFile && !sameDocument(markdown, view.markdown());
        final String text = view.markdown();
        markdown = text;
        file = view.file();
        final long mine = ++asked;
        UiErrands.start("markdown-render", () -> {
            final MarkdownPage page;
            try {
                page = renderer.apply(text);
            } catch (final RuntimeException | StackOverflowError e) {
                Edt.later(() -> {
                    if (mine == asked) {
                        showAsWritten(text);
                    }
                });
                throw e; // the errand logs it
            }
            Edt.later(() -> {
                if (mine == asked) {
                    pane.prepare(page, ready -> {
                        if (mine == asked) {
                            show(ready);
                        }
                    });
                }
            });
        });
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

    private static boolean sameDocument(final String before, final String after) {
        if (before.isEmpty()) {
            return false;
        }
        final int n = Math.min(SAME_START, Math.min(before.length(), after.length()));
        return before.regionMatches(0, after, 0, n);
    }

    private void showAsWritten(final String text) {
        fromTop = false;
        pane.setHtml("<p><i>Not rendered: the Markdown reader failed on this text. It is shown as written.</i></p><pre>"
                + MarkdownHtml.escape(text) + "</pre>");
        pane.setCaretPosition(0);
    }

    private void show(final ReadyPage page) {
        final boolean first = fromTop;
        fromTop = false;
        final JScrollBar bar = scroll.getVerticalScrollBar();
        final boolean atEnd = bar.getValue() + bar.getVisibleAmount() >= bar.getMaximum() - 4 && bar.getValue() > 0;
        final Point at = scroll.getViewport().getViewPosition();
        pane.show(page);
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
}
