package dev.marregui.comando.ui.widgets.changes;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentEvent;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;

import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.RenderedMarkdown;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/// What the tests of [ChangeEditor] share: editors over texts of a folder of the test's, waits for the rendered sides
/// to level, and event queues that act as the reader at a given event of the levelling.
abstract class ChangeEditorFixture {

    /// How far apart the same block may sit on the two sides, in pixels.
    static final int LEVEL = 2;
    /// The events one levelling takes at most: [ChangeEditor] starts it an event behind the render's, moves gaps in up
    /// to three passes, one event each, and puts the view back in the next, the pass that finds the sides level.
    static final int LEVELLING_EVENTS = 1 + ChangeEditor.LEVEL_PASSES + 1;
    /// How many events after the one that shows the new pages a link is still tried: levelling, with the layouts and
    /// paints the pages queue among its passes, was over after 23, counted.
    static final int LINKED_EVENTS = 26;
    final List<Intent> sent = new CopyOnWriteArrayList<>();
    final List<Map.Entry<Path, String>> written = new CopyOnWriteArrayList<>();
    final AtomicInteger answer = new AtomicInteger(1);
    final List<String> asked = new CopyOnWriteArrayList<>();
    final AtomicInteger gone = new AtomicInteger();
    /** Why a write fails; null writes. */
    final AtomicReference<String> failing = new AtomicReference<>();
    @TempDir
    Path root;

    /// A file is read again while the reader is at 200, and a link takes one side to a heading after any event of what
    /// follows, from the one that shows the new pages to well past the last levelling: both sides end with the heading
    /// at the top, whether gaps are to be opened for a block one side added (5 lines) or the pages are level as they
    /// come, and whether or not the levelling a change of size asks for comes `resized` events after the link, as it
    /// does on a slow machine (-1: only once all is level). The link is clicked or followed by key, `by`, also right
    /// after a key that scrolls.
    void linkFollowed(final int linked, final int added, final int resized, final FollowedBy by)
            throws Exception {
        final String tail = paragraphs(40) + "# Target\n\n" + paragraphs(40);
        final String before = "One.\n\n" + tail;
        final String after = "Uno.\n\n" + "Added.\n\n".repeat(added) + tail;
        // the text read again: with no block added, a word changed, and no gap to open
        final String again = added == 0 ? after.replace("Uno.", "Dos.") : after + "Last.\n";
        final List<String> wrong = new ArrayList<>();
        for (int at = 0; at <= LINKED_EVENTS; at++) {
            final ChangeEditor e = rendered(before, after);
            assertLevel(e, "Paragraph 0.");
            levelled(e);
            scroll(e, 0, 200);
            final LinkedAfter queue = new LinkedAfter(e, linked, at, resized, by,
                    x -> !x.pagesAwaited() && x.diff().right().getText().equals(again));
            Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
            try {
                run(e, x -> {
                    queue.armed = true;
                    x.show(texts("README.md", RepoStatus.Kind.MODIFIED, before, again), true);
                });
                Await.until("the link followed", () -> is(e, _ -> !queue.armed));
                assertThat(is(e, _ -> queue.found)).as("the heading is on the side").isTrue();
                levelled(e);
            } finally {
                queue.done();
            }
            // the window's own layout, and the levelling a change of size asks for
            run(e, x -> layOut(x.component()));
            levelled(e);
            run(e, ChangeEditor::sizeHeld);
            levelled(e);
            final int head = on(e, x -> onScreen(x.sides().get(0), "Target"));
            final int tree = on(e, x -> onScreen(x.sides().get(1), "Target"));
            if (Math.abs(head) > LEVEL || Math.abs(tree) > LEVEL) {
                wrong.add("followed after event " + at + ": heading at " + head + " and " + tree);
            }
            run(e, ChangeEditor::unmount);
        }
        assertThat(wrong).as("the links that did not end at their heading").isEmpty();
    }

    /// Draws `page`, a side of the editor `whole`, again at a new width, now, in the event under way; false when no
    /// redraw waited.
    static boolean drawnAtANewWidth(final Container whole, final HtmlPane page) {
        whole.setSize(900, 400);
        layOut(whole);
        // heard now: the event the new size posts would come behind the place
        page.dispatchEvent(new ComponentEvent(page, ComponentEvent.COMPONENT_RESIZED));
        return page.flushResize();
    }

    static <T> T on(final ChangeEditor e, final Function<ChangeEditor, T> f) throws Exception {
        final AtomicReference<T> out = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> out.set(f.apply(e)));
        return out.get();
    }

    static boolean is(final ChangeEditor e, final Predicate<ChangeEditor> p) throws Exception {
        return on(e, p::test);
    }

    static String str(final ChangeEditor e, final Function<ChangeEditor, String> f) throws Exception {
        return on(e, f);
    }

    static void run(final ChangeEditor e, final Consumer<ChangeEditor> f) throws Exception {
        SwingUtilities.invokeAndWait(() -> f.accept(e));
    }

    /** Shows {@code t} and waits until its comparison is on screen. */
    static void shown(final ChangeEditor e, final ChangeTexts t) throws Exception {
        run(e, x -> x.show(t, false));
        await().atMost(Duration.ofSeconds(10)).until(() -> on(e, x -> !x.countShown().startsWith("comparing")));
    }

    static String right(final ChangeEditor e) throws Exception {
        return on(e, x -> x.diff().right().getText());
    }

    /// Turns the wheel down on {@code scroll}; where its view is then.
    static int wheeled(final JScrollPane scroll) {
        return wheeled(scroll, 5);
    }

    /// Turns the wheel by `turns` on `scroll`, down when positive; where its view is then.
    static int wheeled(final JScrollPane scroll, final int turns) {
        scroll.dispatchEvent(new MouseWheelEvent(scroll, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, 10, 10,
                0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, turns));
        return scroll.getVerticalScrollBar().getValue();
    }

    /// The key pressed on a side's page, heard by its key listeners straight away: with no window there is no focus
    /// owner, and a key dispatched to the page reaches none of them.
    static Consumer<RenderedMarkdown> pressed(final int key, final int modifiers) {
        return side -> heard(side.pane(), key, modifiers);
    }

    /// Tells the key listeners of {@code page} that {@code key} was pressed.
    static void heard(final Component page, final int key, final int modifiers) {
        final KeyEvent pressed = new KeyEvent(page, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, key,
                KeyEvent.CHAR_UNDEFINED);
        for (final KeyListener l : page.getKeyListeners()) {
            l.keyPressed(pressed);
        }
    }

    /// Binds {@code key} to {@code action} on the page in {@code scroll}, whatever the platform binds it to.
    static void bind(final JScrollPane scroll, final int key, final int modifiers, final String action) {
        ((JComponent) scroll.getViewport().getView()).getInputMap().put(KeyStroke.getKeyStroke(key, modifiers), action);
    }

    /// Presses {@code key} on the page in {@code scroll} and does the page's {@code action} in that event; where its
    /// view is then.
    static int acted(final JScrollPane scroll, final int key, final int modifiers, final String action) {
        final JComponent page = (JComponent) scroll.getViewport().getView();
        asKey(key, modifiers, () -> {
            heard(page, key, modifiers);
            page.getActionMap().get(action).actionPerformed(new ActionEvent(page, 0, ""));
        });
        return scroll.getVerticalScrollBar().getValue();
    }

    /// Runs {@code move} while a mouse click is dispatched, as the reader's input runs: the click's component is
    /// nowhere on the screen and does nothing else.
    static void asInput(final Runnable move) {
        final JLabel hand = new JLabel();
        hand.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent click) {
                move.run();
            }
        });
        hand.dispatchEvent(new MouseEvent(hand, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, 0, 0, 1,
                false, MouseEvent.BUTTON1));
    }

    /// Runs {@code move} while a key press is dispatched, as [#asInput] does for a click: with no window there is no
    /// focus owner, so the press is taken before one is looked for.
    static void asKey(final int key, final int modifiers, final Runnable move) {
        final JLabel hand = new JLabel();
        final KeyEventDispatcher taken = _ -> {
            move.run();
            return true;
        };
        final KeyboardFocusManager focus = KeyboardFocusManager.getCurrentKeyboardFocusManager();
        focus.addKeyEventDispatcher(taken);
        try {
            hand.dispatchEvent(new KeyEvent(hand, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, key,
                    KeyEvent.CHAR_UNDEFINED));
        } finally {
            focus.removeKeyEventDispatcher(taken);
        }
    }

    /// Scrolls {@code side} down by 100 px in the event of a press of {@code key}, whichever it is. A real Page Down
    /// scrolls there too; a real Down moves the caret there, and the view follows it in a later event.
    static void scrolledByKey(final RenderedMarkdown side, final int key) {
        asKey(key, 0, () -> {
            pressed(key, 0).accept(side);
            final JScrollBar bar = side.scroll().getVerticalScrollBar();
            bar.setValue(bar.getValue() + 100);
        });
    }

    /// Waits until the pages asked for show: they are rendered off the event thread.
    static void pagesShown(final ChangeEditor e) {
        Await.until("the rendered pages", () -> !is(e, ChangeEditor::pagesAwaited));
    }

    static void sized(final ChangeEditor e) throws Exception {
        run(e, x -> {
            x.component().setSize(1000, 400);
            layOut(x.component());
        });
    }

    static void layOut(final Container c) {
        c.doLayout();
        for (final Component child : c.getComponents()) {
            if (child instanceof Container inner) {
                layOut(inner);
            }
        }
    }

    static String paragraphs(final int count) {
        return IntStream.range(0, count).mapToObj(i -> "Paragraph " + i + ".\n\n").collect(Collectors.joining());
    }

    /// Scrolls side {@code side}, 0 for HEAD's, to {@code y}, and waits for what was queued behind the scroll.
    static void scroll(final ChangeEditor e, final int side, final int y) throws Exception {
        run(e, x -> layOut(x.component()));
        run(e, x -> x.sides().get(side).scroll().getVerticalScrollBar().setValue(y));
        run(e, _ -> { });
    }

    /// Where the view of side `side`, 0 for HEAD's, is down its page.
    static int place(final ChangeEditor e, final int side) throws Exception {
        return on(e, x -> valueOf(x, side));
    }

    /// As [#place], on the event thread.
    static int valueOf(final ChangeEditor x, final int side) {
        return x.sides().get(side).scroll().getVerticalScrollBar().getValue();
    }

    /// The furthest down side `side`, 0 for HEAD's, scrolls.
    static int end(final ChangeEditor e, final int side) throws Exception {
        return on(e, x -> endOf(x, side));
    }

    /// As [#end], on the event thread.
    static int endOf(final ChangeEditor x, final int side) {
        final JScrollBar bar = x.sides().get(side).scroll().getVerticalScrollBar();
        return bar.getMaximum() - bar.getVisibleAmount();
    }

    /// Waits out the levelling under way, the view put back where it wants: each event queued here runs after the pass
    /// queued before it, so every queued event moves the levelling on by a pass at least, whatever the machine's speed.
    static void levelled(final ChangeEditor e) throws Exception {
        for (int i = 0; i < LEVELLING_EVENTS; i++) {
            run(e, _ -> { });
        }
    }

    /// Asserts {@code text} sits at the same height on the screen on both sides, in at most 3 seconds.
    static void assertLevel(final ChangeEditor e, final String text) {
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            run(e, x -> layOut(x.component()));
            final int head = on(e, x -> onScreen(x.sides().get(0), text));
            final int tree = on(e, x -> onScreen(x.sides().get(1), text));
            assertThat(head).as(text).isCloseTo(tree, within(LEVEL));
        });
    }

    /// The height of {@code text}'s first appearance, from the top of the view.
    static int onScreen(final RenderedMarkdown side, final String text) {
        try {
            final Document d = side.pane().getDocument();
            final int at = d.getText(0, d.getLength()).indexOf(text);
            assertThat(at).as(text + " on the page").isNotNegative();
            return (int) side.pane().modelToView2D(at).getY() - side.scroll().getViewport().getViewPosition().y;
        } catch (final BadLocationException ex) {
            throw new AssertionError(ex);
        }
    }

    static int height(final RenderedMarkdown side) {
        return side.pane().getPreferredSize().height;
    }

    ChangeEditor editor() throws Exception {
        return on(null, _ -> {
            final ChangeEditor e = new ChangeEditor(sent::add, (file, text) -> {
                written.add(Map.entry(file, text));
                return CompletableFuture.completedFuture(failing.get());
            }, (_, text, _, _) -> {
                asked.add(text);
                return answer.get();
            });
            e.onGone(gone::incrementAndGet);
            return e;
        });
    }

    /** An editor whose writes answer in turn with {@code answers}, which the test completes, then at once. */
    ChangeEditor editor(final List<CompletableFuture<String>> answers) throws Exception {
        final AtomicInteger next = new AtomicInteger();
        return on(null, _ -> new ChangeEditor(sent::add, (file, text) -> {
            written.add(Map.entry(file, text));
            final int i = next.getAndIncrement();
            return i < answers.size() ? answers.get(i) : CompletableFuture.completedFuture(null);
        }, (_, _, _, _) -> answer.get()));
    }

    ChangeTexts texts(final String path, final RepoStatus.Kind kind, final String before, final String after) {
        return new ChangeTexts(root.toString(), new RepoStatus.FileChange(path, "", kind), before, after, "");
    }

    /// As [#readAgainAtTheEnd(int, int, boolean, Consumer)], the wheel turned by each of `turns`.
    WheelOnce readAgainAtTheEnd(final int drawn, final int turned, final boolean placed, final int... turns)
            throws Exception {
        return readAgainAtTheEnd(drawn, turned, placed, scroll -> {
            for (final int turn : turns) {
                wheeled(scroll, turn);
            }
        });
    }

    /// Reads a file again whose sides are at their end, its working tree with a long block HEAD lacks, and draws side
    /// `drawn` again at a new width right after the event that shows the new pages. The `reader` then acts on side
    /// `turned`, with the place shown at the end of HEAD's page, too short for it: `placed`, once the caret's scroll
    /// has left the view near the top and it is put back; else in the event of the redraw, ahead of the caret's scroll.
    /// The queue, `place` where both sides were, once they are level.
    WheelOnce readAgainAtTheEnd(final int drawn, final int turned, final boolean placed,
                                        final Consumer<JScrollPane> reader) throws Exception {
        final String tail = paragraphs(80) + "![p](p.png)\n\n";
        final String before = "One.\n\n" + tail;
        final String after = "One.\n\n" + "Added.\n\n".repeat(30) + tail;
        final ChangeEditor e = rendered(before, after);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        run(e, x -> layOut(x.component()));
        scroll(e, 0, end(e, 0));
        final int end = place(e, 0);
        assertThat(place(e, 1)).as("the other side, level").isEqualTo(end);
        final AtomicBoolean redrawn = new AtomicBoolean();
        final AtomicBoolean atCaret = new AtomicBoolean();
        final WheelOnce queue = new WheelOnce(e, turned, reader, x -> {
            if (x.pagesAwaited() || !x.diff().right().getText().equals(after + "Tail.\n")) {
                return false;
            }
            if (!redrawn.get()) {
                redrawn.set(drawnAtANewWidth(x.component(), x.sides().get(drawn).pane()));
                layOut(x.component());
                return !placed;
            }
            if (valueOf(x, 0) < 100) {
                atCaret.set(true);
            }
            // the place cut to the short page is far below the caret
            return atCaret.get() && valueOf(x, 0) > 1_000 && valueOf(x, 0) < end - 100;
        });
        queue.place = end;
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> {
                queue.armed = true;
                x.show(texts("README.md", RepoStatus.Kind.MODIFIED, before, after + "Tail.\n"), true);
            });
            Await.until("the place shown again on short pages", () -> is(e, _ -> !queue.armed));
            levelled(e);
            levelled(e);
            run(e, x -> layOut(x.component()));
        } finally {
            queue.done();
        }
        assertThat(end(e, 0)).as("the end is as far down as it was").isGreaterThanOrEqualTo(end);
        return queue;
    }

    /// A file shown on sides of 1000 by 400 pixels, its two sides rendered, and drawn at that size where their pages
    /// name a picture: left to its timer, that redraw would move the views at a time no test chose.
    ChangeEditor rendered(final String before, final String after) throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, before, after));
        sized(e);
        run(e, ChangeEditor::toggleRendered);
        pagesShown(e);
        run(e, x -> layOut(x.component()));
        // the redraw is asked for in the event the layout posts
        levelled(e);
        run(e, x -> x.sides().forEach(side -> side.pane().flushResize()));
        levelled(e);
        return e;
    }

    /// An event queue that, once armed, has its `reader` act on one side, by default a turn of the wheel down, right
    /// after the first event that leaves `when` true, and records where the view was and how far it moved. `place` is
    /// where the test had the view before. Its fields are written on the event thread and read by the test's once
    /// `invokeAndWait` has returned behind the queue's events.
    static final class WheelOnce extends EventQueue {
        final ChangeEditor editor;
        final int side;
        final Consumer<JScrollPane> reader;
        final Predicate<ChangeEditor> when;
        boolean armed;
        int from;
        int by;
        int place;

        WheelOnce(final ChangeEditor editor, final int side, final Predicate<ChangeEditor> when) {
            this(editor, side, ChangeEditorFixture::wheeled, when);
        }

        WheelOnce(final ChangeEditor editor, final int side, final Consumer<JScrollPane> reader,
                  final Predicate<ChangeEditor> when) {
            this.editor = editor;
            this.side = side;
            this.reader = reader;
            this.when = when;
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (armed && when.test(editor)) {
                armed = false;
                from = valueOf(editor, side);
                reader.accept(editor.sides().get(side).scroll());
                by = valueOf(editor, side) - from;
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }
    }

    /// How the reader follows a link: by a click, by key, or by key right after a key that scrolls the page.
    enum FollowedBy { CLICK, KEY, KEY_AFTER_PAGE_DOWN, KEY_AFTER_DOWN }

    /// An event queue that, once armed, takes one side to the heading Target, as the reader's link does, `events` after
    /// the first one that leaves `when` true, and `resized` events later, unless negative, levels the sides as the
    /// timer of a change of size does. Its fields are written on the event thread and read there, but for `found`,
    /// read on the test thread after a round trip through the event thread.
    static final class LinkedAfter extends EventQueue {
        final ChangeEditor editor;
        final int side;
        final int events;
        final int resized;
        final FollowedBy by;
        final Predicate<ChangeEditor> when;
        boolean armed;
        /// How many events ran since `when` was true; -1 until then.
        int seen = -1;
        /// Whether the side had the heading to go to.
        boolean found;

        LinkedAfter(final ChangeEditor editor, final int side, final int events, final int resized,
                    final FollowedBy by, final Predicate<ChangeEditor> when) {
            this.editor = editor;
            this.side = side;
            this.events = events;
            this.resized = resized;
            this.by = by;
            this.when = when;
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (seen < 0 && !(armed && when.test(editor))) {
                return;
            }
            seen++;
            if (seen == events) {
                armed = false;
                follow(editor.sides().get(side));
            }
            if (resized >= 0 && seen == events + resized) {
                editor.sizeHeld();
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }

        void follow(final RenderedMarkdown from) {
            final Runnable link = () -> found = from.pane().scrollToHeading("target");
            switch (by) {
                case CLICK -> asInput(link);
                case KEY -> asKey(KeyEvent.VK_ENTER, 0, link);
                case KEY_AFTER_PAGE_DOWN -> {
                    scrolledByKey(from, KeyEvent.VK_PAGE_DOWN);
                    asKey(KeyEvent.VK_ENTER, 0, link);
                }
                case KEY_AFTER_DOWN -> {
                    scrolledByKey(from, KeyEvent.VK_DOWN);
                    asKey(KeyEvent.VK_ENTER, 0, link);
                }
            }
        }
    }
}
