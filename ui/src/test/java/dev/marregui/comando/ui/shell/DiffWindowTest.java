package dev.marregui.comando.ui.shell;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
/// - what follows a drop waits for the file's writes under way, whether they succeed or fail; when one does not answer
///   in time nothing follows, and the user is told, then and when it ends
/// - what waits for a write waits for the newer ones begun meanwhile too, and drops what was typed meanwhile
/// - while a file's write holds an ask, another ask of that file is told and not sent; other files are free
/// - an ask of a folder, as the folder tab's move to the Trash makes, holds and drops as one of each file inside it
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
            window.drop(List.of(root.resolve("A.java")));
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

    /// A write that outlasts the bound, then ends: written, not written, or with an `Error`, with the window still
    /// there or gone. The user is told that nothing was sent; asked again before the end and in the very event of the
    /// end, nothing is sent either and the user is told why; the end is told with its outcome; only an ask after that
    /// is sent.
    @ParameterizedTest(name = "{0}, window gone: {1}")
    @CsvSource({"WRITTEN, false", "REFUSED, false", "ERROR, false", "WRITTEN, true"})
    void aWriteThatEndsLateIsToldAndOnlyThenIsANewAskSent(final LateEnd end, final boolean gone) throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = edited(write, into(notices), (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        assertThat(writesOf("A.java")).isEqualTo(1);

        ask(window, sent, "first", "A.java");
        await().atMost(ChangeEditor.DROP_BOUND.plusSeconds(15)).until(() -> !notices.isEmpty());
        assertThat(notices).singleElement().asString().startsWith("Not rolled back: ").contains("A.java")
                .doesNotContain("ask again");
        if (gone) {
            SwingUtilities.invokeAndWait(window::dispose);
        }
        ask(window, sent, "before the end", "A.java");
        assertThat(notices).hasSize(2).last().asString().startsWith("Not rolled back: ").contains("still under way");
        SwingUtilities.invokeAndWait(() -> {
            end.accept(write);
            window.dropThen(root.toString(), List.of("A.java"), "Not rolled back", () -> sent.add("at the end"));
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> notices.size() >= 4);
        assertThat(notices.get(2)).startsWith("Not rolled back: ").contains("still under way");
        assertThat(notices.get(3)).as("the outcome").contains("A.java").contains(end.told);
        assertThat(sent).as("nothing asked before the outcome was told").isEmpty();

        ask(window, sent, "after the end", "A.java");
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        assertThat(sent).containsExactly("after the end");
        assertThat(notices).hasSize(4);
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// Asked twice while the write is within its bound: the second ask is told, not sent, and takes no edit typed since
    /// the first; the first is sent once the write answers.
    @Test
    void askedTwiceWithinTheBoundOnlyTheFirstIsSentOnceTheWriteAnswers() throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = edited(write, into(notices), (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        ask(window, sent, "first", "A.java");
        final AtomicBoolean kept = new AtomicBoolean();
        SwingUtilities.invokeAndWait(() -> {
            window.editor().diff().right().insert("y", 0);
            window.dropThen(root.toString(), List.of("A.java"), "Not rolled back", () -> sent.add("second"));
            kept.set(window.editor().edited());
        });
        assertThat(sent).as("the write has not answered").isEmpty();
        assertThat(notices).singleElement().asString().startsWith("Not rolled back: ").contains("still under way");
        assertThat(kept).as("an ask not sent drops no edit").isTrue();

        write.complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        assertThat(sent).containsExactly("first");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The writes of A and of B both outlast the bound. A's end frees A alone: an ask of B, or of both, is still not
    /// sent until B's write ends too. A file never written is free throughout.
    @Test
    void theWritesOfTwoFilesHoldEachItsOwnFileOnly() throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final Map<String, CompletableFuture<String>> writes = Map.of("A.java", new CompletableFuture<>(),
                "B.java", new CompletableFuture<>());
        final DiffWindow window = edited(file -> writes.get(file.getFileName().toString()), into(notices),
                (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        show(window.editor(), "B.java", "c\n", "d\n");
        SwingUtilities.invokeAndWait(() -> {
            window.editor().diff().right().insert("x", 0);
            window.editor().save();
        });
        ask(window, sent, "A", "A.java");
        ask(window, sent, "B", "B.java");
        ask(window, sent, "C", "C.java");
        assertThat(sent).as("a file with no write is not held").containsExactly("C");
        await().atMost(ChangeEditor.DROP_BOUND.plusSeconds(15)).until(() -> notices.size() == 2);

        writes.get("A.java").complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> notices.size() == 3);
        ask(window, sent, "A again", "A.java");
        ask(window, sent, "B again", "B.java");
        ask(window, sent, "both", "A.java", "B.java");
        assertThat(sent).containsExactly("C", "A again");
        assertThat(notices).hasSize(5);
        writes.get("B.java").complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> notices.size() == 6);
        ask(window, sent, "both", "A.java", "B.java");
        assertThat(sent).containsExactly("C", "A again", "both");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// Two writes of one file, the newer answered and the older not: what is asked waits for the older one too.
    @Test
    void anOlderWriteOfTheFileHoldsTheAskAsTheNewestDoes() throws Exception {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> older = new CompletableFuture<>();
        final DiffWindow window = edited(_ -> written.size() == 1 ? older : CompletableFuture.completedFuture(null),
                _ -> { }, (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        SwingUtilities.invokeAndWait(() -> {
            window.editor().diff().right().insert("y", 0);
            window.editor().save();
        });
        assertThat(writesOf("A.java")).isEqualTo(2);
        ask(window, sent, "first", "A.java");
        // what the newer write's answer set going has run once the events before this one have
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(sent).as("the older write has not answered").isEmpty();
        older.complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        assertThat(sent).containsExactly("first");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The file opened again, typed in and written while the first ask waits: the ask waits for that newer write too,
    /// which would undo it.
    @Test
    void anAskWaitsForAWriteBegunAfterIt() throws Exception {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> older = new CompletableFuture<>();
        final CompletableFuture<String> newer = new CompletableFuture<>();
        final DiffWindow window = edited(_ -> written.size() == 1 ? older : newer, _ -> { }, (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        ask(window, sent, "first", "A.java");
        typedAgain(window);
        SwingUtilities.invokeAndWait(window.editor()::save);
        assertThat(writesOf("A.java")).isEqualTo(2);
        older.complete(null);
        // what the older write's answer set going has run once the events before this one have
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(sent).as("the newer write has not answered").isEmpty();
        newer.complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        assertThat(sent).containsExactly("first");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The file opened again and typed in while the first ask waits, the write answering before that text is written:
    /// it is dropped as the edits before the ask were, so it is not written over the rollback.
    @Test
    void whatIsTypedWhileAnAskWaitsIsNotWrittenAfterIt() throws Exception {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = edited(write, _ -> { }, (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        ask(window, sent, "first", "A.java");
        show(window.editor(), "A.java", "a\n", "b\n");
        final AtomicLong before = new AtomicLong();
        // in one event, so no autosave comes between
        SwingUtilities.invokeAndWait(() -> {
            window.editor().diff().right().insert("y", 0);
            before.set(writesOf("A.java"));
            write.complete(null);
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        SwingUtilities.invokeAndWait(window.editor()::saveAll);
        assertThat(writesOf("A.java")).as("nothing is written over the rollback").isEqualTo(before.get());
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The bound passes with a newer write under way as well: the end is told once the newer one has ended, with its
    /// outcome, and the file is held until then.
    @Test
    void aLateEndIsThatOfTheNewestWrite() throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> older = new CompletableFuture<>();
        final CompletableFuture<String> newer = new CompletableFuture<>();
        final DiffWindow window = edited(_ -> written.size() == 1 ? older : newer, into(notices),
                (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        ask(window, sent, "first", "A.java");
        await().atMost(ChangeEditor.DROP_BOUND.plusSeconds(15)).until(() -> !notices.isEmpty());
        typedAgain(window);
        SwingUtilities.invokeAndWait(window.editor()::save);
        older.complete(null);
        SwingUtilities.invokeAndWait(() -> { });
        ask(window, sent, "between", "A.java");
        assertThat(sent).isEmpty();
        assertThat(notices).hasSize(2).last().asString().contains("still under way");
        newer.complete("disk full");
        await().atMost(Duration.ofSeconds(10)).until(() -> notices.stream().anyMatch(n -> n.contains("again")));
        assertThat(notices).filteredOn(n -> n.contains("again")).singleElement().asString().contains("disk full");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// A write under way that answers, here by failing, lets what follows the drop happen, with nothing told.
    @Test
    void anAnsweredWriteIsFollowedByWhatWasAsked() throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = edited(write, i -> {
            if (i instanceof Intent.Notify n && n.text().startsWith("Not removed")) {
                notices.add(n.text());
            }
        }, (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        await().atMost(Duration.ofSeconds(10)).until(() -> writesOf("A.java") == 1);

        SwingUtilities.invokeAndWait(() -> window.dropThen(root.toString(), List.of("A.java"), "Not removed",
                () -> sent.add("removed")));
        assertThat(sent).as("the write under way has not answered").isEmpty();
        write.completeExceptionally(new IllegalStateException("store closed"));
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        assertThat(sent).containsExactly("removed");
        assertThat(notices).isEmpty();
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The file, or a folder it lies in, moved to the Trash from the folder tab while its write is under way: nothing
    /// moves until the write has answered, then the move runs once, the window having closed on the file.
    @ParameterizedTest(name = "moved: {0}")
    @ValueSource(strings = {"dir/A.java", "dir", ""})
    void aMoveToTheTrashWaitsForTheWriteUnderWay(final String moved) throws Exception {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = editedInAFolder(_ -> write, _ -> { });
        SwingUtilities.invokeAndWait(window.editor()::save);
        assertThat(writesOf("A.java")).isEqualTo(1);
        trash(window, sent, "moved", moved);
        SwingUtilities.invokeAndWait(() -> {
            assertThat(sent).as("the write has not answered").isEmpty();
            assertThat(window.editor().edited()).as("the edits are dropped").isFalse();
        });
        write.complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        assertThat(sent).containsExactly("moved");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// A refused write is tried again each second while the window shows another file. Once the file, or a folder it
    /// lies in, is moved to the Trash the retries stop: with writes possible again, writing all that waits writes
    /// nothing of it.
    @ParameterizedTest(name = "moved: {0}")
    @ValueSource(strings = {"dir/A.java", "dir"})
    void aMoveToTheTrashEndsTheRetriesOfARefusedWrite(final String moved) throws Exception {
        final List<String> sent = new CopyOnWriteArrayList<>();
        failing.set("read-only");
        final DiffWindow window = editedInAFolder(_ -> CompletableFuture.completedFuture(failing.get()), _ -> { });
        SwingUtilities.invokeAndWait(window.editor()::save);
        show(window.editor(), "B.java", "c\n", "d\n");
        await().atMost(Duration.ofSeconds(10)).until(() -> writesOf("A.java") >= 2);

        final AtomicLong before = new AtomicLong();
        trash(window, sent, "moved", moved);
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        SwingUtilities.invokeAndWait(() -> before.set(writesOf("A.java")));
        failing.set(null);
        final AtomicReference<CompletableFuture<String>> all = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> all.set(window.editor().saveAll()));
        assertThat(all.get().get(5, TimeUnit.SECONDS)).isNull();
        assertThat(writesOf("A.java")).as("a write after the move brings the file back").isEqualTo(before.get());
        assertThat(sent).containsExactly("moved");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The write outlasts the bound of a folder's move to the Trash: nothing moves and the user is told. Until it ends
    /// the folder, the file and a folder around both are refused; then the end is told and the next move runs.
    @Test
    void aFolderWhoseWriteEndsLateIsMovedOnlyWhenAskedAgain() throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = editedInAFolder(_ -> write, into(notices));
        SwingUtilities.invokeAndWait(window.editor()::save);
        trash(window, sent, "first", "dir");
        await().atMost(ChangeEditor.DROP_BOUND.plusSeconds(15)).until(() -> !notices.isEmpty());
        assertThat(notices).singleElement().asString().startsWith("Not moved to the Trash: ").contains("A.java");
        for (final String again : List.of("dir", "dir/A.java", "")) {
            trash(window, sent, "again", again);
        }
        trash(window, sent, "beside", "other");
        assertThat(notices).hasSize(4);
        assertThat(sent).containsExactly("beside");
        write.complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> notices.size() == 5);
        assertThat(sent).as("the late end moves nothing").containsExactly("beside");
        trash(window, sent, "after the end", "dir");
        assertThat(sent).containsExactly("beside", "after the end");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /// The folder tab and the Changes view ask for the same file while its write is under way, in either order: the
    /// first ask is sent once the write answers, the second is told and never sent.
    @ParameterizedTest(name = "the folder tab first: {0}")
    @ValueSource(booleans = {true, false})
    void ofTwoViewsAskingForOneFileOnlyTheFirstIsSent(final boolean tabFirst) throws Exception {
        final List<String> notices = new CopyOnWriteArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = editedInAFolder(_ -> write, into(notices));
        SwingUtilities.invokeAndWait(window.editor()::save);
        if (tabFirst) {
            trash(window, sent, "tab", "dir");
            ask(window, sent, "view", "dir/A.java");
        } else {
            ask(window, sent, "view", "dir/A.java");
            trash(window, sent, "tab", "dir");
        }
        assertThat(sent).isEmpty();
        assertThat(notices).singleElement().asString().contains("still under way");
        write.complete(null);
        await().atMost(Duration.ofSeconds(10)).until(() -> !sent.isEmpty());
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(sent).containsExactly(tabFirst ? "tab" : "view");
        SwingUtilities.invokeAndWait(window.editor()::unmount);
    }

    /** Keeps the text of each notice about an ask not sent, or about a write that ended late. */
    private static IntentSink into(final List<String> notices) {
        return i -> {
            if (i instanceof Intent.Notify n) {
                notices.add(n.text());
            }
        };
    }

    /** Asks for a rollback of {@code paths} on the event thread; sent, it adds {@code name} to {@code sent}. */
    private void ask(final DiffWindow window, final List<String> sent, final String name, final String... paths)
            throws Exception {
        SwingUtilities.invokeAndWait(() -> window.dropThen(root.toString(), List.of(paths), "Not rolled back",
                () -> sent.add(name)));
    }

    /** Moves {@code path} to the Trash as the folder tab does; sent, it adds {@code name} to {@code sent}. */
    private void trash(final DiffWindow window, final List<String> sent, final String name, final String path)
            throws Exception {
        SwingUtilities.invokeAndWait(() -> window.dropThen(List.of(root.resolve(path)), "Not moved to the Trash",
                () -> sent.add(name)));
    }

    /** Opens A.java again and types in it, as a user does while an ask waits. */
    private void typedAgain(final DiffWindow window) throws Exception {
        show(window.editor(), "A.java", "a\n", "b\n");
        SwingUtilities.invokeAndWait(() -> window.editor().diff().right().insert("y", 0));
    }

    private void assertDropWaitsFor(final Consumer<CompletableFuture<String>> answer) throws Exception {
        final CompletableFuture<String> write = new CompletableFuture<>();
        final DiffWindow window = edited(write, _ -> { }, (_, _, _, _) -> 1);
        SwingUtilities.invokeAndWait(window.editor()::save);
        await().atMost(Duration.ofSeconds(10)).until(() -> writesOf("A.java") == 1);

        final AtomicReference<CompletableFuture<Void>> dropped = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> dropped.set(window.drop(List.of(root.resolve("A.java")))));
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
        return edited(_ -> answer, intents, questions);
    }

    /** A window with an unsaved edit of A.java, whose write of a file answers what {@code answers} gives for it. */
    private DiffWindow edited(final Function<Path, CompletableFuture<String>> answers, final IntentSink intents,
            final ResourceActions.Questions questions) throws Exception {
        return edited("A.java", answers, intents, questions);
    }

    /** As {@link #edited(Function, IntentSink, ResourceActions.Questions)} for an A.java in the folder {@code dir}. */
    private DiffWindow editedInAFolder(final Function<Path, CompletableFuture<String>> answers,
            final IntentSink intents) throws Exception {
        return edited("dir/A.java", answers, intents, (_, _, _, _) -> 1);
    }

    private DiffWindow edited(final String path, final Function<Path, CompletableFuture<String>> answers,
            final IntentSink intents, final ResourceActions.Questions questions) throws Exception {
        final AtomicReference<DiffWindow> made = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> made.set(new DiffWindow(null, () -> { }, intents, (file, text) -> {
            written.add(Map.entry(file, text));
            return answers.apply(file);
        }, questions)));
        final ChangeEditor e = made.get().editor();
        show(e, path, "a\n", "b\n");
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
