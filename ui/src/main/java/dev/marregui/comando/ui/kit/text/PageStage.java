package dev.marregui.comando.ui.kit.text;

import java.awt.Container;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.Shape;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import javax.swing.text.AttributeSet;
import javax.swing.text.BoxView;
import javax.swing.text.Element;
import javax.swing.text.Position;
import javax.swing.text.View;
import javax.swing.text.ViewFactory;
import javax.swing.text.html.HTML;

import org.jetbrains.annotations.Nullable;

/**
 * Lays a long page out beside the one its pane shows, a few blocks at a time: Swing makes and lays out a document's
 * views all in one event, which holds the EDT for a second at a megabyte. Each {@link #step} is one event's share; the
 * finished view keeps its layout when the pane takes it over at the same width. The root of the views until then, it
 * lends them the pane's fonts and graphics. EDT only.
 *
 * <p>The shares are of the body's blocks. A block longer than {@link #LONG_BLOCK} is made with stand-ins for its
 * paragraphs (a line of code, a list item's text, a cell's), which are shares of their own; it is laid out once they
 * are all there.</p>
 */
final class PageStage extends View {

    /**
     * The length from which a block's paragraphs are made one by one. A choice: a block below it takes a few
     * milliseconds, as 100 KB of code in one event was measured at 0.3 s.
     */
    private static final int LONG_BLOCK = 2_000;

    private final HtmlPane pane;
    private final ViewFactory views;
    private final int width;
    private final View page;
    /** What is left to do, in the page's order: a stand-in to replace, or a long block to lay out. */
    private final Deque<View> left = new ArrayDeque<>();
    /** What the view being made leaves to do: its stand-ins, then itself when it is a long block. */
    private final List<View> found = new ArrayList<>();
    /** The long block being made, whose paragraphs get stand-ins. */
    private @Nullable Element longBlock;
    private boolean laidOut;

    /** A stage for the document whose root is {@code root}, at {@code width}, its views made by {@code views}. */
    PageStage(final HtmlPane pane, final Element root, final ViewFactory views, final int width) {
        super(root);
        this.pane = pane;
        this.views = views;
        this.width = width;
        page = views.create(root);
        page.setParent(this);
        leave();
    }

    @Override
    public Container getContainer() {
        return pane;
    }

    @Override
    public ViewFactory getViewFactory() {
        return this::create;
    }

    @Override
    public @Nullable AttributeSet getAttributes() {
        return null;
    }

    @Override
    public void preferenceChanged(final View child, final boolean across, final boolean down) {
        // the stage has no size of its own to change
    }

    @Override
    public float getPreferredSpan(final int axis) {
        return page.getPreferredSpan(axis);
    }

    @Override
    public void paint(final Graphics g, final Shape allocation) {
        // never on screen
    }

    @Override
    public Shape modelToView(final int pos, final Shape a, final Position.Bias b) {
        return a;
    }

    @Override
    public int viewToModel(final float x, final float y, final Shape a, final Position.Bias[] bias) {
        bias[0] = Position.Bias.Forward;
        return getStartOffset();
    }

    /** Lays out blocks for about {@code nanos}; true once the whole page is laid out. */
    boolean step(final long nanos) {
        if (laidOut) {
            return true;
        }
        if (!left.isEmpty()) {
            final long startNanos = System.nanoTime();
            do {
                final View next = left.remove();
                if (next instanceof final Later first) {
                    replace(first, startNanos + nanos);
                } else {
                    layOut(next);
                }
            } while (!left.isEmpty() && System.nanoTime() - startNanos < nanos);
            return false;
        }
        page.setSize(width, page.getPreferredSpan(Y_AXIS));
        page.setSize(width, page.getPreferredSpan(Y_AXIS));
        laidOut = true;
        return true;
    }

    /** The width the page is laid out at. */
    int width() {
        return width;
    }

    /** The view of the whole page. */
    View page() {
        return page;
    }

    /** The width {@code parent} gives its child {@code at}. */
    private static int across(final View parent, final int at) {
        final Shape child = parent instanceof final BoxView box
                ? box.getChildAllocation(at, new Rectangle(box.getWidth(), box.getHeight())) : null;
        return child == null ? 0 : child.getBounds().width;
    }

    private static boolean isBody(final @Nullable Element e) {
        return e != null && HTML.Tag.BODY.toString().equals(e.getName());
    }

    /** The next stand-in, taken, when it is {@code parent}'s child {@code at}; else null. */
    private @Nullable View beside(final View parent, final int at) {
        final View next = left.peek();
        return next instanceof Later && next.getParent() == parent && parent.getView(at) == next ? left.remove() : null;
    }

    /** A stand-in for each block of the body and each paragraph of a long one; any other view as the page has it. */
    private View create(final Element e) {
        final boolean paragraph = longBlock != null && e != longBlock && e.getElementCount() > 0
                && e.getElement(0).isLeaf();
        return paragraph || isBody(e.getParentElement()) ? new Later(e) : views.create(e);
    }

    private void layOut(final View block) {
        final float across = Math.min(width, block.getMaximumSpan(X_AXIS));
        block.setSize(across, block.getPreferredSpan(Y_AXIS));
        block.setSize(across, block.getPreferredSpan(Y_AXIS));
    }

    /** Puts what was found while a view was made before what is left. */
    private void leave() {
        for (final View v : found.reversed()) {
            left.push(v);
        }
        found.clear();
    }

    /** Puts the views in for {@code first} and the stand-ins beside it, one at least, until {@code endNanos}. */
    private void replace(final Later first, final long endNanos) {
        final View parent = first.getParent();
        int at = 0;
        while (parent.getView(at) != first) {
            at++;
        }
        final List<View> share = new ArrayList<>();
        for (View next = first; next != null; next = System.nanoTime() - endNanos < 0
                ? beside(parent, at + share.size()) : null) {
            final Element e = next.getElement();
            final boolean block = isBody(e.getParentElement());
            longBlock = block && e.getEndOffset() - e.getStartOffset() > LONG_BLOCK ? e : null;
            final View made = views.create(e);
            made.setParent(parent);
            share.add(made);
            if (longBlock != null) {
                longBlock = null;
                layOut(made); // its stand-ins get their widths
                found.add(made);
                leave();
                break;
            }
            // the narrowest it can be is asked of every view when the page is laid out, and kept by the view
            made.getMinimumSpan(X_AXIS);
            final int across = block ? width : across(parent, at);
            if (across > 0) { // a cell has no width before the whole table is there
                made.setSize(Math.min(across, made.getMaximumSpan(X_AXIS)), made.getPreferredSpan(Y_AXIS));
                made.setSize(Math.min(across, made.getMaximumSpan(X_AXIS)), made.getPreferredSpan(Y_AXIS));
            } else {
                made.getPreferredSpan(X_AXIS);
            }
        }
        parent.replace(at, share.size(), share.toArray(View[]::new));
        parent.preferenceChanged(null, true, true);
    }

    /** Holds the place of a view not made yet. */
    private final class Later extends View {

        Later(final Element e) {
            super(e);
        }

        @Override
        public void setParent(final @Nullable View parent) {
            super.setParent(parent);
            if (parent != null) {
                found.add(this);
            }
        }

        @Override
        public float getPreferredSpan(final int axis) {
            return 0;
        }

        @Override
        public float getMaximumSpan(final int axis) {
            return axis == X_AXIS ? Integer.MAX_VALUE : 0; // as wide as its parent lets the view to come be
        }

        @Override
        public void paint(final Graphics g, final Shape allocation) {
            // never on screen
        }

        @Override
        public Shape modelToView(final int pos, final Shape a, final Position.Bias b) {
            return new Rectangle();
        }

        @Override
        public int viewToModel(final float x, final float y, final Shape a, final Position.Bias[] bias) {
            bias[0] = Position.Bias.Forward;
            return getStartOffset();
        }
    }
}
