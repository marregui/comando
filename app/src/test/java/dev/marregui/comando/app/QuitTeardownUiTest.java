package dev.marregui.comando.app;

import java.awt.Component;
import java.awt.Frame;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPopupMenu;
import javax.swing.JTextArea;
import javax.swing.JTree;
import javax.swing.MenuElement;
import javax.swing.MenuSelectionManager;
import javax.swing.Popup;
import javax.swing.PopupFactory;
import javax.swing.SwingUtilities;
import javax.swing.tree.DefaultMutableTreeNode;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.comando.core.console.ConsoleRegistry;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.Swing;
import dev.marregui.comando.ui.PanelTexts;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.shell.ClosingSteps;
import dev.marregui.comando.ui.shell.ComandoUi;
import dev.marregui.comando.ui.shell.Setup;

import static dev.marregui.comando.testkit.Swing.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/// The real window when something it relies on fails: a step of closing, the teardown or the close itself, the state
/// loop, or the disk under a file it opens or edits. Opens the window, so this runs in `./gradlew :app:uiTest`; the
/// window is off screen. Each test fails when one guard alone is taken out.
/// - a step of the window's teardown that throws does not stop the quit: the steps after it still run, the
///   application is still told to close, and the window's errands still running are interrupted
/// - a step of the window's close that throws leaves the steps after it to run and the window disposed
/// - a teardown that throws outside any step still tells the application to close
/// - a close that throws outside any step still interrupts the window's errands
/// - a stopped state loop, edits that cannot be written at quit, a file that cannot be read and one that no panel
///   in the window holds are each told to the user
/// - a file that cannot be written after its writer has returned is told to the user
/// - a binary file opens each time it is asked for
/// - a rollback or a removal waits for the comparison window's write of the file
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class QuitTeardownUiTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @TempDir
    Path home;

    /// The terminals' step of the teardown throws at quit: the steps after it still run, the application's quit is
    /// still called, once, and an errand still running when the application closes is interrupted.
    @Test
    void aTeardownStepThatThrowsLeavesTheNextStepsAndStillQuits() throws Exception {
        final Quit q = quitWithAFailing("terminals");
        assertThat(q.seen()).as("the steps after the failing one ran")
                .containsSubsequence("terminals", "live plots", "watchdog", "key priority", "listeners");
        assertThat(q.quits()).isEqualTo(1);
        assertThat(q.interrupted()).as("the held errand interrupted").isTrue();
    }

    /// The jobs' step of the window's close throws as the application closes: the comparison window's step still
    /// runs, the window is disposed, and an errand still running is interrupted all the same.
    @Test
    void aCloseStepThatThrowsLeavesTheNextStepsAndDisposesTheWindow() throws Exception {
        final Quit q = quitWithAFailing("jobs");
        assertThat(q.seen()).as("the step after the failing one ran").containsSubsequence("jobs", "comparison window");
        assertThat(q.disposed()).as("the window disposed").isTrue();
        assertThat(q.interrupted()).as("the held errand interrupted").isTrue();
    }

    /// The teardown throws before any of its steps, outside their guard: the application is still told to close,
    /// once.
    @Test
    void aTeardownThatThrowsStillTellsTheApplicationToClose() throws Exception {
        final Quit q = quitWithAFailing("teardown");
        assertThat(q.quits()).as("the application told to close").isEqualTo(1);
        assertThat(q.interrupted()).as("the held errand interrupted").isTrue();
    }

    /// The window's close throws after its steps, outside their guard: an errand still running is interrupted all the
    /// same.
    @Test
    void aCloseThatThrowsStillInterruptsTheErrands() throws Exception {
        final Quit q = quitWithAFailing("close");
        assertThat(q.quits()).isEqualTo(1);
        assertThat(q.interrupted()).as("the held errand interrupted").isTrue();
    }

    /// The state loop stopped: the user is told in a dialog, which says what to do.
    @Test
    void aStateLoopThatStoppedIsToldInADialog() throws Exception {
        try (Shown w = new Shown(home, new Texts())) {
            w.ui.loopStopped();
            final JDialog told = Swing.await(JDialog.class, d -> d.getTitle().equals("comando"));
            assertThat(onEdt(() -> Swing.find(told, JOptionPane.class, _ -> true).getMessage()))
                    .isEqualTo("comando stopped; restart");
        }
    }

    /// The comparison window's edits cannot be written as the user quits: a dialog says why, with `Quit` its one
    /// button, and the application is told to close only once it is pressed.
    @Test
    void editsNotWrittenAtQuitAreToldInADialogWhoseOneButtonQuits() throws Exception {
        final Texts texts = new Texts();
        texts.written = CompletableFuture.completedFuture("disk full");
        try (Shown w = new Shown(home, texts)) {
            w.editInComparison();
            Toolkit.getDefaultToolkit().getSystemEventQueue()
                    .postEvent(new WindowEvent(w.frame, WindowEvent.WINDOW_CLOSING));
            final JDialog told = Swing.await(JDialog.class, d -> d.getTitle().equals("Edits not saved"));
            final List<JButton> buttons = new ArrayList<>();
            onEdt(() -> {
                Swing.collect(told, JButton.class, _ -> true, buttons);
                return null;
            });
            assertThat(onEdt(() -> Swing.find(told, JOptionPane.class, _ -> true).getMessage().toString()))
                    .contains("disk full");
            assertThat(buttons).extracting(JButton::getText).containsExactly("Quit");
            assertThat(w.quits.get()).as("the quit waits for the dialog").isZero();
            SwingUtilities.invokeLater(buttons.getFirst()::doClick);
            Awaitility.await("the quit").atMost(WAIT).until(() -> w.quits.get() == 1);
        }
    }

    /// A window that moves after its quit saves no layout: what saves it on a move no longer listens to the window.
    @Test
    void aWindowThatHasQuitNoLongerSavesItsLayoutOnAMove() throws Exception {
        try (Shown w = new Shown(home, new Texts())) {
            assertThat(w.moveListeners()).as("while the window runs").contains("LayoutKeeper");
            Toolkit.getDefaultToolkit().getSystemEventQueue()
                    .postEvent(new WindowEvent(w.frame, WindowEvent.WINDOW_CLOSING));
            Awaitility.await("the quit").atMost(WAIT).until(() -> w.quits.get() == 1);
            assertThat(w.moveListeners()).as("after the quit").doesNotContain("LayoutKeeper");
        }
    }

    /// Reading a file to open fails: the user is told which file and why.
    @Test
    void aFileWhoseReadFailsIsToldWithItsReason() throws Exception {
        final Texts texts = new Texts();
        texts.opened = CompletableFuture.failedFuture(new IOException("disk gone"));
        try (Shown w = new Shown(home, texts)) {
            w.openFile(Files.writeString(home.resolve("notes.md"), "text"));
            Awaitility.await("the notice").atMost(WAIT).untilAsserted(() ->
                    assertThat(w.notices()).contains("Cannot open notes.md: disk gone"));
        }
    }

    /// A file cannot be written once its writer has returned, so nobody but the application hears of it: the user is
    /// told which file and why.
    @Test
    void aWriteThatFailsBehindItsCallerIsTold() throws Exception {
        final Path file = home.resolve("late.json");
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        try (App app = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false), "late", () -> { })) {
            app.loop().addObserver(intents::add);
            app.start();
            AppCloseTest.failLate(file);
            Awaitility.await("the notice").atMost(WAIT).untilAsserted(() -> assertThat(intents)
                    .contains(new Intent.Notify(Notice.Level.WARN, "Cannot write " + file + ": disk gone", false)));
        }
    }

    /// Reading a file to preview fails, here from a view of its text: the user is told each time it is asked for.
    @Test
    void aPreviewWhoseReadFailsIsToldEachTime() throws Exception {
        final Texts texts = new Texts();
        texts.opened = CompletableFuture.failedFuture(new IOException("disk gone"));
        try (Shown w = new Shown(home, texts)) {
            final Path file = Files.writeString(home.resolve("notes.md"), "text");
            w.loop.dispatch(new Intent.ShowView("", "notes.md",
                    new ViewSpec.Text(file.toString(), "text", "", 1, true, false), Placement.LOWER));
            final JButton open = Swing.await(JButton.class, b -> "Open in a panel".equals(b.getToolTipText()));
            for (int asked = 1; asked <= 2; asked++) {
                final int told = asked;
                SwingUtilities.invokeLater(open::doClick);
                Awaitility.await("the notice").atMost(WAIT).untilAsserted(() -> assertThat(w.notices())
                        .filteredOn("Cannot open notes.md: disk gone"::equals).hasSize(told));
            }
        }
    }

    /// A binary file, which the side pane shows, opens each time it is asked for, not the first time alone.
    @Test
    void aBinaryFileOpensAgain() throws Exception {
        try (Shown w = new Shown(home, new Texts())) {
            final Path file = Files.write(home.resolve("image.bin"), new byte[64]);
            w.openFile(file);
            Awaitility.await("the first opening").atMost(WAIT).until(() -> w.opened(file) == 1);
            // asked again until it answers: the first opening ends in an event after its intent
            Awaitility.await("the second opening").atMost(WAIT).until(() -> {
                w.openFile(file);
                return w.opened(file) > 1;
            });
        }
    }

    /// A file the store says is open, though no panel in the window has it: the user is told to open it again.
    @Test
    void aFileHeldByNoPanelInTheWindowIsTold() throws Exception {
        final Texts texts = new Texts();
        texts.opened = CompletableFuture.completedFuture(PanelTexts.Opened.alreadyOpen("notes.md"));
        try (Shown w = new Shown(home, texts)) {
            w.openFile(Files.writeString(home.resolve("notes.md"), "text"));
            Awaitility.await("the notice").atMost(WAIT).untilAsserted(() -> assertThat(w.notices())
                    .contains("notes.md is held by a panel still opening or closing: open it again"));
        }
    }

    /// A file rolled back or moved to the Trash from the Changes view while the comparison window's write of it is
    /// under way: the comparison closes at once, and what was asked is sent only once the write has answered.
    @ParameterizedTest(name = "{0}")
    @CsvSource({"Roll back, Roll back, RollBack", "Move , Move to Trash, RemoveFiles"})
    void aRollbackOrARemovalWaitsForTheComparisonsWrite(final String item, final String button, final String sent)
            throws Exception {
        final Texts texts = new Texts();
        texts.written = new CompletableFuture<>();
        try (Shown w = new Shown(home, texts)) {
            final JDialog comparison = w.editInComparison();
            Awaitility.await("the write under way").atMost(WAIT).until(() -> texts.writes.get() > 0);
            w.chooseInChanges(item);
            final JButton yes = Swing.await(JButton.class, b -> button.equals(b.getText()));
            SwingUtilities.invokeLater(yes::doClick);
            Awaitility.await("the comparison closed").atMost(WAIT).until(() -> onEdt(() -> !comparison.isVisible()));
            assertThat(w.sent(sent)).as("sent before the write answered").isZero();
            texts.written.complete(null);
            Awaitility.await("what was asked").atMost(WAIT).until(() -> w.sent(sent) == 1);
        }
    }

    /** The comando window showing that is not among {@code before}; null while there is none. */
    private static JFrame frame(final Set<Frame> before) {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof JFrame j && !before.contains(f) && f.isDisplayable()
                    && f.getTitle().startsWith("comando")) {
                return j;
            }
        }
        return null;
    }

    /// Quits the window by its close button with the hook throwing at {@code failing}, and tells what happened once
    /// the held errand was interrupted or {@link #WAIT} passed.
    private Quit quitWithAFailing(final String failing) throws Exception {
        final AtomicInteger quits = new AtomicInteger();
        final List<String> seen = new CopyOnWriteArrayList<>();
        final App[] app = new App[1];
        // as the launcher does: the application closes on a thread of its own once the window has quit
        app[0] = new App(new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false),
                "quit-" + failing, () -> {
                    quits.incrementAndGet();
                    Thread.ofPlatform().name("exit").start(app[0]::close);
                });
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        // this test's window is the one the start adds: another test's, left showing, must not be the one closed
        final Set<Frame> before = onEdt(() -> Set.of(Frame.getFrames()));
        JFrame f = null;
        try {
            app[0].start();
            Awaitility.await("the window").atMost(WAIT).until(()
                    -> app[0].loop().state().focused() != null && onEdt(() -> frame(before) != null));
            ClosingSteps.beforeEach(app[0].ui(), step -> {
                seen.add(step);
                if (step.equals(failing)) {
                    throw new IllegalStateException("simulated failure [step=" + step + ']');
                }
            });
            UiErrands.start("held", () -> {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    interrupted.countDown();
                }
            });

            // posted as the window manager posts it: what the quit throws stays on the event thread
            f = onEdt(() -> frame(before));
            Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new WindowEvent(f, WindowEvent.WINDOW_CLOSING));

            final boolean wasInterrupted = interrupted.await(WAIT.toSeconds(), TimeUnit.SECONDS);
            final JFrame shown = f;
            final boolean disposed = onEdt(() -> !shown.isDisplayable());
            return new Quit(quits.get(), wasInterrupted, List.copyOf(seen), disposed);
        } finally {
            release.countDown();
            app[0].close();
            // a close that failed before its window was disposed leaves it to the test, never to the next one
            if (f != null) {
                SwingUtilities.invokeAndWait(f::dispose);
            }
        }
    }

    /// What a quit with one failing name did: how often the application was told to close, whether the held errand
    /// was interrupted, the names the hook was told in order, and whether the window was disposed.
    private record Quit(int quits, boolean interrupted, List<String> seen, boolean disposed) {
    }

    /// A real window on a state of its own with one panel, whose files are `texts`' and whose effects do nothing.
    private static final class Shown implements AutoCloseable {

        private final AtomicInteger quits = new AtomicInteger();
        private final List<Intent> intents = new CopyOnWriteArrayList<>();
        private final PopupFactory popups = PopupFactory.getSharedInstance();
        private final String root;
        private final StateLoop loop;
        private final ComandoUi ui;
        private final JFrame frame;

        Shown(final Path home, final Texts texts) throws Exception {
            root = home.toString();
            final AppState initial = AppState.initial(List.of(new PanelState(new PanelId("p1"), "one", "", "")),
                    List.of(), List.of());
            loop = new StateLoop(initial, new Reducer(Clock.SYSTEM), _ -> { });
            final IntentSink recording = i -> {
                intents.add(i);
                loop.dispatch(i);
            };
            ui = new ComandoUi(new ComandoUi.Dependencies(recording, loop::state, loop, new TranscriptRegistry(),
                    new ResultRegistry(), new ConsoleRegistry(), new SchemaRegistry(), texts, List::of, null,
                    Setup.NONE, "shown", home, null, quits::incrementAndGet));
            final Set<Frame> before = onEdt(() -> Set.of(Frame.getFrames()));
            loop.start();
            ui.start(ComandoUi.Options.NONE);
            frame = Swing.await("the window", () -> frame(before));
            // a menu opens without a popup on the desktop
            PopupFactory.setSharedInstance(new PopupFactory() {
                @Override
                public Popup getPopup(final Component owner, final Component contents, final int x, final int y) {
                    return new Popup() {
                        @Override
                        public void hide() {
                            // nothing was put on the desktop
                        }
                    };
                }
            });
        }

        @Override
        public void close() {
            // the window closes first, then the loop, also when the window's close fails
            try (loop; ui) {
                SwingUtilities.invokeLater(() -> {
                    MenuSelectionManager.defaultManager().clearSelectedPath();
                    PopupFactory.setSharedInstance(popups);
                    // a dialog a failed test left open would hold the event thread's quit
                    for (final Window d : Window.getWindows()) {
                        if (d instanceof JDialog j && j.isModal()) {
                            d.dispose();
                        }
                    }
                });
            }
        }

        void openFile(final Path file) throws Exception {
            onEdt(() -> {
                ui.openFile(file);
                return null;
            });
        }

        List<String> notices() {
            return intents.stream().filter(Intent.Notify.class::isInstance).map(i -> ((Intent.Notify) i).text())
                    .toList();
        }

        long opened(final Path file) {
            return intents.stream().filter(i -> i instanceof Intent.OpenFile o && o.path().equals(file.toString()))
                    .count();
        }

        /// The classes that listen to the window's moves, by the name of the class each is written in.
        List<String> moveListeners() throws Exception {
            return onEdt(() -> Arrays.stream(frame.getComponentListeners())
                    .map(l -> l.getClass().getNestHost().getSimpleName()).toList());
        }

        /// How many intents of the kind named `kind` were sent.
        long sent(final String kind) {
            return intents.stream().filter(i -> i.getClass().getSimpleName().equals(kind)).count();
        }

        /// Opens the comparison of a changed `A.java` and types in its right side; returns its window.
        JDialog editInComparison() throws Exception {
            ui.showChange(new ChangeTexts(root, changed(), "before\n", "after\n", ""), ChangeAsk.OPEN);
            final JTextArea right = Swing.await(JTextArea.class, a -> a.isEditable() && a.getText().equals("after\n"));
            return onEdt(() -> {
                right.insert("x", 0);
                return (JDialog) SwingUtilities.getWindowAncestor(right);
            });
        }

        /// Shows the changes of the repository and chooses the item starting with `item` in the menu of `A.java`.
        void chooseInChanges(final String item) throws Exception {
            ui.showRepos(List.of(new RepoStatus(root, "main", List.of(changed()), false, "", "")));
            loop.dispatch(new Intent.ShowView("", ViewSpec.Changes.TITLE, new ViewSpec.Changes("", "", ""),
                    Placement.LOWER));
            Awaitility.await("the row of A.java").atMost(WAIT).until(() -> onEdt(() -> {
                final JTree tree = Swing.find(frame, JTree.class, (final JTree t) -> t.isShowing() && row(t) >= 0);
                if (tree == null) {
                    return false;
                }
                final Rectangle at = tree.getRowBounds(row(tree));
                tree.dispatchEvent(new MouseEvent(tree, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(),
                        InputEvent.BUTTON3_DOWN_MASK, at.x + at.width / 2, at.y + at.height / 2, 1, true,
                        MouseEvent.BUTTON3));
                return true;
            }));
            final JMenuItem chosen = Swing.await(item, () -> {
                for (final MenuElement e : MenuSelectionManager.defaultManager().getSelectedPath()) {
                    if (e instanceof JPopupMenu m) {
                        return Swing.find(m, JMenuItem.class, (final JMenuItem i) -> i.getText().startsWith(item));
                    }
                }
                return null;
            });
            // the item asks in a dialog, which holds this event until it is answered
            SwingUtilities.invokeLater(chosen::doClick);
        }

        private static RepoStatus.FileChange changed() {
            return new RepoStatus.FileChange("A.java", "", RepoStatus.Kind.MODIFIED);
        }

        /// The row of `A.java` in `tree`, every row opened first; -1 when there is none.
        private static int row(final JTree tree) {
            for (int r = 0; r < tree.getRowCount(); r++) {
                tree.expandRow(r);
                if (tree.getPathForRow(r).getLastPathComponent() instanceof DefaultMutableTreeNode n
                        && n.getUserObject() instanceof ViewSpec.TreeNode t && t.label().equals("A.java")) {
                    return r;
                }
            }
            return -1;
        }
    }

    /// Panel files that answer as a test says.
    private static final class Texts implements PanelTexts {

        private final AtomicInteger writes = new AtomicInteger();
        /** Set before the window opens, read by its threads. */
        private CompletableFuture<PanelTexts.Opened> opened = CompletableFuture.completedFuture(Opened.BOUND);
        /** Set before the window opens, read by its threads. */
        private CompletableFuture<String> written = CompletableFuture.completedFuture(null);

        @Override
        public String load(final PanelId panel) {
            return "";
        }

        @Override
        public void changed(final PanelId panel, final String text) {
            // nothing is kept
        }

        @Override
        public void forget(final PanelId panel) {
            // nothing is kept
        }

        @Override
        public CompletableFuture<PanelTexts.Opened> open(final PanelId panel, final Path file) {
            return opened;
        }

        @Override
        public CompletableFuture<String> write(final Path file, final String text) {
            writes.incrementAndGet();
            return written;
        }
    }
}
