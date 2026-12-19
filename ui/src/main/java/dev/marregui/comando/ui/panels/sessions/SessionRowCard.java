package dev.marregui.comando.ui.panels.sessions;

import java.awt.Point;
import java.awt.Rectangle;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import javax.swing.JList;
import javax.swing.SwingUtilities;

import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.async.Debouncer;



/**
 * The card a session row shows in place of a tooltip: the row the pointer rests on over its text, the wait before
 * the card follows it there once a click on an ⓘ opened one, and the card shown, left and closed.
 */
final class SessionRowCard {

    private final SessionList list;
    /** Whether the sidebar has a state to show cards for. */
    private final BooleanSupplier rendered;
    private final Debouncer cardWait = new Debouncer(SessionsSidebar.FOLLOW_MILLIS, this::show);
    /** The card the session rows show; none until the shell gives the workspace's. */
    private SessionsSidebar.Cards cards = SessionsSidebar.Cards.NONE;
    /** The name of the row the pointer rests on over its text, whose card shows when the timer fires; null for none. */
    private String cardRow;
    /** Whether the card shown is a session row's, so leaving the rows tells it. */
    private boolean cardShown;
    /**
     * A click on a row's ⓘ opened its card, which has not closed since: the pointer resting on another row's name shows
     * that row's card, without a click.
     */
    private boolean following;

    SessionRowCard(final SessionList list, final BooleanSupplier rendered) {
        this.list = list;
        this.rendered = rendered;
    }

    /** The workspace's card, which the session rows show. */
    void cards(final SessionsSidebar.Cards c) {
        cards = c;
        c.onClose(this::closed);
    }

    /** The name of the session row whose card waits or shows; null for none. */
    String cardRow() {
        return cardRow;
    }

    boolean following() {
        return following;
    }

    /**
     * Where a card beside {@code over}'s rows starts, in its coordinates: after the widest row's icon, name and marks,
     * reaching {@link SessionsSidebar#OVERLAP} back over them, and within the rows shown.
     */
    int beside(final JList<?> over) {
        int widest = 0;
        for (int i = 0; i < over.getModel().getSize(); i++) {
            widest = Math.max(widest, list.layOut(list.getModel().getElementAt(i), i).getPreferredSize().width);
        }
        // the rows shown; a list laid out in no window shows its whole width
        final Rectangle shown = over.getVisibleRect();
        final int right = shown.isEmpty() ? over.getWidth() : shown.x + shown.width;
        return Math.max(0, Math.min(widest, right) - SessionsSidebar.OVERLAP);
    }

    /** A press acts on the row: its click decides the card, not the wait. */
    void stopWait() {
        cardWait.stop();
    }

    /** Shows the card of the row the pointer rests on now, without the wait. */
    void showNow() {
        cardWait.stop();
        show();
    }

    /** A click on {@code row}'s ⓘ: its card shows now and follows the pointer onto other rows' names until closed. */
    void open(final String row) {
        following = true;
        cardRow = row;
        showNow();
    }

    /** The row acts (a double click): its card closes, as when the pointer leaves the row, and follows no more. */
    void leave() {
        following = false;
        cardWait.stop();
        if (cardShown) {
            cardShown = false;
            cards.left();
        }
    }

    /**
     * The pointer rests over {@code row}'s text, or over no row's text when null. While a card follows the pointer, a
     * new row starts the wait for its card, which takes the place of the one shown; off every row's name, the card
     * shown is told, and closes unless the pointer goes on into it.
     */
    void restOn(final String row) {
        if (Objects.equals(row, cardRow)) {
            return;
        }
        cardRow = row;
        if (row != null && following) {
            cardWait.request();
        } else {
            cardWait.stop();
        }
        if (row == null && cardShown) {
            cardShown = false;
            cards.left();
        }
    }

    /**
     * The row's card closed. Left by the pointer for {@code at}, a point on the screen over another row's name, it goes
     * on following: that row's card shows after the wait. Closed any other way, a click on an ⓘ opens the next.
     */
    private void closed(final Point at) {
        cardShown = false;
        cardRow = null;
        cardWait.stop();
        following = at != null && nameAt(at) != null;
    }

    /** The name of the row whose name is at {@code screen}, a point on the screen; null off its names. */
    private String nameAt(final Point screen) {
        if (!list.isShowing()) {
            return null;
        }
        final Point p = new Point(screen);
        SwingUtilities.convertPointFromScreen(p, list);
        final int i = list.locationToIndex(p);
        if (i < 0 || !list.getCellBounds(i, i).contains(p)) {
            return null;
        }
        final SessionState s = list.getModel().getElementAt(i);
        return list.layOut(s, i).hit(list.getCellBounds(i, i), p).isPresent() ? null : s.name();
    }

    /** The wait is over: the card of the row the pointer rests on shows under the row. */
    private void show() {
        if (cardRow == null || !rendered.getAsBoolean()) {
            return;
        }
        for (int i = 0; i < list.getModel().getSize(); i++) {
            if (list.getModel().getElementAt(i).name().equals(cardRow)) {
                cardShown = true;
                cards.show(cardRow, list, list.getCellBounds(i, i), beside(list));
                return;
            }
        }
    }
}
