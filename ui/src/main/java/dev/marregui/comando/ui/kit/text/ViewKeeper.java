package dev.marregui.comando.ui.kit.text;

import java.awt.AWTEvent;
import java.awt.Adjustable;
import java.awt.EventQueue;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.InputEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.util.List;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.event.ChangeListener;
import javax.swing.text.BadLocationException;

/**
 * Keeps an {@link HtmlPane}'s view where the reader left it while the page changes under it: it tells the reader's
 * moves of the view from the pane's own, and puts the view back after a change, moved as the reader moved it since.
 * EDT only.
 */
final class ViewKeeper {

    private final HtmlPane pane;
    /** Where the last of the reader's jumps took the view, along each axis. */
    private final Point jumpedTo = new Point();
    /**
     * How far the reader's moves by a step (wheel, track, keys) took that viewport, summed along each axis since the
     * reader's last jump along it; the page's own moves are not in it.
     */
    private final Point readerMoved = new Point();
    private final MouseAdapter barPressed = new MouseAdapter() {
        @Override
        public void mousePressed(final MouseEvent e) {
            barHeld = true;
        }

        @Override
        public void mouseReleased(final MouseEvent e) {
            barHeld = false;
        }
    };
    /**
     * Counts the reader's moves of the view: a move made while the reader's input is dispatched, or while the reader
     * holds a bar and the pane is not moving the view itself. The page's own moves, the caret's scroll and the view put
     * back, run from the queue afterwards.
     */
    private final ChangeListener viewMoved = e -> {
        if (e.getSource() instanceof JViewport vp) {
            moved(vp.getViewPosition());
        }
    };

    /**
     * The heading the reader was last taken to, and the view's top then: a redraw or a resize that finds the view
     * still there scrolls to the heading again, since a picture drawn above it, or a new width, moves it. Null when
     * none.
     */
    private String anchored;
    private int anchoredY = -1;
    /** The viewport the pane last kept its view in, whose moves are heard; null before the first. */
    private JViewport heard;
    /** Where that viewport was last seen, so a change of its size alone is not taken for a move. */
    private Point seenAt;
    /** How many times the reader moved that viewport, by wheel, bar, keys or a heading's link. */
    private int readerMoves;
    /**
     * How many of those moves took the view, across and down, to a place of the reader's choosing: a thumb dragged,
     * a heading's link. A thumb places the view along its own bar only.
     */
    private int readerJumpsX;
    private int readerJumpsY;
    /** True while the pane scrolls to a heading: a heading's link the reader follows takes the view to that place. */
    private boolean jumping;
    /**
     * Above zero while the pane moves the view itself: the caret's scroll, the view put back. Those moves are not the
     * reader's, even while the reader holds a bar.
     */
    private int ownMoves;
    /** The bars of the scroll pane around {@link #heard}, whose presses are heard; empty before the first. */
    private List<JScrollBar> heardBars = List.of();
    /**
     * True while the reader holds a mouse button on one of those bars: the steps the bar repeats then, from a timer,
     * are the reader's.
     */
    private boolean barHeld;
    /** The place the changes to the page keep while a put-back is queued; null when none is. */
    private Kept keeping;
    /** How many put-backs are queued. */
    private int putBacks;

    ViewKeeper(final HtmlPane pane) {
        this.pane = pane;
    }

    /**
     * As {@link HtmlPane#placesTheThumb}, along which axis of the page, {@link Adjustable#HORIZONTAL} or
     * {@link Adjustable#VERTICAL}, the bar's thumb is placed; -1 when it is not.
     */
    static int placesTheThumbAlong(final AWTEvent event) {
        if (event instanceof MouseEvent m && m.getSource() instanceof JScrollBar bar
                && (m.getID() == MouseEvent.MOUSE_DRAGGED
                || m.getID() == MouseEvent.MOUSE_PRESSED && SwingUtilities.isMiddleMouseButton(m))) {
            return bar.getOrientation();
        }
        return -1;
    }

    /** Hears the reader's moves and presses from now on, when the pane is in a viewport. */
    void hear() {
        if (pane.getParent() instanceof JViewport vp) {
            hear(vp);
        }
    }

    /** The heading the reader was last taken to while the view is still there, else null. */
    String heading() {
        return anchored != null && pane.getParent() instanceof JViewport vp && vp.getViewPosition().y == anchoredY
                ? anchored : null;
    }

    /** Forgets the heading the reader was taken to: another page is shown. */
    void forgetHeading() {
        anchored = null;
    }

    /**
     * Takes the caret to {@code at} and the text there, the heading {@code fragment} names, to the top of the view;
     * false when the page has no such place.
     */
    boolean jump(final String fragment, final int at) {
        // the page's height follows its width: a pane laid out once, as a panel just made is, is too short to scroll
        // to its heading until laid out again at that width
        jumping = true;
        try {
            if (pane.getParent() instanceof JViewport vp) {
                vp.doLayout();
            }
            pane.setCaretPosition(at);
            final Rectangle2D r = pane.modelToView2D(at);
            if (r != null) {
                final Rectangle visible = pane.getVisibleRect();
                pane.scrollRectToVisible(new Rectangle(visible.x, at == 0 ? 0 : (int) r.getY(), 1, visible.height));
            }
            anchored = fragment;
            anchoredY = pane.getParent() instanceof JViewport vp ? vp.getViewPosition().y : -1;
            if (pane.getParent() == heard && EventQueue.getCurrentEvent() instanceof InputEvent) {
                // the reader's link: a place of their choosing, though the view may be there already
                readerMoves++;
                readerJumpedDown(anchoredY);
            }
        } catch (final BadLocationException _) {
            return false;
        } finally {
            jumping = false;
        }
        return true;
    }

    /**
     * Runs {@code change} to the page, then puts the view back where the reader left it, moved as far as the reader
     * moved it since if they did before it is put back.
     */
    void keeping(final Runnable change) {
        final Kept kept;
        if (keeping != null) {
            // a change made while an earlier one's put-back waits, as a picture put in place in a redraw's wake: the
            // view is where the earlier change's caret scrolled it, and the reader's place is the one it kept
            kept = keeping;
        } else if (pane.getParent() instanceof JViewport vp) {
            kept = placeIn(vp);
        } else {
            change.run();
            return;
        }
        keeping = kept;
        putBacks++;
        try {
            change.run();
        } finally {
            SwingUtilities.invokeLater(() -> {
                // the place kept now: another may have been chosen since this put-back was queued
                try {
                    putBack(keeping);
                } finally {
                    // over even when a listener of the view failed: the next change keeps the place then
                    if (--putBacks == 0) {
                        keeping = null;
                    }
                }
            });
        }
    }

    /** As {@link HtmlPane#viewPlaced}. */
    void placed() {
        if (keeping != null && pane.getParent() instanceof JViewport vp) {
            keeping = placeIn(vp);
        }
    }

    /** As {@link HtmlPane#keptPlace}. */
    int keptPlace() {
        if (keeping != null && pane.getParent() == heard) {
            return placeFrom(keeping).y;
        }
        return pane.getParent() instanceof JViewport vp ? vp.getViewPosition().y : 0;
    }

    /** As {@link HtmlPane#awaitsPutBack}. */
    boolean awaitsPutBack() {
        return keeping != null && !jumping;
    }

    /** As {@link HtmlPane#movedByItsChange}. */
    boolean movedByItsChange() {
        return ownMoves > 0 && !jumping && keeping != null && readerMoves == keeping.moves()
                && !(EventQueue.getCurrentEvent() instanceof InputEvent);
    }

    /** Runs {@code move}, a move of the view the pane makes itself. */
    void moving(final Runnable move) {
        ownMoves++;
        try {
            move.run();
        } finally {
            ownMoves--;
        }
    }

    /** Puts the view back at the place {@code kept}, moved as the reader moved it since. */
    private void putBack(final Kept kept) {
        if (readerMoves != kept.moves()) {
            // the reader moved the view since, and the caret's scroll, queued by the change, took it to the caret,
            // before or between those moves: the place the reader last chose, else the place kept, plus how far the
            // reader's steps moved it since, unless the pane has left the viewport it was moved in
            if (pane.getParent() == heard) {
                moving(() -> heard.setViewPosition(placeFrom(kept)));
            }
        } else if (kept.heading() != null) {
            moving(() -> pane.scrollToHeading(kept.heading()));
        } else if (pane.getParent() instanceof JViewport vp) {
            // drawn again as it joined a window, it may have left it since
            moving(() -> vp.setViewPosition(kept.at()));
        }
    }

    /** The place {@code kept}, or the one the reader chose since, moved as the reader's steps moved it since. */
    private Point placeFrom(final Kept kept) {
        final boolean acrossChosen = readerJumpsX != kept.jumpsX();
        final boolean downChosen = readerJumpsY != kept.jumpsY();
        return new Point((acrossChosen ? jumpedTo.x : kept.at().x) + readerMoved.x
                - (acrossChosen ? 0 : kept.moved().x), (downChosen ? jumpedTo.y : kept.at().y) + readerMoved.y
                - (downChosen ? 0 : kept.moved().y));
    }

    /** The view's place now, to keep, in {@code vp}, the pane's viewport, whose moves are heard from now on. */
    private Kept placeIn(final JViewport vp) {
        final Point at = hear(vp);
        // taken to a heading and not scrolled since: the heading, wherever the new pictures put it
        return new Kept(at, readerMoves, readerJumpsX, readerJumpsY, new Point(readerMoved), heading());
    }

    /** Hears the reader's moves of {@code vp}, the pane's viewport, from now on; where its view is. */
    private Point hear(final JViewport vp) {
        if (vp != heard) {
            if (heard != null) {
                heard.removeChangeListener(viewMoved);
            }
            for (final JScrollBar bar : heardBars) {
                bar.removeMouseListener(barPressed);
            }
            vp.addChangeListener(viewMoved);
            heard = vp;
            heardBars = vp.getParent() instanceof JScrollPane sp
                    ? List.of(sp.getVerticalScrollBar(), sp.getHorizontalScrollBar()) : List.of();
            for (final JScrollBar bar : heardBars) {
                bar.addMouseListener(barPressed);
            }
            barHeld = false;
        }
        seenAt = vp.getViewPosition();
        return seenAt;
    }

    /** The viewport's view is at {@code p}: counts the move when it is the reader's. */
    private void moved(final Point p) {
        final AWTEvent current = EventQueue.getCurrentEvent();
        if (!p.equals(seenAt) && (current instanceof InputEvent || barHeld && ownMoves == 0)) {
            readerMoves++;
            final int along = jumping ? Adjustable.VERTICAL : placesTheThumbAlong(current);
            readerMoved.translate(p.x - seenAt.x, p.y - seenAt.y);
            if (along == Adjustable.VERTICAL) {
                readerJumpedDown(p.y);
            } else if (along == Adjustable.HORIZONTAL) {
                readerJumpsX++;
                jumpedTo.x = p.x;
                readerMoved.x = 0;
            }
        }
        seenAt = p;
    }

    /** Records that the reader took the view down the page to {@code y}, a place of their choosing. */
    private void readerJumpedDown(final int y) {
        readerJumpsY++;
        jumpedTo.y = y;
        readerMoved.y = 0;
    }

    /**
     * What a change to the page keeps until the view is put back: where the view was, the reader's moves then, and the
     * heading the reader was taken to and has not scrolled from, else null.
     */
    private record Kept(Point at, int moves, int jumpsX, int jumpsY, Point moved, String heading) {
    }
}
