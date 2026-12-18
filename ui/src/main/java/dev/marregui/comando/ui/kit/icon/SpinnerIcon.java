package dev.marregui.comando.ui.kit.icon;

import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import javax.swing.Icon;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.ui.kit.async.SharedClock;
import dev.marregui.comando.ui.kit.async.ShownTimer;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

/**
 * A bar wheel as an icon (record 42): bars around a centre, the head in the tint chosen and the bars behind it fading
 * into the ground, turning clockwise one bar per {@link #advance()}; the shades are read at each paint, so another
 * theme shows at the next turn. The icon has no clock of its own; its owner advances it on a {@link #timer} and
 * repaints where it is drawn, so one icon serves every place an owner spins, in step. Every owner's timer ticks on one
 * clock, so all the wheels on screen turn in the same event and are repainted in one pass. Not thread-safe: advanced
 * and painted on the EDT.
 * <p>
 * The eight frames of a turn are drawn once per screen scale and theme into pictures of the screen's pixels, and a
 * paint copies the head's picture: anti-aliased fills of the bars at every step were the EDT's top allocation site
 * while sessions worked (soak, 2026-12-18).
 */
public final class SpinnerIcon implements Icon {

    /** How long one bar's turn lasts: eight bars make one revolution in 640 ms. */
    public static final int STEP_MILLIS = 80;
    /**
     * The most screen scales one icon keeps frames for: a Mac's own display and an external one of another scale make
     * two, one more for a third screen; past it the frames painted longest ago are let go (2026-12-18).
     */
    static final int KEPT_SCALES = 3;

    private static final int BAR_COUNT = 8;
    /** The one clock every spinner's timer ticks on. */
    private static final SharedClock CLOCK = new SharedClock(STEP_MILLIS);

    private final int size;
    /** The frames drawn at each screen scale, the one painted last first; at most {@link #KEPT_SCALES}. */
    private final Frames[] kept = new Frames[KEPT_SCALES];
    private int head = BAR_COUNT - 1;
    /** How many sets of frames this icon has drawn. */
    private int drawn;
    /** The ground and tint the kept frames are drawn in; another choice lets them all go. */
    private Ground keptGround;
    private Tint keptTint;

    public SpinnerIcon(final int size) {
        this.size = size;
    }

    /**
     * A timer owned by {@code owner} that runs {@code tick} every {@link #STEP_MILLIS} while it is wanted and the owner
     * shows, on the clock all spinners share.
     */
    public static ShownTimer timer(final Component owner, final Runnable tick) {
        return CLOCK.timer(owner, tick);
    }

    /** Turns the wheel one bar clockwise. */
    public void advance() {
        head = head == 0 ? BAR_COUNT - 1 : head - 1;
    }

    @Override
    public void paintIcon(final Component c, final Graphics g, final int x, final int y) {
        final Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.translate(x, y);
            final AffineTransform t = g2.getTransform();
            if (t.getShearX() != 0 || t.getShearY() != 0 || t.getScaleX() <= 0 || t.getScaleY() <= 0) {
                // turned or mirrored, a frame's pixels would not meet the target's: drawn as shapes, nothing kept
                g2.clipRect(0, 0, size, size);
                paintBars(g2, bars(size), head);
            } else {
                final Frames f = frames(t.getScaleX(), t.getScaleY());
                g2.scale(1 / f.scaleX(), 1 / f.scaleY());
                g2.drawImage(f.images()[head], 0, 0, null);
            }
        } finally {
            g2.dispose();
        }
    }

    @Override
    public int getIconWidth() {
        return size;
    }

    @Override
    public int getIconHeight() {
        return size;
    }

    /** The bar the wheel's head is on. */
    @TestOnly
    int head() {
        return head;
    }

    /** How many sets of frames, one per screen scale, the icon keeps now. */
    @TestOnly
    int keptScales() {
        int n = 0;
        for (final Frames f : kept) {
            if (f != null) {
                n++;
            }
        }
        return n;
    }

    /** How many sets of frames the icon has drawn since it was made. */
    @TestOnly
    int drawnSets() {
        return drawn;
    }

    /**
     * The bars of a wheel of {@code size} points, bar {@code i} turned {@code i} eighths of a turn clockwise from the
     * centre's right.
     */
    static Area[] bars(final int size) {
        final Area[] bars = new Area[BAR_COUNT];
        final double c = size / 2.0;
        // the outer end of a bar stays inside the square: shift + width + height < size / 2
        final double barHeight = Math.max(1.5, size / 8.0);
        final double barWidth = size * 0.18;
        final double shift = size * 0.16;
        final AffineTransform toCentre = AffineTransform.getTranslateInstance(c, c);
        final AffineTransform alongRadius = AffineTransform.getTranslateInstance(shift, -barHeight / 2.0);
        for (int i = 0; i < BAR_COUNT; i++) {
            final Area bar = new Area();
            bar.add(new Area(new Ellipse2D.Double(0, 0, barHeight, barHeight)));
            bar.add(new Area(new Ellipse2D.Double(barWidth, 0, barHeight, barHeight)));
            bar.add(new Area(new Rectangle2D.Double(barHeight / 2.0, 0, barWidth, barHeight)));
            bar.transform(alongRadius);
            bar.transform(toCentre);
            bar.transform(AffineTransform.getRotateInstance(2.0 * Math.PI / BAR_COUNT * i, c, c));
            bars[i] = bar;
        }
        return bars;
    }

    /** Fills {@code bars} on {@code g} in the theme's shades, the head on bar {@code head}. */
    static void paintBars(final Graphics2D g, final Area[] bars, final int head) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        for (int i = 0; i < BAR_COUNT; i++) {
            g.setColor(Theme.spinnerShade((i + head) % BAR_COUNT));
            g.fill(bars[i]);
        }
    }

    /**
     * The frames at that scale in the theme chosen: the kept ones while the theme is the one they were drawn in, else
     * drawn now; the set returned moves to the front, and a set drawn when {@link #KEPT_SCALES} are kept replaces the
     * one painted longest ago.
     */
    private Frames frames(final double scaleX, final double scaleY) {
        final Ground ground = Theme.groundChosen();
        final Tint tint = Theme.tint();
        if (ground != keptGround || tint != keptTint) {
            Arrays.fill(kept, null);
            keptGround = ground;
            keptTint = tint;
        }
        int i = 0;
        while (i < KEPT_SCALES && kept[i] != null && (kept[i].scaleX() != scaleX || kept[i].scaleY() != scaleY)) {
            i++;
        }
        final Frames f = i < KEPT_SCALES && kept[i] != null ? kept[i] : draw(scaleX, scaleY);
        System.arraycopy(kept, 0, kept, 1, Math.min(i, KEPT_SCALES - 1));
        kept[0] = f;
        return f;
    }

    /** The eight frames of a turn, each of {@code size × scaleX} by {@code size × scaleY} pixels. */
    private Frames draw(final double scaleX, final double scaleY) {
        drawn++;
        final Area[] bars = bars(size);
        final int w = Math.max(1, (int) Math.ceil(size * scaleX));
        final int h = Math.max(1, (int) Math.ceil(size * scaleY));
        final BufferedImage[] images = new BufferedImage[BAR_COUNT];
        for (int at = 0; at < BAR_COUNT; at++) {
            final BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            final Graphics2D g = image.createGraphics();
            try {
                g.scale(scaleX, scaleY);
                g.clipRect(0, 0, size, size);
                paintBars(g, bars, at);
            } finally {
                g.dispose();
            }
            images[at] = image;
        }
        return new Frames(scaleX, scaleY, images);
    }

    /** A turn's frames at one screen scale, frame {@code i} with the head on bar {@code i}. */
    private record Frames(double scaleX, double scaleY, BufferedImage[] images) {
    }
}
