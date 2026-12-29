package dev.marregui.comando.ui.kit.text;

import java.awt.Container;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.Shape;
import java.util.ArrayList;
import java.util.List;
import javax.swing.text.AttributeSet;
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
 * <p>The shares are of the body's blocks: one block, a table or a list however long, is laid out in one.</p>
 */
final class PageStage extends View {

    private final HtmlPane pane;
    private final ViewFactory views;
    private final int width;
    private final View page;
    /** The view of the body, whose blocks are made step by step; null for a document without blocks. */
    private @Nullable View body;
    private int made;
    private boolean laidOut;

    /** A stage for the document whose root is {@code root}, at {@code width}, its views made by {@code views}. */
    PageStage(final HtmlPane pane, final Element root, final ViewFactory views, final int width) {
        super(root);
        this.pane = pane;
        this.views = views;
        this.width = width;
        page = views.create(root);
        page.setParent(this);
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
        final View blocks = body;
        if (blocks != null && made < blocks.getViewCount()) {
            final long start = System.nanoTime();
            final List<View> share = new ArrayList<>();
            final int first = made;
            while (made < blocks.getViewCount() && (share.isEmpty() || System.nanoTime() - start < nanos)) {
                final View block = views.create(blocks.getView(made).getElement());
                block.setParent(blocks);
                // the narrowest it can be is asked of every block when the page is laid out, and kept by the block
                block.getMinimumSpan(X_AXIS);
                final float across = Math.min(width, block.getMaximumSpan(X_AXIS));
                block.setSize(across, block.getPreferredSpan(Y_AXIS));
                block.setSize(across, block.getPreferredSpan(Y_AXIS));
                share.add(block);
                made++;
            }
            blocks.replace(first, share.size(), share.toArray(View[]::new));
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

    /** A stand-in for each block of the body, which {@link #step} replaces; any other view as the page has it. */
    private View create(final Element e) {
        final Element parent = e.getParentElement();
        return parent != null && HTML.Tag.BODY.toString().equals(parent.getName()) ? new Later(e) : views.create(e);
    }

    /** Holds the place of a block not made yet. */
    private final class Later extends View {

        Later(final Element e) {
            super(e);
        }

        @Override
        public void setParent(final @Nullable View parent) {
            super.setParent(parent);
            if (parent != null) {
                body = parent;
            }
        }

        @Override
        public float getPreferredSpan(final int axis) {
            return 0;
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
