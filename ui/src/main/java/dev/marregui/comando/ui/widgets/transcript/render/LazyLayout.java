package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Point;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.JViewport;
import javax.swing.Timer;

import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * Where the transcript's top-level items sit, laid out lazily: only a window of pixels around the view is laid out,
 * once per width and style and again when its block changes; an item far from the view gets an estimated height, which
 * an idle pass makes exact in slices, and an item far from the view lets its layout go and keeps its height. Every
 * change of heights keeps the content at the top of the view where it was on screen, or the end when the view showed
 * it. EDT only.
 */
final class LazyLayout {

    private static final int PAD_Y = Theme.PAD;
    /**
     * How close to the end, in pixels, the view still counts as showing it and follows new blocks. Set by hand with
     * the first painted transcript, not measured: it is more than one scroll step (24 px, {@link
     * TranscriptCanvas#getScrollableUnitIncrement}), so a view a step short of the end still follows. A test that
     * scrolls a step and a line short of the end would settle it.
     */
    private static final int END_SLACK_PX = 40;
    /** The view shows the end, which follows new blocks, or nothing yet: no block to keep in place. */
    private static final Anchor NO_ANCHOR = new Anchor(null, -1, 0, -1, 0, 0);
    /**
     * The window laid out around the view, in pixels: the idle pass lays out the items within this distance above and
     * below it, at least this many view heights; items farther than twice that let their layout go. The conversation
     * is whole, and what it costs follows what is near the view, not its length.
     */
    private static final int BAND_MIN = 1600;
    private static final int BAND_VIEWS = 2;
    /**
     * How long a slice of layout may hold the event thread: 8 ms, the slice the idle pass ({@link #refine}) uses.
     * Unmeasured as a bound of its own; the gate's frames ({@code TranscriptGate}, 16 ms p99) are what it must keep.
     */
    private static final long SLICE_NANOS = 8_000_000L;

    private final JComponent canvas;
    private final Host host;
    private final List<Item> items;
    private final Timer refiner = new Timer(1, _ -> refine());

    /**
     * Where the view was when the visible pass grew the content while the view showed the end, -1 when not: the idle
     * pass puts the view back at the end, as long as the view is still there (a scroll away gives the end up).
     */
    private int endKeptAt = -1;
    private boolean estimated;
    /** Heights used for positions: exact, or estimated while {@link #estimated}. */
    private int[] heights = new int[0];
    private int laidWidth = -1;
    /**
     * Where the view was when the window last slid; it slides again once the view has moved half a window from there.
     */
    private int slidAt = Integer.MIN_VALUE;
    private boolean structureChanged = true;
    private int[] tops = new int[0];
    private int total;

    /** Places {@code items}, the canvas's top-level items in order, which {@code canvas} shows. */
    LazyLayout(final JComponent canvas, final List<Item> items, final Host host) {
        this.canvas = canvas;
        this.items = items;
        this.host = host;
    }

    /** True while blocks appended since the last layout have no position yet. */
    boolean behind() {
        return tops.length != items.size();
    }

    /** The items are gone: nothing appended from now on reads the places of those that left as its own. */
    void clear() {
        refiner.stop();
        estimated = false;
        endKeptAt = -1;
        tops = new int[0];
        heights = new int[0];
    }

    /** After a paint: a view that moved far enough has the idle pass lay out the window around it. */
    void afterPaint(final Rectangle vis) {
        if (laidWidth >= 0) {
            slide(vis);
        }
    }

    /** Lays out at {@code w}: see {@link TranscriptCanvas#ensureLayout}. */
    void ensureLayout(final int w) {
        layout(w, false);
    }

    /** Lays out at the canvas's width, or its viewport's while it has none. */
    void ensureLaidOut() {
        layout(canvas.getWidth() > 0 ? canvas.getWidth() : viewportWidth(), false);
    }

    boolean isEstimated() {
        return estimated;
    }

    /**
     * The first item whose bottom is below {@code y}; {@code items.size()} when none. A block appended since
     * the last layout has no position yet, so a mouse event lays out first instead of indexing past it.
     */
    int firstAt(final int y) {
        if (tops.length != items.size()) {
            layout(Math.max(canvas.getWidth(), 1), false);
        }
        int lo = 0;
        int hi = items.size() - 1;
        int found = items.size();
        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            if (tops[mid] + heights[mid] >= y) {
                found = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return found;
    }

    /** Lays out the top-level item at {@code index} alone if it is not; the block at the view's top stays in place. */
    void layOut(final int index) {
        final Item item = items.get(index);
        final Style s = host.style();
        if (item.needsLayoutTo(laidWidth, s, Integer.MAX_VALUE)) {
            // its exact height may differ from the estimate
            final Anchor anchor = anchor();
            heights[index] = item.layout(laidWidth, s);
            recomputeTops();
            keep(anchor);
            canvas.revalidate();
        }
    }

    /** Lays out at the canvas's width, then what the view shows exactly; the rest stays with the idle pass. */
    void layOutShown() {
        layout(canvas.getWidth(), false);
        layoutVisible(canvas.getVisibleRect());
    }

    /** Lays out every item exactly at width {@code w}. */
    void layoutFully(final int w) {
        layout(w, true);
    }

    /**
     * Lays out stale items inside {@code clip} before they are painted; true when positions moved. A view that showed
     * the end keeps showing it: the next slice of the idle pass puts it back at the end the grown content has.
     */
    boolean layoutVisible(final Rectangle clip) {
        if (!estimated) {
            return false;
        }
        final View before = view();
        boolean moved = false;
        final Style s = host.style();
        for (int round = 0; round < 3; round++) {
            boolean changed = false;
            // from the item shown at the clip's top: one that ends there would move it if laid out
            final int n = Math.min(tops.length, items.size());
            for (int i = indexAt(clip.y, n); i < n && tops[i] <= clip.y + clip.height; i++) {
                final Item item = items.get(i);
                final int to = clip.y + clip.height - tops[i];
                if (item.needsLayoutTo(laidWidth, s, to)) {
                    heights[i] = layOutTo(item, laidWidth, s, to, System.nanoTime() + SLICE_NANOS);
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
            recomputeTops();
            moved = true;
        }
        if (moved) {
            if (before.atEnd()) {
                endKeptAt = canvas.getVisibleRect().y;
            } else if (stepMoved(before.item(), before.step(), before.stepTop()) != 0) {
                restore(before); // the row at the view's top made steps above it exact: the step in view stays
            }
            canvas.revalidate();
        }
        return moved;
    }

    /** True when the view shows some of the items from {@code from} up to {@code to} and is away from the end. */
    boolean readerOn(final int from, final int to) {
        final int known = Math.min(to, tops.length);
        if (!(canvas.getParent() instanceof JViewport) || laidWidth < 0 || from >= known) {
            return false;
        }
        final Rectangle vis = canvas.getVisibleRect();
        return vis.height > 0 && !showsEnd(vis) && vis.y < tops[known - 1] + heights[known - 1]
                && vis.y + vis.height > tops[from];
    }

    /** Runs the idle pass over the window around the view at once. */
    void refineAll() {
        if (laidWidth < 0) {
            return;
        }
        while (refine()) {
            // the next slice
        }
    }

    /** Whether the idle pass is scheduled to run. */
    boolean refining() {
        return refiner.isRunning();
    }

    /** Blocks, folds or the style changed: the next layout lays out again what they touch. */
    void restructure() {
        structureChanged = true;
    }

    /**
     * The items from {@code from} up to {@code to} became {@code fold}: its place is the span they had, and what
     * follows keeps its own, so the next layout's {@link Anchor} reads the same content at the same place and an item
     * below the fold stays where it is on screen. An open fold is placed by the step at the top of the view, whose
     * exact place in the fold may differ from the estimates above it: that step does not move.
     */
    void spliceTops(final int from, final int to, final Items.StepsItem fold) {
        if (from >= tops.length) {
            return;
        }
        final int end = Math.min(to, tops.length);
        final int rest = tops.length - end;
        final int bottom = tops[end - 1] + heights[end - 1];
        final Rectangle vis = canvas.getVisibleRect();
        int step = from;
        while (step < end - 1 && tops[step] + heights[step] <= vis.y) {
            step++;
        }
        final int stepTop = tops[step];
        final int foldTop = tops[from];
        heights[from] = bottom - foldTop;
        System.arraycopy(tops, end, tops, from + 1, rest);
        System.arraycopy(heights, end, heights, from + 1, rest);
        tops = Arrays.copyOf(tops, from + 1 + rest);
        heights = Arrays.copyOf(heights, from + 1 + rest);
        if (fold.isOpen()) {
            fold.layoutTo(laidWidth, host.style(), vis.y + vis.height - foldTop, System.nanoTime() + SLICE_NANOS);
            tops[from] = stepTop - fold.topOf(fold.children().get(step - from));
            heights[from] = bottom - tops[from];
        }
    }

    /** The top of the top-level item at {@code i} as laid out now. */
    int top(final int i) {
        return tops[i];
    }

    /** The top of the top-level item at {@code i} as laid out now, -1 when it has no position. */
    int topOrNone(final int i) {
        return i < 0 || i >= tops.length ? -1 : tops[i];
    }

    /** The height of the content, padding included. */
    int total() {
        return total;
    }

    int viewportWidth() {
        final Component p = canvas.getParent();
        return p instanceof JViewport v ? v.getWidth() : canvas.getWidth();
    }

    /** How far around the view the window reaches, in pixels. */
    private static int band(final Rectangle vis) {
        return Math.max(BAND_MIN, BAND_VIEWS * vis.height);
    }

    /**
     * Lays out {@code item} at {@code width}, a row of steps only down to {@code to} below its top, by {@code
     * deadlineNanos}.
     */
    private static int layOutTo(
            final Item item,
            final int width,
            final Style s,
            final int to,
            final long deadlineNanos
    ) {
        return item instanceof Items.StepsItem fold
                ? fold.layoutTo(width, s, to, deadlineNanos)
                : item.layout(width, s);
    }

    private Anchor anchor() {
        final int n = Math.min(tops.length, items.size());
        if (!(canvas.getParent() instanceof JViewport) || laidWidth < 0 || n == 0) {
            return NO_ANCHOR;
        }
        final Rectangle vis = canvas.getVisibleRect();
        if (vis.height <= 0 || showsEnd(vis)) {
            return NO_ANCHOR;
        }
        final int i = indexAt(vis.y, n);
        if (i >= n) {
            return NO_ANCHOR;
        }
        final int step = stepAt(i, vis.y);
        return new Anchor(items.get(i), i, tops[i], step, stepTop(i, step), vis.y);
    }

    private boolean anyStale(final Style s) {
        for (int i = 0, n = items.size(); i < n; i++) {
            if (items.get(i).needsLayoutTo(laidWidth, s, Integer.MAX_VALUE)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The first of the first {@code n} items whose bottom is below {@code y}, by the positions as they are: the item
     * the view shows at its top, not one that ends there.
     */
    private int indexAt(final int y, final int n) {
        int lo = 0;
        int hi = n - 1;
        int found = n;
        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            if (tops[mid] + heights[mid] > y) {
                found = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return found;
    }

    /**
     * Keeps the block that was at the top of the view at the same place on screen: heights above it changed (a result
     * arrived, text streamed, a card opened, a guess became exact) or blocks arrived below. The canvas is sized to its
     * content first, so the position is not clamped to the old size.
     */
    private void keep(final Anchor anchor) {
        if (anchor.index() < 0 || anchor.index() >= items.size() || items.get(anchor.index()) != anchor.item()) {
            return;
        }
        final int delta = tops[anchor.index()] - anchor.top()
                + stepMoved(anchor.index(), anchor.step(), anchor.stepTop());
        if (delta != 0 && canvas.getParent() instanceof JViewport v && v.getViewPosition().y == anchor.viewY()) {
            v.setViewSize(new Dimension(Math.max(canvas.getWidth(), 1), total));
            v.setViewPosition(new Point(0, Math.max(0, anchor.viewY() + delta)));
        }
    }

    /**
     * Lays out the items an exact layout still has to, on every core when there are many ({@link Forks}): an item lays
     * out only its own subtree, with its own boxes and the shared immutable style, so items are independent.
     */
    private void layOutInParallel(final int inner, final Style s) {
        final List<Item> stale = new ArrayList<>();
        for (int i = 0, n = items.size(); i < n; i++) {
            final Item item = items.get(i);
            if (item.needsLayout(inner, s)) {
                stale.add(item);
            }
        }
        if (stale.size() >= Forks.PARALLEL_FROM) {
            Forks.each("transcript-layout", stale.size(), i -> stale.get(i).layout(inner, s));
        }
    }

    private void layout(final int w, final boolean exact) {
        final int inner = Math.max(80, w - 2 * TranscriptCanvas.PAD_X);
        final Style s = host.style();
        boolean any = inner != laidWidth || structureChanged || tops.length != items.size() || (exact && estimated);
        if (!any) {
            for (int i = 0, n = items.size(); i < n; i++) {
                final Item item = items.get(i);
                if (item.isDirty() && item.laidOut()) { // a block never laid out is the idle pass's
                    any = true;
                    break;
                }
            }
        }
        if (!any) {
            return;
        }
        final Anchor anchor = anchor();
        laidWidth = inner;
        structureChanged = false;
        if (tops.length != items.size()) {
            tops = Arrays.copyOf(tops, items.size());
            heights = Arrays.copyOf(heights, items.size());
        }
        if (exact) {
            layOutInParallel(inner, s);
        }
        final Rectangle vis = canvas.getVisibleRect();
        final int lo = vis.y;
        final int hi = vis.y + vis.height;
        boolean guessed = false;
        int y = PAD_Y;
        for (int i = 0; i < items.size(); i++) {
            final Item item = items.get(i);
            tops[i] = y;
            int h;
            if (!item.needsLayoutTo(inner, s, exact ? Integer.MAX_VALUE : hi - y)) {
                h = item.height;
            } else if (exact) {
                h = item.layout(inner, s);
            } else if ((item.laidOut() && item.isDirty()) || (y <= hi && y + item.estimate(inner, s) >= lo)) {
                h = layOutTo(item, inner, s, hi - y, System.nanoTime() + SLICE_NANOS);
            } else {
                h = item.estimate(inner, s);
            }
            guessed |= item.needsLayoutTo(inner, s, Integer.MAX_VALUE);
            heights[i] = h;
            y += h;
        }
        total = y + PAD_Y;
        host.unplace();
        estimated = guessed;
        if (estimated) {
            refiner.start();
        }
        keep(anchor);
    }

    private void recomputeTops() {
        int y = PAD_Y;
        for (int i = 0; i < items.size(); i++) {
            tops[i] = y;
            y += heights[i];
        }
        total = y + PAD_Y;
        host.unplace();
    }

    /**
     * One slice of the idle pass: lays out the stale items within the window around the view, nearest first, for up to
     * 8 ms, keeping the view in place; items beyond it keep their estimates. True when the window still has work.
     */
    private boolean refine() {
        final Style s = host.style();
        final long deadlineNanos = System.nanoTime() + SLICE_NANOS;
        final View before = view();
        final Rectangle vis = canvas.getVisibleRect();
        final int band = band(vis);
        final int lo = vis.y - band;
        final int hi = vis.y + vis.height + band;
        final int n = Math.min(tops.length, items.size());
        final int first = Math.min(before.item(), Math.max(0, n - 1));
        boolean left = false;
        boolean changed = false;
        boolean down = true;
        boolean up = true;
        for (int d = 0; (down || up) && !left; d++) {
            final int i = first + (d % 2 == 0 ? d / 2 : -(d / 2 + 1));
            if (d % 2 == 0 && (i >= n || tops[i] > hi)) {
                down = false;
                continue;
            }
            if (d % 2 == 1 && (i < 0 || tops[i] + heights[i] < lo)) {
                up = false;
                continue;
            }
            if (i < 0 || i >= n) {
                continue;
            }
            final Item item = items.get(i);
            if (item.needsLayoutTo(laidWidth, s, hi - tops[i])) {
                if (System.nanoTime() - deadlineNanos > 0) {
                    left = true;
                    break;
                }
                heights[i] = layOutTo(item, laidWidth, s, hi - tops[i], deadlineNanos);
                changed = true;
                left = item instanceof Items.StepsItem fold && fold.outOfTime();
            }
        }
        if (!left) {
            refiner.stop();
            releaseFar(vis, band);
            estimated = anyStale(s);
        }
        if (!changed && !(endKeptAt >= 0 && before.atEnd())) {
            endKeptAt = -1;
            return left;
        }
        recomputeTops();
        restore(before);
        return left;
    }

    /**
     * Lets the items farther than twice the window from the view drop their layout, keeping their heights; not the
     * items the selection starts or ends in. A find's matches name items and boxes by position, so they hold no
     * layout.
     */
    private void releaseFar(final Rectangle vis, final int band) {
        final int lo = vis.y - 2 * band;
        final int hi = vis.y + vis.height + 2 * band;
        boolean released = false;
        for (int i = 0; i < Math.min(tops.length, items.size()); i++) {
            final Item item = items.get(i);
            if (item.laidOut() && (tops[i] + heights[i] < lo || tops[i] > hi) && !host.selects(item)) {
                item.release();
                released = true;
            }
        }
        if (released) {
            host.released();
            estimated = true;
        }
    }

    /** Sizes the canvas to its content and shows what {@code before} showed; the end when it showed the end. */
    private void restore(final View before) {
        endKeptAt = -1;
        if (canvas.getParent() instanceof JViewport v) {
            v.setViewSize(new Dimension(canvas.getWidth(), total));
            final int y = before.atEnd() || before.item() >= items.size() ? Math.max(0, total - before.height())
                    : Math.max(0, tops[before.item()] + before.offset()
                            + stepMoved(before.item(), before.step(), before.stepTop()));
            v.setViewPosition(new Point(0, y));
        }
        canvas.revalidate();
        canvas.repaint();
    }

    /** True when {@code vis} shows the end of the content, or did when the idle pass last grew it. */
    private boolean showsEnd(final Rectangle vis) {
        return vis.y + vis.height >= total - END_SLACK_PX || (endKeptAt >= 0 && vis.y == endKeptAt);
    }

    /** A view that moved far enough has the idle pass lay out the window around it and let go of the rest. */
    private void slide(final Rectangle vis) {
        if (Math.abs((long) vis.y - slidAt) >= band(vis) / 2) {
            slidAt = vis.y;
            refiner.start();
        }
    }

    /** The step of the open row at {@code i} shown at {@code y}; -1 when it is no row with its steps placed there. */
    private int stepAt(final int i, final int y) {
        return items.get(i) instanceof Items.StepsItem fold ? fold.stepPlacedAt(y - tops[i]) : -1;
    }

    /**
     * How far the step at {@code step} of the row at {@code i} moved within it from {@code was}; 0 when no step was
     * taken or it is no longer placed.
     */
    private int stepMoved(final int i, final int step, final int was) {
        final int now = stepTop(i, step);
        return was < 0 || now < 0 ? 0 : now - was;
    }

    /** The top within the row at {@code i} of its step at {@code step}; -1 when there is no such step placed. */
    private int stepTop(final int i, final int step) {
        return step >= 0 && items.get(i) instanceof Items.StepsItem fold ? fold.topAt(step) : -1;
    }

    private View view() {
        if (tops.length != items.size() && laidWidth >= 0) {
            // blocks appended since the last layout get their positions first
            layout(Math.max(canvas.getWidth(), 1), false);
        }
        final Rectangle vis = canvas.getVisibleRect();
        final boolean atEnd = showsEnd(vis);
        if (items.isEmpty() || tops.length != items.size()) {
            return new View(atEnd, 0, 0, -1, -1, vis.height); // never laid out: nothing shown yet
        }
        // the item the view shows at its top, not one that ends there: that one may change height above the view
        final int first = Math.min(indexAt(vis.y, items.size()), items.size() - 1);
        final int step = stepAt(first, vis.y);
        return new View(atEnd, first, vis.y - tops[first], step, stepTop(first, step), vis.height);
    }

    /** What the layout needs from the canvas. */
    interface Host {

        /** The style items are laid out in. */
        Style style();

        /** The boxes moved: they are placed again before they are next read. */
        void unplace();

        /** Items far from the view let their layout go: the placed boxes, and the find's marks on them, go. */
        void released();

        /** True when the selection starts or ends in {@code item}'s text, which then keeps its layout. */
        boolean selects(Item item);
    }

    /**
     * The block at the top of the view and its top, taken before a layout changes heights; {@link #NO_ANCHOR} when the
     * view shows the end, which follows new blocks, or nothing is shown yet. In an open row, also the step at the top
     * of the view and its top within the row, -1 when the view shows the row's heading: the steps above it may hold
     * estimates that a later slice makes exact.
     */
    private record Anchor(Item item, int index, int top, int step, int stepTop, int viewY) {
    }

    /**
     * What the view shows: the end, or the item at its top and how far into it, and in an open row the step at its top
     * and that step's top within the row ({@link Anchor}). Taken before a layout changes heights, so {@link #restore}
     * can show the same content after it.
     */
    private record View(boolean atEnd, int item, int offset, int step, int stepTop, int height) {
    }
}
