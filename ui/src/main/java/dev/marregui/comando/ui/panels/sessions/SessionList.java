package dev.marregui.comando.ui.panels.sessions;

import java.awt.Cursor;
import java.awt.Graphics;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.Optional;
import javax.swing.DefaultListModel;
import javax.swing.JList;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;

import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;



/**
 * The session list: over a control its tip; over a row's text no tooltip, as the row's card follows there once an ⓘ
 * opened one; a row dragged by its text moves, a line marking where it will land, and the drop goes to its
 * {@link Drop}.
 */
final class SessionList extends JList<SessionState> {
    /** How far the mouse moves with the button down before a press becomes a drag. */
    private static final int DRAG_SLOP = 5;

    private final Drop drop;
    private int pressed = -1;
    private Point pressedAt;
    /** The gap a drag would drop into, -1 while no drag runs. */
    private int gap = -1;
    /** A drop just ended: a click the platform sends for the same press and release is not a click on a control. */
    private boolean dropped;

    SessionList(final DefaultListModel<SessionState> model, final Drop drop) {
        super(model);
        this.drop = drop;
        setToolTipText("");
    }

    /** As wide as the tab while every name fits; wider than it, the tab scrolls sideways to a long name. */
    @Override
    public boolean getScrollableTracksViewportWidth() {
        return fitsTab(this);
    }

    @Override
    public String getToolTipText(final MouseEvent e) {
        final int i = locationToIndex(e.getPoint());
        if (i < 0 || !getCellBounds(i, i).contains(e.getPoint())) {
            return null;
        }
        final SessionState s = getModel().getElementAt(i);
        // over a control its tip; over the text no tooltip: the row's card follows there
        return layOut(s, i).tip(getCellBounds(i, i), e.getPoint()).map(Plain::text).orElse(null);
    }

    @Override
    protected void processMouseEvent(final MouseEvent e) {
        if (e.getID() == MouseEvent.MOUSE_CLICKED && dropped) {
            dropped = false;
            e.consume();
            return;
        }
        if (e.getID() == MouseEvent.MOUSE_PRESSED) {
            dropped = false;
            final SessionState s = at(this, e);
            // a press that extends the selection picks rows: it never starts a drag
            final boolean onText = s != null && SwingUtilities.isLeftMouseButton(e) && !e.isPopupTrigger()
                    && !extendsSelection(e) && control(s, e).isEmpty();
            pressed = onText ? locationToIndex(e.getPoint()) : -1;
            pressedAt = e.getPoint();
            if (e.isPopupTrigger()) {
                // the menu decides the selection (rowMenu): the list's own press, a Ctrl-click's on the Mac,
                // would select the row alone first
                e.consume();
            }
        } else if (e.getID() == MouseEvent.MOUSE_RELEASED) {
            final int from = pressed;
            final int to = gap;
            pressed = -1;
            if (to >= 0) {
                endDrag();
                dropped = true;
                drop.drop(from, to);
            }
        }
        // a release reaches the list after a drop too: its press left the selection adjusting
        super.processMouseEvent(e);
    }

    @Override
    protected void processMouseMotionEvent(final MouseEvent e) {
        if (e.getID() == MouseEvent.MOUSE_DRAGGED && pressed >= 0) {
            if (gap < 0 && e.getPoint().distance(pressedAt) < DRAG_SLOP) {
                return;
            }
            final int next = gapAt(e.getPoint().y);
            if (next != gap) {
                gap = next;
                setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
                repaint();
            }
            // the list's own drag would move the selection along: the drag is the row's
            return;
        }
        super.processMouseMotionEvent(e);
    }

    @Override
    protected void paintComponent(final Graphics g) {
        super.paintComponent(g);
        // the report's bar down the left edge of the selected row (record 98)
        for (final int i : getSelectedIndices()) {
            final Rectangle r = getCellBounds(i, i);
            if (r != null) {
                // a heading above the row is not the row
                final int heading = layOut(getModel().getElementAt(i),
                        i).getInsets().top - SessionsSidebar.ROW_BORDER.getBorderInsets(this).top;
                SidebarLook.bar(g, new Rectangle(r.x, r.y + heading, r.width, r.height - heading));
            }
        }
        final int n = getModel().getSize();
        if (gap < 0 || n == 0) {
            return;
        }
        final Rectangle r = getCellBounds(Math.min(gap, n - 1), Math.min(gap, n - 1));
        final int y = gap < n ? r.y : r.y + r.height;
        g.setColor(Theme.tint().body);
        g.fillRect(0, Math.max(0, y - 1), getWidth(), 2);
    }

    /**
     * Whether a press extends the selection rather than replacing it: ⇧ for a range, ⌘ (Ctrl off the Mac) for one
     * more row. Any of the three keys counts, so the press needs no toolkit to tell which is the menu shortcut.
     */
    static boolean extendsSelection(final MouseEvent e) {
        return e.isShiftDown() || e.isMetaDown() || e.isControlDown();
    }

    static <T> T at(final JList<T> list, final MouseEvent e) {
        final int i = list.locationToIndex(e.getPoint());
        return i >= 0 && list.getCellBounds(i, i).contains(e.getPoint()) ? list.getModel().getElementAt(i) : null;
    }

    /** The row at {@code index}, filled as it was painted, so its controls sit where they were drawn. */
    SessionRow layOut(final SessionState s, final int index) {
        return (SessionRow) getCellRenderer()
                .getListCellRendererComponent(this, s, index, isSelectedIndex(index), false);
    }

    /** The row control under a mouse event on {@code s}'s cell, if any. */
    Optional<SessionRow.Control> control(final SessionState s, final MouseEvent e) {
        final int i = locationToIndex(e.getPoint());
        final Rectangle cell = getCellBounds(i, i);
        return layOut(s, i).hit(cell, e.getPoint());
    }

    /** Whether {@code list}'s rows, at their widest, fit its tab: it then fills the tab, else it scrolls. */
    private static boolean fitsTab(final JList<?> list) {
        return !(list.getParent() instanceof JViewport v) || v.getWidth() >= list.getPreferredSize().width;
    }

    private void endDrag() {
        gap = -1;
        setCursor(null);
        repaint();
    }

    /** The gap nearest {@code y}: before the row whose upper half holds it, after the last row below them all. */
    private int gapAt(final int y) {
        final int n = getModel().getSize();
        for (int i = 0; i < n; i++) {
            final Rectangle r = getCellBounds(i, i);
            if (y < r.y + r.height / 2) {
                return i;
            }
        }
        return n;
    }

    /** Where a dragged row lands: the session at {@code from} dropped into the gap before {@code gap}. */
    interface Drop {
        void drop(int from, int gap);
    }
}
