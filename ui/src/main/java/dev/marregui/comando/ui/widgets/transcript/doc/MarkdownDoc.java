package dev.marregui.comando.ui.widgets.transcript.doc;

import java.util.ArrayList;
import java.util.List;

import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableBody;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.Emphasis;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.node.Text;
import org.commonmark.node.ThematicBreak;
import org.commonmark.parser.Parser;

import dev.marregui.comando.ui.kit.text.Fences;
import dev.marregui.comando.ui.kit.text.NoteLinks;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.text.TextLinks;

/**
 * Markdown to the transcript's paragraph list. A soft line break stays a line break: Claude's text uses
 * single newlines as line ends. Raw HTML is kept as literal text. {@code path:line} references in text and
 * code spans become links, and so do web addresses and {@code [[name]]} notes outside code spans.
 */
public final class MarkdownDoc {

    private static final List<Extension> EXTENSIONS = List.of(TablesExtension.create());
    private static final Parser PARSER = Parser.builder().extensions(EXTENSIONS).build();

    private MarkdownDoc() {
    }

    public static List<Para> parse(final String markdown) {
        return parse(markdown, true);
    }

    /**
     * The paragraphs of {@code markdown} with their text as {@link #parse} gives it; {@code links} false leaves out the
     * links, which change no text but a {@code [[name]]} note's, so a find reads the text without looking for them.
     */
    public static List<Para> parse(final String markdown, final boolean links) {
        final List<Para> out = new ArrayList<>();
        blocks(PARSER.parse(markdown), 0, links, out);
        return out;
    }

    private static void blocks(final Node parent, final int depth, final boolean links, final List<Para> out) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNext()) {
            block(n, depth, "", links, out);
        }
    }

    private static void block(
            final Node n,
            final int depth,
            final String marker,
            final boolean links,
            final List<Para> out
    ) {
        switch (n) {
            case Heading h -> out.add(new Para.Text(Para.Kind.HEADING, h.getLevel(), depth, "", inlines(h, links)));
            case Paragraph p -> out.add(new Para.Text(Para.Kind.PARAGRAPH, 0, depth, marker, inlines(p, links)));
            case FencedCodeBlock c ->
                    out.add(new Para.Code(Fences.language(c.getInfo()), trimEnd(c.getLiteral()), depth));
            case IndentedCodeBlock c -> out.add(new Para.Code("", trimEnd(c.getLiteral()), depth));
            case HtmlBlock h -> out.add(new Para.Code("", trimEnd(h.getLiteral()), depth));
            case ThematicBreak _ -> out.add(new Para.Rule(depth));
            case BulletList l -> items(l, depth, false, 0, links, out);
            case OrderedList l -> items(l, depth, true, l.getMarkerStartNumber() == null ? 1 : l.getMarkerStartNumber(),
                    links, out);
            case BlockQuote q -> {
                for (Node c = q.getFirstChild(); c != null; c = c.getNext()) {
                    if (c instanceof Paragraph p) {
                        out.add(new Para.Text(Para.Kind.QUOTE, 0, depth, "", inlines(p, links)));
                    } else {
                        block(c, depth + 1, "", links, out);
                    }
                }
            }
            case TableBlock t -> out.add(table(t, depth, links));
            default -> blocks(n, depth, links, out);
        }
    }

    private static void items(
            final Node list,
            final int depth,
            final boolean ordered,
            final int start,
            final boolean links,
            final List<Para> out
    ) {
        int number = start;
        for (Node item = list.getFirstChild(); item != null; item = item.getNext()) {
            if (!(item instanceof ListItem)) {
                continue;
            }
            final String marker = ordered ? number++ + "." : depth % 2 == 0 ? "•" : "◦";
            boolean first = true;
            for (Node c = item.getFirstChild(); c != null; c = c.getNext()) {
                if (c instanceof Paragraph p) {
                    out.add(new Para.Text(Para.Kind.ITEM, 0, depth + 1, first ? marker : "", inlines(p, links)));
                } else {
                    if (first) {
                        out.add(new Para.Text(Para.Kind.ITEM, 0, depth + 1, marker, List.of()));
                    }
                    block(c, depth + 1, "", links, out);
                }
                first = false;
            }
            if (first) {
                out.add(new Para.Text(Para.Kind.ITEM, 0, depth + 1, marker, List.of()));
            }
        }
    }

    private static Para.Table table(final TableBlock t, final int depth, final boolean links) {
        final List<List<List<Span>>> rows = new ArrayList<>();
        for (Node section = t.getFirstChild(); section != null; section = section.getNext()) {
            if (section instanceof TableHead || section instanceof TableBody) {
                for (Node row = section.getFirstChild(); row != null; row = row.getNext()) {
                    if (row instanceof TableRow) {
                        final List<List<Span>> cells = new ArrayList<>();
                        for (Node cell = row.getFirstChild(); cell != null; cell = cell.getNext()) {
                            if (cell instanceof TableCell) {
                                cells.add(inlines(cell, links));
                            }
                        }
                        rows.add(cells);
                    }
                }
            }
        }
        return new Para.Table(rows, depth);
    }

    private static List<Span> inlines(final Node parent, final boolean links) {
        final List<Span> out = new ArrayList<>();
        inline(parent, 0, "", links, out);
        return merge(out);
    }

    private static void inline(
            final Node parent,
            final int style,
            final String href,
            final boolean links,
            final List<Span> out
    ) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNext()) {
            switch (n) {
                case Text t -> text(t.getLiteral(), style, href, links, out);
                case Code c -> text(c.getLiteral(), style | Span.CODE, href, links, out);
                case Emphasis e -> inline(e, style | Span.ITALIC, href, links, out);
                case StrongEmphasis e -> inline(e, style | Span.BOLD, href, links, out);
                case Link l -> inline(l, style, l.getDestination() == null ? "" : l.getDestination(), links, out);
                case Image i -> inline(i, style | Span.ITALIC, href, links, out);
                case SoftLineBreak _ -> out.add(new Span("\n", style, href));
                case HardLineBreak _ -> out.add(new Span("\n", style, href));
                case HtmlInline h -> out.add(new Span(h.getLiteral(), style, href));
                default -> inline(n, style, href, links, out);
            }
        }
    }

    /**
     * Adds text, splitting out its links unless the text is inside a link: {@code path:line} references, web addresses,
     * and {@code [[name]]} notes, shown as their labels ({@link TextLinks}). A code span is as written, as on the
     * rendered page: only its {@code path:line} references are links.
     */
    private static void text(
            final String text,
            final int style,
            final String href,
            final boolean links,
            final List<Span> out
    ) {
        if (!href.isEmpty() || (!links && ((style & Span.CODE) != 0 || !text.contains("[[")))) {
            // without links, only a [[name]] note outside code changes the text: it reads as its label
            out.add(new Span(text, style, href));
            return;
        }
        final boolean code = (style & Span.CODE) != 0;
        int at = 0;
        for (final TextLinks.Ref r : TextLinks.refs(text, false)) {
            if (code && !r.href().startsWith(SourceLinks.SCHEME)) {
                continue;
            }
            if (r.start() > at) {
                out.add(new Span(text.substring(at, r.start()), style, ""));
            }
            out.add(new Span(NoteLinks.is(r.href()) ? r.label() : text.substring(r.start(), r.end()), style, r.href()));
            at = r.end();
        }
        if (at < text.length()) {
            out.add(new Span(text.substring(at), style, ""));
        }
    }

    /** Joins neighbours with the same style and link, so a paragraph is a few runs, not one per token. */
    private static List<Span> merge(final List<Span> spans) {
        final List<Span> out = new ArrayList<>(spans.size());
        for (final Span s : spans) {
            if (s.text().isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                final Span last = out.getLast();
                if (last.style() == s.style() && last.href().equals(s.href())) {
                    out.set(out.size() - 1, new Span(last.text() + s.text(), s.style(), s.href()));
                    continue;
                }
            }
            out.add(s);
        }
        return out;
    }

    private static String trimEnd(final String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return s.substring(0, end);
    }
}
