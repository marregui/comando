package dev.marregui.comando.ui.kit.text;

import com.sun.management.ThreadMXBean;
import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.awt.Point;
import java.awt.Toolkit;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.awt.geom.Rectangle2D;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.plaf.TextUI;
import javax.swing.text.BadLocationException;
import javax.swing.text.BoxView;
import javax.swing.text.Document;
import javax.swing.text.Element;
import javax.swing.text.ElementIterator;
import javax.swing.text.StyleConstants;
import javax.swing.text.View;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// A page longer than [HtmlPane#LONG_PAGE] is built beside the one shown, in slices, so that no event holds the window.
/// - Built in slices it lies as the same page put at once does, block by block, and later changes reach it.
/// - The page shown stays until the new one is ready; the newest page asked for is the one shown.
/// - A width, a theme or a page of HTML that comes while it is built is followed.
/// - Drawn again, it keeps the view where the reader left it.
class LongPageTest {

    private static final MarkdownHtml.Anchors LINES = MarkdownHtml.Anchors.gaps(Map.of());

    /// Built in slices, a page of every kind of block has each block at the height it has when put at once, and the
    /// same HTML.
    @Test
    void aLongPageLiesAsTheSamePagePutAtOnce() throws Exception {
        final String text = blocks("same", HtmlPane.LONG_PAGE * 2);
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page(text));
            return null;
        });
        awaitText(shown, "same 0");
        final NavigableMap<Integer, Integer> built = settledHeights(shown);
        final Shown atOnce = shown(700);
        onEdt(() -> {
            atOnce.pane.showPage(MarkdownPage.render("short", null, MarkdownHtml.Marks.NONE, LINES));
            atOnce.pane.setMarkdown(text);
            return null;
        });
        assertThat(built).hasSizeGreaterThan(500).isEqualTo(settledHeights(atOnce));
        assertThat(text(shown.pane)).isEqualTo(text(atOnce.pane));
    }

    /// A block of code of 1,700 lines is read in memory of its own size, as the text and the lines Swing's own
    /// reader makes of it, which copies the whole block for each line and takes over 160 MB.
    @Test
    void aBlockOfCodeIsReadInMemoryOfItsOwnSize() throws Exception {
        final String html = "<pre>" + "a line of code in the block\n".repeat(1_700) + "</pre>";
        final Shown shown = shown(700);
        final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long bytes = onEdt(() -> {
            final HTMLEditorKit swing = new HTMLEditorKit();
            final Document expected = swing.createDefaultDocument();
            swing.read(new StringReader(html), expected, 0);
            final Document read = shown.pane.getEditorKit().createDefaultDocument();
            final long before = threads.getCurrentThreadAllocatedBytes();
            shown.pane.getEditorKit().read(new StringReader(html), read, 0);
            final long taken = threads.getCurrentThreadAllocatedBytes() - before;
            assertThat(read.getText(0, read.getLength())).isEqualTo(expected.getText(0, expected.getLength()));
            assertThat(paragraphs(read)).isGreaterThanOrEqualTo(1_700).isEqualTo(paragraphs(expected));
            return taken;
        });
        assertThat(bytes).isLessThan(40_000_000L);
    }

    /// A short page shows in the event that asks for it. Of a long one the pane holds, after each event, either the
    /// page before or the whole new one, and other events run while it is built.
    @Test
    void thePageShownStaysWhileALongOneIsBuiltInManyEvents() throws Exception {
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page("the page before"));
            return null;
        });
        assertThat(text(shown.pane)).as("a short page shows in the event that asks").contains("before");
        final List<Integer> lengths = new ArrayList<>();
        final Watched watched = new Watched(() -> lengths.add(shown.pane.getDocument().getLength()));
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(watched);
        try {
            onEdt(() -> {
                shown.pane.showPage(page(blocks("next", HtmlPane.LONG_PAGE * 4)));
                return null;
            });
            awaitText(shown, "next 0");
        } finally {
            onEdt(() -> {
                watched.pop();
                return null;
            });
        }
        final List<Integer> distinct = lengths.stream().distinct().toList();
        assertThat(distinct).as("the page before, then the whole of the next, nothing between").hasSize(2);
        assertThat(lengths.stream().filter(distinct.getFirst()::equals).count()).as("events while it was built")
                .isGreaterThan(3);
    }

    /// A megabyte of ordinary blocks holds the event thread for less than 200 ms of its processor time at once. Put in
    /// one event it takes three times that.
    @Test
    void noEventOfAMegabyteTakesTheEventThreadsBudget() throws Exception {
        assertThat(longestEvent(blocks("mega", 1_000_000), "mega 0")).isLessThan(Duration.ofMillis(200));
    }

    /// One block of 100 KB, whatever its kind, holds the event thread for less than 200 ms of its processor time at
    /// once.
    @ParameterizedTest
    @EnumSource(LongBlock.class)
    void noEventOfOneLongBlockTakesTheEventThreadsBudget(final LongBlock kind) throws Exception {
        longestEvent(kind.markdown(100_000), "block"); // warms the code up, as a window in use has
        assertThat(longestEvent(kind.markdown(100_000), "block")).isLessThan(Duration.ofMillis(200));
    }

    /// Built in slices, one long block of each kind lies as when it is put at once.
    @ParameterizedTest
    @EnumSource(LongBlock.class)
    void aLongBlockLiesAsWhenPutAtOnce(final LongBlock kind) throws Exception {
        final String text = kind.markdown(HtmlPane.LONG_PAGE * 2) + "\n\nafter it\n";
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page(text));
            return null;
        });
        awaitText(shown, "block");
        final Shown atOnce = shown(700);
        onEdt(() -> {
            atOnce.pane.showPage(MarkdownPage.render("short", null, MarkdownHtml.Marks.NONE, LINES));
            atOnce.pane.setMarkdown(text);
            return null;
        });
        assertThat(settledHeights(shown)).isEqualTo(settledHeights(atOnce));
        assertThat(places(shown)).hasSizeGreaterThan(100).isEqualTo(places(atOnce));
    }

    /// A pane that loses its width while a long page is laid out waits, posting no events, and shows the page once it
    /// has a width again.
    @Test
    void aPaneWithoutAWidthWaitsForOneAndThenShowsThePage() throws Exception {
        final Shown shown = shown(700);
        final AtomicInteger events = new AtomicInteger();
        final Watched watched = new Watched(events::incrementAndGet);
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(watched);
        try {
            onEdt(() -> {
                shown.pane.showPage(page(blocks("narrow", HtmlPane.LONG_PAGE * 4)));
                shown.pane.setSize(0, 300);
                return null;
            });
            Thread.sleep(1_000); // long enough to read the page and, before it waited, to post thousands of events
            assertThat(events).hasValueLessThan(200);
        } finally {
            onEdt(() -> {
                watched.pop();
                return null;
            });
        }
        onEdt(() -> {
            shown.pane.setSize(600, 300);
            return null;
        });
        awaitText(shown, "narrow 0");
    }

    /// Of two long pages asked for in turn only the second is handed over, and what waited for the building runs after
    /// it.
    @Test
    void theNewestPageAskedForIsTheOneShown() throws Exception {
        final Shown shown = shown(700);
        final List<String> handed = new ArrayList<>();
        onEdt(() -> {
            shown.pane.prepare(page(blocks("older", HtmlPane.LONG_PAGE + 1)), _ -> handed.add("older"));
            shown.pane.prepare(page(blocks("newer", HtmlPane.LONG_PAGE + 1)), ready -> {
                handed.add("newer");
                shown.pane.show(ready);
            });
            shown.pane.whenBuilt(() -> handed.add("built"));
            return null;
        });
        awaitText(shown, "newer 0");
        assertThat(onEdt(() -> List.copyOf(handed))).containsExactly("newer", "built");
    }

    /// HTML set while a long page is built gives that page up: it is still there once a page asked for later is built.
    @Test
    void htmlSetWhileALongPageIsBuiltIsNotReplacedByIt() throws Exception {
        final Shown shown = shown(700);
        final List<String> after = new ArrayList<>();
        onEdt(() -> {
            shown.pane.showPage(page(blocks("late", HtmlPane.LONG_PAGE + 1)));
            shown.pane.whenBuilt(() -> after.add("given up"));
            shown.pane.setHtml("<p>as written</p>");
            return null;
        });
        assertThat(after).containsExactly("given up");
        // a second long page shown after it: the first would have come before
        onEdt(() -> {
            shown.pane.prepare(page(blocks("second", HtmlPane.LONG_PAGE + 1)), _ -> after.add("second"));
            return null;
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> after.size() == 2));
        assertThat(text(shown.pane)).contains("as written").doesNotContain("late 0");
    }

    /// The pane made narrower while a long page is built: its blocks lie as those of the page put at once at that
    /// width.
    @Test
    void aWidthGivenWhileALongPageIsBuiltIsTheOneItIsLaidOutAt() throws Exception {
        final String text = blocks("width", HtmlPane.LONG_PAGE * 2);
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page(text));
            return null;
        });
        onEdt(() -> {
            shown.scroll.setSize(420, 300);
            layOut(shown.scroll);
            return null;
        });
        awaitText(shown, "width 0");
        final Shown atOnce = shown(420);
        onEdt(() -> {
            atOnce.pane.showPage(MarkdownPage.render("short", null, MarkdownHtml.Marks.NONE, LINES));
            atOnce.pane.setMarkdown(text);
            return null;
        });
        assertThat(settledHeights(shown)).isEqualTo(settledHeights(atOnce));
    }

    /// The layout built is the one shown, whether the pane has its bar already or the page brings it: the pane is never
    /// asked its size at another width, which would lay the whole page out again in one event.
    @Test
    void theLayoutBuiltIsTheOneShown() throws Exception {
        final Shown shown = shown(700);
        for (final String word : List.of("first", "second")) {
            final List<Float> widths = new ArrayList<>();
            final List<Boolean> taken = new ArrayList<>();
            onEdt(() -> {
                shown.pane.prepare(page(blocks(word, HtmlPane.LONG_PAGE * 2)), ready -> {
                    final BoxView built = (BoxView) Objects.requireNonNull(ready.built).view();
                    widths.add((float) built.getWidth());
                    shown.pane.show(ready);
                    shown.pane.getPreferredSize();
                    widths.add((float) built.getWidth());
                    layOut(shown.scroll);
                    shown.pane.getPreferredSize();
                    widths.add((float) built.getWidth());
                    taken.add(shown.pane.getUI().getRootView(shown.pane).getView(0) == built);
                });
                return null;
            });
            awaitText(shown, word + " 0");
            assertThat(onEdt(() -> List.copyOf(taken))).as("the views built are the pane's").containsExactly(true);
            assertThat(onEdt(() -> List.copyOf(widths))).as(word).hasSize(3).containsOnly(widths.getFirst());
        }
    }

    /// Once a long page is shown nothing says its styles changed, which would lay the whole of it out again.
    @Test
    void aLongPageShownIsNotStyledAgain() throws Exception {
        final Shown shown = shown(700);
        final AtomicInteger changes = new AtomicInteger();
        onEdt(() -> {
            shown.pane.prepare(page(blocks("styled", HtmlPane.LONG_PAGE + 1)), ready -> {
                Objects.requireNonNull(ready.built).document().addDocumentListener(new DocumentListener() {
                    @Override
                    public void insertUpdate(final DocumentEvent e) {
                        changes.incrementAndGet();
                    }

                    @Override
                    public void removeUpdate(final DocumentEvent e) {
                        changes.incrementAndGet();
                    }

                    @Override
                    public void changedUpdate(final DocumentEvent e) {
                        changes.incrementAndGet();
                    }
                });
                shown.pane.show(ready);
            });
            return null;
        });
        awaitText(shown, "styled 0");
        settledHeights(shown);
        SwingUtilities.invokeAndWait(() -> { });
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(changes).hasValue(0);
    }

    /// A pane with no size yet keeps a long page asked for, and builds it once it is given a width.
    @Test
    void aLongPageAskedForBeforeThePaneHasAWidthIsBuiltOnceItHasOne() throws Exception {
        final HtmlPane pane = new HtmlPane();
        final JScrollPane scroll = new JScrollPane(pane);
        onEdt(() -> {
            pane.showPage(page(blocks("sized", HtmlPane.LONG_PAGE + 1)));
            return null;
        });
        assertThat(text(pane)).doesNotContain("sized 0");
        onEdt(() -> {
            scroll.setSize(700, 300);
            layOut(scroll);
            // a pane in no window is sent no event of its own
            for (final ComponentListener l : pane.getComponentListeners()) {
                l.componentResized(new ComponentEvent(pane,
                        ComponentEvent.COMPONENT_RESIZED));
            }
            return null;
        });
        awaitText(new Shown(pane, scroll), "sized 0");
    }

    /// A theme chosen while a long page is built is the one the page is shown in.
    @Test
    void aThemeChosenWhileALongPageIsBuiltColoursIt() throws Exception {
        onEdt(() -> {
            Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
            return null;
        });
        final Shown shown = shown(700);
        try {
            onEdt(() -> {
                shown.pane.showPage(page(blocks("tint", HtmlPane.LONG_PAGE + 1)));
                Theme.choose(Ground.FOG, Tint.SLATE_INK);
                shown.pane.followTheme();
                return null;
            });
            awaitText(shown, "tint 0");
            await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> shown.pane.page.isInTheThemeChosen()));
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /// The look and feel set again, as a theme chosen does, leaves a long page as it is until the page built again
    /// under it is there; a short page takes the look at once.
    @Test
    void aLongPageTakesANewLookWithThePageBuiltAgain() throws Exception {
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page(blocks("look", HtmlPane.LONG_PAGE + 1)));
            return null;
        });
        awaitText(shown, "look 0");
        final NavigableMap<Integer, Integer> before = settledHeights(shown);
        final Document first = onEdt(shown.pane::getDocument);
        final TextUI look = onEdt(shown.pane::getUI);
        onEdt(() -> {
            final View page = shown.pane.getUI().getRootView(shown.pane).getView(0);
            shown.pane.updateUI();
            assertThat(shown.pane.getUI()).as("the look before").isSameAs(look);
            assertThat(shown.pane.getUI().getRootView(shown.pane).getView(0)).as("the views before").isSameAs(page);
            return null;
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> shown.pane.getDocument() != first));
        assertThat(onEdt(() -> shown.pane.getUI() != look)).as("the new look").isTrue();
        assertThat(settledHeights(shown)).isEqualTo(before);
        onEdt(() -> {
            shown.pane.setMarkdown("short");
            shown.pane.showPage(page("short"));
            final TextUI last = shown.pane.getUI();
            shown.pane.updateUI();
            assertThat(shown.pane.getUI()).as("a short page's look").isNotSameAs(last);
            return null;
        });
    }

    /// A long page drawn again leaves the view where the reader had it, and a short page put after it lies as in a new
    /// pane.
    @Test
    void aLongPageDrawnAgainKeepsTheReadersPlaceAndTakesLaterChanges() throws Exception {
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page(blocks("place", HtmlPane.LONG_PAGE * 2)));
            return null;
        });
        awaitText(shown, "place 0");
        settledHeights(shown);
        onEdt(() -> {
            shown.scroll.getViewport().setViewPosition(new Point(0, 5_000));
            return null;
        });
        final Object first = onEdt(shown.pane::getDocument);
        onEdt(() -> {
            shown.pane.anchors(MarkdownHtml.Anchors.NONE);
            return null;
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> shown.pane.getDocument() != first));
        SwingUtilities.invokeAndWait(() -> { });
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(onEdt(() -> shown.scroll.getViewport().getViewPosition().y)).isEqualTo(5_000);
        // the views taken over hear the document, once: a page put into it at once lies as in a new pane
        onEdt(() -> {
            shown.pane.setMarkdown("after\n\nit");
            return null;
        });
        final Shown fresh = shown(700);
        onEdt(() -> {
            fresh.pane.setMarkdown("after\n\nit");
            return null;
        });
        assertThat(onEdt(() -> shown.pane.getPreferredSize().height))
                .isEqualTo(onEdt(() -> fresh.pane.getPreferredSize().height));
    }

    /// A page held ready while the one shown is asked to be drawn again is the one that stays once shown.
    @Test
    void anOlderPageBuiltAgainNeverReplacesTheOneShownSince() throws Exception {
        final Shown shown = shown(700);
        onEdt(() -> {
            shown.pane.showPage(page(blocks("old", HtmlPane.LONG_PAGE + 1)));
            return null;
        });
        awaitText(shown, "old 0");
        final List<ReadyPage> held = new ArrayList<>();
        onEdt(() -> {
            shown.pane.prepare(page(blocks("new", HtmlPane.LONG_PAGE + 1)), held::add);
            return null;
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> held.size() == 1));
        final List<String> done = new ArrayList<>();
        onEdt(() -> {
            shown.pane.anchors(MarkdownHtml.Anchors.NONE);
            shown.pane.show(held.getFirst());
            shown.pane.whenBuilt(() -> done.add("built"));
            return null;
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> done.size() == 1));
        assertThat(text(shown.pane)).contains("new 0").doesNotContain("old 0");
    }

    /// A short page held ready while another theme is chosen is shown in that theme.
    @Test
    void aShortPageHeldWhileTheThemeChangesIsShownInTheThemeChosen() throws Exception {
        onEdt(() -> {
            Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
            return null;
        });
        final Shown shown = shown(700);
        final List<ReadyPage> held = new ArrayList<>();
        try {
            onEdt(() -> {
                shown.pane.prepare(page("a `short` page"), held::add);
                Theme.choose(Ground.FOG, Tint.SLATE_INK);
                shown.pane.followTheme();
                shown.pane.show(held.getFirst());
                return null;
            });
            await().atMost(Duration.ofSeconds(10)).until(() -> onEdt(() -> shown.pane.page.isInTheThemeChosen()));
        } finally {
            onEdt(() -> {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                return null;
            });
        }
    }

    /// What waits for a page runs also when the one the page is handed to fails.
    @Test
    void whatWaitsRunsAlsoWhenThePagesTakerFails() throws Exception {
        final Shown shown = shown(700);
        final List<String> done = new ArrayList<>();
        onEdt(() -> {
            shown.pane.prepare(page(blocks("fails", HtmlPane.LONG_PAGE + 1)), _ -> {
                throw new IllegalStateException("the taker fails, as the test asks");
            });
            shown.pane.whenBuilt(() -> done.add("built"));
            return null;
        });
        await().dontCatchUncaughtExceptions().atMost(Duration.ofSeconds(20)).until(() -> onEdt(() -> done.size() == 1));
    }

    /// Of two that wait for a page the second runs also when the first fails.
    @Test
    void oneThatWaitsAndFailsKeepsNoOtherWaiting() throws Exception {
        final Shown shown = shown(700);
        final List<String> done = new ArrayList<>();
        onEdt(() -> {
            shown.pane.showPage(page(blocks("waits", HtmlPane.LONG_PAGE + 1)));
            shown.pane.whenBuilt(() -> {
                throw new IllegalStateException("the first that waits fails, as the test asks");
            });
            shown.pane.whenBuilt(() -> done.add("second"));
            return null;
        });
        await().dontCatchUncaughtExceptions().atMost(Duration.ofSeconds(20)).until(() -> onEdt(() -> done.size() == 1));
    }

    /// What waits for a page waits for the next one too when that is asked for as the first is handed over.
    @Test
    void whatWaitsRunsOnlyOnceNoPageIsBuilt() throws Exception {
        final Shown shown = shown(700);
        final List<String> at = new ArrayList<>();
        onEdt(() -> {
            shown.pane.prepare(page(blocks("one", HtmlPane.LONG_PAGE + 1)), ready -> {
                shown.pane.show(ready);
                shown.pane.showPage(page(blocks("two", HtmlPane.LONG_PAGE + 1)));
            });
            shown.pane.whenBuilt(() -> at.add(shown.pane.getText().contains("two 0") ? "two" : "one"));
            return null;
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(() -> at.size() == 1));
        assertThat(at).containsExactly("two");
    }

    /** The most processor time one event of the event thread takes while {@code text} is shown. */
    private static Duration longestEvent(final String text, final String first) throws Exception {
        final Shown shown = shown(700);
        final MarkdownPage page = page(text);
        final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        final AtomicLong longestNanos = new AtomicLong();
        final AtomicLong lastNanos = new AtomicLong(onEdt(threads::getCurrentThreadCpuTime));
        final Watched watched = new Watched(() -> {
            final long nowNanos = threads.getCurrentThreadCpuTime();
            longestNanos.accumulateAndGet(nowNanos - lastNanos.getAndSet(nowNanos), Math::max);
        });
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(watched);
        try {
            onEdt(() -> {
                shown.pane.showPage(page);
                return null;
            });
            awaitText(shown, first);
        } finally {
            onEdt(() -> {
                watched.pop();
                return null;
            });
        }
        return Duration.ofNanos(longestNanos.get());
    }

    /** Where every 500th character of the page lies. */
    private static List<Rectangle2D> places(final Shown shown) throws Exception {
        return onEdt(() -> {
            layOut(shown.scroll);
            layOut(shown.scroll);
            final List<Rectangle2D> out = new ArrayList<>();
            for (int at = 0; at < shown.pane.getDocument().getLength(); at += 500) {
                out.add(shown.pane.modelToView2D(at));
            }
            return out;
        });
    }

    private static MarkdownPage page(final String text) {
        return MarkdownPage.render(text, null, MarkdownHtml.Marks.NONE, LINES);
    }

    /** Markdown of every kind of block, at least {@code length} characters, each heading {@code word} and a number. */
    private static String blocks(final String word, final int length) {
        final StringBuilder out = new StringBuilder(length + 400);
        for (int i = 0; out.length() < length; i++) {
            out.append("## ").append(word).append(' ').append(i).append("""


                    Some *prose* with `code` and a [link](https://example.org) that runs on for long enough to wrap \
                    over two lines of the page at least, as prose does in a document that one reads.

                    - first item with **bold**
                    - second item
                      - nested

                    | a | b |
                    |---|---|
                    | one cell | `two` |

                    ```java
                    final int x = 1;
                    ```

                    """);
        }
        return out.toString();
    }

    private static Shown shown(final int width) throws Exception {
        return onEdt(() -> {
            final HtmlPane pane = new HtmlPane();
            final JScrollPane scroll = new JScrollPane(pane);
            scroll.setSize(width, 300);
            layOut(scroll);
            return new Shown(pane, scroll);
        });
    }

    private static NavigableMap<Integer, Integer> settledHeights(final Shown shown) throws Exception {
        return onEdt(() -> {
            // twice: the bar a long page brings narrows it
            layOut(shown.scroll);
            layOut(shown.scroll);
            return shown.pane.anchorHeights();
        });
    }

    private static void awaitText(final Shown shown, final String text) {
        final BooleanSupplier there = () -> {
            final Document doc = shown.pane.getDocument();
            try {
                return doc.getText(0, Math.min(200, doc.getLength())).contains(text);
            } catch (final BadLocationException e) {
                throw new IllegalStateException(e);
            }
        };
        await().atMost(Duration.ofSeconds(60)).until(() -> onEdt(there::getAsBoolean));
    }

    private static String text(final HtmlPane pane) throws Exception {
        return onEdt(pane::getText);
    }

    private static void layOut(final Container c) {
        c.doLayout();
        for (final Component child : c.getComponents()) {
            if (child instanceof Container inner) {
                layOut(inner);
            }
        }
    }

    private static <T> T onEdt(final Callable<T> work) throws Exception {
        final FutureTask<T> task = new FutureTask<>(work);
        SwingUtilities.invokeAndWait(task);
        return task.get();
    }

    private static int paragraphs(final Document of) {
        final ElementIterator all = new ElementIterator(of);
        int found = 0;
        for (Element e = all.next(); e != null; e = all.next()) {
            if (HTML.Tag.IMPLIED.equals(e.getAttributes().getAttribute(StyleConstants.NameAttribute))) {
                found++;
            }
        }
        return found;
    }

    /** The blocks that can be long alone. */
    private enum LongBlock {
        CODE("```java\n", "final int block%d = %d; // a line of code as long as many a line is\n", "```\n"),
        LIST("", "- block %d with **bold**, `code` and words enough to go over the line's end in the window %d\n", ""),
        TABLE("| a | b | c |\n|---|---|---|\n", "| block %d | `code` | some words of prose in the cell %d |\n", "");

        private final String head;
        private final String line;
        private final String tail;

        LongBlock(final String head, final String line, final String tail) {
            this.head = head;
            this.line = line;
            this.tail = tail;
        }

        String markdown(final int length) {
            final StringBuilder out = new StringBuilder(length + 200).append(head);
            for (int i = 0; out.length() < length; i++) {
                out.append(line.replace("%d", Integer.toString(i)));
            }
            return out.append(tail).toString();
        }
    }

    private record Shown(HtmlPane pane, JScrollPane scroll) {
    }

    /** Runs {@code after} behind each event. */
    private static final class Watched extends EventQueue {
        private final Runnable after;

        Watched(final Runnable after) {
            this.after = after;
        }

        @Override
        public void pop() {
            super.pop();
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            after.run();
        }
    }
}
