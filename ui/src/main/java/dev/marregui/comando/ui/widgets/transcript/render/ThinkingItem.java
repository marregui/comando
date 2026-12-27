package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.kit.format.Labels;

final class ThinkingItem extends Item {

    private final Fold fold;

    private TextBox header;
    /** One box per line of the text: while it streams, only the growing last line is laid out again. */
    private List<TextBox> body = List.of();
    private List<String> bodyLines = List.of();
    private int[] bodyTops = new int[0];
    private Style built;
    private boolean stale = true;

    ThinkingItem(final Block.Thinking b) {
        super(b);
        fold = new Fold(live(b));
    }

    @Override
    void changed(final Block previous, final Block next) {
        stale = true;
        fold.follow(live((Block.Thinking) next));
    }

    @Override
    Fold fold() {
        return fold;
    }

    @Override
    void foldChanged() {
        stale = true;
        invalidate();
    }

    @TestOnly
    boolean isOpen() {
        return fold.isOpen();
    }

    @Override
    void dropLayout() {
        built = null;
        header = null;
        body = List.of();
        bodyLines = List.of();
    }

    @Override
    int doLayout(final int w, final Style s) {
        if (built != s || stale) {
            final Block.Thinking t = thinking();
            final String tokens = t.tokens() > 0 ? " · " + Labels.tokens(t.tokens()) + " tokens" : "";
            final String arrow = t.text().isEmpty() ? "" : fold.isOpen() ? "  ▾" : "  ▸";
            header = new TextBox(new Rich(s.body, s.outside)
                    .append((t.streaming() ? "Thinking…" : "Thought") + tokens + arrow));
            final List<String> lines = List.of(t.text().split("\n", -1));
            final List<TextBox> boxes = new ArrayList<>(lines.size());
            for (int i = 0; i < lines.size(); i++) {
                final boolean same = built == s && i < bodyLines.size() && bodyLines.get(i).equals(lines.get(i));
                boxes.add(same ? body.get(i)
                        : new TextBox(new Rich(s.italic, s.outside).append(lines.get(i)).linked(s.link)));
            }
            body = boxes;
            bodyLines = lines;
            built = s;
            stale = false;
        }
        final int inner = Math.max(40, w - 22);
        int h = 2 + header.layout(inner, s) + 2;
        if (shown()) {
            bodyTops = new int[body.size()];
            for (int i = 0; i < body.size(); i++) {
                bodyTops[i] = h;
                h += body.get(i).layout(inner, s);
            }
            h += 4;
        }
        return h;
    }

    @Override
    void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        // no mark before it: the line itself says Thought, in the theme's colours (record 119); kept in the tools'
        // column
        Paras.paintBox(g, header, x + 22, y + 2, clip, marks);
        if (!shown()) {
            return;
        }
        for (int i = 0; i < body.size() && i < bodyTops.length; i++) {
            final TextBox box = body.get(i);
            final int top = y + bodyTops[i];
            if (top + box.height() >= clip.y && top <= clip.y + clip.height) {
                Paras.paintBox(g, box, x + 22, top, clip, marks);
            }
        }
    }

    @Override
    void collect(final int x, final int y, final List<Placed> out) {
        if (!shown()) {
            return;
        }
        for (int i = 0; i < body.size() && i < bodyTops.length; i++) {
            out.add(new Placed(body.get(i), x + 22, y + bodyTops[i], this));
        }
    }

    @Override
    void findTexts(final List<String> out) {
        if (shown()) {
            for (final String line : thinking().text().split("\n", -1)) {
                out.add(Rich.detab(line));
            }
        }
    }

    @Override
    Item toggleAt(final int px, final int py) {
        return py < 4 + header.height() ? this : null;
    }

    @Override
    boolean toggle() {
        if (thinking().text().isEmpty()) {
            return false;
        }
        fold.toggle();
        foldChanged();
        return true;
    }

    @Override
    String text() {
        return thinking().text();
    }

    @Override
    String markdown() {
        return "";
    }

    /** Open while it streams, so the reasoning can be followed; closed once the final block arrives. */
    private static boolean live(final Block.Thinking t) {
        return t.streaming() && !t.text().isEmpty();
    }

    private Block.Thinking thinking() {
        return (Block.Thinking) block;
    }

    private boolean shown() {
        return fold.isOpen() && !thinking().text().isEmpty();
    }
}
