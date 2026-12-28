package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.List;

import dev.marregui.comando.core.result.Formats;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.kit.theme.Theme;

final class TurnItem extends Item {

    private TextBox label;
    private float labelWidth;

    TurnItem(final Block.TurnEnd b) {
        super(b);
    }

    /** The turn failed or the user stopped it: it got as far as it did, and its last text is no conclusion. */
    boolean cutShort() {
        return turn().error();
    }

    /** The user stopped the turn: not a failure, so it reads as any text outside a card. */
    boolean interrupted() {
        return turn().error() && turn().text().equals("interrupted");
    }

    /**
     * {@code 12.4 s · 13:27 UTC}: how long the turn took, after the error text when it failed or was interrupted, then
     * when it ended ({@link Items#clock}). A turn of a stored conversation records no duration, so it shows only when
     * it ended; nothing when that is unknown too. No spend: a subscription's limits are the plan usage the status bar
     * shows, not money per turn.
     */
    String summary() {
        final Block.TurnEnd t = turn();
        final StringBuilder sb = new StringBuilder();
        if (t.timed()) {
            if (t.error()) {
                sb.append(t.text()).append(" · ");
            }
            Formats.appendMillis(sb, t.durationMillis());
        }
        final String at = Items.clock(t.atMillis());
        if (!at.isEmpty()) {
            sb.append(sb.isEmpty() ? "" : " · ").append(at);
        }
        return sb.toString();
    }

    /**
     * How long the turn took, in its own numbers or by its stored lines; {@link Block.TurnEnd#UNTIMED} if unknown.
     */
    long tookMillis() {
        return turn().tookMillis();
    }

    Color color(final Style s) {
        return turn().error() && !interrupted() ? Theme.DANGER : s.outside;
    }

    @Override
    void dropLayout() {
        label = null;
    }

    @Override
    int doLayout(final int w, final Style s) {
        label = new TextBox(new Rich(s.small, color(s)).append(summary())).noWrap();
        labelWidth = label.naturalWidth();
        label.layout(Math.max(1, (int) Math.ceil(labelWidth)), s);
        return 6 + label.height() + 8;
    }

    /** Over the summary, the whole time the turn ended. */
    @Override
    String hoverAt(final int px, final int py) {
        return label == null || px < labelX(0) || py < 6 || py >= 6 + label.height() ? null
                : Items.fullClock(turn().atMillis());
    }

    @Override
    void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        Paras.paintBox(g, label, labelX(x), y + 6, clip, marks);
        g.setColor(Theme.CARD_BORDER);
        g.fillRect(x, y + height - 1, width(), 1);
    }

    @Override
    void collect(final int x, final int y, final List<Placed> out) {
        out.add(new Placed(label, labelX(x), y + 6, this));
    }

    @Override
    void findTexts(final List<String> out) {
        out.add(Rich.detab(summary()));
    }

    @Override
    String text() {
        return summary();
    }

    @Override
    String markdown() {
        final String summary = summary();
        return summary.isEmpty() ? "" : "_" + summary + "_";
    }

    private Block.TurnEnd turn() {
        return (Block.TurnEnd) block;
    }

    private int labelX(final int x) {
        return x + width() - Math.round(labelWidth);
    }
}
