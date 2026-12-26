package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.comando.ui.kit.text.Highlighter;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.widgets.transcript.doc.Para;
import dev.marregui.comando.ui.widgets.transcript.doc.Span;

/** Painters for the paragraphs of Markdown text. Each rebuilds its text only when the style changes. */
final class Paras {

    private Paras() {
    }

    static View of(final Para p) {
        return switch (p) {
            case Para.Text t -> new TextView(t);
            case Para.Code c -> new CodeView(c);
            case Para.Table t -> new TableView(t);
            case Para.Rule r -> new RuleView(r);
        };
    }

    static Rich rich(
            final List<Span> spans,
            final Font base,
            final Color color,
            final Style s,
            final boolean keepFont
    ) {
        final Rich r = new Rich(base, color);
        for (final Span sp : spans) {
            final boolean code = sp.has(Span.CODE);
            final Font f = code ? s.mono : keepFont ? base : s.font(sp.style(), false);
            final Color c = sp.isLink() ? s.link
                    : code && s.codeText != null ? s.codeText
                    : !keepFont && sp.has(Span.BOLD) && color.equals(s.text) ? s.strong
                    : color;
            final int start = r.length();
            r.append(sp.text(), f, c, code ? s.inlineCodeBackground : null, sp.isLink());
            if (sp.isLink()) {
                r.link(start, r.length(), sp.href());
            }
        }
        return r;
    }

    /** Adds the text of each box the view of {@code p} places, in its order, as its {@code collect} does. */
    static void findTexts(final Para p, final List<String> out) {
        switch (p) {
            case Para.Text t -> {
                final String s = spansText(t.spans());
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            case Para.Code c -> out.add(Rich.detab(c.text()));
            case Para.Table t -> {
                final int columns = t.rows().stream().mapToInt(List::size).max().orElse(0);
                for (final List<List<Span>> row : t.rows()) {
                    for (int c = 0; c < columns; c++) {
                        out.add(spansText(c < row.size() ? row.get(c) : List.of()));
                    }
                }
            }
            case Para.Rule _ -> {
                // nothing to find
            }
        }
    }

    static void paintBox(
            final Graphics2D g,
            final TextBox b,
            final int x,
            final int y,
            final Rectangle clip,
            final Marks marks
    ) {
        final int[] sel = marks.selection(b);
        b.paint(g, x, y, clip.y - y, clip.y + clip.height - y, sel[0], sel[1], marks.finds(b), marks.currentFind(b));
    }

    /** Reuses the views of paragraphs that did not change, so streaming relays out only the last one. */
    static List<View> reuse(final List<Para> next, final List<View> previous) {
        final Map<Para, ArrayDeque<View>> old = new HashMap<>();
        for (final View v : previous) {
            old.computeIfAbsent(v.para(), _ -> new ArrayDeque<>()).add(v);
        }
        final List<View> out = new ArrayList<>(next.size());
        for (final Para p : next) {
            final ArrayDeque<View> same = old.get(p);
            final View v = same != null && !same.isEmpty() ? same.poll() : of(p);
            if (v instanceof CodeView c && c.box == null) {
                c.growFrom(previous);
            }
            out.add(v);
        }
        return out;
    }

    /** The text {@link #rich} makes of {@code spans}: the spans' text, tabs expanded across them. */
    private static String spansText(final List<Span> spans) {
        final StringBuilder sb = new StringBuilder();
        for (final Span sp : spans) {
            sb.append(sp.text());
        }
        return Rich.detab(sb.toString());
    }

    /** A paragraph's painter; coordinates are its top left. */
    interface View {
        int layout(int w, Style s);

        void paint(Graphics2D g, int x, int y, Rectangle clip, Marks marks);

        void collect(int x, int y, Item owner, List<Placed> out);

        Para para();
    }

    static final class TextView implements View {
        private final Para.Text para;

        private Style built;
        private TextBox box;
        private TextLayout marker;
        private int indent;
        private int top;
        private int width;

        TextView(final Para.Text para) {
            this.para = para;
        }

        @Override
        public Para para() {
            return para;
        }

        @Override
        public int layout(final int w, final Style s) {
            if (s != built) {
                built = s;
                final Font base = switch (para.kind()) {
                    case HEADING -> s.headings[Math.clamp(para.level() - 1, 0, 5)];
                    case QUOTE -> s.italic;
                    default -> s.body;
                };
                final Color color = switch (para.kind()) {
                    case HEADING -> s.heading;
                    case QUOTE -> s.muted;
                    default -> s.text;
                };
                box = new TextBox(rich(para.spans(), base, color, s, para.kind() == Para.Kind.HEADING));
                marker = para.marker().isEmpty() ? null : new TextLayout(para.marker(), s.body, Style.FRC);
            }
            indent = para.depth() * s.indent + (para.kind() == Para.Kind.QUOTE ? s.indent : 0);
            top = para.kind() == Para.Kind.HEADING ? s.paraGap / 2 : 0;
            width = w;
            final int h = box.length() == 0 ? Math.round(s.height(s.body)) : box.layout(Math.max(40, w - indent), s);
            return top + h + (para.kind() == Para.Kind.HEADING && para.level() <= 2 ? 6 : 0);
        }

        @Override
        public void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
            final Style s = built;
            if (marker != null) {
                g.setColor(s.mark);
                final float baseline = box.lines().isEmpty() ? y + top + marker.getAscent()
                        : y + top + box.lines().getFirst().baseline();
                marker.draw(g, x + indent - marker.getAdvance() - 6, baseline);
            }
            if (para.kind() == Para.Kind.QUOTE) {
                g.setColor(s.mark);
                g.fillRect(x + indent - s.indent + 4, y, 3, box.height());
            }
            paintBox(g, box, x + indent, y + top, clip, marks);
            if (para.kind() == Para.Kind.HEADING && para.level() <= 2) {
                if (s.answer && para.spans().stream().noneMatch(Span::isLink)) {
                    gild(g, box, x + indent, y + top, s.tint);
                }
                g.setColor(s.headingRule);
                g.fillRect(x, y + top + box.height() + 3, width, 1);
            }
        }

        @Override
        public void collect(final int x, final int y, final Item owner, final List<Placed> out) {
            if (box.length() > 0) {
                out.add(new Placed(box, x + indent, y + top, owner));
            }
        }

        /**
         * Paints the glyphs of {@code b} at {@code (x, y)} again along the tint's ramp, highlight at the letters' tops
         * to shade at the baseline, as light runs down polished metal; the selection and find marks under them stay.
         */
        private static void gild(final Graphics2D g, final TextBox b, final int x, final int y, final Tint tint) {
            for (final TextBox.Line line : b.lines()) {
                if (line.layout() == null) {
                    continue;
                }
                final float baseline = y + line.baseline();
                final float top = baseline - line.layout().getAscent() * 0.8f;
                final Shape glyphs = line.layout().getOutline(AffineTransform.getTranslateInstance(x, baseline));
                final Paint was = g.getPaint();
                g.setPaint(tint.ramp(top, baseline, true));
                g.fill(glyphs);
                g.setPaint(was);
            }
        }
    }

    static final class CodeView implements View {
        private static final int INSET = 8;

        private final Para.Code para;
        private final String text;
        private final List<Highlighter.Run> colors;

        private Style built;
        private TextBox box;
        private int indent;
        /** The view this one grew from while it streamed, until the first layout takes its line layouts. */
        private CodeView grewFrom;

        CodeView(final Para.Code para) {
            this.para = para;
            this.text = Rich.detab(para.text());
            this.colors = Highlighter.runs(text, para.language());
        }

        @Override
        public Para para() {
            return para;
        }

        @Override
        public int layout(final int w, final Style s) {
            if (s != built) {
                built = s;
                final Rich r = new Rich(s.mono, s.text).append(text);
                for (final Highlighter.Run c : colors) {
                    r.color(c.start(), c.end(), c.color());
                }
                box = new TextBox(r);
                if (grewFrom != null && grewFrom.built == s) {
                    // a lexer reads forward, so the lines before the old text's last line end are coloured as before
                    box.adoptLines(grewFrom.box, grewFrom.text.lastIndexOf('\n') + 1);
                }
                grewFrom = null;
            }
            indent = para.depth() * s.indent;
            return box.layout(Math.max(40, w - indent - 2 * INSET), s) + 2 * INSET;
        }

        @Override
        public void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
            g.setColor(built.codeBackground);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.fillRoundRect(x + indent, y, box.width() + 2 * INSET, box.height() + 2 * INSET, 8, 8);
            paintBox(g, box, x + indent + INSET, y + INSET, clip, marks);
        }

        @Override
        public void collect(final int x, final int y, final Item owner, final List<Placed> out) {
            out.add(new Placed(box, x + indent + INSET, y + INSET, owner));
        }

        /**
         * Grows from the longest of {@code previous} whose text this one's starts with, in the same language: its whole
         * lines keep their layouts, which a code block streamed one delta at a time would otherwise lay out again each
         * time.
         */
        void growFrom(final List<View> previous) {
            for (final View v : previous) {
                if (v instanceof CodeView c && c.box != null && c.para.language().equals(para.language())
                        && text.startsWith(c.text)
                        && (grewFrom == null || c.text.length() > grewFrom.text.length())) {
                    grewFrom = c;
                }
            }
        }
    }

    static final class TableView implements View {
        private static final int CELL = 6;
        private final Para.Table para;
        private Style built;
        private TextBox[][] cells;
        private int[] widths;
        private int[] heights;
        private int indent;

        TableView(final Para.Table para) {
            this.para = para;
        }

        @Override
        public Para para() {
            return para;
        }

        @Override
        public int layout(final int w, final Style s) {
            final int columns = para.rows().stream().mapToInt(List::size).max().orElse(0);
            if (s != built) {
                built = s;
                cells = new TextBox[para.rows().size()][columns];
                for (int r = 0; r < para.rows().size(); r++) {
                    final List<List<Span>> row = para.rows().get(r);
                    for (int c = 0; c < columns; c++) {
                        final List<Span> spans = c < row.size() ? row.get(c) : List.of();
                        cells[r][c] = new TextBox(
                                rich(spans, r == 0 ? s.bold : s.body, r == 0 ? s.tableHead : s.text, s, r == 0));
                    }
                }
            }
            indent = para.depth() * s.indent;
            final int avail = Math.max(80, w - indent);
            widths = new int[columns];
            final float[] natural = new float[columns];
            float total = 0;
            for (int c = 0; c < columns; c++) {
                for (final TextBox[] row : cells) {
                    natural[c] = Math.max(natural[c], row[c].naturalWidth() + 2 * CELL + 2);
                }
                total += natural[c];
            }
            for (int c = 0; c < columns; c++) {
                widths[c] = total <= avail ? Math.round(natural[c])
                        : Math.max(40, Math.round(natural[c] * avail / total));
            }
            heights = new int[cells.length];
            int h = 0;
            for (int r = 0; r < cells.length; r++) {
                int rh = 0;
                for (int c = 0; c < columns; c++) {
                    rh = Math.max(rh, cells[r][c].layout(widths[c] - 2 * CELL, s));
                }
                heights[r] = rh + 2 * CELL;
                h += heights[r];
            }
            return h + 1;
        }

        @Override
        public void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
            int tableWidth = 0;
            for (final int w : widths) {
                tableWidth += w;
            }
            int ry = y;
            for (int r = 0; r < cells.length; r++) {
                if (r == 0) {
                    g.setColor(built.tableHeadBackground);
                    g.fillRect(x + indent, ry, tableWidth, heights[r]);
                }
                int cx = x + indent;
                for (int c = 0; c < widths.length; c++) {
                    paintBox(g, cells[r][c], cx + CELL, ry + CELL, clip, marks);
                    cx += widths[c];
                }
                g.setColor(built.tableRule);
                g.fillRect(x + indent, ry, tableWidth, 1);
                ry += heights[r];
            }
            g.fillRect(x + indent, ry, tableWidth, 1);
            int cx = x + indent;
            for (final int width : widths) {
                g.fillRect(cx, y, 1, ry - y);
                cx += width;
            }
            g.fillRect(cx, y, 1, ry - y + 1);
        }

        @Override
        public void collect(final int x, final int y, final Item owner, final List<Placed> out) {
            int ry = y;
            for (int r = 0; r < cells.length; r++) {
                int cx = x + indent;
                for (int c = 0; c < widths.length; c++) {
                    out.add(new Placed(cells[r][c], cx + CELL, ry + CELL, owner));
                    cx += widths[c];
                }
                ry += heights[r];
            }
        }
    }

    static final class RuleView implements View {
        private final Para.Rule para;
        private Style built;
        private int width;

        RuleView(final Para.Rule para) {
            this.para = para;
        }

        @Override
        public Para para() {
            return para;
        }

        @Override
        public int layout(final int w, final Style s) {
            built = s;
            width = w;
            return s.paraGap;
        }

        @Override
        public void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
            g.setColor(built.muted);
            g.fillRect(x, y + built.paraGap / 2, width, 1);
        }

        @Override
        public void collect(final int x, final int y, final Item owner, final List<Placed> out) {
            // nothing to select
        }
    }
}
