package dev.marregui.comando.ui.widgets.changes;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [ChangeEditor]'s writes that answer late or with an exception.
/// - saving all waits for a write already under way, and says why it failed
/// - a write that ends with an exception is a failed one
/// - a file is removed, rolled back or forgotten once its write under way has answered
class ChangeEditorWriteAnswersTest {

    private final List<String> written = new ArrayList<>();
    private final List<Intent> sent = new CopyOnWriteArrayList<>();
    private final AtomicReference<ChangeEditor> editor = new AtomicReference<>();

    @TempDir
    Path root;

    /// Stops the editor's autosave, which would write a failed edit again every second.
    @AfterEach
    void unmount() throws Exception {
        SwingUtilities.invokeAndWait(() -> editor.get().unmount());
    }

    /// `saveAll` completes with null once all is written: with the save of the last edit still under way it is not
    /// complete, and it completes with that write's reason.
    @Test
    void saveAllWaitsForTheWriteUnderWay() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        shown(answer, RepoStatus.Kind.MODIFIED);
        final AtomicReference<CompletableFuture<String>> all = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            editor.get().diff().right().insert("x", 0);
            editor.get().save();
            all.set(editor.get().saveAll());
        });
        assertThat(written).containsExactly("xb\n");
        final boolean early = all.get().isDone();
        answer.complete("disk full");
        assertThat(early).as("said to be written before the write answered").isFalse();
        assertThat(all.get()).isCompletedWithValue("disk full");
    }

    /// A write whose future ends with an exception is a failed write: it is written again by the next save of all.
    @Test
    void aWriteThatEndsWithAnExceptionIsWrittenAgain() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        shown(answer, RepoStatus.Kind.MODIFIED);
        SwingUtilities.invokeAndWait(() -> {
            editor.get().diff().right().insert("x", 0);
            editor.get().save();
        });
        answer.completeExceptionally(new IllegalStateException("the writer failed"));
        SwingUtilities.invokeAndWait(() -> {
        });
        SwingUtilities.invokeAndWait(() -> editor.get().saveAll());
        assertThat(written).containsExactly("xb\n", "xb\n");
    }

    /// Remove, chosen while the file's text is being written, sends the file to the Trash once the write has answered:
    /// sent before, the write would create the file again.
    @Test
    void aFileIsRemovedOnceItsWriteUnderWayHasAnswered() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        shown(answer, RepoStatus.Kind.MODIFIED);
        SwingUtilities.invokeAndWait(() -> {
            editor.get().diff().right().insert("x", 0);
            editor.get().save();
            editor.get().remove();
        });
        assertThat(sent).as("while the write is under way").isEmpty();
        answer.complete(null);
        assertThat(sent).containsExactly(new Intent.RemoveFiles(root.toString(), List.of("A.java")));
    }

    /// A roll back through git waits for the file's write under way as removing does.
    @Test
    void aFileIsRolledBackOnceItsWriteUnderWayHasAnswered() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        shown(answer, RepoStatus.Kind.UNTRACKED);
        SwingUtilities.invokeAndWait(() -> {
            editor.get().diff().right().insert("x", 0);
            editor.get().save();
            editor.get().rollBack();
        });
        assertThat(sent).as("while the write is under way").isEmpty();
        answer.complete(null);
        assertThat(sent).containsExactly(new Intent.RollBack(root.toString(),
                List.of(new RepoStatus.FileChange("A.java", "", RepoStatus.Kind.UNTRACKED))));
    }

    /// Forgetting files changed elsewhere completes once the write of one under way has answered, so the change can
    /// wait for it; with none under way it is complete at once.
    @Test
    void forgettingAFileCompletesOnceItsWriteUnderWayHasAnswered() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        shown(answer, RepoStatus.Kind.MODIFIED);
        final AtomicReference<CompletableFuture<Void>> forgotten = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            editor.get().diff().right().insert("x", 0);
            editor.get().save();
            forgotten.set(editor.get().forget(root.toString(), List.of("A.java", "B.java")));
        });
        assertThat(forgotten.get()).isNotDone();
        answer.complete("disk full");
        assertThat(forgotten.get()).isCompleted();
        SwingUtilities.invokeAndWait(() ->
                forgotten.set(editor.get().forget(root.toString(), List.of("A.java", "B.java"))));
        assertThat(forgotten.get()).isCompleted();
    }

    /// Shows A.java, of `kind`, in an editor whose writes all answer with `answer` and whose questions are answered
    /// yes.
    private void shown(final CompletableFuture<String> answer, final RepoStatus.Kind kind) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            editor.set(new ChangeEditor(sent::add, (_, text) -> {
                written.add(text);
                return answer;
            }, (_, _, _, _) -> 0));
            editor.get().show(new ChangeTexts(root.toString(), new RepoStatus.FileChange("A.java", "", kind), "a\n",
                    "b\n", ""), false);
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            final boolean[] ready = new boolean[1];
            SwingUtilities.invokeAndWait(() -> ready[0] = editor.get().diff().right().getText().equals("b\n")
                    && editor.get().diff().right().isEditable());
            return ready[0];
        });
    }
}
