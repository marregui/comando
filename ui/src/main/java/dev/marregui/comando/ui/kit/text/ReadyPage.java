package dev.marregui.comando.ui.kit.text;

import java.util.Map;
import java.util.function.Supplier;
import javax.swing.text.View;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.StyleSheet;

import org.jetbrains.annotations.Nullable;

import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Tint;

/**
 * A page {@link HtmlPane#prepare} has made ready for its pane, which {@link HtmlPane#show} puts in place once: a short
 * page as it is, a long one with its document built and laid out, so that putting it in place is short too.
 */
public final class ReadyPage {

    final MarkdownPage page;
    /** The long page's document, laid out; null for a short page. */
    final @Nullable Built built;
    /** Whether the page is put in the colours it has: it could not be rendered in the theme chosen. */
    final boolean asItIs;

    ReadyPage(final MarkdownPage page, final @Nullable Built built) {
        this(page, built, false);
    }

    private ReadyPage(final MarkdownPage page, final @Nullable Built built, final boolean asItIs) {
        this.page = page;
        this.built = built;
        this.asItIs = asItIs;
    }

    /** {@code page} in the colours it has, whichever theme is chosen. */
    static ReadyPage asItIs(final MarkdownPage page) {
        return new ReadyPage(page, null, true);
    }

    /**
     * What a long page was built into.
     *
     * @param document   the page's document
     * @param view       the view of the document's root element, laid out
     * @param width      the width it is laid out at
     * @param styles     the rules it was built under
     * @param ground     the ground those rules were made for
     * @param tint       the tint those rules were made for
     * @param waitingFor the page's diagrams and pictures that were not ready, as {@link HtmlPane} keeps them
     * @param sizedFor   the width its pictures were sized for; -1 when it has none
     */
    record Built(HTMLDocument document, View view, int width, StyleSheet styles, Ground ground, Tint tint,
                 Map<String, Supplier<String>> waitingFor, int sizedFor) {
    }
}
