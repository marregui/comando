package dev.marregui.comando.ui.kit.text;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

/**
 * A page of Markdown rendered and not shown yet. {@link #render} touches no component, so a long text is parsed on the
 * caller's thread, away from the EDT; {@link HtmlPane#showPage} then shows it, on the EDT. Its pictures and diagrams
 * are left to the pane that shows it, as they are sized for its width. Immutable.
 */
public final class MarkdownPage {

    /** What stands in the HTML for a picture or diagram: the page's own text is escaped, so it holds no such tag. */
    private static final Pattern STAND_IN = Pattern.compile("<stand-in:(\\d+)>");

    private final String markdown;
    private final Path folder;
    private final MarkdownHtml.Marks marks;
    private final MarkdownHtml.Anchors anchors;
    /** The ground and the tint chosen when the rendering began, whose colours are in {@link #html}. */
    private final Ground ground;
    private final Tint tint;
    private final String html;
    /** The HTML of each picture and diagram for the pane that shows the page, by its stand-in's number. */
    private final List<Function<HtmlPane, String>> pieces;

    private MarkdownPage(
            final String markdown,
            final Path folder,
            final MarkdownHtml.Marks marks,
            final MarkdownHtml.Anchors anchors,
            final Ground ground,
            final Tint tint,
            final String html,
            final List<Function<HtmlPane, String>> pieces) {
        this.markdown = markdown;
        this.folder = folder;
        this.marks = marks;
        this.anchors = anchors;
        this.ground = ground;
        this.tint = tint;
        this.html = html;
        this.pieces = List.copyOf(pieces);
    }

    /**
     * Renders {@code markdown}, its relative images read from {@code folder} (null: none are), what {@code marks}
     * names shaded as changed, laid out for a comparison as {@code anchors} says. Safe on any thread.
     */
    public static MarkdownPage render(
            final String markdown,
            final Path folder,
            final MarkdownHtml.Marks marks,
            final MarkdownHtml.Anchors anchors) {
        // read before the rendering: a theme chosen while it runs then differs from these
        final Ground ground = Theme.groundChosen();
        final Tint tint = Theme.tint();
        final List<Function<HtmlPane, String>> pieces = new ArrayList<>();
        final String html = MarkdownHtml.render(markdown,
                source -> standIn(pieces, pane -> pane.diagram(source)),
                (destination, alt) -> LocalImages.resolve(folder, destination)
                        .map(file -> standIn(pieces, pane -> pane.picture(file, alt)))
                        .orElse(null),
                marks, anchors);
        return new MarkdownPage(markdown, folder, marks, anchors, ground, tint, html, pieces);
    }

    /** This page, or it rendered again when another ground or tint was chosen since. */
    MarkdownPage inTheThemeChosen() {
        return isInTheThemeChosen() ? this : render(markdown, folder, marks, anchors);
    }

    /** Whether the ground and the tint chosen now are those the page was rendered in. */
    boolean isInTheThemeChosen() {
        return ground == Theme.groundChosen() && tint == Theme.tint();
    }

    /** The page's HTML with its pictures and diagrams as {@code pane} shows them now. EDT only. */
    String htmlFor(final HtmlPane pane) {
        return STAND_IN.matcher(html).replaceAll(
                m -> Matcher.quoteReplacement(pieces.get(Integer.parseInt(m.group(1))).apply(pane)));
    }

    String markdown() {
        return markdown;
    }

    Path folder() {
        return folder;
    }

    MarkdownHtml.Marks marks() {
        return marks;
    }

    MarkdownHtml.Anchors anchors() {
        return anchors;
    }

    private static String standIn(
            final List<Function<HtmlPane, String>> pieces, final Function<HtmlPane, String> piece) {
        pieces.add(piece);
        return "<stand-in:" + (pieces.size() - 1) + ">";
    }
}
