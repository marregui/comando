package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.widgets.transcript.doc.MarkdownDoc;

final class TextItem extends Item {

    /** A report's text starts this far right of its frame's edge, past the bar. */
    private static final int GUTTER = 14;
    /** A report's frame reaches this far above, below and right of its text. */
    private static final int FRAME = 10;

    /** Null until the first layout: a block far from the view is never parsed. */
    private List<Paras.View> views;
    private int[] tops = new int[0];
    /**
     * True when this text ends its turn: the report, on the transcript's ground with a bar of the tint down its
     * left edge, so it is found again among the turn's cards.
     */
    private boolean report;

    TextItem(final Block.AssistantText b) {
        super(b);
    }

    /** Streamed text reuses the paragraphs it had; a text never parsed waits for its first layout. */
    @Override
    void changed(final Block previous, final Block next) {
        final String before = ((Block.AssistantText) previous).text();
        final String after = ((Block.AssistantText) next).text();
        if (views != null && !before.equals(after)) {
            views = Paras.reuse(MarkdownDoc.parse(after), views);
        }
    }

    /**
     * Whether the text has been parsed into paragraphs: at its first layout, until it lets its layout go; for
     * tests.
     */
    @TestOnly
    boolean parsed() {
        return views != null;
    }

    /** Frames this text as its turn's report, or not; the next layout makes room for the frame. */
    void report(final boolean on) {
        if (report != on) {
            report = on;
            invalidate();
        }
    }

    boolean isReport() {
        return report;
    }

    /** The paragraphs go too: parsed again from the block at the next layout. */
    @Override
    void dropLayout() {
        views = null;
        tops = new int[0];
    }

    @Override
    int doLayout(final int w, final Style style) {
        final Style s = style.outside();
        final List<Paras.View> paras = views();
        tops = new int[paras.size()];
        final int inner = report ? w - GUTTER - FRAME : w;
        return Items.stack(paras, tops, report ? FRAME : 4, inner, s) + (report ? FRAME : 4);
    }

    @Override
    void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        if (report) {
            // on the transcript's own ground, framed by the tint's bar alone (record 96)
            g.setPaint(style().tint.ramp(y, y + height, false));
            g.fillRect(x, y, 3, height);
        }
        Items.paintStack(g, views(), tops, x + inset(), y, y + height, clip, marks);
    }

    @Override
    void collect(final int x, final int y, final List<Placed> out) {
        Items.collectStack(views(), tops, x + inset(), y, this, out);
    }

    /** The paragraphs the views hold when laid out; else parsed for this find and not kept. */
    @Override
    void findTexts(final List<String> out) {
        Items.findStack(views, text(), out);
    }

    @Override
    String text() {
        return ((Block.AssistantText) block).text();
    }

    @Override
    int guess(final int w, final Style s) {
        return guessText(text(), w, s);
    }

    private List<Paras.View> views() {
        if (views == null) {
            views = Paras.reuse(MarkdownDoc.parse(text()), List.of());
        }
        return views;
    }

    private int inset() {
        return report ? GUTTER : 0;
    }
}
