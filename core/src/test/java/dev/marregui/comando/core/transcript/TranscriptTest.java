package dev.marregui.comando.core.transcript;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [Transcript] publishes one writer's ordered blocks safely to concurrent readers.
///
/// - Appends grow the log and replacements advance its version.
/// - Readers see a block or a clear boundary, never an unwritten slot.
/// - Readers racing a clear complete without an indexing failure.
/// - A streamed block keeps the text it was published with while its successors grow.
class TranscriptTest {

    /// [Transcript] assigns sequential append indexes, retains the 200-block size after replacement, and increments
    /// its version so views can observe an in-place block change.
    @Test
    void appendGrowsAndReplaceBumpsVersion() {
        final Transcript t = new Transcript();
        for (int i = 0; i < 200; i++) {
            assertThat(t.append(new Block.UserPrompt("p" + i, "", ""))).isEqualTo(i);
        }
        final long v = t.version();
        t.replace(5, new Block.UserPrompt("changed", "", ""));
        assertThat(t.version()).isEqualTo(v + 1);
        assertThat(((Block.UserPrompt) t.get(5)).text()).isEqualTo("changed");
        assertThat(t.size()).isEqualTo(200);
    }

    /// [Transcript] publishes each of 200,000 appended blocks before its size, so a concurrent reader never finds a
    /// null block below the size it observed.
    @Test
    void readerNeverSeesAHoleBelowSize() throws Exception {
        final Transcript t = new Transcript();
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<String> failure = new AtomicReference<>();
        final Thread reader = Thread.ofPlatform().name("transcript-reader").start(() -> {
            while (!stop.get()) {
                final int n = t.size();
                for (int i = 0; i < n; i++) {
                    if (t.get(i) == null) {
                        failure.set("null block at " + i + " of " + n);
                        return;
                    }
                }
            }
        });
        try {
            for (int i = 0; i < 200_000; i++) {
                t.append(new Block.Note(Block.NoteKind.INFO, "n", ""));
            }
        } finally {
            stop.set(true);
        }
        reader.join(5_000);
        assertThat(reader.isAlive()).as("the reader still runs").isFalse();
        assertThat(failure.get()).isNull();
    }

    /// A block a reader holds keeps its text while later deltas arrive, two blocks grown from one block keep their own
    /// deltas, and a grown block equals one built with the whole text.
    @Test
    void aStreamedBlockKeepsItsTextWhileItGrows() {
        final Block.AssistantText first = new Block.AssistantText("m", 0, "a", true, "");
        final Block.AssistantText second = first.appended("b");
        final Block.AssistantText third = second.appended("c");
        final Block.AssistantText branch = first.appended("x");

        assertThat(List.of(first.text(), second.text(), third.text(), branch.text()))
                .containsExactly("a", "ab", "abc", "ax");
        assertThat(third).isEqualTo(new Block.AssistantText("m", 0, "abc", true, ""))
                .hasSameHashCodeAs(new Block.AssistantText("m", 0, "abc", true, ""));

        final Block.Thinking thought = new Block.Thinking("m", 0, "a", 5L, true, "");
        assertThat(thought.appended("b", 7L)).isEqualTo(new Block.Thinking("m", 0, "ab", 7L, true, ""));
        assertThat(thought.text()).isEqualTo("a");
    }

    /// 50,000 deltas of one character are appended while a reader asks for the text of the block it finds: each text is
    /// the numbers' prefix it was published with, whole.
    @Test
    void aReaderSeesWholePrefixesWhileTheWriterAppends() throws Exception {
        final Transcript t = new Transcript();
        t.append(new Block.AssistantText("m", 0, "", true, ""));
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<String> failure = new AtomicReference<>();
        final Thread reader = Thread.ofPlatform().name("transcript-reader").start(() -> {
            while (!stop.get() && failure.get() == null) {
                final String text = ((Block.AssistantText) t.get(0)).text();
                for (int i = 0; i < text.length(); i++) {
                    if (text.charAt(i) != (char) ('0' + i % 10)) {
                        failure.set("wrong character [at=" + i + ", length=" + text.length() + ']');
                        return;
                    }
                }
            }
        });
        try {
            for (int i = 0; i < 50_000; i++) {
                t.replace(0, ((Block.AssistantText) t.get(0)).appended(String.valueOf(i % 10)));
            }
        } finally {
            stop.set(true);
        }
        reader.join(5_000);
        assertThat(reader.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(((Block.AssistantText) t.get(0)).text()).hasSize(50_000);
    }

    /// [Transcript#get] returns null for a non-negative index retained from before `clear`, while negative indexes
    /// remain invalid, allowing an old reader to stop safely.
    @Test
    void aReaderHoldingASizeFromBeforeAClearGetsNull() {
        final Transcript t = new Transcript();
        for (int i = 0; i < 100; i++) {
            t.append(new Block.Note(Block.NoteKind.INFO, "n" + i, ""));
        }
        final int n = t.size();
        t.clear();
        assertThat(t.get(n - 1)).as("past the end of the cleared log, and past its new array").isNull();
        assertThat(t.get(0)).isNull();
        assertThatThrownBy(() -> t.get(-1)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    /// [Transcript] lets a reader stop at null while 20,000 clears replace the backing array, without exposing an
    /// exception from a size-and-get race.
    @Test
    void aReaderRacingClearsNeverFails() throws Exception {
        final Transcript t = new Transcript();
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread reader = Thread.ofPlatform().name("transcript-reader").start(() -> {
            try {
                while (!stop.get()) {
                    final int n = t.size();
                    int i = 0;
                    // a null ends the walk: the log was cleared under it
                    while (i < n && t.get(i) != null) {
                        i++;
                    }
                }
            } catch (final Throwable e) {
                failure.set(e);
            }
        });
        try {
            for (int round = 0; round < 20_000 && failure.get() == null; round++) {
                for (int i = 0; i < 100; i++) {
                    t.append(new Block.Note(Block.NoteKind.INFO, "n", ""));
                }
                t.clear();
            }
        } finally {
            stop.set(true);
        }
        reader.join(5_000);
        assertThat(reader.isAlive()).as("the reader still runs").isFalse();
        assertThat(failure.get()).isNull();
    }
}
