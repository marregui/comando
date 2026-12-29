package dev.marregui.comando.ui.widgets.changes;

import java.awt.AWTEvent;
import java.awt.EventQueue;
import java.awt.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JScrollPane;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.ui.kit.text.RenderedMarkdown;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/// [ChangeEditor], its rendered sides laid out at another width: they end level, the reader where they were.
class ChangeEditorWidthTest extends ChangeEditorFixture {

    /// In place of where a view is scrolled to: the reader is taken to a heading instead.
    private static final int AT_HEADING = -1;

    /// Sides that cannot be compared, one scrolled to its end, and the other's page grows as its side is made narrower:
    /// the side scrolled stays at its end.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aPageThatGrowsLeavesTheOtherSideWhereItWasScrolled(final int scrolled) throws Exception {
        final ChangeEditor e = editor();
        final String wraps = "Many words that wrap when the side is made narrower than it was. ".repeat(40) + "\n\n";
        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, wraps + paragraphs(30), wraps + paragraphs(90)));
        sized(e);
        run(e, x -> x.diff().right().append("word ".repeat(2_100) + "\n"));
        await().atMost(Duration.ofSeconds(10)).until(() -> str(e, ChangeEditor::countShown).contains("not compared"));
        run(e, ChangeEditor::toggleRendered);
        pagesShown(e);
        final int grown = 1 - scrolled;
        Await.until("the pages as long as their text at the width beside their bars", () -> is(e, x -> {
            layOut(x.component());
            return x.sides().stream().allMatch(side -> side.scroll().getVerticalScrollBar().isVisible()
                    && side.pane().getHeight() == height(side));
        }));
        levelled(e);
        final int end = end(e, scrolled);
        run(e, x -> x.sides().get(scrolled).scroll().getVerticalScrollBar().setValue(end));
        final int before = end(e, grown);
        run(e, x -> {
            final JScrollPane side = x.sides().get(grown).scroll();
            side.setSize(side.getWidth() * 2 / 3, side.getHeight());
            // a page wraps to its new width in one layout and is as long as that takes in the next
            layOut(side);
            layOut(side);
        });
        levelled(e);
        assertThat(end(e, grown)).as("the other page grew").isGreaterThan(before + 20);
        assertThat(place(e, scrolled)).as("the side scrolled, at its end").isEqualTo(end);
        run(e, ChangeEditor::unmount);
    }

    /// A link takes one side to a heading and the window is made wider, where the paragraph only one side has takes
    /// fewer lines: the side drawn again at the heading takes the other along once the sides are level again.
    @ParameterizedTest
    @CsvSource({"0,0", "0,1", "1,0", "1,1"})
    void sidesAtAHeadingStayLevelAtANewWidth(final int linked, final int longer) throws Exception {
        final ChangeEditor e = scrolledWhereOneSideWraps(linked, longer, AT_HEADING);
        run(e, x -> {
            x.component().setSize(1400, 400);
            layOut(x.component());
        });
        levelled(e);
        run(e, x -> x.sides().forEach(side -> side.pane().flushResize()));
        // no layout until then: the one that follows finds the pages' new length
        Await.until("the heading at one height on both pages", () -> is(e, x -> {
            final int[] top = x.sides().stream().mapToInt(side -> onScreen(side, "Target")
                    + side.scroll().getViewport().getViewPosition().y).toArray();
            return Math.abs(top[0] - top[1]) <= LEVEL;
        }));
        levelled(e);
        assertLevel(e, "Target");
        final int at = linked;
        assertThat(on(e, x -> onScreen(x.sides().get(at), "Target")).intValue()).as("the heading, from the view's top")
                .isCloseTo(0, within(LEVEL));
        run(e, ChangeEditor::unmount);
    }

    /// The window is made narrower or wider with one side at a heading, or scrolled to 200, and lays the pages out
    /// after one event of the levelling that follows, whichever it is, or after each: the sides end level, the reader
    /// where they were.
    @ParameterizedTest
    @CsvSource({"700,0,0,-1", "700,0,1,-1", "700,1,0,-1", "700,1,1,-1", "1400,0,0,-1", "1400,0,1,-1", "1400,1,0,-1",
            "1400,1,1,-1", "700,0,1,200", "700,1,1,200", "1400,0,1,200", "1400,1,1,200"})
    void sidesStayLevelWheneverTheWindowLaysThemOut(final int width, final int scrolled, final int longer,
                                                    final int to) throws Exception {
        final List<String> wrong = new ArrayList<>();
        for (int at = LaidOutAfter.EACH; at <= LEVELLING_EVENTS; at++) {
            final ChangeEditor e = scrolledWhereOneSideWraps(scrolled, longer, to);
            run(e, x -> {
                x.component().setSize(width, 400);
                layOut(x.component());
            });
            levelled(e);
            final LaidOutAfter queue = new LaidOutAfter(e, at);
            Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
            try {
                run(e, x -> {
                    queue.armed = true;
                    x.sizeHeld();
                });
                levelled(e);
            } finally {
                queue.done();
            }
            // the window's own layout and one more redraw: nothing left to come that would level the sides
            run(e, x -> layOut(x.component()));
            levelled(e);
            run(e, ChangeEditor::sizeHeld);
            levelled(e);
            run(e, x -> layOut(x.component()));
            levelled(e);
            final int head = on(e, x -> onScreen(x.sides().get(0), "Target"));
            final int tree = on(e, x -> onScreen(x.sides().get(1), "Target"));
            final int off = to == AT_HEADING ? scrolled == 0 ? head : tree : place(e, scrolled) - to;
            if (Math.abs(head - tree) > LEVEL || Math.abs(off) > LEVEL) {
                wrong.add("laid out after event " + at + ": heading at " + head + " and " + tree + ", off by " + off);
            }
            run(e, ChangeEditor::unmount);
        }
        assertThat(wrong).as("the layouts that left the sides apart or the reader elsewhere").isEmpty();
    }

    /// As [#rendered], side `longer` alone with a paragraph that takes more lines the narrower the page is, above a
    /// heading; the reader then takes side `scrolled` to that heading for [#AT_HEADING], else scrolls it to `to`.
    private ChangeEditor scrolledWhereOneSideWraps(final int scrolled, final int longer, final int to)
            throws Exception {
        final String wraps = "Many words that wrap when the window is made narrower than it was. ".repeat(20) + "\n\n";
        final String tail = paragraphs(5) + "# Target\n\n" + paragraphs(80);
        final ChangeEditor e = rendered("One.\n\n" + (longer == 0 ? wraps : "") + tail,
                "One.\n\n" + (longer == 1 ? wraps : "") + tail);
        assertLevel(e, "Target");
        run(e, x -> asInput(() -> {
            final RenderedMarkdown side = x.sides().get(scrolled);
            if (to == AT_HEADING) {
                assertThat(side.pane().scrollToHeading("target")).isTrue();
            } else {
                side.scroll().getVerticalScrollBar().setValue(to);
            }
        }));
        levelled(e);
        return e;
    }

    /// An event queue that, once armed, lays the editor out right after event `at`, counted from 0 for the one that
    /// armed it, or after every event for [#EACH]. Its fields are written on the event thread and read there.
    private static final class LaidOutAfter extends EventQueue {
        private static final int EACH = -1;

        private final ChangeEditor editor;
        private final int at;
        private boolean armed;
        private int seen;

        LaidOutAfter(final ChangeEditor editor, final int at) {
            this.editor = editor;
            this.at = at;
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (armed) {
                if (at == EACH || seen == at) {
                    layOut(editor.component());
                }
                seen++;
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }
    }
}
