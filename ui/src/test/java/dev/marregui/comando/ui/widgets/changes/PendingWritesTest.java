package dev.marregui.comando.ui.widgets.changes;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.RepoStatus;

import static org.assertj.core.api.Assertions.assertThat;

/// [PendingWrites] keeps the edits not known to be on disk, one text per file.
/// - only the answer of a file's newest write counts
/// - edits whose write failed wait, the oldest failure first, until written, taken or forgotten
class PendingWritesTest {

    private final PendingWrites writes = new PendingWrites();

    /// The first write fails after the second succeeded: nothing waits to be written.
    @Test
    void aLateFailureOfAnOlderWriteCountsForNothing() {
        final PendingWrites.Edits one = edits("A", "one");
        final PendingWrites.Edits two = edits("A", "two");
        final long first = begin(one);
        final long second = begin(two);
        assertThat(writes.answered(second, two, true)).isTrue();
        assertThat(writes.answered(first, one, false)).isFalse();
        assertThat(writes.waiting()).isEmpty();
        assertThat(writes.latest(one.file())).isNull();
    }

    /// Both writes fail, in either order: the newer text waits.
    @Test
    void ofTwoFailuresTheNewerWaits() {
        final PendingWrites.Edits one = edits("A", "one");
        final PendingWrites.Edits two = edits("A", "two");
        final long first = begin(one);
        final long second = begin(two);
        assertThat(writes.answered(first, one, false)).isFalse();
        assertThat(writes.latest(one.file())).as("the newer is under way still").isEqualTo(two);
        assertThat(writes.waiting()).isEmpty();
        assertThat(writes.answered(second, two, false)).isTrue();
        assertThat(writes.waiting()).containsExactly(two);
    }

    /// The files inside a folder are those with a write under way and those whose write failed; a file stands for
    /// itself, and one whose name only starts with the folder's is not inside it.
    @Test
    void theFilesInsideAFolderAreThoseWithEditsPending() {
        final PendingWrites.Edits failed = edits("notes/A", "a");
        final PendingWrites.Edits begun = edits("notes/deep/B", "b");
        final PendingWrites.Edits beside = edits("notes.md", "c");
        writes.answered(begin(failed), failed, false);
        begin(begun);
        begin(beside);
        assertThat(writes.inside(failed.file().getParent())).containsExactlyInAnyOrder(failed.file(), begun.file());
        assertThat(writes.inside(beside.file())).containsExactly(beside.file());
    }

    /// The latest edits of a file are those under way, then those that failed; writing them again takes them off the
    /// waiting ones, and its success leaves nothing.
    @Test
    void failedEditsWaitUntilWritten() {
        final PendingWrites.Edits a = edits("A", "a");
        final PendingWrites.Edits b = edits("B", "b");
        writes.answered(begin(b), b, false);
        writes.answered(begin(a), a, false);
        assertThat(writes.waiting()).containsExactly(b, a);
        assertThat(writes.underWay(b.file())).isFalse();

        final long again = begin(b);
        assertThat(writes.underWay(b.file())).isTrue();
        assertThat(writes.waiting()).containsExactly(a);
        assertThat(writes.answered(again, b, true)).isTrue();
        assertThat(writes.latest(Path.of("/repo/B"))).isNull();
        assertThat(writes.take(a.file())).isEqualTo(a);
        assertThat(writes.waiting()).isEmpty();
    }

    /// A file forgotten while its write is under way has nothing to write again when that write fails; forgetting it
    /// hands over the answer still awaited, and a completed one once nothing is under way.
    @Test
    void aForgottenFileIsNotWrittenAgain() {
        final PendingWrites.Edits a = edits("A", "a");
        final CompletableFuture<String> answer = new CompletableFuture<>();
        final long number = writes.begin(a, answer);
        assertThat(writes.answers()).containsExactly(answer);
        assertThat(writes.forget(a.file())).isSameAs(answer);
        assertThat(writes.forget(a.file())).isCompletedWithValue(null);
        assertThat(writes.answers()).isEmpty();
        assertThat(writes.answered(number, a, false)).isFalse();
        assertThat(writes.waiting()).isEmpty();
    }

    private static PendingWrites.Edits edits(final String path, final String text) {
        return new PendingWrites.Edits("/repo", new RepoStatus.FileChange(path, "", RepoStatus.Kind.MODIFIED), text);
    }

    /// Begins a write of `edits` whose own future says nothing: the test gives the answer.
    private long begin(final PendingWrites.Edits edits) {
        return writes.begin(edits, new CompletableFuture<>());
    }
}
