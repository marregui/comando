package dev.marregui.comando.ui.shell;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.widgets.changes.ChangeEditor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// [DiffWindow]: the comparison window around [ChangeEditor].
/// - a file changed elsewhere, dropped, has its edits waiting to be written forgotten, so no later write undoes it
/// - what follows a drop waits for the file's write under way, whether it succeeds or fails
/// - edits not written at quit, failed or late, are told to the user
class DiffWindowTest {

    private final List<Map.Entry<Path, String>> written = new CopyOnWriteArrayList<>();
    /** Why a write fails; null writes. */
    private final AtomicReference<String> failing = new AtomicReference<>();
    @TempDir
    Path root;

    /// The window moved from A to B while A's edits could not be written, so they wait to be written again; A is then
    /// rolled back elsewhere and dropped. Once writes succeed again, writing every waiting edit writes nothing of A.
    @Test
    void aDroppedFilesWaitingEditsAreNeverWritten() throws Exception {
        final AtomicReference<DiffWindow> made = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> made.set(new DiffWindow(null, () -> { }, _ -> { }, (file, text) -> {
            written.add(Map.entry(file, text));
            return CompletableFuture.completedFuture(failing.get());
        }, (_, _, _, _) -> 1)));
        final DiffWindow window = made.get();
        final ChangeEditor e = window.editor();
        show(e, "A.java", "a\n", "b\n");
        SwingUtilities.invokeAndWait(() -> e.diff().right().insert("x", 0));
        failing.set("disk full");
        show(e, "B.java", "c\n", "d\n");
        await().atMost(Duration.ofSeconds(10)).until(() -> writesOf("A.java") >= 2);

        final AtomicLong before = new AtomicLong();
        SwingUtilities.invokeAndWait(() -> {
            window.drop(root.toString(), List.of("A.java"));
            before.set(writesOf("A.java"));
        });
        failing.set(null);
        // a retry under way when A was dropped has ended once the events before this one have run
        SwingUtilities.invokeAndWait(() -> { });
        final AtomicReference<CompletableFuture<String>> all = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> all.set(e.saveAll()));
        assertThat(all.get().get(5, TimeUnit.SECONDS)).isNull();
        assertThat(writesOf("A.java")).as("A's edits, dropped, are not written over its rollback")
                .isEqualTo(before.get());
        SwingUtilities.invokeAndWait(e::unmount);
    }

    /// A write that fails while comando quits is told twice: in a notice, and in a dialog, which the closing window
    /// still shows.
    @Test
    void aSaveThatFailsAtQuitIsTold() throws Exception {
        assertToldAtQuit(CompletableFuture.completedFuture("disk full"), "disk full");
    }

    /// A write that never answers holds the quit no longer than its bound, and is told as one that failed.
    @Test
    void aSaveThatDoesNotFinishAtQuitIsTold() throws Exception {
        assertToldAtQuit(new CompletableFuture<>(), "not saved in time");
    }

    /// What follows a drop, a rollback or a removal, waits for the write under way, which would bring the file back.
    @Test
    void aDropWaitsForTheWriteUnderWay() throws Exception {
        assertDropWaitsFor(write -> write.complete(null));
    }

    /// A write under way that fails ends the wait too, without failing it, so what follows the drop still happens.
    @Test
    void aFailedWriteUnderWayEndsTheDrop() throws Exception {
        assertDropWaitsFor(write -> write.completeExceptionally(new IllegalStateException("store closed")));
    }

    private void assertDropWaitsFor(final Consumer<CompletableFuture<String>> answer) throws Exception {
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = edited(write, _ -> { }, (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        await().atMost(Duration.ofSeconds(10)).until(() -> writesOf("A.java") == 1);

        final AtomicReference<CompletableFuture<Void>> dropped = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> dropped.set(window.drop(root.toString(), List.of("A.java"))));
        assertThat(dropped.get()).as("the write under way has not answered").isNotDone();
        answer.accept(write);
        assertThat(dropped.get()).succeedsWithin(Duration.ofSeconds(5));
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /** Quits with an edit whose write answers {@code answer}; the notice and the dialog must both say {@code told}. */
    private void assertToldAtQuit(final CompletableFuture<String> answer, final String told) throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> dialogs = new CopyOnWriteArrayList<>();
        final DiffWindow window = edited(answer, i -> {
            if (i instanceof Intent.Notify n && n.text().contains("comparison window's edits")) {
                notices.add(n.text());
            }
        }, (_, text, _, _) -> {
            dialogs.add(text);
            return 0;
        });
        SwingUtilities.invokeAndWait(window::saveAtQuit);
        assertThat(notices).singleElement().asString().contains(told);
        assertThat(dialogs).singleElement().asString().contains(told);
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /** A window with an unsaved edit of A.java, each write of which answers {@code answer}. */
    private DiffWindow edited(final CompletableFuture<String> answer, final IntentSink intents,
            final ResourceActions.Questions questions) throws Exception {
        final AtomicReference<DiffWindow> made = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> made.set(new DiffWindow(null, () -> { }, intents, (file, text) -> {
            written.add(Map.entry(file, text));
            return answer;
        }, questions)));
        final ChangeEditor e = made.get().editor();
        show(e, "A.java", "a\n", "b\n");
        SwingUtilities.invokeAndWait(() -> e.diff().right().insert("x", 0));
        return made.get();
    }

    /** Shows {@code path} changed from {@code before} to {@code after} and waits until its comparison is on screen. */
    private void show(final ChangeEditor e, final String path, final String before, final String after)
            throws Exception {
        final ChangeTexts t = new ChangeTexts(root.toString(),
                new RepoStatus.FileChange(path, "", RepoStatus.Kind.MODIFIED), before, after, "");
        SwingUtilities.invokeAndWait(() -> e.show(t, false));
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            final AtomicReference<String> right = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> right.set(e.diff().right().getText()));
            return after.equals(right.get());
        });
    }

    private long writesOf(final String name) {
        return written.stream().filter(w -> w.getKey().getFileName().toString().equals(name)).count();
    }
}
