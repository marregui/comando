package dev.marregui.comando.ui.widgets.plot;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.swing.JComponent;

import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.widgets.RowSort;

/**
 * Series over shared axes. Points are sorted by x once per data change; a paint finds the visible range
 * by binary search and reduces each pixel column to its minimum and maximum, so a series of millions of
 * points costs one linear pass and draws at most one bar per pixel column. That paint goes into an image, drawn again
 * only for another size, scale, view, data, font or theme; the crosshair and the zoom box, which follow the mouse, are
 * drawn over it.
 */
final class PlotCanvas extends JComponent {

    private static final int LEFT = 70;
    private static final int RIGHT = 20;
    private static final int TOP = 26;
    private static final int BOTTOM = 42;
    /**
     * Pixel offsets beyond this are drawn here: far outside any screen, and with the plot's origin added still far
     * inside the int range.
     */
    private static final int FAR_PIXELS = 1 << 30;
    /** The ticks an axis has at most. Chosen, not measured: far more than fit any screen. */
    private static final double MAX_TICKS = 1000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter TIME_MILLIS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    /** Steps a clock reads well: milliseconds, seconds, minutes, hours and days in 1-2-5 or clock divisions. */
    private static final long[] TIME_STEPS = {
            1, 2, 5, 10, 20, 50, 100, 200, 500,
            1_000, 2_000, 5_000, 10_000, 15_000, 30_000,
            60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000,
            3_600_000, 7_200_000, 10_800_000, 21_600_000, 43_200_000,
            86_400_000L, 172_800_000L, 604_800_000L, 2_592_000_000L, 31_536_000_000L};

    private final List<Sorted> series = new ArrayList<>();

    /** The plot without crosshair and zoom box, as last drawn; null until painted. Package-visible for tests. */
    BufferedImage layer;
    private String xLabel = "";
    private String yLabel = "";
    private boolean timeX;
    private double dataX0, dataX1, dataY0, dataY1;
    private double viewX0, viewX1, viewY0, viewY1;
    private int dragStart = -1;
    private int dragNow = -1;
    private int hoverX = -1;
    /** Counts the data set, so a layer drawn of earlier data is told from the current. */
    private long dataRevision;
    /** What {@link #layer} was drawn of. */
    private LayerKey layerKey;

    PlotCanvas() {
        final MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                requestFocusInWindow(); // zoom and export keys act on the focused widget
                dragStart = e.getX();
                dragNow = e.getX();
            }

            @Override
            public void mouseDragged(final MouseEvent e) {
                dragNow = e.getX();
                hoverX = e.getX();
                repaint();
            }

            @Override
            public void mouseReleased(final MouseEvent e) {
                if (dragStart >= 0 && Math.abs(dragNow - dragStart) > 6) {
                    final double a = toX(Math.min(dragStart, dragNow));
                    final double b = toX(Math.max(dragStart, dragNow));
                    zoomTo(a, b);
                }
                dragStart = -1;
                dragNow = -1;
                repaint();
            }

            @Override
            public void mouseClicked(final MouseEvent e) {
                if (e.getClickCount() == 2) {
                    reset();
                }
            }

            @Override
            public void mouseMoved(final MouseEvent e) {
                hoverX = e.getX();
                repaint();
            }

            @Override
            public void mouseExited(final MouseEvent e) {
                hoverX = -1;
                repaint();
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        setFocusable(true);
    }

    /** Lets go of the image while the plot is in no window. */
    @Override
    public void removeNotify() {
        layer = null;
        layerKey = null;
        super.removeNotify();
    }

    @Override
    protected void paintComponent(final Graphics g0) {
        final Graphics2D g = (Graphics2D) g0.create();
        try {
            paintLayer(g);
            paintOverlay(g);
        } finally {
            g.dispose();
        }
    }

    /** Sorts each series by x (series sharing one x share one sort) and finds the bounds; any thread. */
    static Prepared prepare(final ViewSpec.Plot plot) {
        final List<Sorted> sorted = new ArrayList<>(plot.series().size());
        double[] lastX = null;
        int[] lastOrder = null;
        int i = 0;
        for (final ViewSpec.Series s : plot.series()) {
            final int[] order = lastX != null && Arrays.equals(lastX, s.x()) ? lastOrder : order(s.x());
            sorted.add(sorted(s, order, Theme.content().series(i++)));
            lastX = s.x();
            lastOrder = order;
        }
        double x0 = Double.POSITIVE_INFINITY;
        double x1 = Double.NEGATIVE_INFINITY;
        double y0 = Double.POSITIVE_INFINITY;
        double y1 = Double.NEGATIVE_INFINITY;
        for (final Sorted s : sorted) {
            for (int k = 0; k < s.x.length; k++) {
                if (Double.isFinite(s.x[k]) && Double.isFinite(s.y[k])) {
                    x0 = Math.min(x0, s.x[k]);
                    x1 = Math.max(x1, s.x[k]);
                    y0 = Math.min(y0, s.y[k]);
                    y1 = Math.max(y1, s.y[k]);
                }
            }
        }
        if (!Double.isFinite(x0)) {
            x0 = 0;
            x1 = 1;
            y0 = 0;
            y1 = 1;
        }
        if (x0 == x1) {
            // one instant: half a minute either side reads as time; a number gets one unit
            final double half = plot.timeX() ? 30_000 : 1;
            x0 -= half;
            x1 += half;
        }
        if (y0 == y1) {
            y0 -= 1;
            y1 += 1;
        }
        return new Prepared(plot.xLabel(), plot.yLabel(), plot.timeX(), sorted, x0, x1, y0, y1);
    }

    /** Shows {@code p}, zoomed out to all of it; on the event thread. */
    void setData(final Prepared p) {
        series.clear();
        series.addAll(p.series());
        xLabel = p.xLabel();
        yLabel = p.yLabel();
        timeX = p.timeX();
        dataX0 = p.x0();
        dataX1 = p.x1();
        dataY0 = p.y0();
        dataY1 = p.y1();
        dataRevision++;
        reset();
    }

    void reset() {
        final double padY = (dataY1 - dataY0) * 0.05;
        viewX0 = dataX0;
        viewX1 = dataX1;
        viewY0 = dataY0 - padY;
        viewY1 = dataY1 + padY;
        repaint();
    }

    void zoomTo(final double x0, final double x1) {
        if (x1 - x0 <= 0) {
            return;
        }
        viewX0 = x0;
        viewX1 = x1;
        fitY();
        repaint();
    }

    void zoom(final int steps) {
        final double mid = (viewX0 + viewX1) / 2;
        final double half = (viewX1 - viewX0) / 2 * Math.pow(0.8, steps);
        zoomTo(mid - half, mid + half);
    }

    static int lowerBound(final double[] a, final double key) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
            final int mid = (lo + hi) >>> 1;
            if (a[mid] < key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    int px(final double x, final Rectangle a) { // package-visible for tests
        return a.x + pixels((x - viewX0) / (viewX1 - viewX0), a.width);
    }

    int py(final double y, final Rectangle a) { // package-visible for tests
        return a.y + a.height - pixels((y - viewY0) / (viewY1 - viewY0), a.height);
    }

    BufferedImage snapshot() {
        final BufferedImage img = new BufferedImage(Math.max(getWidth(), 800), Math.max(getHeight(), 500),
                BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = img.createGraphics();
        try {
            g.setColor(getBackground() == null ? Theme.CARD : getBackground());
            g.fillRect(0, 0, img.getWidth(), img.getHeight());
            paintPlot(g, img.getWidth(), img.getHeight());
        } finally {
            g.dispose();
        }
        return img;
    }

    /** Round tick values: steps of 1, 2 or 5 times a power of ten. */
    static double[] ticks(final double lo, final double hi, final int target) {
        final double range = hi - lo;
        if (!(range > 0) || !Double.isFinite(range)) {
            return new double[0];
        }
        final double step = roundStep(range, target);
        final double start = Math.ceil(lo / step) * step;
        return steps(start, hi, step);
    }

    static String number(final double v, final double range) {
        if (Math.abs(v) < 1e-12 * Math.max(1, Math.abs(range))) {
            return "0";
        }
        final double abs = Math.abs(v);
        if (abs >= 1e7 || abs < 1e-4) {
            return String.format(Locale.ROOT, "%.3g", v);
        }
        final int decimals = range >= 100 ? 0 : range >= 1 ? 2 : 4;
        return String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    /** Time ticks on epoch milliseconds, aligned to whole steps in UTC, about {@code target} of them at most. */
    static double[] timeTicks(final double lo, final double hi, final int target) {
        final double range = hi - lo;
        if (!(range > 0) || !Double.isFinite(range)) {
            return new double[0];
        }
        // a range longer than the steps cover takes a round number of the last one, a year
        final long year = TIME_STEPS[TIME_STEPS.length - 1];
        double step = year * roundStep(range / year, target);
        for (final long s : TIME_STEPS) {
            if (range / s <= target) {
                step = s;
                break;
            }
        }
        final double start = Math.ceil(lo / step) * step;
        return steps(start, hi, step);
    }

    static String time(final double millis, final double range) {
        final Instant t = Instant.ofEpochMilli((long) millis);
        if (range < 10_000L) {
            return TIME_MILLIS.format(t);
        }
        if (range < 86_400_000L) {
            return TIME.format(t);
        }
        if (range < 30L * 86_400_000L) {
            return DATE_TIME.format(t);
        }
        return DATE.format(t);
    }

    /** {@code start} and each {@code step} after it up to {@code hi}, at most {@link #MAX_TICKS} of them. */
    private static double[] steps(final double start, final double hi, final double step) {
        // clamped before it narrows: a count past an int would wrap to none
        final double[] out = new double[(int) Math.clamp(Math.floor((hi - start) / step) + 1, 0, MAX_TICKS)];
        for (int i = 0; i < out.length; i++) {
            out[i] = start + i * step;
        }
        return out;
    }

    /** The step of 1, 2 or 5 times a power of ten that cuts {@code range} into about {@code target} parts. */
    private static double roundStep(final double range, final int target) {
        final double raw = range / target;
        final double mag = Math.pow(10, Math.floor(Math.log10(raw)));
        final double norm = raw / mag;
        return (norm < 1.5 ? 1 : norm < 3.5 ? 2 : norm < 7.5 ? 5 : 10) * mag;
    }

    /** The indices of {@code x} in ascending order; null when it is ascending already. */
    private static int[] order(final double[] x) {
        boolean ascending = true;
        for (int i = 1; i < x.length && ascending; i++) {
            ascending = x[i - 1] <= x[i];
        }
        if (ascending) {
            return null;
        }
        return RowSort.stable(x.length, (a, b) -> Double.compare(x[a], x[b]), () -> false);
    }

    private static Sorted sorted(final ViewSpec.Series s, final int[] order, final Color color) {
        if (order == null) {
            return new Sorted(s.name(), s.x(), s.y(), color);
        }
        final double[] sx = new double[order.length];
        final double[] sy = new double[order.length];
        for (int i = 0; i < order.length; i++) {
            sx[i] = s.x()[order[i]];
            sy[i] = s.y()[order[i]];
        }
        return new Sorted(s.name(), sx, sy, color);
    }

    private static Rectangle area(final int width, final int height) {
        return new Rectangle(LEFT, TOP, Math.max(1, width - LEFT - RIGHT), Math.max(1, height - TOP - BOTTOM));
    }

    /**
     * {@code ratio} of {@code span} pixels, clamped to {@link #FAR_PIXELS} before it narrows to an int: a point many
     * views away (the next point past a flat or very narrow view) keeps its side instead of wrapping to the other.
     */
    private static int pixels(final double ratio, final int span) {
        return Math.clamp(Math.round(ratio * span), -FAR_PIXELS, FAR_PIXELS);
    }

    /** Fits y to the points inside the visible x range. */
    private void fitY() {
        double lo = Double.POSITIVE_INFINITY;
        double hi = Double.NEGATIVE_INFINITY;
        for (final Sorted s : series) {
            final int a = lowerBound(s.x, viewX0);
            final int b = lowerBound(s.x, viewX1 + Math.ulp(viewX1));
            for (int i = a; i < b; i++) {
                if (Double.isFinite(s.y[i])) {
                    lo = Math.min(lo, s.y[i]);
                    hi = Math.max(hi, s.y[i]);
                }
            }
        }
        if (Double.isFinite(lo)) {
            final double pad = Math.max((hi - lo) * 0.05, 1e-9);
            viewY0 = lo - pad;
            viewY1 = hi + pad;
        }
    }

    private double toX(final int px) {
        final Rectangle a = area(getWidth(), getHeight());
        return viewX0 + (px - a.x) * (viewX1 - viewX0) / a.width;
    }

    /** Draws the plot from its image, at the screen's own pixels, drawing the image first when it is out of date. */
    private void paintLayer(final Graphics2D g) {
        final AffineTransform screen = g.getTransform();
        final LayerKey now = new LayerKey(getWidth(), getHeight(), screen.getScaleX(), screen.getScaleY(), viewX0,
                viewX1, viewY0, viewY1, dataRevision, font(), Theme.tint(), Theme.CARD_BORDER.getRGB(),
                Theme.MUTED.getRGB());
        if (layer == null || !now.equals(layerKey)) {
            final BufferedImage img = new BufferedImage(
                    Math.max(1, (int) Math.ceil(now.width() * now.scaleX())),
                    Math.max(1, (int) Math.ceil(now.height() * now.scaleY())), BufferedImage.TYPE_INT_ARGB);
            final Graphics2D onImage = img.createGraphics();
            try {
                onImage.scale(now.scaleX(), now.scaleY());
                paintPlot(onImage, now.width(), now.height());
            } finally {
                onImage.dispose();
            }
            layer = img;
            layerKey = now;
        }
        g.drawImage(layer, AffineTransform.getScaleInstance(1 / now.scaleX(), 1 / now.scaleY()), null);
    }

    private Font font() {
        return getFont() == null ? new Font(Font.SANS_SERIF, Font.PLAIN, 12) : getFont();
    }

    /** Sets the smoothing and the font the plot is drawn with; returns the font's metrics. */
    private FontMetrics pen(final Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(font());
        return g.getFontMetrics();
    }

    /** Draws all but what follows the mouse: axes, series and legend. */
    private void paintPlot(final Graphics2D g, final int width, final int height) {
        final FontMetrics fm = pen(g);
        final Rectangle a = area(width, height);
        g.setColor(Theme.CARD_BORDER);
        g.draw(a);
        // grid and ticks
        final double[] yTicks = ticks(viewY0, viewY1, Math.max(2, a.height / 50));
        final double[] xTicks = timeX ? timeTicks(viewX0, viewX1, Math.max(2, a.width / 110))
                : ticks(viewX0, viewX1, Math.max(2, a.width / 110));
        g.setStroke(new BasicStroke(1f));
        for (final double t : yTicks) {
            final int y = py(t, a);
            g.setColor(Theme.CARD_BORDER);
            g.drawLine(a.x, y, a.x + a.width, y);
            g.setColor(Theme.MUTED);
            final String label = number(t, viewY1 - viewY0);
            g.drawString(label, a.x - fm.stringWidth(label) - 6, y + fm.getAscent() / 2 - 1);
        }
        for (final double t : xTicks) {
            final int x = px(t, a);
            g.setColor(Theme.CARD_BORDER);
            g.drawLine(x, a.y, x, a.y + a.height);
            g.setColor(Theme.MUTED);
            final String label = timeX ? time(t, viewX1 - viewX0) : number(t, viewX1 - viewX0);
            g.drawString(label, x - fm.stringWidth(label) / 2, a.y + a.height + fm.getAscent() + 4);
        }
        g.setColor(Theme.MUTED);
        if (!xLabel.isEmpty()) {
            g.drawString(xLabel, a.x + a.width - fm.stringWidth(xLabel), height - 6);
        }
        if (!yLabel.isEmpty()) {
            g.drawString(yLabel, 6, TOP - 8);
        }
        // series
        final Graphics2D clip = (Graphics2D) g.create();
        clip.clip(a);
        clip.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        for (final Sorted s : series) {
            clip.setColor(s.color);
            line(clip, s, a);
            dots(clip, s, a);
        }
        clip.dispose();
        // legend, after the y label
        int lx = Math.max(a.x + 8, yLabel.isEmpty() ? 0 : 6 + fm.stringWidth(yLabel) + 16);
        for (final Sorted s : series) {
            g.setColor(s.color);
            g.fillRect(lx, 8, 10, 10);
            g.setColor(Theme.MUTED);
            g.drawString(s.name, lx + 14, 8 + fm.getAscent() - 2);
            lx += fm.stringWidth(s.name) + 30;
        }
    }

    /** Draws what follows the mouse: the zoom box while dragging, else the crosshair. */
    private void paintOverlay(final Graphics2D g) {
        final FontMetrics fm = pen(g);
        final Rectangle a = area(getWidth(), getHeight());
        g.setStroke(new BasicStroke(1f));
        if (dragStart >= 0 && dragNow >= 0) {
            g.setColor(Theme.withAlpha(Theme.tint().body, 50));
            g.fillRect(Math.min(dragStart, dragNow), a.y, Math.abs(dragNow - dragStart), a.height);
        } else if (hoverX >= a.x && hoverX <= a.x + a.width) {
            paintCrosshair(g, a, fm);
        }
    }

    /** Marks each point when few are visible, so a sparse or single-point series shows. */
    private void dots(final Graphics2D g, final Sorted s, final Rectangle a) {
        final int from = Math.max(0, lowerBound(s.x, viewX0) - 1);
        final int to = Math.min(s.x.length, lowerBound(s.x, viewX1) + 1);
        if (to - from > Math.max(2, a.width / 12)) {
            return;
        }
        for (int i = from; i < to; i++) {
            if (Double.isFinite(s.y[i]) && Double.isFinite(s.x[i])) {
                g.fillOval(px(s.x[i], a) - 3, py(s.y[i], a) - 3, 6, 6);
            }
        }
    }

    /**
     * Draws the visible points: a pixel column that holds several as one bar from its lowest to its highest, the others
     * joined by lines. Bars are filled, not stroked: a stroke up and down each of 1,500 columns was most of a zoomed
     * frame, 24 of its 27 ms over 4 series of 200,000 points.
     */
    private void line(final Graphics2D g, final Sorted s, final Rectangle a) {
        final Trace trace = new Trace(g, a);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        final int from = Math.max(0, lowerBound(s.x, viewX0) - 1);
        final int to = Math.min(s.x.length, lowerBound(s.x, viewX1) + 1);
        int column = Integer.MIN_VALUE;
        double lo = 0;
        double hi = 0;
        double first = 0;
        double last = 0;
        for (int i = from; i < to; i++) {
            final double y = s.y[i];
            if (!Double.isFinite(y) || !Double.isFinite(s.x[i])) {
                continue; // a point without an x has no place on the axis
            }
            final int c = px(s.x[i], a);
            if (c != column) {
                if (column != Integer.MIN_VALUE) {
                    trace.column(column, py(first, a), py(hi, a), py(lo, a), py(last, a));
                }
                column = c;
                lo = hi = first = last = y;
            } else {
                lo = Math.min(lo, y);
                hi = Math.max(hi, y);
                last = y;
            }
        }
        if (column != Integer.MIN_VALUE) {
            trace.column(column, py(first, a), py(hi, a), py(lo, a), py(last, a));
        }
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.draw(trace.lines);
    }

    private void paintCrosshair(final Graphics2D g, final Rectangle a, final FontMetrics fm) {
        g.setColor(Theme.MUTED);
        g.drawLine(hoverX, a.y, hoverX, a.y + a.height);
        final double x = toX(hoverX);
        final List<String> lines = new ArrayList<>();
        lines.add(timeX ? Instant.ofEpochMilli((long) x).toString() : number(x, viewX1 - viewX0));
        for (final Sorted s : series) {
            final int i = lowerBound(s.x, x);
            int best = i;
            if (i > 0 && (i == s.x.length || Math.abs(s.x[i - 1] - x) < Math.abs(s.x[i] - x))) {
                best = i - 1;
            }
            // points without a finite x sort last; the nearest point is the last finite one before them
            while (best > 0 && best < s.x.length && !Double.isFinite(s.x[best])) {
                best--;
            }
            if (best < s.x.length && Double.isFinite(s.x[best]) && Double.isFinite(s.y[best])) {
                lines.add(s.name + ": " + number(s.y[best], viewY1 - viewY0));
                g.setColor(s.color);
                g.fillOval(px(s.x[best], a) - 3, py(s.y[best], a) - 3, 7, 7);
            }
        }
        int w = 0;
        for (final String l : lines) {
            w = Math.max(w, fm.stringWidth(l));
        }
        final int h = lines.size() * fm.getHeight() + 8;
        final int bx = hoverX + 12 + w + 16 > a.x + a.width ? hoverX - w - 28 : hoverX + 12;
        g.setColor(Theme.CARD);
        g.fillRoundRect(bx, a.y + 8, w + 16, h, 8, 8);
        g.setColor(Theme.CARD_BORDER);
        g.drawRoundRect(bx, a.y + 8, w + 16, h, 8, 8);
        g.setColor(getForeground());
        int y = a.y + 8 + fm.getAscent() + 4;
        for (final String l : lines) {
            g.drawString(l, bx + 8, y);
            y += fm.getHeight();
        }
    }

    /** One series as it is drawn: the bars at once, the lines between them gathered into {@link #lines}. */
    private static final class Trace {
        private final Graphics2D g;
        private final Rectangle area;
        private final Path2D.Double lines = new Path2D.Double();
        private int before = Integer.MIN_VALUE;
        private int beforeY;

        Trace(final Graphics2D g, final Rectangle area) {
            this.g = g;
            this.area = area;
        }

        /** Adds pixel column {@code x}: the pixel y of its first, highest, lowest and last point. */
        void column(final int x, final int first, final int top, final int bottom, final int last) {
            if (before == Integer.MIN_VALUE) {
                lines.moveTo(x, first);
            }
            if (top == bottom) {
                lines.lineTo(x, first);
            } else {
                // a bar beside the column before it reaches that one's last point; past a gap a line does
                final boolean beside = before == x - 1;
                if (!beside) {
                    lines.lineTo(x, first);
                }
                bar(x, beside ? Math.min(top, beforeY) : top, beside ? Math.max(bottom, beforeY) : bottom);
                lines.moveTo(x, last);
            }
            before = x;
            beforeY = last;
        }

        /** Fills the part of the bar in the plot: its ends may lie {@link #FAR_PIXELS} away. */
        private void bar(final int x, final int top, final int bottom) {
            final int from = Math.max(top, area.y);
            final int to = Math.min(bottom, area.y + area.height);
            if (from <= to) {
                g.fillRect(x, from, 1, to - from + 1);
            }
        }
    }

    /** A series with x ascending. */
    record Sorted(String name, double[] x, double[] y, Color color) {
    }

    /**
     * What a plot shows, ready to paint: each series sorted by x, and the bounds of its finite points. Made by {@link
     * #prepare}, which touches no Swing state, so a large plot is prepared off the event thread.
     */
    record Prepared(
            String xLabel,
            String yLabel,
            boolean timeX,
            List<Sorted> series,
            double x0,
            double x1,
            double y0,
            double y1
    ) {
    }

    /** All that a layer's pixels depend on. The colours by value: the theme may change one in place. */
    private record LayerKey(int width, int height, double scaleX, double scaleY, double x0, double x1, double y0,
                            double y1, long data, Font font, Tint tint, int border, int muted) {
    }
}
