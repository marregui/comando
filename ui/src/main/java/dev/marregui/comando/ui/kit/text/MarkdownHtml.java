package dev.marregui.comando.ui.kit.text;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Code;
import org.commonmark.node.CustomNode;
import org.commonmark.node.Document;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Heading;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SourceSpan;
import org.commonmark.node.Text;
import org.commonmark.node.ThematicBreak;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.NodeRenderer;
import org.commonmark.renderer.html.AttributeProvider;
import org.commonmark.renderer.html.HtmlNodeRendererContext;
import org.commonmark.renderer.html.HtmlRenderer;
import org.commonmark.renderer.html.HtmlWriter;

import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * Markdown to HTML for Swing's HTML 3.2 renderer. Raw HTML in the source is escaped, not rendered. An image is
 * what the caller's {@link Pictures} makes of it, the picture of a file on this machine; else its alt text: Swing
 * would fetch the image's URL while laying out, and the Markdown may come from Claude, so an image link in a plan or a
 * view would be a network request nobody approved. A code block that names its language takes the editors' syntax
 * colours. A heading has the id GitHub gives it, which a link to {@code #} and that id names. With {@link Marks}, the
 * blocks whose source lines changed are shaded as a comparison shades lines, and the words that changed inside them
 * more strongly: the rendered sides of a comparison read as its texts do. With {@link Anchors}, each block says its
 * source line and a side can leave gaps, so the two sides of a comparison lie level. A web address in the text is a
 * link, and so is a wiki link, {@code [[name]]}, shown as its label ({@link NoteLinks}); front matter at the top shows
 * as its facts, a key and its value a row ({@link FrontMatter}).
 */
public final class MarkdownHtml {

    /** The attribute in which a block says its source line, with {@link Anchors}. */
    public static final String LINE = "data-line";
    /**
     * The tag of a block that a gap's empty block can stand above, and its line: not a list or a row, which take no
     * block among their items. Text and code are escaped, so only a tag matches.
     */
    private static final Pattern ANCHORED =
            Pattern.compile("<(?!(?:tr|li|ul|ol)\\b)\\w+[^>]* " + LINE + "=\"(\\d+)\"[^>]*>");
    /**
     * What a gap's empty block adds to the gap's height: an empty block is one line tall at least, so its line is
     * written at the smallest size, which leaves a gap of a point or two as near as a block can be.
     */
    private static final String SMALLEST_LINE = "; font-size: 1pt";
    /** The top padding of a table's cell, {@code 2px} in {@link HtmlPane#styles}, in the points a gap counts. */
    private static final int CELL_TOP = 2;

    /**
     * Every table is a {@code grid}, its cells one pixel apart so the table's ground draws the lines between them
     * ({@link HtmlPane#styles}), and says {@code border="0"}, which is how Swing draws one without it: each cell reads
     * its table's border and, when the table has none, Swing parses the missing value as a number and catches the
     * failure, once per cell of every page drawn.
     */
    private static final AttributeProvider TABLE_GRID = (node, _, attributes) -> {
        if (node instanceof TableBlock) {
            attributes.put("class", "grid");
            attributes.put("cellspacing", "1");
            attributes.put("border", "0");
        }
    };

    private static final List<Extension> EXTENSIONS = List.of(TablesExtension.create());
    private static final Parser PARSER = Parser.builder().extensions(EXTENSIONS).build();
    /** The parser for a marked text: every block and every run of text knows where its source is. */
    private static final Parser SPANNING = Parser.builder().extensions(EXTENSIONS)
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder()
            .extensions(EXTENSIONS)
            .escapeHtml(true)
            .sanitizeUrls(true)
            .softbreak("<br>")
            .attributeProviderFactory(_ -> new HeadingIds())
            .attributeProviderFactory(_ -> TABLE_GRID)
            .nodeRendererFactory(c -> new ImageAsText(c, Pictures.NONE))
            .nodeRendererFactory(c -> new ColouredCode(c, null, Marks.NONE, false))
            .nodeRendererFactory(NoteLinkHtml::new)
            .build();

    /**
     * What a heading's id leaves out of its text: all but letters, marks, digits, connectors such as {@code _}, spaces
     * and hyphens.
     */
    private static final Pattern NOT_IN_SLUG = Pattern.compile("[^\\p{L}\\p{M}\\p{N}\\p{Pc} -]");

    private MarkdownHtml() {
    }

    /** Markdown to HTML, a Mermaid block shown as code. */
    public static String render(final String markdown) {
        return render(markdown, null);
    }

    /**
     * Markdown to HTML; a {@code mermaid} code block becomes what {@code mermaid} makes of its text, the picture or
     * the source with a note. Without it, a Mermaid block shows as code.
     */
    public static String render(final String markdown, final Function<String, String> mermaid) {
        return render(markdown, mermaid, Pictures.NONE);
    }

    /** As {@link #render(String, Function)}, an image link shown as {@code pictures} makes it. */
    public static String render(final String markdown, final Function<String, String> mermaid,
                                final Pictures pictures) {
        return render(markdown, mermaid, pictures, Marks.NONE);
    }

    /** As {@link #render(String, Function, Pictures)}, what {@code marks} names shaded as changed. */
    public static String render(final String markdown, final Function<String, String> mermaid, final Pictures pictures,
                                final Marks marks) {
        return render(markdown, mermaid, pictures, marks, Anchors.NONE);
    }

    /** As {@link #render(String, Function, Pictures, Marks)}, laid out for a comparison as {@code anchors} says. */
    public static String render(final String markdown, final Function<String, String> mermaid, final Pictures pictures,
                                final Marks marks, final Anchors anchors) {
        final boolean marked = marks.any();
        final HtmlRenderer.Builder b = HtmlRenderer.builder()
                .extensions(EXTENSIONS)
                .escapeHtml(true)
                .sanitizeUrls(true)
                .softbreak("<br>")
                .attributeProviderFactory(_ -> new HeadingIds())
                .attributeProviderFactory(_ -> TABLE_GRID)
                .nodeRendererFactory(c -> new ImageAsText(c, pictures))
                .nodeRendererFactory(c -> new ColouredCode(c, mermaid, marks, anchors.lines()))
                .nodeRendererFactory(NoteLinkHtml::new);
        if (marked) {
            b.attributeProviderFactory(_ -> new ShadedBlocks(marks))
                    .nodeRendererFactory(c -> new ShadedWords(c, marks));
        }
        if (anchors.lines()) {
            b.attributeProviderFactory(_ -> new LineAnchors(anchors.gaps()));
        }
        final boolean plain = mermaid == null && pictures == Pictures.NONE && !marked && !anchors.lines();
        final HtmlRenderer renderer = plain ? RENDERER : b.build();
        final FrontMatter.Split front = FrontMatter.split(markdown);
        final Node document = (marked || anchors.lines() ? SPANNING : PARSER).parse(front.body());
        linkText(document);
        final String html = (front.any() ? facts(front.facts()) : "") + renderer.render(document);
        // Swing's renderer draws <pre><code> with a wrapping paragraph margin
        final String drawn = html.replace("<pre><code", "<pre class=\"code\"><code");
        if (!anchors.lines()) {
            return drawn;
        }
        return withGaps(drawn.replace("<pre " + LINE, "<pre class=\"code\" " + LINE), anchors.gaps());
    }

    /**
     * The headings of {@code markdown}, in order, with the ids {@link #render} gives them: front matter is no heading,
     * nor is a {@code #} in a code block.
     */
    public static List<Section> sections(final String markdown) {
        final Node document = SPANNING.parse(FrontMatter.split(markdown).body());
        linkText(document);
        final HeadingIds ids = new HeadingIds();
        final List<Section> out = new ArrayList<>();
        document.accept(new AbstractVisitor() {
            @Override
            public void visit(final Heading heading) {
                final StringBuilder text = new StringBuilder();
                HeadingIds.headingText(heading, text);
                final List<SourceSpan> spans = heading.getSourceSpans();
                final int line = spans.isEmpty() ? 0 : spans.getFirst().getLineIndex();
                out.add(new Section(heading.getLevel(), text.toString().strip(),
                        ids.unique(slug(text.toString())), line));
            }
        });
        return out;
    }

    /** {@code text} with {@code &}, {@code <} and {@code >} escaped for HTML. */
    public static String escape(final String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** The front matter's facts as a table: the key muted, the value with its links. */
    static String facts(final List<FrontMatter.Fact> facts) {
        final StringBuilder out = new StringBuilder("<table class=\"front\" cellspacing=\"0\" border=\"0\">");
        for (final FrontMatter.Fact f : facts) {
            out.append("<tr><td class=\"front-key\" valign=\"top\">").append(escape(f.key()))
                    .append("</td><td class=\"front-value\">").append(linkedHtml(f.value())).append("</td></tr>");
        }
        return out.append("</table>\n").toString();
    }

    /** {@code text} escaped, its web addresses and wiki links as links. */
    static String linkedHtml(final String text) {
        final StringBuilder out = new StringBuilder();
        int at = 0;
        for (final TextLinks.Ref r : rendered(text)) {
            out.append(escape(text.substring(at, r.start())));
            out.append("<a href=\"").append(escape(r.href()).replace("\"", "&quot;")).append("\">")
                    .append(escape(r.label())).append("</a>");
            at = r.end();
        }
        return out.append(escape(text.substring(at))).toString();
    }

    /**
     * Makes the web addresses and wiki links in the document's text links; text already in a link or an image stays as
     * it is. A wiki link becomes a {@link NoteLink}, which {@link NoteLinkHtml} writes, as the renderer would drop its
     * {@code comando-note:} address.
     */
    static void linkText(final Node document) {
        final List<Text> texts = new ArrayList<>();
        document.accept(new AbstractVisitor() {
            @Override
            public void visit(final Text text) {
                texts.add(text);
            }

            @Override
            public void visit(final Link link) {
                // its text is the link's already
            }

            @Override
            public void visit(final Image image) {
                // its text is its alt text
            }
        });
        for (final Text t : texts) {
            final String literal = t.getLiteral();
            final List<TextLinks.Ref> refs = rendered(literal);
            if (refs.isEmpty()) {
                continue;
            }
            int at = 0;
            for (final TextLinks.Ref r : refs) {
                if (r.start() > at) {
                    t.insertBefore(new Text(literal.substring(at, r.start())));
                }
                final Node link = NoteLinks.is(r.href()) ? new NoteLink(r.href()) : new Link(r.href(), null);
                link.appendChild(new Text(r.label()));
                t.insertBefore(link);
                at = r.end();
            }
            if (at < literal.length()) {
                t.insertBefore(new Text(literal.substring(at)));
            }
            t.unlink();
        }
    }

    /**
     * A heading's text as GitHub makes it an id: lower case, without punctuation or symbols but {@code _} and
     * {@code -}, each space a hyphen.
     */
    static String slug(final String text) {
        return NOT_IN_SLUG.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("").replace(' ', '-');
    }

    /** {@code code} as HTML, each token in its colour for {@code language}; escaped and uncoloured when unknown. */
    static String coloured(final String code, final String language) {
        final List<Highlighter.Run> runs = language.isEmpty() ? List.of() : Highlighter.runs(code, language);
        final StringBuilder out = new StringBuilder(code.length() + runs.size() * 24);
        int at = 0;
        for (final Highlighter.Run r : runs) {
            if (r.start() < at) {
                continue;
            }
            out.append(escape(code.substring(at, r.start())));
            out.append("<font color=\"").append(Theme.hex(r.color())).append("\">")
                    .append(escape(code.substring(r.start(), Math.min(r.end(), code.length())))).append("</font>");
            at = Math.min(r.end(), code.length());
        }
        out.append(escape(code.substring(at)));
        return out.toString();
    }

    /** {@code html} with each of {@code gaps} open above the block that says its line, and below the last. */
    private static String withGaps(final String html, final Map<Integer, Integer> gaps) {
        final Matcher tags = ANCHORED.matcher(html);
        final StringBuilder out = new StringBuilder(html.length());
        while (tags.find()) {
            final int gap = gaps.getOrDefault(Integer.valueOf(tags.group(1)), 0);
            if (gap > 0) {
                tags.appendReplacement(out, Matcher.quoteReplacement(spacer(gap) + tags.group()));
            }
        }
        tags.appendTail(out);
        final int end = gaps.getOrDefault(Anchors.END, 0);
        return end > 0 ? out.append(spacer(end)).toString() : out.toString();
    }

    private static String spacer(final int gap) {
        return "<div style=\"height: " + gap + "pt" + SMALLEST_LINE + "\"></div>";
    }

    /** The attribute that says {@code node}'s source line, with its leading space; empty when it has none. */
    private static String lineAttribute(final Node node) {
        final List<SourceSpan> spans = node.getSourceSpans();
        return spans.isEmpty() ? "" : " " + LINE + "=\"" + spans.getFirst().getLineIndex() + "\"";
    }

    /** The links of a text that rendered Markdown shows as links: web addresses and wiki links. */
    private static List<TextLinks.Ref> rendered(final String text) {
        return TextLinks.refs(text, false).stream().filter(r -> !r.href().startsWith(SourceLinks.SCHEME)).toList();
    }

    /** The HTML of an image link's picture, or null to show its alt text; {@code alt} is plain text. */
    @FunctionalInterface
    public interface Pictures {
        Pictures NONE = (_, _) -> null;

        String html(String destination, String alt);
    }

    /**
     * What changed in a Markdown text, to be shaded where it renders: its source lines (from 0) and the character
     * spans of its changed words (offsets into the text, end exclusive), as a comparison worked them out;
     * {@code gained} for the newer side, in green, else the older one, in red.
     */
    public record Marks(Set<Integer> lines, List<int[]> words, boolean gained) {

        public static final Marks NONE = new Marks(Set.of(), List.of(), false);

        public Marks {
            lines = Set.copyOf(lines);
            words = words.stream().sorted(Comparator.comparingInt(w -> w[0])).toList();
        }

        boolean any() {
            return !lines.isEmpty() || !words.isEmpty();
        }

        String lineColour() {
            return Theme.hex(gained ? Theme.content().added : Theme.content().removed);
        }

        String wordColour() {
            return Theme.hex(gained ? Theme.content().addedWord : Theme.content().removedWord);
        }

        /** Whether one of {@code node}'s source lines changed. */
        boolean touches(final Node node) {
            for (final SourceSpan span : node.getSourceSpans()) {
                if (lines.contains(span.getLineIndex())) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * How a rendered side of a comparison lies against the other. With {@code lines}, each block at the top of the
     * page, each row of a table's body and each item of a list says its source line (from 0) in {@link #LINE};
     * {@code gaps} leaves that many points open above the block of a line, or at the end of the page under
     * {@link #END}.
     */
    public record Anchors(boolean lines, Map<Integer, Integer> gaps) {

        /** A page as a panel's preview shows it: no block says its line. */
        public static final Anchors NONE = new Anchors(false, Map.of());
        /** The line that stands for the end of the page, below every block. */
        public static final int END = Integer.MAX_VALUE;

        public Anchors {
            gaps = Map.copyOf(gaps);
        }

        /** A page whose blocks say their lines, {@code gaps} left open. */
        public static Anchors gaps(final Map<Integer, Integer> gaps) {
            return new Anchors(true, gaps);
        }
    }

    /**
     * A heading of a Markdown text, as an outline lists it (record 113): its level (1 to 6), its text as the rendered
     * page shows it, the id the rendered page gives it, and its line in the text, from 0.
     */
    public record Section(int level, String text, String id, int line) {
    }

    /**
     * The id GitHub gives a heading: its text in lower case, without punctuation or symbols, each space a hyphen; a
     * heading whose id is taken already gets {@code -1}, {@code -2}, and so on. One per rendering, as ids count from
     * the top of the document.
     */
    private static final class HeadingIds implements AttributeProvider {
        private final Map<String, Integer> seen = new HashMap<>();

        @Override
        public void setAttributes(final Node node, final String tagName, final Map<String, String> attributes) {
            if (node instanceof Heading) {
                final StringBuilder text = new StringBuilder();
                headingText(node, text);
                attributes.put("id", unique(slug(text.toString())));
            }
        }

        private static void headingText(final Node node, final StringBuilder out) {
            for (Node c = node.getFirstChild(); c != null; c = c.getNext()) {
                if (c instanceof Text t) {
                    out.append(t.getLiteral());
                } else if (c instanceof Code code) {
                    out.append(code.getLiteral());
                }
                headingText(c, out);
            }
        }

        private String unique(final String slug) {
            String id = slug;
            while (seen.containsKey(id)) {
                final int n = seen.merge(slug, 1, Integer::sum);
                id = slug + "-" + n;
            }
            seen.put(id, 0);
            return id;
        }
    }

    /**
     * Writes the source line on the blocks a comparison lines up: those at the top of the page, a table's body rows and
     * list items, each a place a gap can open. A table's head is the table's own line, and what sits inside a quote
     * or an item moves with it. A gap above a row is its cells' top padding, which is exact to the point where a row of
     * its own would add its height, spacing and rule; a gap above an item is its margin.
     */
    private static final class LineAnchors implements AttributeProvider {
        private final Map<Integer, Integer> gaps;

        LineAnchors(final Map<Integer, Integer> gaps) {
            this.gaps = gaps;
        }

        @Override
        public void setAttributes(final Node node, final String tagName, final Map<String, String> attributes) {
            if (node instanceof TableCell && bodyRow(node.getParent())) {
                final int gap = gap(node.getParent());
                if (gap > 0) {
                    style(attributes, "padding-top: " + (gap + CELL_TOP) + "pt");
                }
                return;
            }
            final boolean block = node.getParent() instanceof Document && !tagName.equals("code");
            if ((block || bodyRow(node) || node instanceof ListItem) && !node.getSourceSpans().isEmpty()) {
                attributes.put(LINE, String.valueOf(node.getSourceSpans().getFirst().getLineIndex()));
            }
            if (node instanceof ListItem && gap(node) > 0) {
                style(attributes, "margin-top: " + gap(node) + "pt");
            }
        }

        private static boolean bodyRow(final Node node) {
            return node instanceof TableRow && !(node.getParent() instanceof TableHead);
        }

        private static void style(final Map<String, String> attributes, final String rule) {
            attributes.merge("style", rule, (shade, gap) -> gap + "; " + shade);
        }

        private int gap(final Node node) {
            final List<SourceSpan> spans = node.getSourceSpans();
            return spans.isEmpty() ? 0 : gaps.getOrDefault(spans.getFirst().getLineIndex(), 0);
        }
    }

    /**
     * Shades a block whose source lines changed: a paragraph, a heading, a table's cell, a rule, an indented code
     * block, and a list item whose own text is a paragraph (a tight list writes no paragraph to shade).
     */
    private static final class ShadedBlocks implements AttributeProvider {
        private final Marks marks;

        ShadedBlocks(final Marks marks) {
            this.marks = marks;
        }

        @Override
        public void setAttributes(final Node node, final String tagName, final Map<String, String> attributes) {
            final boolean block = node instanceof Paragraph || node instanceof Heading || node instanceof TableCell
                    || node instanceof ThematicBreak
                    || node instanceof IndentedCodeBlock && tagName.equals("pre");
            final boolean changed = block ? marks.touches(node)
                    : node instanceof ListItem && node.getFirstChild() instanceof Paragraph p && marks.touches(p);
            if (changed) {
                attributes.merge("style", "background-color: " + marks.lineColour(), (a, b) -> a + "; " + b);
            }
        }
    }

    /** Writes a run of text with its changed words shaded; a run whose text is not its source's (an escape), plain. */
    private static final class ShadedWords implements NodeRenderer {
        private final HtmlNodeRendererContext context;
        private final Marks marks;
        /** The first word that ends past the last run written: runs come in the text's order, as the words do. */
        private int next;
        /** Where the last run written starts in the text. */
        private int reached;

        ShadedWords(final HtmlNodeRendererContext context, final Marks marks) {
            this.context = context;
            this.marks = marks;
        }

        @Override
        public Set<Class<? extends Node>> getNodeTypes() {
            return Set.of(Text.class);
        }

        @Override
        public void render(final Node node) {
            final String text = ((Text) node).getLiteral();
            final HtmlWriter w = context.getWriter();
            final List<SourceSpan> spans = node.getSourceSpans();
            final List<int[]> words = marks.words();
            if (words.isEmpty() || spans.size() != 1 || spans.getFirst().getLength() != text.length()) {
                w.text(text);
                return;
            }
            final int at = spans.getFirst().getInputIndex();
            final int end = at + text.length();
            if (at < reached) {
                next = 0;
            }
            reached = at;
            while (next < words.size() && words.get(next)[1] <= at) {
                next++;
            }
            int done = 0;
            for (int i = next; i < words.size() && words.get(i)[0] < end; i++) {
                final int[] word = words.get(i);
                final int from = Math.max(word[0], at) - at;
                final int to = Math.min(word[1], end) - at;
                if (from >= to || from < done) {
                    continue;
                }
                w.text(text.substring(done, from));
                w.raw("<span style=\"background-color: " + marks.wordColour() + "\">");
                w.text(text.substring(from, to));
                w.raw("</span>");
                done = to;
            }
            w.text(text.substring(done));
        }
    }

    /** A wiki link in the document: its {@code comando-note:} address; its label is its text. */
    static final class NoteLink extends CustomNode {
        final String href;

        NoteLink(final String href) {
            this.href = href;
        }
    }

    /** Writes a {@link NoteLink} as an anchor to its note. */
    private static final class NoteLinkHtml implements NodeRenderer {
        private final HtmlNodeRendererContext context;

        NoteLinkHtml(final HtmlNodeRendererContext context) {
            this.context = context;
        }

        @Override
        public Set<Class<? extends Node>> getNodeTypes() {
            return Set.of(NoteLink.class);
        }

        @Override
        public void render(final Node node) {
            final HtmlWriter w = context.getWriter();
            w.tag("a", Map.of("href", ((NoteLink) node).href));
            for (Node c = node.getFirstChild(); c != null; c = c.getNext()) {
                context.render(c);
            }
            w.tag("/a");
        }
    }

    /**
     * Writes an image as the caller's picture of it; else as its alt text in italics, never naming its URL in an
     * attribute Swing loads.
     */
    private static final class ImageAsText implements NodeRenderer {
        private final HtmlNodeRendererContext context;
        private final Pictures pictures;

        ImageAsText(final HtmlNodeRendererContext context, final Pictures pictures) {
            this.context = context;
            this.pictures = pictures;
        }

        @Override
        public Set<Class<? extends Node>> getNodeTypes() {
            return Set.of(Image.class);
        }

        @Override
        public void render(final Node node) {
            final StringBuilder alt = new StringBuilder();
            altText(node, alt);
            final String picture = pictures.html(((Image) node).getDestination(), alt.toString());
            if (picture != null) {
                context.getWriter().raw(picture);
                return;
            }
            context.getWriter().tag("i");
            context.getWriter().text(alt.isEmpty() ? "image" : alt.toString());
            context.getWriter().tag("/i");
        }

        private static void altText(final Node node, final StringBuilder out) {
            for (Node c = node.getFirstChild(); c != null; c = c.getNext()) {
                if (c instanceof Text t) {
                    out.append(t.getLiteral());
                }
                altText(c, out);
            }
        }
    }

    /**
     * A fenced code block in the editors' colours for the language its fence names; plain when it names none. A
     * Mermaid block becomes what the diagram function makes of it, when there is one.
     */
    private static final class ColouredCode implements NodeRenderer {
        private final HtmlNodeRendererContext context;
        private final Function<String, String> mermaid;
        private final Marks marks;
        private final boolean lines;

        ColouredCode(final HtmlNodeRendererContext context, final Function<String, String> mermaid, final Marks marks,
                     final boolean lines) {
            this.context = context;
            this.mermaid = mermaid;
            this.marks = marks;
            this.lines = lines;
        }

        @Override
        public Set<Class<? extends Node>> getNodeTypes() {
            return Set.of(FencedCodeBlock.class);
        }

        @Override
        public void render(final Node node) {
            final FencedCodeBlock block = (FencedCodeBlock) node;
            final String code = block.getLiteral() == null ? "" : block.getLiteral();
            final String language = Fences.language(block.getInfo());
            final HtmlWriter w = context.getWriter();
            final String shade = marks.touches(block) ? " style=\"background-color: " + marks.lineColour() + "\"" : "";
            final String line = lines && block.getParent() instanceof Document ? lineAttribute(block) : "";
            if (mermaid != null && language.equalsIgnoreCase("mermaid")) {
                final String own = line + shade;
                w.line();
                w.raw(own.isEmpty() ? mermaid.apply(code) : "<div" + own + ">" + mermaid.apply(code) + "</div>");
                w.line();
                return;
            }
            w.line();
            w.raw("<pre class=\"code\"" + line + shade + "><code>");
            w.raw(coloured(code, language));
            w.raw("</code></pre>");
            w.line();
        }
    }
}
