package dev.marregui.comando.ui.widgets.changes;

import java.awt.AWTEvent;
import java.awt.EventQueue;
import java.awt.Toolkit;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.testkit.Await;

import static org.assertj.core.api.Assertions.assertThat;

/// [ChangeEditor], a file read again while the reader is at the end of its rendered sides: whatever the reader does
/// while they level counts from there, and a scroll to the top ends at the top.
class ChangeEditorAtEndTest extends ChangeEditorFixture {

    /// The wheel turned up as far as it goes, on a page read again and still too short for the place: the reader went
    /// to the top and stays there, though the top was nearer than it is from the place.
    @ParameterizedTest
    @CsvSource({"0,0,true", "1,0,true", "0,0,false", "1,0,false", "0,1,false", "1,1,false"})
    void aScrollToTheTopWhileSidesReadAgainAtTheirEndLevelStaysAtTheTop(final int drawn, final int turned,
                                                                         final boolean placed) throws Exception {
        final WheelOnce w = readAgainAtTheEnd(drawn, turned, placed, -1_000);
        assertThat(-w.by).as("the way to the top, shorter than the place").isBetween(100, w.place - 100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isZero();
        assertThat(place(w.editor, 1)).as("the working tree's side").isZero();
    }

    /// The same, the wheel turned down again from the top: both sides end as far from the top as it took them.
    @ParameterizedTest
    @CsvSource({"0,0,true", "1,0,true", "0,0,false", "1,0,false", "0,1,false", "1,1,false"})
    void aScrollToTheTopAndDownWhileSidesReadAgainAtTheirEndLevelStartsFromTheTop(final int drawn, final int turned,
                                                                                    final boolean placed)
            throws Exception {
        final WheelOnce w = readAgainAtTheEnd(drawn, turned, placed, -1_000, 5);
        assertThat(w.from).as("where the short page showed the place").isBetween(1_000, w.place - 100);
        assertThat(w.from + w.by).as("the way down from the top").isBetween(100, w.from - 100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.from + w.by);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.from + w.by);
    }

    /// The same, with a key pressed that is no scroll, by what the page binds it to: the caret moved by a character or
    /// within its line, all selected, or a step to the next link on a page with none. It moves no view, and both sides
    /// are at the end again once level.
    @ParameterizedTest
    @CsvSource({"LEFT,caret-backward", "meta LEFT,caret-begin-line", "meta A,select-all", "meta T,next-link-action"})
    void aKeyThatIsNoScrollLeavesSidesReadAgainAtTheirEnd(final String stroke, final String action) throws Exception {
        final KeyStroke key = KeyStroke.getKeyStroke(stroke);
        final WheelOnce w = readAgainAtTheEnd(0, 0, true, scroll -> {
            bind(scroll, key.getKeyCode(), key.getModifiers(), action);
            acted(scroll, key.getKeyCode(), key.getModifiers(), action);
        });
        assertThat(w.from).as("where the short page showed the place").isBetween(1_000, w.place - 100);
        assertThat(w.by).as("no scroll").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place);
    }

    /// The same, with a key pressed that moves the caret up or down a line, or to the text's end, all in view: no view
    /// moves, and both sides are at the end again once level, as when the key is pressed there on whole pages.
    @ParameterizedTest
    @CsvSource({"0,0,DOWN,caret-down", "1,0,UP,caret-up", "0,1,DOWN,caret-down", "1,1,UP,caret-up",
        "0,0,KP_DOWN,caret-down", "1,0,KP_UP,caret-up", "0,0,ctrl N,caret-down", "1,0,ctrl P,caret-up",
        "0,0,shift DOWN,selection-down", "1,0,shift UP,selection-up", "0,1,shift DOWN,selection-down",
        "1,1,shift UP,selection-up", "0,0,meta DOWN,caret-end", "1,0,shift meta DOWN,selection-end"})
    void aCaretsKeyThatScrollsNothingLeavesSidesReadAgainAtTheirEnd(final int drawn, final int turned,
                                                                     final String stroke, final String action)
            throws Exception {
        final WheelOnce w = keyedAtTheEnd(drawn, turned, stroke, action);
        assertThat(w.by).as("no scroll").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place);
    }

    /// The same, with a key pressed that takes the caret to the text's beginning: both sides are at the caret there.
    @ParameterizedTest
    @CsvSource({"0,0,meta UP,caret-begin", "0,0,meta KP_UP,caret-begin", "1,0,shift meta UP,selection-begin",
        "0,1,meta UP,caret-begin", "1,1,meta UP,caret-begin"})
    void aKeyForTheTextsBeginningWhileSidesReadAgainAtTheirEndLevelEndsThere(final int drawn, final int turned,
                                                                             final String stroke, final String action)
            throws Exception {
        final WheelOnce w = keyedAtTheEnd(drawn, turned, stroke, action);
        final int at = w.from + w.by;
        assertThat(at).as("where the caret is").isLessThan(100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(at);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(at);
    }

    /// The way up to the top taken in two turns of the wheel, `events` apart, while HEAD's page is too short for the
    /// place and grows between them: the reader who went on to the top is at the top, and both sides end as far down as
    /// the wheel then turns. The first turn is made as soon as the end is shown, or once the page has grown below it.
    @ParameterizedTest
    @CsvSource({"0,THE_END", "1,THE_END", "2,THE_END", "3,THE_END", "4,THE_END", "5,THE_END", "6,THE_END", "8,THE_END",
        "10,THE_END", "11,THE_END", "12,THE_END", "16,THE_END", "0,THE_END_GROWN", "1,THE_END_GROWN",
        "2,THE_END_GROWN", "4,THE_END_GROWN"})
    void aScrollToTheTopInTwoTurnsWhileTheSidesLevelStartsFromTheTop(final int events, final TurnedFrom start)
            throws Exception {
        final WheelTwice w = turnedAsTheEndIsReadAgain(0, start, -10, events, -1_000, 5);
        assertThat(w.first).as("part of the way to the top").isBetween(100, w.from - 100);
        assertThat(w.last).as("the way down from the top").isBetween(100, w.from - 100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.last);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.last);
    }

    /// The same with `lost` blocks that only HEAD has: the two pages, each without its gaps, end at different places,
    /// and the first turn begins at the end of HEAD's.
    @ParameterizedTest
    @CsvSource({"10,0,THE_END", "10,0,THE_END_GROWN", "10,1,THE_END_GROWN", "10,4,THE_END_GROWN", "20,0,THE_END",
        "20,0,THE_END_GROWN", "20,2,THE_END_GROWN"})
    void aScrollToTheTopFromTheEndOfTheSideWithBlocksOfItsOwnStartsFromTheTop(final int lost, final int events,
                                                                              final TurnedFrom start)
            throws Exception {
        final WheelTwice w = turnedAsTheEndIsReadAgain(lost, start, -10, events, -1_000, 5);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.last);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.last);
    }

    /// One small turn of the wheel up, made where the caret's scroll has taken the view for a moment, a few pixels from
    /// the top: it reaches the top, but the reader scrolled those few pixels from the end, and both sides end there.
    @Test
    void aTurnUpToTheTopFromWhereTheCaretTookTheViewIsCountedFromThePlace() throws Exception {
        final WheelTwice w = turnedAsTheEndIsReadAgain(0, TurnedFrom.THE_CARET, -1, 0);
        assertThat(w.from).as("where the caret's scroll took the view").isBetween(1, 99);
        assertThat(w.first).as("the turn reached the top").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place - w.from);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place - w.from);
    }

    /// As [#readAgainAtTheEnd(int, int, boolean, Consumer)], the place shown again and `stroke` pressed, bound to
    /// `action` on that side; the editor asks HEAD's page what a key is bound to, so on the other side only a key it
    /// knows by its code will do.
    private WheelOnce keyedAtTheEnd(final int drawn, final int turned, final String stroke, final String action)
            throws Exception {
        final KeyStroke key = KeyStroke.getKeyStroke(stroke);
        return readAgainAtTheEnd(drawn, turned, true, scroll -> {
            bind(scroll, key.getKeyCode(), key.getModifiers(), action);
            acted(scroll, key.getKeyCode(), key.getModifiers(), action);
        });
    }

    /// Reads a file again whose sides are at their end, HEAD with `lost` blocks its working tree lacks and the tree
    /// with a long block HEAD lacks, and turns the
    /// wheel on HEAD's side by `first` from `start`, and by each of `then` `events` events later; the queue, once the
    /// sides are level.
    private WheelTwice turnedAsTheEndIsReadAgain(final int lost, final TurnedFrom start, final int first,
                                                 final int events, final int... then) throws Exception {
        final String top = "One.\n\n" + paragraphs(40);
        final String rest = paragraphs(40) + "![p](p.png)\n\n";
        final String after = top + "Added.\n\n".repeat(30) + rest;
        final String head = "One.\n\n" + "Gone.\n\n".repeat(lost) + paragraphs(40) + rest;
        final ChangeEditor e = rendered(head, after);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        run(e, x -> layOut(x.component()));
        scroll(e, 0, end(e, 0));
        final WheelTwice queue = new WheelTwice(e, after + "Tail.\n", place(e, 0), start, first, events, then);
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> x.show(texts("README.md", RepoStatus.Kind.MODIFIED, head, after + "Tail.\n"), true));
            Await.until("the wheel turned", () -> is(e, _ -> queue.done));
            levelled(e);
            levelled(e);
            run(e, x -> layOut(x.component()));
        } finally {
            queue.done();
        }
        return queue;
    }

    /// Where [WheelTwice] first turns the wheel: at the end of HEAD's page too short for the place, as soon as it is
    /// shown or with the page grown below it since, or where the caret's scroll took the view.
    private enum TurnedFrom { THE_END, THE_END_GROWN, THE_CARET }

    /// An event queue that lays the editor out after each event once `after` is shown, as a window does, and turns the
    /// wheel on HEAD's side by `turn` right after the first one that leaves the view at `start`, then by each of
    /// `then`, `events` later. It records where the view was, `from`, and where the `first` turn and the `last` took
    /// it. `place` is where the test had the view before. Its fields are written on the event thread and read by the
    /// test's once `invokeAndWait` has returned behind the queue's events.
    private static final class WheelTwice extends EventQueue {
        private final ChangeEditor editor;
        private final String after;
        private final int place;
        private final TurnedFrom start;
        private final int turn;
        private final int events;
        private final int[] then;
        private boolean atCaret;
        /// How many events ran since the first turn; -1 until then.
        private int seen = -1;
        private int from;
        private int first;
        private int last;
        private boolean done;

        WheelTwice(final ChangeEditor editor, final String after, final int place, final TurnedFrom start,
                   final int turn, final int events, final int... then) {
            this.editor = editor;
            this.after = after;
            this.place = place;
            this.start = start;
            this.turn = turn;
            this.events = events;
            this.then = then;
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (done || editor.pagesAwaited() || !editor.diff().right().getText().equals(after)) {
                return;
            }
            layOut(editor.component());
            final JScrollPane scroll = editor.sides().get(0).scroll();
            if (seen < 0) {
                if (!atStart(valueOf(editor, 0))) {
                    return;
                }
                from = valueOf(editor, 0);
                first = wheeled(scroll, turn);
            }
            seen++;
            if (seen == events) {
                for (final int by : then) {
                    last = wheeled(scroll, by);
                }
                done = true;
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }

        private boolean atStart(final int value) {
            atCaret |= value < 100;
            // the place cut to the short page is far below the caret
            final boolean atEnd = value > 1_000 && value < place - 100;
            final JScrollBar bar = editor.sides().get(0).scroll().getVerticalScrollBar();
            return switch (start) {
                case THE_END -> atEnd;
                case THE_END_GROWN -> atEnd && value < bar.getMaximum() - bar.getVisibleAmount();
                case THE_CARET -> atCaret;
            };
        }
    }
}
