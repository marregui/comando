package dev.marregui.comando.ui.widgets.changes;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.Container;
import java.awt.EventQueue;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.InvocationEvent;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultEditorKit;
import javax.swing.text.DefaultHighlighter;
import javax.swing.text.Document;
import javax.swing.text.Highlighter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.LocalImages;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.MarkdownPage;
import dev.marregui.comando.ui.kit.text.RenderedMarkdown;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/// [ChangeEditor]: one changed file compared with HEAD, its working-tree side editable, saved, rolled back or removed.
/// - an edit is compared again, saved within a second, and undone and redone
/// - a read while edited is not shown; a read of the saved text keeps the undo history
/// - rolling back a changed file is one undoable edit; a file HEAD lacks goes to the Trash after a question
/// - removing asks, then moves the file to the Trash; a removed file stays removed while its text is empty
/// - Markdown offers both sides rendered; a file not compared is not editable
/// - Markdown that cannot be rendered goes back to its texts; a symbolic link is not editable
/// - a failed write says so and is tried again
/// - of two writes of a file only the newer one's answer counts, and edits come back to a file shown again before its
///   write answered
/// - the rendered sides stay level on what did not change, a block one side lacks leaving a gap there, and scroll
///   together on those blocks; a scroll the reader makes while they level stays where the reader put it
/// - the header says what the window's title lacks; a theme chosen shades the comparison on screen again
class ChangeEditorTest {

    /// In place of where a view is scrolled to: the reader is taken to a heading instead.
    private static final int AT_HEADING = -1;
    /// How far apart the same block may sit on the two sides, in pixels.
    private static final int LEVEL = 2;
    /// The events one levelling takes at most: [ChangeEditor] starts it an event behind the render's, moves gaps in up
    /// to three passes, one event each, and puts the view back in the next, the pass that finds the sides level.
    private static final int LEVELLING_EVENTS = 1 + ChangeEditor.LEVEL_PASSES + 1;
    /// How many events after the one that shows the new pages a link is still tried: levelling, with the layouts and
    /// paints the pages queue among its passes, was over after 23, counted.
    private static final int LINKED_EVENTS = 26;

    private final List<Intent> sent = new CopyOnWriteArrayList<>();
    private final List<Map.Entry<Path, String>> written = new CopyOnWriteArrayList<>();
    private final AtomicInteger answer = new AtomicInteger(1);
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final AtomicInteger gone = new AtomicInteger();
    /** Why a write fails; null writes. */
    private final AtomicReference<String> failing = new AtomicReference<>();

    @TempDir
    Path root;

    /// The first of two writes fails after the second succeeded: the first text is not written over the second.
    @Test
    void anOlderWriteThatFailsIsNotWrittenOverANewerOne() throws Exception {
        final List<CompletableFuture<String>> answers = List.of(new CompletableFuture<>(), new CompletableFuture<>());
        final ChangeEditor e = savedTwiceThenLeft(answers);
        answers.get(1).complete(null);
        answers.get(0).complete("disk full");
        run(e, ChangeEditor::saveAll);
        run(e, ChangeEditor::saveAll);
        assertThat(textsOf("A.java")).containsExactly("one-b\n", "two-one-b\n");
        run(e, ChangeEditor::unmount);
    }

    /// Both writes fail: the text of the second is written again, that of the first never.
    @Test
    void ofTwoFailedWritesTheNewerIsWrittenAgain() throws Exception {
        final List<CompletableFuture<String>> answers = List.of(new CompletableFuture<>(), new CompletableFuture<>());
        final ChangeEditor e = savedTwiceThenLeft(answers);
        answers.get(0).complete("disk full");
        answers.get(1).complete("disk full");
        run(e, ChangeEditor::saveAll);
        run(e, ChangeEditor::saveAll);
        assertThat(textsOf("A.java")).containsExactly("one-b\n", "two-one-b\n", "two-one-b\n");
        run(e, ChangeEditor::unmount);
    }

    /// A file left and shown again before its write answered shows the edits, not the text read from disk; when the
    /// write then fails the edits are still there, said to be unwritten, and the next save writes them.
    @Test
    void editsStayWhenTheirFileIsShownAgainBeforeItsWriteFails() throws Exception {
        final List<CompletableFuture<String>> answers = List.of(new CompletableFuture<>(), new CompletableFuture<>());
        final ChangeEditor e = editor(answers);
        final ChangeTexts a = texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n");
        shown(e, a);
        run(e, x -> x.diff().right().insert("one-", 0));
        shown(e, texts("B.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        shown(e, a);
        assertThat(right(e)).isEqualTo("one-b\n");
        assertThat(str(e, ChangeEditor::status)).isNotEqualTo("✓ saved");

        answers.getFirst().complete("disk full");
        assertThat(str(e, ChangeEditor::status)).isNotEqualTo("✓ saved");
        assertThat(right(e)).isEqualTo("one-b\n");
        run(e, ChangeEditor::save);
        answers.getLast().complete(null);
        assertThat(textsOf("A.java")).containsExactly("one-b\n", "one-b\n");
        assertThat(str(e, ChangeEditor::status)).isEqualTo("✓ saved");
        run(e, ChangeEditor::unmount);
    }

    /// An edit marks the file edited and is compared again once typing pauses; saving writes the text and marks it
    /// saved, and undo and redo move between the two texts.
    @Test
    void anEditIsComparedAgainSavedAndUndoneAndRedone() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\nb\nc\n", "a\nB\nc\n"));
        assertThat(str(e, ChangeEditor::countShown)).isEqualTo("1 difference");
        assertThat(is(e, x -> x.diff().right().isEditable())).isTrue();

        run(e, x -> x.diff().right().insert("x", 0));
        assertThat(str(e, ChangeEditor::status)).isEqualTo("● edited");
        assertThat(is(e, x -> x.diff().right().canUndo())).isTrue();
        assertThat(str(e, ChangeEditor::countShown)).isEqualTo("1 difference");
        // compared again once typing pauses: the first line differs now
        await().atMost(Duration.ofSeconds(10))
                .until(() -> on(e, (ChangeEditor x) -> x.diff().chunks().getFirst().leftStart() == 0));

        run(e, ChangeEditor::save);
        assertThat(written).containsExactly(Map.entry(root.resolve("A.java"), "xa\nB\nc\n"));
        assertThat(str(e, ChangeEditor::status)).isEqualTo("✓ saved");

        run(e, ChangeEditor::undo);
        assertThat(right(e)).isEqualTo("a\nB\nc\n");
        assertThat(is(e, x -> x.diff().right().canRedo())).isTrue();
        run(e, ChangeEditor::redo);
        assertThat(right(e)).isEqualTo("xa\nB\nc\n");
    }

    /// A fresh read arriving while the side has unsaved edits leaves the edits on screen; after saving, a read of the
    /// saved text keeps the undo history.
    @Test
    void aReadWhileEditedIsLeftUnshownAndAReadOfTheSavedTextKeepsTheUndoHistory() throws Exception {
        final ChangeEditor e = editor();
        final ChangeTexts t = texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n");
        shown(e, t);
        run(e, x -> x.diff().right().insert("x", 0));
        run(e, x -> x.show(texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "from a session\n"), true));
        assertThat(right(e)).as("the edits win").isEqualTo("xb\n");

        run(e, ChangeEditor::save);
        run(e, x -> x.show(texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "xb\n"), true));
        assertThat(right(e)).isEqualTo("xb\n");
        assertThat(is(e, x -> x.diff().right().canUndo())).as("the read of what was saved keeps the history").isTrue();
    }

    /// Rolling back a modified file writes HEAD's text without asking, sends `Unstage`, and a single undo brings back
    /// the working-tree text.
    @Test
    void rollingBackAChangedFileTakesHeadsTextAsOneEditThatUndoTakesBack() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("docs/A.java", RepoStatus.Kind.MODIFIED, "one\ntwo\n", "one\n2\nthree\n"));
        run(e, ChangeEditor::rollBack);
        assertThat(right(e)).isEqualTo("one\ntwo\n");
        assertThat(written).containsExactly(Map.entry(root.resolve("docs/A.java"), "one\ntwo\n"));
        assertThat(sent).containsExactly(new Intent.Unstage(root.toString(), List.of("docs/A.java")));
        assertThat(asked).as("undo is the way back: nothing asked").isEmpty();

        run(e, ChangeEditor::undo);
        assertThat(right(e)).as("one undo").isEqualTo("one\n2\nthree\n");
    }

    /// A changed file rolled back before its comparison shows is left alone: whether its text may be edited is not
    /// known yet, so nothing is asked, written or sent. Once it shows it rolls back.
    @Test
    void aChangedFileIsNotRolledBackBeforeItsComparisonShows() throws Exception {
        final ChangeEditor e = editor();
        final ChangeTexts t = texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n");
        run(e, x -> {
            x.show(t, false);
            x.rollBack();
        });
        assertThat(asked).isEmpty();
        assertThat(written).isEmpty();
        assertThat(sent).isEmpty();

        shown(e, t);
        run(e, ChangeEditor::rollBack);
        assertThat(written).containsExactly(Map.entry(root.resolve("A.java"), "a\n"));
        run(e, ChangeEditor::unmount);
    }

    /// Rolling back an untracked file asks first, sends nothing when cancelled, and when confirmed sends `RollBack` and
    /// leaves the window.
    @Test
    void aFileHeadDoesNotHaveRollsBackThroughGitAfterAQuestionAndLeavesTheWindow() throws Exception {
        final ChangeEditor e = editor();
        final RepoStatus.FileChange c = new RepoStatus.FileChange("notes/n.md", "", RepoStatus.Kind.UNTRACKED);
        shown(e, new ChangeTexts(root.toString(), c, "", "# n\n", ""));
        run(e, ChangeEditor::rollBack);
        assertThat(sent).as("cancelled").isEmpty();
        answer.set(0);
        run(e, ChangeEditor::rollBack);
        assertThat(asked.getLast()).isEqualTo("n.md is not in HEAD: rolling it back moves it to the Trash.");
        assertThat(sent).containsExactly(new Intent.RollBack(root.toString(), List.of(c)));
        assertThat(gone).hasValue(1);
    }

    /// Remove asks, sends `RemoveFiles` and leaves the window; a deleted file does not offer remove.
    @Test
    void removingAsksThenSendsTheFileToTheTrashAndLeavesTheWindow() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        answer.set(0);
        run(e, ChangeEditor::remove);
        assertThat(asked).containsExactly("Move A.java to the Trash? It can be put back from there.");
        assertThat(sent).containsExactly(new Intent.RemoveFiles(root.toString(), List.of("A.java")));
        assertThat(gone).hasValue(1);

        shown(e, texts("gone.txt", RepoStatus.Kind.DELETED, "bye\n", ""));
        assertThat(is(e, x -> x.offered("remove"))).as("a removed file is not removed again").isFalse();
    }

    /// A deleted file whose side is edited back to empty writes nothing on save; rolling it back writes HEAD's text and
    /// sends `Unstage`.
    @Test
    void aRemovedFileStaysRemovedWhileItsTextIsEmpty() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("gone.txt", RepoStatus.Kind.DELETED, "bye\n", ""));
        run(e, x -> x.diff().right().insert("y", 0));
        run(e, x -> x.diff().right().setText(""));
        run(e, ChangeEditor::save);
        assertThat(written).isEmpty();
        run(e, ChangeEditor::rollBack);
        assertThat(written).as("rolled back: written again as HEAD has it")
                .containsExactly(Map.entry(root.resolve("gone.txt"), "bye\n"));
        assertThat(sent).containsExactly(new Intent.Unstage(root.toString(), List.of("gone.txt")));
    }

    /// Only Markdown offers the rendered view, whose sides shade the removed text red and the added green; another file
    /// shown next is edited as text.
    @Test
    void markdownOffersBothSidesRenderedAndOtherTextNot() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(is(e, x -> x.offered("rendered"))).isFalse();
        run(e, ChangeEditor::toggleRendered);
        assertThat(is(e, ChangeEditor::rendering)).isFalse();

        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, "# Old\n", "# New\n"));
        assertThat(is(e, x -> x.offered("rendered"))).isTrue();
        run(e, ChangeEditor::toggleRendered);
        assertThat(is(e, ChangeEditor::rendering)).isTrue();
        pagesShown(e);
        assertThat(str(e, x -> x.sides().get(0).pane().getText())).contains("Old");
        assertThat(str(e, x -> x.sides().get(1).pane().getText())).contains("New");
        assertThat(str(e, x -> x.sides().get(0).pane().getText())).as("HEAD's changed heading shaded red")
                .containsIgnoringCase(Theme.hex(Theme.content().removed));
        assertThat(str(e, x -> x.sides().get(1).pane().getText())).as("the working tree's shaded green")
                .containsIgnoringCase(Theme.hex(Theme.content().added));

        shown(e, texts("B.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        run(e, x -> x.diff().right().insert("x", 0));
        assertThat(str(e, ChangeEditor::status)).as("the choice holds for Markdown only: other text is edited as ever")
                .isEqualTo("● edited");
    }

    /// The sides are rendered off the event thread: the event that asks for them ends with their pages still awaited,
    /// and of two renders asked for in one event only the newest text's page shows.
    @Test
    void theSidesAreRenderedOffTheEventThread() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, "# Old\n", "# New\n"));
        final String[] inTheEvent = new String[1];
        run(e, x -> {
            x.toggleRendered();
            inTheEvent[0] = x.sides().get(1).pane().getText();
        });
        assertThat(inTheEvent[0]).as("no page yet when the event ends").doesNotContain("New");
        pagesShown(e);
        assertThat(str(e, x -> x.sides().get(1).pane().getText())).contains("New");
    }

    /// A binary file shown as a note is not editable and offers no rendered view, but offers remove.
    @Test
    void aFileNotComparedIsNotEdited() throws Exception {
        final ChangeEditor e = editor();
        final RepoStatus.FileChange c = new RepoStatus.FileChange("a.png", "", RepoStatus.Kind.MODIFIED);
        run(e, x -> x.show(ChangeTexts.noted(root.toString(), c, "a binary file: not compared"), false));
        assertThat(is(e, x -> x.diff().right().isEditable())).isFalse();
        assertThat(is(e, x -> x.offered("rendered"))).isFalse();
        assertThat(is(e, x -> x.offered("remove"))).isTrue();
    }

    /// A symbolic link is compared and not edited: a write would put a file in the link's place. The file shown after
    /// it is edited as ever.
    @Test
    void aSymbolicLinkIsComparedAndNotEdited() throws Exception {
        Files.createSymbolicLink(root.resolve("link.txt"), Path.of("target.txt"));
        final ChangeEditor e = editor();
        shown(e, texts("link.txt", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(right(e)).isEqualTo("b\n");
        assertThat(is(e, x -> x.diff().right().isEditable())).isFalse();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(is(e, x -> x.diff().right().isEditable())).isTrue();
        run(e, ChangeEditor::unmount);
    }

    /// Whether the file shown is a symbolic link is asked of the disk off the EDT, where a slow disk would hold the
    /// window.
    @Test
    void aSymbolicLinkIsLookedForOffTheEdt() throws Exception {
        final List<Boolean> onEdt = new CopyOnWriteArrayList<>();
        final ChangeEditor e = editor();
        run(e, x -> x.linksToldBy(_ -> {
            onEdt.add(SwingUtilities.isEventDispatchThread());
            return true;
        }));
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(onEdt).as("the asks on the EDT").containsExactly(false);
        assertThat(is(e, x -> x.diff().right().isEditable())).as("a link edited").isFalse();
        run(e, ChangeEditor::unmount);
    }

    /// Sides that cannot be rendered do not leave an older page on screen: the texts show again, no page is awaited,
    /// and an error notice names the file and the reason.
    @Test
    void sidesThatCannotBeRenderedGiveWayToTheTexts() throws Exception {
        final ChangeEditor e = on(null, _ -> new ChangeEditor(sent::add,
                (_, _) -> CompletableFuture.completedFuture(null), (_, _, _, _) -> answer.get(), (_, _, _, _) -> {
            throw new IllegalStateException("no page");
        }));
        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, "# Old\n", "# New\n"));
        run(e, ChangeEditor::toggleRendered);
        pagesShown(e);
        assertThat(is(e, ChangeEditor::rendering)).isFalse();
        assertThat(is(e, x -> x.diff().component().isVisible())).as("the texts on screen").isTrue();
        assertThat(sent).singleElement().isInstanceOfSatisfying(Intent.Notify.class, n -> {
            assertThat(n.level()).isEqualTo(Notice.Level.ERROR);
            assertThat(n.text()).contains("README.md", "no page");
        });
        run(e, ChangeEditor::unmount);
    }

    /// The same paragraphs after two only the working tree has sit at one height on both sides: at the top, the gap on
    /// HEAD's side holding the place of the blocks it lacks, and after scrolling either side.
    @Test
    void blocksBothSidesKeepSitLevelAfterABlockOneSideAdded() throws Exception {
        final String tail = paragraphs(40);
        final ChangeEditor e = rendered("# Title\n\nFirst.\n\n" + tail,
                "# Title\n\nFirst.\n\nOnly here.\n\nAnd only here, a second block.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        assertLevel(e, "Paragraph 39.");
        scroll(e, 0, 300);
        assertLevel(e, "Paragraph 20.");
        scroll(e, 1, 150);
        assertLevel(e, "Paragraph 10.");
    }

    /// The working tree lost a block: the gap is on its side now, and the blocks after it level all the same.
    @Test
    void aBlockRemovedLeavesItsGapOnTheOtherSide() throws Exception {
        final String tail = paragraphs(30);
        final ChangeEditor e = rendered("Start.\n\n## Gone\n\nGone too.\n\n" + tail, "Start.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        scroll(e, 1, 200);
        assertLevel(e, "Paragraph 15.");
    }

    /// A row added inside a table leaves a gap in the table on the other side, and the rows below it level.
    @Test
    void aRowOneSideAddedLeavesAGapAmongTheRows() throws Exception {
        final String head = "| Name | Says |\n| --- | --- |\n";
        final String rows =
                IntStream.range(0, 20).mapToObj(i -> "| row" + i + " | text |\n").collect(Collectors.joining());
        final ChangeEditor e = rendered("Above.\n\n" + head + "| one | text |\n" + rows + "\nBelow.\n",
                "Above.\n\n" + head + "| one | text |\n| added | text |\n" + rows + "\nBelow.\n");
        assertLevel(e, "row0");
        assertLevel(e, "row19");
        assertLevel(e, "Below.");
    }

    /// An item added to a list leaves a gap among the items on the other side.
    @Test
    void anItemOneSideAddedLeavesAGapAmongTheItems() throws Exception {
        final String items = IntStream.range(0, 12).mapToObj(i -> "- item" + i + "\n").collect(Collectors.joining());
        final ChangeEditor e =
                rendered("- first\n" + items + "\nBelow.\n", "- first\n- added\n" + items + "\nBelow.\n");
        assertLevel(e, "item0");
        assertLevel(e, "Below.");
    }

    /// A block at the very end only one side has: the sides end level, with the same length to scroll.
    @Test
    void aBlockAddedAtTheEndLeavesTheSidesEqualInLength() throws Exception {
        final String common = paragraphs(5);
        final ChangeEditor e = rendered(common, common + "A closing block.\n\nAnd another.\n");
        final int head = on(e, x -> height(x.sides().get(0)));
        final int tree = on(e, x -> height(x.sides().get(1)));
        assertThat(head).isCloseTo(tree, within(LEVEL));
    }

    /// A file read again while its sides show keeps the reader's place, as its texts do.
    @Test
    void sidesReadAgainKeepTheirPlace() throws Exception {
        final String tail = paragraphs(30);
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        scroll(e, 0, 200);
        final String after = "One.\n\nAdded.\n\n" + tail + "Tail.\n";
        run(e, x -> x.show(new ChangeTexts(x.root(), x.change(), x.shown().before(), after, ""), true));
        await().atMost(Duration.ofSeconds(10)).until(() -> on(e, x -> x.diff().right().getText().equals(after)));
        pagesShown(e);
        levelled(e);
        assertLevel(e, "Paragraph 20.");
        final int place = on(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().getValue());
        assertThat(place).isCloseTo(200, within(40));
    }

    /// Sides rendered again start from the top, though the gaps opened after the render keep the view where it was.
    @Test
    void sidesRenderedAgainStartFromTheTop() throws Exception {
        final String tail = paragraphs(30);
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        scroll(e, 0, 200);
        run(e, ChangeEditor::toggleRendered);
        run(e, ChangeEditor::toggleRendered);
        pagesShown(e);
        run(e, x -> layOut(x.component()));
        levelled(e);
        final int head = on(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().getValue());
        final int tree = on(e, x -> x.sides().get(1).scroll().getVerticalScrollBar().getValue());
        assertThat(head).isZero();
        assertThat(tree).isZero();
    }

    /// A wheel scroll the reader makes while the sides rendered again still level is the reader's place: the levelling
    /// does not take the view back to the top, and the other side follows to the blocks both keep. The scroll is queued
    /// behind the render, as a reader's input is, so it comes after the caret's scroll to the top and before the first
    /// pass, which opens the added block's gap and leaves at least one more pass, and the view put back, to come.
    @Test
    void aScrollMadeWhileTheSidesLevelKeepsItsPlace() throws Exception {
        final String tail = paragraphs(30);
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        final int[] scrolled = new int[1];
        run(e, x -> {
            x.toggleRendered();
            x.toggleRendered();
            oncePagesShow(x, 0, () -> scrolled[0] = wheeled(x.sides().get(0).scroll()));
        });
        pagesShown(e);
        levelled(e);
        assertThat(scrolled[0]).as("the wheel scrolled down the page").isGreaterThan(100);
        final int head = on(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().getValue());
        assertThat(head).as("the reader's scroll, not the top the render put back").isEqualTo(scrolled[0]);
        assertLevel(e, "Paragraph 10.");
    }

    /// Sides read again keep the reader's place, and a wheel scroll made in any event while they level starts from
    /// it: the place is shown again before the caret's scroll to the top can be seen, and the view ends where the
    /// wheel took it from there.
    @Test
    void aScrollMadeWhileTheSidesReadAgainLevelStartsFromTheirPlace() throws Exception {
        final String tail = paragraphs(30);
        final String after = "One.\n\nAdded.\n\n" + tail + "Tail.\n";
        for (int events = 0; events < LEVELLING_EVENTS; events++) {
            final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
            assertLevel(e, "Paragraph 0.");
            levelled(e);
            scroll(e, 0, 200);
            final int[] from = new int[1];
            final int[] scrolled = new int[1];
            final int behind = events;
            run(e, x -> {
                x.show(new ChangeTexts(x.root(), x.change(), x.shown().before(), after, ""), true);
                oncePagesShow(x, behind, () -> {
                    final JScrollPane scroll = x.sides().get(0).scroll();
                    from[0] = scroll.getVerticalScrollBar().getValue();
                    scrolled[0] = wheeled(scroll);
                });
            });
            await().atMost(Duration.ofSeconds(10)).until(() -> on(e, x -> x.diff().right().getText().equals(after)));
            pagesShown(e);
            levelled(e);
            final String when = "the wheel " + events + " events after the render";
            final int moved = scrolled[0] - from[0];
            assertThat(moved).as(when + ": the wheel scrolled down the page").isGreaterThan(100);
            final int head = on(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().getValue());
            assertThat(head).as(when + ": the place kept and the reader's scroll from it").isEqualTo(200 + moved);
            assertThat(from[0]).as(when + ": the place kept, shown again").isEqualTo(200);
            assertLevel(e, "Paragraph 20.");
        }
    }

    /// A wheel scroll that lands between the event that shows the sides read again and the one that shows their place
    /// again, before the caret's scroll to the top, moves the reader from their place: the view ends at the place plus
    /// the scroll, though the caret's scroll moved it since. The queue turns the wheel right after the event in which
    /// the new texts are shown, where the reader's input lands when the comparison is worked out before it arrives.
    @Test
    void aScrollMadeBeforeThePlaceIsShownAgainStartsFromIt() throws Exception {
        final WheelOnceShown w = wheeledOnceShown(false, ChangeEditorTest::wheeled);
        assertThat(w.from).as("the place, as the texts were shown").isEqualTo(200);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - w.from);
    }

    /// The same scroll, made once the caret's scroll has taken the view to the top: the view ends at the place plus
    /// the scroll, not where the wheel took it from the top.
    @Test
    void aScrollMadeAfterTheCaretsScrollStartsFromThePlace() throws Exception {
        final WheelOnceShown w = wheeledOnceShown(true, ChangeEditorTest::wheeled);
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - w.from);
    }

    /// The same scroll, with a side's size settled before the place is shown again, as when the window was resized just
    /// before the file was read again: the levelling that starts then finds the view where the wheel took it from the
    /// top, and the view still ends at the place plus the scroll.
    @Test
    void aScrollMadeAsASidesSizeSettlesStartsFromThePlace() throws Exception {
        final WheelOnceShown w = wheeledOnceShown(paragraphs(80), true, ChangeEditorTest::wheeled,
                ChangeEditor::sizeHeld);
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - w.from);
    }

    /// The same scroll, with HEAD's page drawn again at a new width before the place is shown again, as when the window
    /// was resized just before the file was read again: the redraw finds the view where the wheel took it from the top,
    /// and the view still ends at the place plus the scroll. The picture has no file: a page that names one is drawn
    /// again at a new width, and nothing arrives later.
    @Test
    void aScrollMadeAsAPageIsDrawnAgainAtANewWidthStartsFromThePlace() throws Exception {
        final AtomicBoolean drawn = new AtomicBoolean();
        final WheelOnceShown w = wheeledOnceShown(paragraphs(80) + "![p](p.png)\n\n", true,
                ChangeEditorTest::wheeled, x -> drawn.set(drawnAtANewWidth(x.component(), x.sides().get(0).pane())));
        assertThat(drawn).as("the page was drawn again").isTrue();
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - w.from);
    }

    /// The same scroll of HEAD's side, with the working tree's page drawn again at a new width before the place is
    /// shown again: that page scrolls to its caret and back once the place is shown, which does not take HEAD's side
    /// along, and both sides end at the place plus the scroll. The working tree's side has a long block HEAD lacks, so
    /// a place worked out from the lengths of the two pages would end far off.
    @Test
    void aScrollMadeAsTheOtherSideIsDrawnAgainStartsFromThePlace() throws Exception {
        final AtomicBoolean drawn = new AtomicBoolean();
        final WheelOnceShown w = wheeledOnceShown("README.md", "Added.\n\n".repeat(30),
                paragraphs(80) + "![p](p.png)\n\n", true, ChangeEditorTest::wheeled,
                x -> drawn.set(drawnAtANewWidth(x.component(), x.sides().get(1).pane())));
        assertThat(drawn).as("the page was drawn again").isTrue();
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - w.from);
        assertThat(w.tree).as("the side drawn again, level with the side scrolled").isEqualTo(w.head);
    }

    /// HEAD's page drawn again at a new width before the reader scrolls it: the working tree's side does not follow the
    /// redraw's own moves, and both sides still end at the place plus the scroll.
    @Test
    void aScrollMadeAfterAPageIsDrawnAgainMovesBothSidesAlike() throws Exception {
        final AtomicBoolean drawn = new AtomicBoolean();
        final AtomicInteger from = new AtomicInteger();
        final WheelOnceShown w = wheeledOnceShown("README.md", "Added.\n\n".repeat(30),
                paragraphs(80) + "![p](p.png)\n\n", false, s -> {
                    Container whole = s;
                    while (whole.getParent() != null) {
                        whole = whole.getParent();
                    }
                    drawn.set(drawnAtANewWidth(whole, (HtmlPane) s.getViewport().getView()));
                    from.set(s.getVerticalScrollBar().getValue());
                    return wheeled(s);
                }, _ -> { });
        assertThat(drawn).as("the page was drawn again").isTrue();
        assertThat(w.to - from.get()).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - from.get());
        assertThat(w.tree).as("the other side, level with the side scrolled").isEqualTo(w.head);
    }

    /// The wheel turned on one of two level sides while the other, drawn again at a new width, is at its caret and not
    /// yet back: the side drawn again follows the wheel, and that move is not the reader's own on that side, so both
    /// sides end at the place plus the scroll, not at twice the scroll.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aScrollMadeWhileTheOtherSideIsAtItsCaretMovesBothSidesOnce(final int turned) throws Exception {
        final int drawn = 1 - turned;
        scrolledInTheRedraw(turned, List.of(drawn), x -> valueOf(x, drawn) < 100);
    }

    /// Both level sides drawn again, and the wheel turned on the one at its caret while the other, still at its place,
    /// has its own put-back queued: that put-back does not pull the two sides to where the wheel took the view from the
    /// caret.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aScrollMadeWhileBothSidesAreDrawnAgainStartsFromThePlace(final int turned) throws Exception {
        scrolledInTheRedraw(turned, List.of(turned, 1 - turned),
                x -> valueOf(x, turned) < 100 && valueOf(x, 1 - turned) == 900);
    }

    /// The wheel turned on either side once the place is shown again and before the first gap opens, on a file whose
    /// working tree has a long block HEAD lacks: the side scrolled is not pulled back, and the other ends level with
    /// it, as soon as the sides are level and with no later levelling to mend them.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aScrollMadeBeforeTheSidesAreLevelMovesBothByTheSameDistance(final int turned) throws Exception {
        final String before = "One.\n\n" + paragraphs(80);
        final String after = "One.\n\n" + "Added.\n\n".repeat(30) + paragraphs(80);
        final ChangeEditor e = rendered(before, after);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        scroll(e, 0, 200);
        final AtomicBoolean left = new AtomicBoolean();
        final WheelOnce queue = new WheelOnce(e, turned, x -> {
            if (x.pagesAwaited() || !x.diff().right().getText().equals(after + "Tail.\n")) {
                return false;
            }
            left.compareAndSet(false, valueOf(x, 0) != 200);
            if (!left.get() || valueOf(x, 0) != 200 || valueOf(x, 1) != 200) {
                return false;
            }
            // the sides are as long as their new pages, one longer than the other
            layOut(x.component());
            return true;
        });
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> {
                queue.armed = true;
                x.show(texts("README.md", RepoStatus.Kind.MODIFIED, before, after + "Tail.\n"), true);
            });
            Await.until("the wheel turned", () -> is(e, _ -> !queue.armed));
            levelled(e);
        } finally {
            queue.done();
        }
        assertThat(queue.by).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(place(e, turned)).as("the side scrolled, at the place plus the scroll").isEqualTo(200 + queue.by);
        assertThat(place(e, 1 - turned)).as("the other side").isEqualTo(200 + queue.by);
    }

    /// A file read again while the reader is at the end of its sides, a page of them drawn again at a new width before
    /// the place is shown: without their gaps the new pages are too short for the place, and both sides are at the end
    /// again once level.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void sidesReadAgainAtTheirEndStayAtTheirEnd(final int drawn) throws Exception {
        final WheelOnce w = readAgainAtTheEnd(drawn, 0, true);
        assertThat(w.by).as("no scroll").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place);
    }

    /// The same, the wheel turned up on side `turned` while HEAD's page is still too short for the place, before the
    /// views are put back there or after: both sides end at the place less the scroll.
    @ParameterizedTest
    @CsvSource({"0,0,true", "1,0,true", "0,0,false", "1,0,false", "0,1,false", "1,1,false"})
    void aScrollUpWhileSidesReadAgainAtTheirEndLevelStartsFromTheEnd(final int drawn, final int turned,
                                                                      final boolean placed) throws Exception {
        final WheelOnce w = readAgainAtTheEnd(drawn, turned, placed, -5);
        assertThat(w.by).as("the wheel scrolled up the page").isLessThan(-100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place + w.by);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place + w.by);
    }

    /// The same, the wheel turned up as far as it goes: the reader went to the top and stays there, though the top was
    /// nearer than it is from the place.
    @ParameterizedTest
    @CsvSource({"0,0,true", "1,0,true", "0,0,false", "1,0,false", "0,1,false", "1,1,false"})
    void aScrollToTheTopWhileSidesReadAgainAtTheirEndLevelStaysAtTheTop(final int drawn, final int turned,
                                                                         final boolean placed) throws Exception {
        final WheelOnce w = readAgainAtTheEnd(drawn, turned, placed, -1_000);
        assertThat(-w.by).as("the way to the top, shorter than the place").isBetween(100, w.place - 100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isZero();
        assertThat(place(w.editor, 1)).as("the working tree's side").isZero();
    }

    /// The same, the wheel turned down again from the top: both sides end as far from the top as it took them.
    @ParameterizedTest
    @CsvSource({"0,0,true", "1,0,true", "0,0,false", "1,0,false", "0,1,false", "1,1,false"})
    void aScrollToTheTopAndDownWhileSidesReadAgainAtTheirEndLevelStartsFromTheTop(final int drawn, final int turned,
                                                                                    final boolean placed)
            throws Exception {
        final WheelOnce w = readAgainAtTheEnd(drawn, turned, placed, -1_000, 5);
        assertThat(w.from).as("where the short page showed the place").isBetween(1_000, w.place - 100);
        assertThat(w.from + w.by).as("the way down from the top").isBetween(100, w.from - 100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.from + w.by);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.from + w.by);
    }

    /// The same, with a key pressed that is no scroll, by what the page binds it to: the caret moved by a character or
    /// within its line, all selected, or a step to the next link on a page with none. It moves no view, and both sides
    /// are at the end again once level.
    @ParameterizedTest
    @CsvSource({"LEFT,caret-backward", "meta LEFT,caret-begin-line", "meta A,select-all", "meta T,next-link-action"})
    void aKeyThatIsNoScrollLeavesSidesReadAgainAtTheirEnd(final String stroke, final String action) throws Exception {
        final KeyStroke key = KeyStroke.getKeyStroke(stroke);
        final WheelOnce w = readAgainAtTheEnd(0, 0, true, scroll -> {
            bind(scroll, key.getKeyCode(), key.getModifiers(), action);
            acted(scroll, key.getKeyCode(), key.getModifiers(), action);
        });
        assertThat(w.from).as("where the short page showed the place").isBetween(1_000, w.place - 100);
        assertThat(w.by).as("no scroll").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place);
    }

    /// The same, with a key pressed that moves the caret up or down a line, or to the text's end, all in view: no view
    /// moves, and both sides are at the end again once level, as when the key is pressed there on whole pages.
    @ParameterizedTest
    @CsvSource({"0,0,DOWN,caret-down", "1,0,UP,caret-up", "0,1,DOWN,caret-down", "1,1,UP,caret-up",
        "0,0,KP_DOWN,caret-down", "1,0,KP_UP,caret-up", "0,0,ctrl N,caret-down", "1,0,ctrl P,caret-up",
        "0,0,shift DOWN,selection-down", "1,0,shift UP,selection-up", "0,1,shift DOWN,selection-down",
        "1,1,shift UP,selection-up", "0,0,meta DOWN,caret-end", "1,0,shift meta DOWN,selection-end"})
    void aCaretsKeyThatScrollsNothingLeavesSidesReadAgainAtTheirEnd(final int drawn, final int turned,
                                                                     final String stroke, final String action)
            throws Exception {
        final WheelOnce w = keyedAtTheEnd(drawn, turned, stroke, action);
        assertThat(w.by).as("no scroll").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place);
    }

    /// The same, with a key pressed that takes the caret to the text's beginning: both sides are at the caret there.
    @ParameterizedTest
    @CsvSource({"0,0,meta UP,caret-begin", "0,0,meta KP_UP,caret-begin", "1,0,shift meta UP,selection-begin",
        "0,1,meta UP,caret-begin", "1,1,meta UP,caret-begin"})
    void aKeyForTheTextsBeginningWhileSidesReadAgainAtTheirEndLevelEndsThere(final int drawn, final int turned,
                                                                             final String stroke, final String action)
            throws Exception {
        final WheelOnce w = keyedAtTheEnd(drawn, turned, stroke, action);
        final int at = w.from + w.by;
        assertThat(at).as("where the caret is").isLessThan(100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(at);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(at);
    }

    /// The way up to the top taken in two turns of the wheel, `events` apart, while HEAD's page is too short for the
    /// place and grows between them: the reader who went on to the top is at the top, and both sides end as far down as
    /// the wheel then turns. The first turn is made as soon as the end is shown, or once the caret's scroll has left it
    /// and it is shown again, or once the page has grown below it.
    @ParameterizedTest
    @CsvSource({"0,THE_END", "1,THE_END", "2,THE_END", "3,THE_END", "4,THE_END", "5,THE_END", "6,THE_END", "8,THE_END",
        "10,THE_END", "11,THE_END", "12,THE_END", "16,THE_END", "0,THE_END_AGAIN", "1,THE_END_AGAIN",
        "2,THE_END_AGAIN", "3,THE_END_AGAIN", "4,THE_END_AGAIN", "5,THE_END_AGAIN", "6,THE_END_AGAIN",
        "8,THE_END_AGAIN", "10,THE_END_AGAIN", "11,THE_END_AGAIN", "12,THE_END_AGAIN", "16,THE_END_AGAIN",
        "0,THE_END_GROWN", "1,THE_END_GROWN", "2,THE_END_GROWN", "4,THE_END_GROWN"})
    void aScrollToTheTopInTwoTurnsWhileTheSidesLevelStartsFromTheTop(final int events, final TurnedFrom start)
            throws Exception {
        final WheelTwice w = turnedAsTheEndIsReadAgain(0, start, -10, events, -1_000, 5);
        assertThat(w.first).as("part of the way to the top").isBetween(100, w.from - 100);
        assertThat(w.last).as("the way down from the top").isBetween(100, w.from - 100);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.last);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.last);
    }

    /// The same with `lost` blocks that only HEAD has: the two pages, each without its gaps, end at different places,
    /// and the first turn begins at the end of HEAD's.
    @ParameterizedTest
    @CsvSource({"10,0,THE_END", "10,0,THE_END_GROWN", "10,1,THE_END_GROWN", "10,4,THE_END_GROWN", "20,0,THE_END",
        "20,0,THE_END_GROWN", "20,2,THE_END_GROWN"})
    void aScrollToTheTopFromTheEndOfTheSideWithBlocksOfItsOwnStartsFromTheTop(final int lost, final int events,
                                                                              final TurnedFrom start)
            throws Exception {
        final WheelTwice w = turnedAsTheEndIsReadAgain(lost, start, -10, events, -1_000, 5);
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.last);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.last);
    }

    /// One small turn of the wheel up, made where the caret's scroll has taken the view for a moment, a few pixels from
    /// the top: it reaches the top, but the reader scrolled those few pixels from the end, and both sides end there.
    @Test
    void aTurnUpToTheTopFromWhereTheCaretTookTheViewIsCountedFromThePlace() throws Exception {
        final WheelTwice w = turnedAsTheEndIsReadAgain(0, TurnedFrom.THE_CARET, -1, 0);
        assertThat(w.from).as("where the caret's scroll took the view").isBetween(1, 99);
        assertThat(w.first).as("the turn reached the top").isZero();
        assertThat(place(w.editor, 0)).as("HEAD's side").isEqualTo(w.place - w.from);
        assertThat(place(w.editor, 1)).as("the working tree's side").isEqualTo(w.place - w.from);
    }

    /// The new pages of a file read again arrive while HEAD's page, drawn again at a new width, is at its caret and
    /// not yet back: the sides keep the reader's place, not the caret's.
    @Test
    void sidesReadAgainWhileAPageIsAtItsCaretKeepTheReadersPlace() throws Exception {
        final String tail = paragraphs(80) + "![p](p.png)\n\n";
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        scroll(e, 0, 200);
        final PagesHeld queue = new PagesHeld(e, 200);
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> x.show(texts("README.md", RepoStatus.Kind.MODIFIED, "One.\n\n" + tail,
                    "One.\n\nAdded.\n\n" + tail + "Tail.\n"), true));
            Await.until("the new pages shown", () -> is(e, _ -> queue.shownAt >= 0));
            levelled(e);
        } finally {
            queue.done();
        }
        assertThat(queue.shownAt).as("where the view was as the new pages arrived").isLessThan(100);
        assertThat(place(e, 0)).as("HEAD's side").isEqualTo(200);
        assertThat(place(e, 1)).as("the working tree's side").isEqualTo(200);
    }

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

    /// A file is read again while the reader is at 200, and a link takes one side to a heading after any event of what
    /// follows, from the one that shows the new pages to well past the last levelling: both sides end with the heading
    /// at the top, whether gaps are to be opened for a block one side added (5 lines) or the pages are level as they
    /// come, and whether or not the levelling a change of size asks for comes `resized` events after the link, as it
    /// does on a slow machine (-1: only once all is level). The link is clicked or followed by key, `by`, also right
    /// after a key that scrolls.
    @ParameterizedTest
    @CsvSource({"0,5,-1,CLICK", "1,5,-1,CLICK", "0,0,-1,CLICK", "1,0,-1,CLICK", "0,5,0,CLICK", "0,5,5,CLICK",
            "0,0,3,CLICK", "1,0,3,CLICK", "0,5,0,KEY", "0,5,5,KEY", "0,0,3,KEY", "0,5,0,KEY_AFTER_PAGE_DOWN",
            "0,5,5,KEY_AFTER_PAGE_DOWN", "1,0,3,KEY_AFTER_PAGE_DOWN", "0,5,0,KEY_AFTER_DOWN", "0,5,5,KEY_AFTER_DOWN"})
    void aHeadingsLinkFollowedWhileTheSidesReadAgainLevelEndsAtTheHeading(final int linked, final int added,
                                                                          final int resized, final FollowedBy by)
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

    /// A line too long to compare is pasted and the sides are shown rendered: they never level, and scroll by the share
    /// of their length, so that the end of one shows with the end of the other.
    @Test
    void sidesThatCannotBeComparedScrollByTheShareOfTheirLength() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, paragraphs(30), paragraphs(90)));
        sized(e);
        run(e, x -> x.diff().right().append("word ".repeat(2_100) + "\n"));
        await().atMost(Duration.ofSeconds(10)).until(() -> str(e, ChangeEditor::countShown).contains("not compared"));
        run(e, ChangeEditor::toggleRendered);
        pagesShown(e);
        // a page's first layout brings its bar, which narrows the page: where the font then wraps the long line into
        // more rows, the page is as long as they are only from the next layout on
        Await.until("the pages as long as their text at the width beside their bars", () -> is(e, x -> {
            layOut(x.component());
            return x.sides().stream().allMatch(side -> side.scroll().getVerticalScrollBar().isVisible()
                    && side.pane().getHeight() == height(side));
        }));
        levelled(e);
        final int headEnd = on(e, x -> endOf(x, 0));
        final int treeEnd = on(e, x -> endOf(x, 1));
        assertThat(treeEnd).as("the tree's page, much the longer").isGreaterThan(2 * headEnd);
        scroll(e, 0, headEnd);
        assertThat(place(e, 1)).as("the tree's side, HEAD's at its end").isCloseTo(treeEnd, within(LEVEL));
        scroll(e, 1, treeEnd / 2);
        assertThat(place(e, 0)).as("HEAD's side, the tree's at half").isCloseTo(headEnd / 2, within(LEVEL));
        run(e, ChangeEditor::unmount);
    }

    /// Another file shows from its top, and a scroll made once the caret's scroll has taken the view there is kept,
    /// though the top is shown again after it.
    @Test
    void aScrollMadeAsAnotherFileShowsStartsFromItsTop() throws Exception {
        final WheelOnceShown w = wheeledOnceShown("OTHER.md", "Added.\n\n", paragraphs(80), true,
                ChangeEditorTest::wheeled, _ -> { });
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the top plus the scroll").isEqualTo(w.to - w.from);
    }

    /// Another file shows, and its page is drawn again at a new width while the view is still at the last file's place:
    /// the redraw does not keep that place, and both sides end at the top plus the reader's scroll.
    @Test
    void anotherFileDrawnAgainAtANewWidthDoesNotKeepTheLastFilesPlace() throws Exception {
        final AtomicBoolean drawn = new AtomicBoolean();
        final WheelOnceShown w = wheeledOnceShown("OTHER.md", "Added.\n\n".repeat(30),
                paragraphs(80) + "![p](p.png)\n\n", false, ChangeEditorTest::wheeled,
                x -> drawn.set(drawnAtANewWidth(x.component(), x.sides().get(0).pane())));
        assertThat(drawn).as("the page was drawn again").isTrue();
        assertThat(w.from).as("the last file's place, as the texts were shown").isEqualTo(200);
        assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(w.head).as("the top plus the scroll").isEqualTo(w.to - w.from);
        assertThat(w.tree).as("the other side, level with the side scrolled").isEqualTo(w.head);
    }

    /// The same scroll, with a picture of HEAD's page put in place before the place is shown again: the view still ends
    /// at the place plus the scroll. The thread that reads pictures is held until then, so the picture cannot arrive
    /// sooner.
    @Test
    void aScrollMadeAsAPictureArrivesStartsFromThePlace() throws Exception {
        final Path picture = root.resolve("p.png");
        final Path first = root.resolve("first.png");
        for (final Path file : List.of(picture, first)) {
            ImageIO.write(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB), "png", file.toFile());
        }
        final CountDownLatch wheelTurned = new CountDownLatch(1);
        final CountDownLatch read = new CountDownLatch(1);
        final AtomicBoolean arrived = new AtomicBoolean();
        LocalImages.install(null);
        try {
            LocalImages.current().picture(first, () -> awaited(wheelTurned));
            final WheelOnceShown w = wheeledOnceShown(paragraphs(80) + "![p](p.png)\n\n", true,
                    ChangeEditorTest::wheeled, x -> {
                        // told behind the page, which has waited since it was rendered
                        LocalImages.current().picture(picture, read::countDown);
                        wheelTurned.countDown();
                        arrived.set(awaited(read) && x.sides().get(0).pane().flushArrivals());
                    });
            assertThat(arrived).as("the picture arrived and was put in place").isTrue();
            assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
            assertThat(w.to - w.from).as("the wheel scrolled down the page").isGreaterThan(100);
            assertThat(w.head).as("the place plus the scroll").isEqualTo(200 + w.to - w.from);
        } finally {
            wheelTurned.countDown();
            LocalImages.install(null);
        }
    }

    /// A thumb dragged once the caret's scroll has taken the view to the top puts the view where it was dragged: a
    /// drag places the view, so it is not a step taken from the place.
    @Test
    void aThumbDraggedAfterTheCaretsScrollStaysWhereItWasDragged() throws Exception {
        final WheelOnceShown w = wheeledOnceShown(true, ChangeEditorTest::dragged);
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to - w.from).as("the drag moved the view down the page").isGreaterThan(100);
        assertThat(w.head).as("where the thumb was dragged").isEqualTo(w.to);
    }

    /// A middle press on the thumb once the caret's scroll has taken the view to the top moves nothing, and the place
    /// is kept: the press sets the bar adjusting, which is not a move.
    @Test
    void aMiddlePressThatMovesNothingAfterTheCaretsScrollKeepsThePlace() throws Exception {
        final WheelOnceShown w = wheeledOnceShown(true, ChangeEditorTest::middlePressed);
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.to).as("the press moved nothing").isEqualTo(w.from);
        assertThat(w.head).as("the place").isEqualTo(200);
    }

    /// A page down by a key other than Page Down, one the page binds to it as macOS does Ctrl+V, is counted with the
    /// scroll by wheel or key before it: the view ends at the place plus both.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPageDownByABoundKeyIsCountedWithTheScrollBeforeIt(final boolean afterAKey) throws Exception {
        final WheelOnceShown w = wheeledOnceShown(true, scroll -> {
            final int first = afterAKey
                    ? acted(scroll, KeyEvent.VK_PAGE_DOWN, 0, DefaultEditorKit.pageDownAction) : wheeled(scroll);
            bind(scroll, KeyEvent.VK_V, InputEvent.CTRL_DOWN_MASK, DefaultEditorKit.pageDownAction);
            final int second = acted(scroll, KeyEvent.VK_V, InputEvent.CTRL_DOWN_MASK,
                    DefaultEditorKit.pageDownAction);
            assertThat(second - first).as("the bound key scrolled down the page").isGreaterThan(100);
            return second;
        });
        assertThat(w.from).as("where the caret's scroll took the view").isLessThan(100);
        assertThat(w.head).as("the place plus both scrolls").isEqualTo(200 + w.to - w.from);
    }

    /// A key that scrolls the page, by itself or by what the page binds it to, pressed while the sides rendered again
    /// still level, is the reader's scroll and keeps the place the view is at; a copy or a space moves nothing, and the
    /// view goes back to the top.
    @Test
    void onlyAKeyThatMovesThePageKeepsItsPlaceWhileTheSidesLevel() throws Exception {
        final String tail = paragraphs(30);
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        assertThat(movedWhileLevelling(e, pressed(KeyEvent.VK_C, InputEvent.META_DOWN_MASK)))
                .as("a copy: the view put back").isZero();
        assertThat(movedWhileLevelling(e, pressed(KeyEvent.VK_SPACE, 0))).as("a space: the view put back").isZero();
        assertThat(movedWhileLevelling(e, pressed(KeyEvent.VK_PAGE_DOWN, 0))).as("a page down: where the view was")
                .isEqualTo(300);
        assertThat(movedWhileLevelling(e, side -> {
            bind(side.scroll(), KeyEvent.VK_N, InputEvent.CTRL_DOWN_MASK, DefaultEditorKit.downAction);
            pressed(KeyEvent.VK_N, InputEvent.CTRL_DOWN_MASK).accept(side);
        })).as("a key bound to the caret's step down: where the view was").isEqualTo(300);
    }

    /// A press on the bar while the sides rendered again still level is the reader's scroll and keeps its place.
    @Test
    void aPressOnTheBarWhileTheSidesLevelKeepsItsPlace() throws Exception {
        final String tail = paragraphs(30);
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        final Consumer<RenderedMarkdown> pressOnBar = side -> {
            final JScrollBar bar = side.scroll().getVerticalScrollBar();
            for (final int id : new int[] {MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED}) {
                bar.dispatchEvent(new MouseEvent(bar, id, System.currentTimeMillis(), InputEvent.BUTTON1_DOWN_MASK,
                        bar.getWidth() / 2, bar.getHeight() - 4, 1, false, MouseEvent.BUTTON1));
            }
        };
        assertThat(movedWhileLevelling(e, pressOnBar)).as("where the bar and the view were left").isEqualTo(300);
    }

    /// A scroll lands on the other side where the blocks both keep say: at a block, on that block; between two, the
    /// same share of the way; past the last, up to the other side's end.
    @Test
    void aScrollFallsBetweenTheBlocksBothKeep() {
        final int[] here = {100, 200};
        final int[] there = {100, 300};
        assertThat(ChangeEditor.across(here, there, 100, 400, 400)).isEqualTo(100);
        assertThat(ChangeEditor.across(here, there, 150, 400, 400)).isEqualTo(200);
        assertThat(ChangeEditor.across(here, there, 200, 400, 400)).isEqualTo(300);
        assertThat(ChangeEditor.across(here, there, 300, 400, 400)).isEqualTo(350);
        assertThat(ChangeEditor.across(here, there, 400, 400, 400)).isEqualTo(400);
    }

    /// With no block to go by the scroll is the same share of the length; a side with nothing to scroll stays at its
    /// top; a block past what either side can scroll to is passed over.
    @Test
    void aScrollWithNoBlockToGoByIsAShareOfTheLength() {
        final int[] none = {};
        assertThat(ChangeEditor.across(none, none, 50, 100, 300)).isEqualTo(150);
        assertThat(ChangeEditor.across(none, none, 0, 0, 300)).isZero();
        assertThat(ChangeEditor.across(new int[] {500}, new int[] {20}, 50, 100, 300)).isEqualTo(150);
    }

    /// Sides rendered before they had a size, as in a window not yet laid out, level once they have one.
    @Test
    void sidesRenderedBeforeTheyHadASizeLevelOnceTheyHaveOne() throws Exception {
        final String tail = paragraphs(20);
        final ChangeEditor e = editor();
        shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, "One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail));
        run(e, ChangeEditor::toggleRendered);
        sized(e);
        assertLevel(e, "Paragraph 10.");
    }

    /// The header leaves the path to the window's title, and keeps the file's state, what it was renamed from and its
    /// root.
    @Test
    void theHeaderSaysWhatTheWindowsTitleLacks() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("docs/README.md", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(str(e, ChangeEditor::titleShown)).doesNotContain("README.md")
                .contains(RepoChanges.describe(RepoStatus.Kind.MODIFIED)).contains(Labels.shortPath(root.toString()));

        final RepoStatus.FileChange moved = new RepoStatus.FileChange("new.md", "old.md", RepoStatus.Kind.RENAMED);
        shown(e, new ChangeTexts(root.toString(), moved, "a\n", "b\n", ""));
        assertThat(str(e, ChangeEditor::titleShown)).doesNotContain("new.md").contains("from old.md");
    }

    /// With the comparison on screen, a theme chosen shades both the texts and the rendered sides in its colours; once
    /// unmounted, it no longer hears the theme.
    @Test
    void aThemeChosenShadesTheComparisonShownAgain() throws Exception {
        SwingUtilities.invokeAndWait(() -> Theme.choose(Ground.GRAPHITE, Tint.TREASURE));
        try {
            final ChangeEditor e = editor();
            shown(e, texts("README.md", RepoStatus.Kind.MODIFIED, "one old word\n", "one new word\n"));
            run(e, ChangeEditor::toggleRendered);
            pagesShown(e);
            final String darkLine = Theme.hex(Theme.content().removed);
            SwingUtilities.invokeAndWait(() -> Theme.choose(Ground.FOG, Tint.SLATE_INK));
            final String lightLine = Theme.hex(Theme.content().removed);
            assertThat(lightLine).as("the two themes shade differently").isNotEqualToIgnoringCase(darkLine);
            // a page shown takes the theme once rendered in it off the event thread, which no page asked for awaits
            Await.until("the rendered side drawn again", () -> !is(e,
                    x -> x.sides().get(0).pane().getText().toLowerCase(Locale.ROOT)
                            .contains(darkLine.toLowerCase(Locale.ROOT))));
            assertThat(str(e, x -> x.sides().get(0).pane().getText())).as("the rendered side, in the theme chosen")
                    .containsIgnoringCase(lightLine).doesNotContainIgnoringCase(darkLine);
            assertThat(on(e, ChangeEditorTest::wordShades)).as("the text's words, in the theme chosen")
                    .contains(Theme.content().removedWord.getRGB());

            run(e, ChangeEditor::unmount);
            SwingUtilities.invokeAndWait(() -> Theme.choose(Ground.GRAPHITE, Tint.TREASURE));
            // a page still hearing the theme would be rendered by an errand, which queues it for the event thread as
            // it ends: once the errands have ended, the page is read behind it
            UiErrands.closeAll();
            assertThat(str(e, x -> x.sides().get(0).pane().getText())).as("unmounted: left as it was")
                    .containsIgnoringCase(lightLine);
        } finally {
            SwingUtilities.invokeAndWait(() -> Theme.choose(Ground.GRAPHITE, Tint.TREASURE));
        }
    }

    /// A theme chosen renders each side once, though a side in a window hears it from the theme and from the
    /// comparison: the reads of a side's folder, which a render makes for each picture, are those of one render.
    @Test
    void aThemeChosenRendersEachSideOnce() throws Exception {
        SwingUtilities.invokeAndWait(() -> Theme.choose(Ground.GRAPHITE, Tint.TREASURE));
        final ChangeEditor e = rendered("One.\n", "Two.\n");
        try {
            final List<AtomicInteger> reads = List.of(new AtomicInteger(), new AtomicInteger());
            final List<MarkdownPage> pages = reads.stream().map(r -> MarkdownPage.render("![a](a.png)\n",
                    counted(root, r), MarkdownHtml.Marks.NONE, MarkdownHtml.Anchors.NONE)).toList();
            final int once = reads.getFirst().get();
            assertThat(once).as("the reads of one render").isPositive();
            run(e, x -> {
                for (int side = 0; side < 2; side++) {
                    final HtmlPane pane = x.sides().get(side).pane();
                    pane.addNotify();
                    pane.showPage(pages.get(side));
                    reads.get(side).set(0);
                }
                Theme.choose(Ground.FOG, Tint.SLATE_INK);
            });
            // returns once the renders have ended
            UiErrands.closeAll();
            assertThat(reads).extracting(AtomicInteger::get).as("each side's reads").containsExactly(once, once);
        } finally {
            run(e, x -> {
                x.unmount();
                x.sides().forEach(side -> side.pane().removeNotify());
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
            });
        }
    }

    /// An edit is written without asking within a second, the status goes from edited to saved, and the modified
    /// callback reports true then false.
    @Test
    void editsAreWrittenWithinASecondAndTheWorkingTreesSideSaysSo() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        final List<Boolean> modified = new CopyOnWriteArrayList<>();
        run(e, x -> x.onModified(modified::add));
        run(e, x -> x.diff().right().insert("x", 0));
        assertThat(str(e, ChangeEditor::status)).isEqualTo("● edited");
        await().atMost(Duration.ofSeconds(3)).until(() -> written.size() == 1);
        assertThat(written.getFirst().getValue()).as("written without asking").isEqualTo("xb\n");
        await().atMost(Duration.ofSeconds(3)).until(() -> str(e, ChangeEditor::status).equals("✓ saved"));
        assertThat(modified).as("modified while edited, not once written").containsSubsequence(true, false);
        assertThat(is(e, ChangeEditor::edited)).isFalse();
    }

    /// A failed write shows "not saved", posts an error notice whose subject opens the log, keeps the file edited and
    /// retries until the write succeeds.
    @Test
    void aWriteThatFailsSaysSoAndIsTriedAgain() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        failing.set("disk full");
        run(e, x -> x.diff().right().insert("x", 0));
        run(e, ChangeEditor::save);
        assertThat(str(e, ChangeEditor::status)).isEqualTo("✗ not saved");
        assertThat(sent).singleElement().isInstanceOfSatisfying(Intent.Notify.class, n -> {
            assertThat(n.level()).isEqualTo(Notice.Level.ERROR);
            assertThat(n.text()).isEqualTo("Cannot save A.java: disk full");
            assertThat(n.subject()).as("its click opens the log at the entry").startsWith("log:");
        });
        assertThat(is(e, ChangeEditor::edited)).as("tried again at the next second").isTrue();
        failing.set(null);
        await().atMost(Duration.ofSeconds(3)).until(() -> str(e, ChangeEditor::status).equals("✓ saved"));
    }

    /// The window moves to another file while the edits of the one it showed cannot be written: the write is tried
    /// again every second until it succeeds, and the file shown again meanwhile shows the edits, still to be written.
    @Test
    void anEditWhoseWriteFailsAsTheWindowMovesOnIsTriedAgainAndShownOnComingBack() throws Exception {
        final ChangeEditor e = editor();
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        run(e, x -> x.diff().right().insert("x", 0));
        failing.set("disk full");
        shown(e, texts("B.java", RepoStatus.Kind.MODIFIED, "c\n", "d\n"));
        assertThat(written).extracting(w -> w.getKey().getFileName().toString()).containsExactly("A.java");
        await().atMost(Duration.ofSeconds(5)).until(() -> writesOf("A.java") >= 2);
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(right(e)).as("A's edits, not its text on disk").isEqualTo("xb\n");
        assertThat(is(e, ChangeEditor::edited)).isTrue();
        assertThat(str(e, ChangeEditor::status)).isEqualTo("✗ not saved");
        failing.set(null);
        await().atMost(Duration.ofSeconds(3)).until(() -> str(e, ChangeEditor::status).equals("✓ saved"));
        assertThat(written.getLast()).isEqualTo(Map.entry(root.resolve("A.java"), "xb\n"));
        final long writes = written.size();
        // twice the pause before an edit is written: a write still due would come within it
        Thread.sleep(ChangeEditor.AUTOSAVE_MILLIS * 2L);
        assertThat(written).as("nothing left to write once written").hasSize((int) writes);
        run(e, ChangeEditor::unmount);
    }

    /// `dir`, each call of which is counted in `calls`.
    private static Path counted(final Path dir, final AtomicInteger calls) {
        return (Path) Proxy.newProxyInstance(ChangeEditorTest.class.getClassLoader(), new Class<?>[]{Path.class},
                (_, method, args) -> {
                    calls.incrementAndGet();
                    try {
                        return method.invoke(dir, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /// Whether `latch` opened within 10 seconds, for a thread that cannot throw.
    private static boolean awaited(final CountDownLatch latch) {
        try {
            return latch.await(10, TimeUnit.SECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Draws `page`, a side of the editor `whole`, again at a new width, now, in the event under way; false when no
    /// redraw waited.
    private static boolean drawnAtANewWidth(final Container whole, final HtmlPane page) {
        whole.setSize(900, 400);
        layOut(whole);
        // heard now: the event the new size posts would come behind the place
        page.dispatchEvent(new ComponentEvent(page, ComponentEvent.COMPONENT_RESIZED));
        return page.flushResize();
    }

    private static <T> T on(final ChangeEditor e, final Function<ChangeEditor, T> f) throws Exception {
        final AtomicReference<T> out = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> out.set(f.apply(e)));
        return out.get();
    }

    private static boolean is(final ChangeEditor e, final Predicate<ChangeEditor> p) throws Exception {
        return on(e, p::test);
    }

    private static String str(final ChangeEditor e, final Function<ChangeEditor, String> f) throws Exception {
        return on(e, f);
    }

    private static void run(final ChangeEditor e, final Consumer<ChangeEditor> f) throws Exception {
        SwingUtilities.invokeAndWait(() -> f.accept(e));
    }

    /** Shows {@code t} and waits until its comparison is on screen. */
    private static void shown(final ChangeEditor e, final ChangeTexts t) throws Exception {
        run(e, x -> x.show(t, false));
        await().atMost(Duration.ofSeconds(10)).until(() -> on(e, x -> !x.countShown().startsWith("comparing")));
    }

    private static String right(final ChangeEditor e) throws Exception {
        return on(e, x -> x.diff().right().getText());
    }

    /// Presses and releases the middle button on the thumb of the vertical bar of {@code scroll}, whose look is
    /// [Thumbed]; where its view is then.
    private static int middlePressed(final JScrollPane scroll) {
        final JScrollBar bar = scroll.getVerticalScrollBar();
        final Rectangle thumb = ((Thumbed) bar.getUI()).thumb();
        final int x = thumb.x + thumb.width / 2;
        final int y = thumb.y + thumb.height / 2;
        bar.dispatchEvent(new MouseEvent(bar, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON2_DOWN_MASK, x, y, 1,
                false, MouseEvent.BUTTON2));
        bar.dispatchEvent(new MouseEvent(bar, MouseEvent.MOUSE_RELEASED, 0L, 0, x, y, 1, false, MouseEvent.BUTTON2));
        return bar.getValue();
    }

    /// Drags the thumb of the vertical bar of {@code scroll}, whose look is [Thumbed], 60 px down; where its view is
    /// then.
    private static int dragged(final JScrollPane scroll) {
        final JScrollBar bar = scroll.getVerticalScrollBar();
        final Rectangle thumb = ((Thumbed) bar.getUI()).thumb();
        final int x = thumb.x + thumb.width / 2;
        final int y = thumb.y + thumb.height / 2;
        bar.dispatchEvent(new MouseEvent(bar, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK, x, y, 1,
                false, MouseEvent.BUTTON1));
        bar.dispatchEvent(new MouseEvent(bar, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK, x, y + 60, 1,
                false, MouseEvent.BUTTON1));
        bar.dispatchEvent(new MouseEvent(bar, MouseEvent.MOUSE_RELEASED, 0L, 0, x, y + 60, 1, false,
                MouseEvent.BUTTON1));
        return bar.getValue();
    }

    /// Runs {@code task} on the event thread behind {@code events} events posted one after another, each when the one
    /// before it runs.
    private static void later(final int events, final Runnable task) {
        SwingUtilities.invokeLater(events == 0 ? task : () -> later(events - 1, task));
    }

    /// Turns the wheel down on {@code scroll}; where its view is then.
    private static int wheeled(final JScrollPane scroll) {
        return wheeled(scroll, 5);
    }

    /// Turns the wheel by `turns` on `scroll`, down when positive; where its view is then.
    private static int wheeled(final JScrollPane scroll, final int turns) {
        scroll.dispatchEvent(new MouseWheelEvent(scroll, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, 10, 10,
                0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, turns));
        return scroll.getVerticalScrollBar().getValue();
    }

    /// The key pressed on a side's page, heard by its key listeners straight away: with no window there is no focus
    /// owner, and a key dispatched to the page reaches none of them.
    private static Consumer<RenderedMarkdown> pressed(final int key, final int modifiers) {
        return side -> heard(side.pane(), key, modifiers);
    }

    /// Tells the key listeners of {@code page} that {@code key} was pressed.
    private static void heard(final Component page, final int key, final int modifiers) {
        final KeyEvent pressed = new KeyEvent(page, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, key,
                KeyEvent.CHAR_UNDEFINED);
        for (final KeyListener l : page.getKeyListeners()) {
            l.keyPressed(pressed);
        }
    }

    /// Binds {@code key} to {@code action} on the page in {@code scroll}, whatever the platform binds it to.
    private static void bind(final JScrollPane scroll, final int key, final int modifiers, final String action) {
        ((JComponent) scroll.getViewport().getView()).getInputMap().put(KeyStroke.getKeyStroke(key, modifiers), action);
    }

    /// Presses {@code key} on the page in {@code scroll} and does the page's {@code action} in that event; where its
    /// view is then.
    private static int acted(final JScrollPane scroll, final int key, final int modifiers, final String action) {
        final JComponent page = (JComponent) scroll.getViewport().getView();
        asKey(key, modifiers, () -> {
            heard(page, key, modifiers);
            page.getActionMap().get(action).actionPerformed(new ActionEvent(page, 0, ""));
        });
        return scroll.getVerticalScrollBar().getValue();
    }

    /// Renders the sides again, does {@code input} on the head side in the event after and moves its view to 300
    /// there, inside a dispatched input event as the reader's scroll is, so the page tells it from its own moves
    /// whatever the levelling has queued by then; the head side's place once levelled. That event comes ahead of the
    /// one that first shows the place: on a slow machine a levelling a change of size asked for, queued ahead of the
    /// render's own, is over right after that one, and an input later still would find nothing left to put back.
    private static int movedWhileLevelling(final ChangeEditor e, final Consumer<RenderedMarkdown> input)
            throws Exception {
        run(e, x -> {
            x.toggleRendered();
            x.toggleRendered();
            oncePagesShow(x, -1, () -> asInput(() -> {
                final RenderedMarkdown head = x.sides().get(0);
                input.accept(head);
                head.scroll().getVerticalScrollBar().setValue(300);
            }));
        });
        pagesShown(e);
        levelled(e);
        return on(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().getValue());
    }

    /// Runs {@code move} while a mouse click is dispatched, as the reader's input runs: the click's component is
    /// nowhere on the screen and does nothing else.
    private static void asInput(final Runnable move) {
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
    private static void asKey(final int key, final int modifiers, final Runnable move) {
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
    private static void scrolledByKey(final RenderedMarkdown side, final int key) {
        asKey(key, 0, () -> {
            pressed(key, 0).accept(side);
            final JScrollBar bar = side.scroll().getVerticalScrollBar();
            bar.setValue(bar.getValue() + 100);
        });
    }

    /// Waits until the pages asked for show: they are rendered off the event thread.
    private static void pagesShown(final ChangeEditor e) {
        Await.until("the rendered pages", () -> !is(e, ChangeEditor::pagesAwaited));
    }

    /// Runs `input` as [#later] does, counted from the event queued right after the next pages show, as a reader's
    /// input behind the render is; -1 for that event itself, which comes ahead of the one that shows the place.
    private static void oncePagesShow(final ChangeEditor x, final int events, final Runnable input) {
        final Document tree = x.sides().get(1).pane().getDocument();
        tree.addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent shown) {
                tree.removeDocumentListener(this);
                later(events + 1, input);
            }

            @Override
            public void removeUpdate(final DocumentEvent emptied) {
                // the page before goes first
            }

            @Override
            public void changedUpdate(final DocumentEvent styled) {
                // attributes only
            }
        });
    }

    private static void sized(final ChangeEditor e) throws Exception {
        run(e, x -> {
            x.component().setSize(1000, 400);
            layOut(x.component());
        });
    }

    private static void layOut(final Container c) {
        c.doLayout();
        for (final Component child : c.getComponents()) {
            if (child instanceof Container inner) {
                layOut(inner);
            }
        }
    }

    private static String paragraphs(final int count) {
        return IntStream.range(0, count).mapToObj(i -> "Paragraph " + i + ".\n\n").collect(Collectors.joining());
    }

    /// Scrolls side {@code side}, 0 for HEAD's, to {@code y}, and waits for what was queued behind the scroll.
    private static void scroll(final ChangeEditor e, final int side, final int y) throws Exception {
        run(e, x -> layOut(x.component()));
        run(e, x -> x.sides().get(side).scroll().getVerticalScrollBar().setValue(y));
        run(e, _ -> { });
    }

    /// Where the view of side `side`, 0 for HEAD's, is down its page.
    private static int place(final ChangeEditor e, final int side) throws Exception {
        return on(e, x -> valueOf(x, side));
    }

    /// As [#place], on the event thread.
    private static int valueOf(final ChangeEditor x, final int side) {
        return x.sides().get(side).scroll().getVerticalScrollBar().getValue();
    }

    /// The furthest down side `side`, 0 for HEAD's, scrolls.
    private static int end(final ChangeEditor e, final int side) throws Exception {
        return on(e, x -> endOf(x, side));
    }

    /// As [#end], on the event thread.
    private static int endOf(final ChangeEditor x, final int side) {
        final JScrollBar bar = x.sides().get(side).scroll().getVerticalScrollBar();
        return bar.getMaximum() - bar.getVisibleAmount();
    }

    /// Waits out the levelling under way, the view put back where it wants: each event queued here runs after the pass
    /// queued before it, so every queued event moves the levelling on by a pass at least, whatever the machine's speed.
    private static void levelled(final ChangeEditor e) throws Exception {
        for (int i = 0; i < LEVELLING_EVENTS; i++) {
            run(e, _ -> { });
        }
    }

    /// Asserts {@code text} sits at the same height on the screen on both sides, in at most 3 seconds.
    private static void assertLevel(final ChangeEditor e, final String text) {
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            run(e, x -> layOut(x.component()));
            final int head = on(e, x -> onScreen(x.sides().get(0), text));
            final int tree = on(e, x -> onScreen(x.sides().get(1), text));
            assertThat(head).as(text).isCloseTo(tree, within(LEVEL));
        });
    }

    /// The height of {@code text}'s first appearance, from the top of the view.
    private static int onScreen(final RenderedMarkdown side, final String text) {
        try {
            final Document d = side.pane().getDocument();
            final int at = d.getText(0, d.getLength()).indexOf(text);
            assertThat(at).as(text + " on the page").isNotNegative();
            return (int) side.pane().modelToView2D(at).getY() - side.scroll().getViewport().getViewPosition().y;
        } catch (final BadLocationException ex) {
            throw new AssertionError(ex);
        }
    }

    private static int height(final RenderedMarkdown side) {
        return side.pane().getPreferredSize().height;
    }

    /// The colours of the words shaded on HEAD's text.
    private static List<Integer> wordShades(final ChangeEditor e) {
        return Arrays.stream(e.diff().left().getHighlighter().getHighlights()).map(Highlighter.Highlight::getPainter)
                .filter(DefaultHighlighter.DefaultHighlightPainter.class::isInstance)
                .map(p -> ((DefaultHighlighter.DefaultHighlightPainter) p).getColor().getRGB()).toList();
    }

    private ChangeEditor editor() throws Exception {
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
    private ChangeEditor editor(final List<CompletableFuture<String>> answers) throws Exception {
        final AtomicInteger next = new AtomicInteger();
        return on(null, _ -> new ChangeEditor(sent::add, (file, text) -> {
            written.add(Map.entry(file, text));
            final int i = next.getAndIncrement();
            return i < answers.size() ? answers.get(i) : CompletableFuture.completedFuture(null);
        }, (_, _, _, _) -> answer.get()));
    }

    /** Edits and saves A.java twice, then shows B.java, both writes still unanswered. */
    private ChangeEditor savedTwiceThenLeft(final List<CompletableFuture<String>> answers) throws Exception {
        final ChangeEditor e = editor(answers);
        shown(e, texts("A.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        run(e, x -> x.diff().right().insert("one-", 0));
        run(e, ChangeEditor::save);
        run(e, x -> x.diff().right().insert("two-", 0));
        run(e, ChangeEditor::save);
        shown(e, texts("B.java", RepoStatus.Kind.MODIFIED, "a\n", "b\n"));
        assertThat(textsOf("A.java")).containsExactly("one-b\n", "two-one-b\n");
        return e;
    }

    /** The texts written of {@code name}, in the order the writes began. */
    private List<String> textsOf(final String name) {
        return written.stream().filter(w -> w.getKey().getFileName().toString().equals(name)).map(Map.Entry::getValue)
                .toList();
    }

    private ChangeTexts texts(final String path, final RepoStatus.Kind kind, final String before, final String after) {
        return new ChangeTexts(root.toString(), new RepoStatus.FileChange(path, "", kind), before, after, "");
    }

    /// As [#wheeledOnceShown(String, boolean, ToIntFunction, Consumer)], on paragraphs alone and nothing done in the
    /// event after.
    private WheelOnceShown wheeledOnceShown(final boolean afterTheCaret, final ToIntFunction<JScrollPane> reader)
            throws Exception {
        return wheeledOnceShown(paragraphs(80), afterTheCaret, reader, _ -> { });
    }

    /// As [#wheeledOnceShown(String, String, String, boolean, ToIntFunction, Consumer)], the file read again and one
    /// paragraph added.
    private WheelOnceShown wheeledOnceShown(final String tail, final boolean afterTheCaret,
                                            final ToIntFunction<JScrollPane> reader,
                                            final Consumer<ChangeEditor> then) throws Exception {
        return wheeledOnceShown("README.md", "Added.\n\n", tail, afterTheCaret, reader, then);
    }

    /// Shows {@code file} after README.md, whose view is at 200: README.md itself is read again, another file starts
    /// from its top. Its long page has {@code added} on the working tree's side alone and ends with {@code tail}.
    /// HEAD's bar is in the look [Thumbed], and {@code reader} moves HEAD's view once the new texts are shown, and once
    /// the caret's scroll has moved the view off 200 too when {@code afterTheCaret}, {@code then} done in the event
    /// after; the queue, with where the two views ended once levelled.
    private WheelOnceShown wheeledOnceShown(final String file, final String added, final String tail,
                                            final boolean afterTheCaret, final ToIntFunction<JScrollPane> reader,
                                            final Consumer<ChangeEditor> then) throws Exception {
        final String before = "One.\n\n" + tail;
        final String after = "One.\n\n" + added + tail + "Tail.\n";
        final ChangeEditor e = rendered(before, "One.\n\n" + added + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        run(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().setUI(new Thumbed()));
        scroll(e, 0, 200);
        final WheelOnceShown queue = new WheelOnceShown(e, after, afterTheCaret ? 200 : -1, reader, then);
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> {
                queue.armed = true;
                x.show(texts(file, RepoStatus.Kind.MODIFIED, before, after), file.equals(x.change().path()));
            });
            await().atMost(Duration.ofSeconds(10)).until(() -> on(e, x -> x.diff().right().getText().equals(after)));
            pagesShown(e);
            levelled(e);
        } finally {
            queue.done();
        }
        queue.head = on(e, x -> x.sides().get(0).scroll().getVerticalScrollBar().getValue());
        queue.tree = on(e, x -> x.sides().get(1).scroll().getVerticalScrollBar().getValue());
        assertLevel(e, "Paragraph 20.");
        return queue;
    }

    /// As [#readAgainAtTheEnd(int, int, boolean, Consumer)], the wheel turned by each of `turns`.
    private WheelOnce readAgainAtTheEnd(final int drawn, final int turned, final boolean placed, final int... turns)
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
    private WheelOnce readAgainAtTheEnd(final int drawn, final int turned, final boolean placed,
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

    /// As [#readAgainAtTheEnd(int, int, boolean, Consumer)], the place shown again and `stroke` pressed, bound to
    /// `action` on that side; the editor asks HEAD's page what a key is bound to, so on the other side only a key it
    /// knows by its code will do.
    private WheelOnce keyedAtTheEnd(final int drawn, final int turned, final String stroke, final String action)
            throws Exception {
        final KeyStroke key = KeyStroke.getKeyStroke(stroke);
        return readAgainAtTheEnd(drawn, turned, true, scroll -> {
            bind(scroll, key.getKeyCode(), key.getModifiers(), action);
            acted(scroll, key.getKeyCode(), key.getModifiers(), action);
        });
    }

    /// Reads a file again whose sides are at their end, HEAD with `lost` blocks its working tree lacks and the tree
    /// with a long block HEAD lacks, and turns the
    /// wheel on HEAD's side by `first` from `start`, and by each of `then` `events` events later; the queue, once the
    /// sides are level.
    private WheelTwice turnedAsTheEndIsReadAgain(final int lost, final TurnedFrom start, final int first,
                                                 final int events, final int... then) throws Exception {
        final String top = "One.\n\n" + paragraphs(40);
        final String rest = paragraphs(40) + "![p](p.png)\n\n";
        final String after = top + "Added.\n\n".repeat(30) + rest;
        final String head = "One.\n\n" + "Gone.\n\n".repeat(lost) + paragraphs(40) + rest;
        final ChangeEditor e = rendered(head, after);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        run(e, x -> layOut(x.component()));
        scroll(e, 0, end(e, 0));
        final WheelTwice queue = new WheelTwice(e, after + "Tail.\n", place(e, 0), start, first, events, then);
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> x.show(texts("README.md", RepoStatus.Kind.MODIFIED, head, after + "Tail.\n"), true));
            Await.until("the wheel turned", () -> is(e, _ -> queue.done));
            levelled(e);
            levelled(e);
            run(e, x -> layOut(x.component()));
        } finally {
            queue.done();
        }
        return queue;
    }

    /// Draws the sides `drawn` again in turn, at a new width, the two sides level with their views at 900, and turns
    /// the wheel on side `turned` right after the first event that leaves `when` true: both sides end at 900 plus the
    /// scroll.
    private void scrolledInTheRedraw(final int turned, final List<Integer> drawn, final Predicate<ChangeEditor> when)
            throws Exception {
        final String tail = paragraphs(80) + "![p](p.png)\n\n";
        final ChangeEditor e = rendered("One.\n\n" + tail, "One.\n\nAdded.\n\n" + tail);
        assertLevel(e, "Paragraph 0.");
        levelled(e);
        scroll(e, turned, 900);
        assertThat(place(e, 1 - turned)).as("the other side, level").isEqualTo(900);
        final WheelOnce queue = new WheelOnce(e, turned, when);
        Toolkit.getDefaultToolkit().getSystemEventQueue().push(queue);
        try {
            run(e, x -> {
                queue.armed = true;
                for (final int side : drawn) {
                    assertThat(drawnAtANewWidth(x.component(), x.sides().get(side).pane())).as("drawn again").isTrue();
                }
            });
            levelled(e);
        } finally {
            queue.done();
        }
        assertThat(queue.by).as("the wheel scrolled down the page").isGreaterThan(100);
        assertThat(place(e, turned)).as("the side scrolled, at the place plus the scroll").isEqualTo(900 + queue.by);
        assertThat(place(e, 1 - turned)).as("the other side").isEqualTo(900 + queue.by);
    }

    /// A file shown on sides of 1000 by 400 pixels, its two sides rendered, and drawn at that size where their pages
    /// name a picture: left to its timer, that redraw would move the views at a time no test chose.
    private ChangeEditor rendered(final String before, final String after) throws Exception {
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

    private long writesOf(final String name) {
        return written.stream().filter(w -> w.getKey().getFileName().toString().equals(name)).count();
    }

    /// A scroll bar's look that tells where its thumb is, and moves the thumb to a middle press, as comando's look
    /// does.
    private static final class Thumbed extends BasicScrollBarUI {
        @Override
        public boolean getSupportsAbsolutePositioning() {
            return true;
        }

        Rectangle thumb() {
            return getThumbBounds();
        }
    }

    /// The event queue of [#wheeledOnceShown]: once armed, it moves HEAD's view by its reader right after the first
    /// event that leaves `after` shown and, when `place` is not negative, HEAD's view off `place`; it records where
    /// the view was then and where the reader took it. It then does `then`, as a timer that fires or a picture that
    /// arrives, in an event of its own ahead of those queued. Its fields are written on the event thread, and read by
    /// the test thread once `invokeAndWait` has returned behind the queue's events, which orders those reads after the
    /// writes.
    private static final class WheelOnceShown extends EventQueue {
        private final ChangeEditor editor;
        private final String after;
        private final int place;
        private final ToIntFunction<JScrollPane> reader;
        private final Consumer<ChangeEditor> then;
        private boolean armed;
        private int from = -1;
        private int to = -1;
        private int head = -1;
        private int tree = -1;

        WheelOnceShown(final ChangeEditor editor, final String after, final int place,
                       final ToIntFunction<JScrollPane> reader, final Consumer<ChangeEditor> then) {
            this.editor = editor;
            this.after = after;
            this.place = place;
            this.reader = reader;
            this.then = then;
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (!armed || !editor.diff().right().getText().equals(after) || editor.pagesAwaited()) {
                return;
            }
            final JScrollPane scroll = editor.sides().get(0).scroll();
            if (place < 0 || scroll.getVerticalScrollBar().getValue() != place) {
                armed = false;
                from = scroll.getVerticalScrollBar().getValue();
                to = reader.applyAsInt(scroll);
                super.dispatchEvent(new InvocationEvent(this, () -> then.accept(editor)));
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }
    }

    /// An event queue that, once armed, has its `reader` act on one side, by default a turn of the wheel down, right
    /// after the first event that leaves `when` true, and records where the view was and how far it moved. `place` is
    /// where the test had the view before. Its fields are read as those of [WheelOnceShown].
    private static final class WheelOnce extends EventQueue {
        private final ChangeEditor editor;
        private final int side;
        private final Consumer<JScrollPane> reader;
        private final Predicate<ChangeEditor> when;
        private boolean armed;
        private int from;
        private int by;
        private int place;

        WheelOnce(final ChangeEditor editor, final int side, final Predicate<ChangeEditor> when) {
            this(editor, side, ChangeEditorTest::wheeled, when);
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

    /// Where [WheelTwice] first turns the wheel: at the end of HEAD's page too short for the place, as soon as it is
    /// shown or once shown again after the caret's scroll, or with the page grown below it since, or where that scroll
    /// took the view.
    private enum TurnedFrom { THE_END, THE_END_AGAIN, THE_END_GROWN, THE_CARET }

    /// An event queue that lays the editor out after each event once `after` is shown, as a window does, and turns the
    /// wheel on HEAD's side by `turn` right after the first one that leaves the view at `start`, then by each of
    /// `then`, `events` later. It records where the view was, `from`, and where the `first` turn and the `last` took
    /// it. `place` is where the test had the view before. Its fields are read as those of [WheelOnceShown].
    private static final class WheelTwice extends EventQueue {
        private final ChangeEditor editor;
        private final String after;
        private final int place;
        private final TurnedFrom start;
        private final int turn;
        private final int events;
        private final int[] then;
        private boolean atCaret;
        /// How many events ran since the first turn; -1 until then.
        private int seen = -1;
        private int from;
        private int first;
        private int last;
        private boolean done;

        WheelTwice(final ChangeEditor editor, final String after, final int place, final TurnedFrom start,
                   final int turn, final int events, final int... then) {
            this.editor = editor;
            this.after = after;
            this.place = place;
            this.start = start;
            this.turn = turn;
            this.events = events;
            this.then = then;
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (done || editor.pagesAwaited() || !editor.diff().right().getText().equals(after)) {
                return;
            }
            layOut(editor.component());
            final JScrollPane scroll = editor.sides().get(0).scroll();
            if (seen < 0) {
                if (!atStart(valueOf(editor, 0))) {
                    return;
                }
                from = valueOf(editor, 0);
                first = wheeled(scroll, turn);
            }
            seen++;
            if (seen == events) {
                for (final int by : then) {
                    last = wheeled(scroll, by);
                }
                done = true;
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }

        private boolean atStart(final int value) {
            atCaret |= value < 100;
            // the place cut to the short page is far below the caret
            final boolean atEnd = value > 1_000 && value < place - 100;
            final JScrollBar bar = editor.sides().get(0).scroll().getVerticalScrollBar();
            return switch (start) {
                case THE_END -> atEnd;
                case THE_END_AGAIN -> atEnd && atCaret;
                case THE_END_GROWN -> atEnd && value < bar.getMaximum() - bar.getVisibleAmount();
                case THE_CARET -> atCaret;
            };
        }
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

    /// How the reader follows a link: by a click, by key, or by key right after a key that scrolls the page.
    private enum FollowedBy { CLICK, KEY, KEY_AFTER_PAGE_DOWN, KEY_AFTER_DOWN }

    /// An event queue that, once armed, takes one side to the heading Target, as the reader's link does, `events` after
    /// the first one that leaves `when` true, and `resized` events later, unless negative, levels the sides as the
    /// timer of a change of size does. Its fields are written on the event thread and read there, but for `found`,
    /// read on the test thread after a round trip through the event thread.
    private static final class LinkedAfter extends EventQueue {
        private final ChangeEditor editor;
        private final int side;
        private final int events;
        private final int resized;
        private final FollowedBy by;
        private final Predicate<ChangeEditor> when;
        private boolean armed;
        /// How many events ran since `when` was true; -1 until then.
        private int seen = -1;
        /// Whether the side had the heading to go to.
        private boolean found;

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

        private void follow(final RenderedMarkdown from) {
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

    /// An event queue that holds back the event the next render shows its pages in, draws HEAD's page again at a new
    /// width in its stead, and lets the held event go right after the first event that leaves HEAD's view off `place`:
    /// the caret's scroll, which comes before the view is put back. Its fields are written on the event
    /// thread and read as those of [WheelOnceShown].
    private static final class PagesHeld extends EventQueue {
        private final ChangeEditor editor;
        private final int place;
        private AWTEvent held;
        private int shownAt = -1;

        PagesHeld(final ChangeEditor editor, final int place) {
            this.editor = editor;
            this.place = place;
        }

        @Override
        public void postEvent(final AWTEvent event) {
            if (Thread.currentThread().getName().equals("changes-render")) {
                super.postEvent(new InvocationEvent(this, () -> {
                    drawnAtANewWidth(editor.component(), editor.sides().get(0).pane());
                    held = event;
                }));
            } else {
                super.postEvent(event);
            }
        }

        @Override
        protected void dispatchEvent(final AWTEvent event) {
            super.dispatchEvent(event);
            if (held != null && valueOf(editor, 0) != place) {
                final AWTEvent pages = held;
                held = null;
                shownAt = valueOf(editor, 0);
                super.dispatchEvent(pages);
            }
        }

        /// Gives the queue's events back to the queue it was pushed on.
        void done() {
            pop();
        }
    }
}
