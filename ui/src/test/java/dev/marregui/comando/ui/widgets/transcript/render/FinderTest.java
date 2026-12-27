package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.transcript.Block;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/// [Finder] finds the find's text in the texts the transcript's boxes show.
/// - a match's offsets index the box's own text, also after a char whose lowercase is longer than itself
/// - case is folded as `equalsIgnoreCase` folds it, so a final sigma and a dotted capital I match their other forms
/// - after a block changed, the next step of a find reads that item again and no other
/// - a find of a new text goes to the first match at or after the current one, else to the first of all
/// - the arrays of the matches grow to twice their length, and to no negative one past half of an `int`
class FinderTest {

    /// In `"İstanbul: find me"` a find of "find" matches at 10, and the highlighted range is `find`: `İ` (U+0130)
    /// lowercases to two chars in a whole-string `toLowerCase`, which would move the match one char late.
    @Test
    void aMatchIndexesTheBoxTextAfterACharWhoseLowercaseIsLonger() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final TextBox box = new TextBox(new Rich(null, null).append("İstanbul: find me"));
            final Fixed host = new Fixed(List.of(new Boxes(List.of(box))));
            final Finder finder = new Finder(host);
            assertThat(finder.find("find", true)).isEqualTo(1);
            host.mark(finder);
            assertThat(finder.matches()).containsExactly(new int[]{0, 0, 10});
            final List<int[]> finds = finder.finds(box);
            assertThat(finds).hasSize(1);
            assertThat(finds.getFirst()).containsExactly(10, 14);
            assertThat(box.text().substring(finds.getFirst()[0], finds.getFirst()[1])).isEqualTo("find");
        });
    }

    /// `"ΟΔΟΣ"` is found by `"οδος"`, typed with a final sigma, and `"İstanbul"` by `"istanbul"`: each char is folded
    /// through upper case, then lower, so both forms of a letter meet.
    @Test
    void aFindMatchesEveryCaseFormOfALetter() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final TextBox greek = new TextBox(new Rich(null, null).append("ΟΔΟΣ"));
            final TextBox turkish = new TextBox(new Rich(null, null).append("İstanbul"));
            final Fixed host = new Fixed(List.of(new Boxes(List.of(greek, turkish))));
            final Finder finder = new Finder(host);
            assertThat(finder.find("οδος", true)).isEqualTo(1);
            host.mark(finder);
            assertThat(finder.finds(greek)).hasSize(1);
            assertThat(finder.find("istanbul", true)).isEqualTo(1);
            host.mark(finder);
            assertThat(finder.finds(turkish).getFirst()).containsExactly(0, 8);
        });
    }

    /// Three items hold the word; the middle one's block is replaced and its text with it. The next step reads the
    /// middle one a second time and the others not again, and counts its new matches; an item gone is not counted.
    @Test
    void aChangedBlockIsReadAgainAndTheOthersAreNot() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final Boxes first = boxes("one word");
            final Boxes middle = boxes("word");
            final Boxes last = boxes("a word");
            final AtomicLong version = new AtomicLong();
            final List<Item> items = new ArrayList<>(List.of(first, middle, last));
            final Finder finder = new Finder(new Fixed(items, version));
            assertThat(finder.find("word", true)).isEqualTo(3);

            middle.boxes = List.of(new TextBox(new Rich(null, null).append("word word")));
            middle.update(new Block.Note(Block.NoteKind.INFO, "", ""));
            version.incrementAndGet();
            assertThat(finder.find("word", true)).isEqualTo(4);
            assertThat(finder.matches()).containsExactly(new int[]{0, 0, 4}, new int[]{1, 0, 0}, new int[]{1, 0, 5},
                    new int[]{2, 0, 2});
            assertThat(List.of(first.reads, middle.reads, last.reads)).containsExactly(1, 2, 1);

            items.remove(middle);
            version.incrementAndGet();
            assertThat(finder.find("word", true)).isEqualTo(2);
            assertThat(finder.matches()).containsExactly(new int[]{0, 0, 4}, new int[]{1, 0, 2});

            assertThat(finder.find("a", true)).as("another text reads each item for itself").isEqualTo(1);
            assertThat(finder.matches()).containsExactly(new int[]{1, 0, 0});
        });
    }

    /// From the second of three matches of `ab`, rewound, a find of `abc` goes to the `abc` past it, not to the one
    /// before it; a text only found before it wraps to the first.
    @Test
    void aNewTextStartsAtTheMatchItWasRewoundTo() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final Fixed host = new Fixed(List.of(boxes("abc abz"), boxes("ab"), boxes("abd abc abc")));
            final Finder finder = new Finder(host);
            finder.find("ab", true);
            finder.find("ab", true);
            finder.find("ab", true);
            finder.rewind();
            assertThat(finder.find("abc", true)).isEqualTo(3);
            finder.rewind();
            host.mark(finder);
            assertThat(finder.currentFind(((Boxes) host.items().get(2)).boxes.getFirst())).isZero();
            assertThat(finder.find("abz", true)).isEqualTo(1);
            host.mark(finder);
            assertThat(finder.currentFind(((Boxes) host.items().get(0)).boxes.getFirst())).isZero();
        });
    }

    /// An array grows to twice its length, or to what is needed when that is more; from 2^30 on, where twice is past an
    /// `int`, to the longest an array is made, or to what is needed; a need past an `int` is out of memory.
    @Test
    void aMatchArrayGrowsToNoLessThanItNeeds() {
        assertThat(Finder.grown(64, 65)).isEqualTo(128);
        assertThat(Finder.grown(0, 2)).isEqualTo(2);
        final int half = 1 << 30;
        assertThat(Finder.grown(half, half + 2)).isEqualTo(Integer.MAX_VALUE - 8);
        assertThat(Finder.grown(Integer.MAX_VALUE - 8, Integer.MAX_VALUE - 6)).isEqualTo(Integer.MAX_VALUE - 6);
        assertThatExceptionOfType(OutOfMemoryError.class)
                .isThrownBy(() -> Finder.grown(Integer.MAX_VALUE, Integer.MIN_VALUE));
    }

    private static Boxes boxes(final String text) {
        return new Boxes(List.of(new TextBox(new Rich(null, null).append(text))));
    }

    /** An item that shows boxes, one under another, counts the finds that read them, and opens and closes nothing. */
    private static final class Boxes extends Item {
        private List<TextBox> boxes;
        private int reads;

        Boxes(final List<TextBox> boxes) {
            super(new Block.Note(Block.NoteKind.INFO, "", ""));
            this.boxes = boxes;
        }

        @Override
        int doLayout(final int w, final Style s) {
            return 0;
        }

        @Override
        void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        }

        @Override
        void collect(final int x, final int y, final List<Placed> out) {
            for (int i = 0; i < boxes.size(); i++) {
                out.add(new Placed(boxes.get(i), x, y + 20 * i, this));
            }
        }

        @Override
        void findTexts(final List<String> out) {
            reads++;
            boxes.forEach(b -> out.add(b.text()));
        }

        @Override
        String text() {
            return String.join("\n", boxes.stream().map(TextBox::text).toList());
        }
    }

    /** A host of items that open and close nothing, at the version the test gives. */
    private record Fixed(List<Item> items, AtomicLong versions) implements Finder.Host {

        Fixed(final List<Item> items) {
            this(items, new AtomicLong());
        }

        @Override
        public Item parentOf(final Item item) {
            return null;
        }

        @Override
        public void foldChanged(final Item item) {
        }

        @Override
        public void structureChanged() {
        }

        @Override
        public List<Placed> place(final int index) {
            final List<Placed> out = new ArrayList<>();
            items.get(index).collect(0, 0, out);
            return out;
        }

        @Override
        public long version() {
            return versions.get();
        }

        @Override
        public void scrollTo(final int y) {
        }

        @Override
        public void repaint() {
        }

        /** Places every item, as painting the canvas does, so the finder marks their boxes. */
        void mark(final Finder finder) {
            finder.startPlacing();
            for (int i = 0; i < items.size(); i++) {
                finder.placed(i, place(i));
            }
        }
    }
}
