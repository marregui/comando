package dev.marregui.comando.ui.widgets.changes;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [ChangeEditor]'s writes that answer late or with an exception.
/// - saving all waits for a write already under way, and says why it failed
/// - a write that ends with an exception is a failed one
/// - a file is removed, rolled back or forgotten once its write under way has answered
/// - a write that does not answer in time lets neither follow, now or later: the user is told, then and when it
///   ends, and until then the file is not removed or rolled back again
class ChangeEditorWriteAnswersTest {

    private final List<String> written = new CopyOnWriteArrayList<>();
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
        drain();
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
        drain();
        assertThat(sent).containsExactly(new Intent.RollBack(root.toString(),
                List.of(new RepoStatus.FileChange("A.java", "", RepoStatus.Kind.UNTRACKED))));
    }

    /// A write that outlasts the bound, then ends: written, not written, or with an `Error`. The user is told that
    /// nothing was sent; the button pressed again before the end and in the very event of the end sends nothing either
    /// and says why; the end is told with its outcome; only the button pressed after that sends.
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource({"REMOVE, WRITTEN", "REMOVE, REFUSED", "REMOVE, ERROR", "ROLL_BACK, WRITTEN", "ROLL_BACK, REFUSED",
            "ROLL_BACK, ERROR"})
    void aWriteThatEndsLateIsToldAndOnlyThenIsTheButtonHeard(final Button button, final LateEnd end) throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        // the rollback of a file HEAD does not have goes through git
        shown(answer, RepoStatus.Kind.UNTRACKED);
        typeAndSave("x");
        SwingUtilities.invokeAndWait(() -> button.press.accept(editor.get()));
        await().atMost(ChangeEditor.DROP_BOUND.plusSeconds(15)).until(() -> !notices().isEmpty());
        assertThat(notices()).singleElement().asString().startsWith(button.notDone).contains("A.java");

        SwingUtilities.invokeAndWait(() -> button.press.accept(editor.get()));
        assertThat(notices()).hasSize(2).last().asString().startsWith(button.notDone).contains("still under way");
        SwingUtilities.invokeAndWait(() -> {
            end.accept(answer);
            button.press.accept(editor.get());
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> notices().size() >= 4);
        assertThat(notices().get(2)).startsWith(button.notDone).contains("still under way");
        assertThat(notices().get(3)).as("the outcome").contains("A.java").contains(end.told);
        assertThat(asks()).as("nothing asked before the outcome was told").isEmpty();

        SwingUtilities.invokeAndWait(() -> button.press.accept(editor.get()));
        assertThat(asks()).singleElement().isInstanceOf(button.sends);
        assertThat(notices()).hasSize(4);
    }

    /// The writes of A and of B both outlast the bound. A's end frees A alone, and a file never written is free
    /// throughout.
    @Test
    void theButtonsHoldEachFileForItsOwnWriteOnly() throws Exception {
        final Map<String, CompletableFuture<String>> answers = Map.of("A.java", new CompletableFuture<>(),
                "B.java", new CompletableFuture<>());
        made(file -> answers.get(file.getFileName().toString()));
        for (final String name : List.of("A.java", "B.java")) {
            show(name, RepoStatus.Kind.MODIFIED);
            typeAndSave("x");
            SwingUtilities.invokeAndWait(() -> editor.get().remove());
        }
        removeOf("C.java");
        assertThat(asks()).as("a file with no write is not held").containsExactly(removed("C.java"));
        await().atMost(ChangeEditor.DROP_BOUND.plusSeconds(15)).until(() -> notices().size() == 2);

        answers.get("A.java").complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> notices().size() == 3);
        removeOf("A.java");
        removeOf("B.java");
        assertThat(asks()).containsExactly(removed("C.java"), removed("A.java"));
        assertThat(notices()).hasSize(4).last().asString().contains("B.java").contains("still under way");
        answers.get("B.java").complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> notices().size() == 5);
        removeOf("B.java");
        assertThat(asks()).containsExactly(removed("C.java"), removed("A.java"), removed("B.java"));
    }

    /// While a removal waits for the write, neither button does anything but say so: a rollback that only writes
    /// `HEAD`'s text would be a write after the removal was asked for. The removal is sent once the write answers.
    @Test
    void whileARemovalWaitsBothButtonsAreToldAndNothingChanges() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        shown(answer, RepoStatus.Kind.MODIFIED);
        typeAndSave("x");
        SwingUtilities.invokeAndWait(() -> {
            editor.get().remove();
            editor.get().remove();
            editor.get().rollBack();
        });
        assertThat(notices()).hasSize(2).allSatisfy(n -> assertThat(n).contains("still under way"));
        assertThat(notices().getFirst()).startsWith("Not removed");
        assertThat(notices().getLast()).startsWith("Not rolled back");
        assertThat(asks()).isEmpty();
        assertThat(written).containsExactly("xb\n");
        answer.complete(null);
        drain();
        assertThat(asks()).containsExactly(removed("A.java"));
    }

    /// Typed and written again while the removal waits: it waits for that newer write too, which would bring the file
    /// back.
    @Test
    void aRemovalWaitsForAWriteBegunAfterItWasAsked() throws Exception {
        final CompletableFuture<String> older = new CompletableFuture<>();
        final CompletableFuture<String> newer = new CompletableFuture<>();
        made(_ -> written.size() == 1 ? older : newer);
        show("A.java", RepoStatus.Kind.MODIFIED);
        typeAndSave("x");
        SwingUtilities.invokeAndWait(() -> editor.get().remove());
        typeAndSave("y");
        assertThat(written).containsExactly("xb\n", "yxb\n");
        older.complete(null);
        drain();
        assertThat(asks()).as("the newer write has not answered").isEmpty();
        newer.complete(null);
        drain();
        assertThat(asks()).containsExactly(removed("A.java"));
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
            forgotten.set(editor.get().forget(List.of(root.resolve("A.java"), root.resolve("B.java"))));
        });
        assertThat(forgotten.get()).isNotDone();
        answer.complete("disk full");
        assertThat(forgotten.get()).isCompleted();
        SwingUtilities.invokeAndWait(() ->
                forgotten.set(editor.get().forget(List.of(root.resolve("A.java"), root.resolve("B.java")))));
        assertThat(forgotten.get()).isCompleted();
    }

    /// Runs the events posted so far.
    private static void drain() throws Exception {
        SwingUtilities.invokeAndWait(() -> { });
    }

    /// Shows A.java, of `kind`, in an editor whose writes all answer with `answer` and whose questions are answered
    /// yes.
    private void shown(final CompletableFuture<String> answer, final RepoStatus.Kind kind) throws Exception {
        made(_ -> answer);
        show("A.java", kind);
    }

    /// Makes an editor whose write of a file answers what `answers` gives for it, and whose questions are answered yes.
    private void made(final Function<Path, CompletableFuture<String>> answers) throws Exception {
        SwingUtilities.invokeAndWait(() -> editor.set(new ChangeEditor(sent::add, (file, text) -> {
            written.add(text);
            return answers.apply(file);
        }, (_, _, _, _) -> 0)));
    }

    /// Shows `name`, of `kind`, and waits until it may be edited.
    private void show(final String name, final RepoStatus.Kind kind) throws Exception {
        SwingUtilities.invokeAndWait(() -> editor.get().show(new ChangeTexts(root.toString(),
                new RepoStatus.FileChange(name, "", kind), "a\n", "b\n", ""), false));
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            final boolean[] ready = new boolean[1];
            SwingUtilities.invokeAndWait(() -> ready[0] = editor.get().diff().right().getText().equals("b\n")
                    && editor.get().diff().right().isEditable());
            return ready[0];
        });
    }

    private void typeAndSave(final String text) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            editor.get().diff().right().insert(text, 0);
            editor.get().save();
        });
    }

    private void removeOf(final String name) throws Exception {
        show(name, RepoStatus.Kind.MODIFIED);
        SwingUtilities.invokeAndWait(() -> editor.get().remove());
    }

    private Intent removed(final String name) {
        return new Intent.RemoveFiles(root.toString(), List.of(name));
    }

    /// What was sent but for the notices.
    private List<Intent> asks() {
        return sent.stream().filter(i -> !(i instanceof Intent.Notify)).toList();
    }

    private List<String> notices() {
        return sent.stream().filter(Intent.Notify.class::isInstance).map(i -> ((Intent.Notify) i).text()).toList();
    }

    /// The buttons that wait for a write, what a notice of an ask not sent starts with, and what is sent.
    private enum Button {
        REMOVE(ChangeEditor::remove, "Not removed: ", Intent.RemoveFiles.class),
        ROLL_BACK(ChangeEditor::rollBack, "Not rolled back: ", Intent.RollBack.class);

        private final Consumer<ChangeEditor> press;
        private final String notDone;
        private final Class<? extends Intent> sends;

        Button(final Consumer<ChangeEditor> press, final String notDone, final Class<? extends Intent> sends) {
            this.press = press;
            this.notDone = notDone;
            this.sends = sends;
        }
    }

    /// How a write that outlasted its bound ends, and what the user is then told of it.
    private enum LateEnd {
        WRITTEN("written"),
        REFUSED("disk full"),
        ERROR("simulated error");

        private final String told;

        LateEnd(final String told) {
            this.told = told;
        }

        void accept(final CompletableFuture<String> write) {
            switch (this) {
                case WRITTEN -> write.complete(null);
                case REFUSED -> write.complete("disk full");
                case ERROR -> write.completeExceptionally(new AssertionError("simulated error"));
            }
        }
    }
}
