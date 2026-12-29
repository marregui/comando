package dev.marregui.comando.ui.kit.text;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JScrollPane;

import dev.marregui.comando.ui.kit.theme.FocusRing;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * Markdown rendered as comando shows it wherever a text is read rather than edited: an {@link HtmlPane} on the editors'
 * paper, padded, in a borderless scroll pane, its relative images read from the file's folder. An editor panel's
 * preview is one; the comparison window's two rendered sides are two.
 */
public final class RenderedMarkdown {

    private final HtmlPane pane = new HtmlPane();
    private final JScrollPane scroll = new JScrollPane(pane);

    public RenderedMarkdown() {
        pane.setBorder(BorderFactory.createEmptyBorder(Theme.PAD, Theme.PAD * 2, Theme.PAD, Theme.PAD * 2));
        FocusRing.install(scroll);
    }

    public JComponent component() {
        return scroll;
    }

    public JScrollPane scroll() {
        return scroll;
    }

    public HtmlPane pane() {
        return pane;
    }

    /** Shows {@code page}, which the pane has made ready, from its top. EDT only. */
    public void show(final ReadyPage page) {
        pane.show(page);
        pane.setCaretPosition(0);
    }
}
