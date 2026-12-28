package dev.marregui.comando.ui.panels.lower;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.widgets.terminal.TerminalWidget;

import static org.assertj.core.api.Assertions.assertThat;

/// [TerminalAccess] lets agents reach every editor panel's Terminal without bringing it to the front.
/// - a start opens the shell of a panel not focused, in the panel's folder or the directory asked for
/// - the list names every editor panel, with whether its shell started and runs
/// - a send to a shell that is not running is refused and starts nothing; a stop ends the shell
/// - an unknown panel, and every action before the window is built, are refused
/// - an action is refused for a busy window only when it never began, and then it never takes effect
class TerminalAccessTest {

    private static final PanelId P1 = new PanelId("p1");
    private static final PanelId P2 = new PanelId("p2");

    @TempDir
    Path root;
    private TerminalTabs tabs;

    @AfterEach
    void closeTerminals() throws Exception {
        if (tabs != null) {
            SwingUtilities.invokeAndWait(tabs::closeAll);
        }
    }

    /// A start on the panel that is not focused starts its shell in the panel's folder; the focused panel's terminal
    /// stays in front, not started. A second start leaves the running shell as it is and says so.
    @Test
    void aStartOnAPanelNotFocusedStartsItsShellInThePanelsFolder() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final TerminalAccess access = access(state(eden), List.of("/bin/sh", "-c", "sleep 30"));

        assertThat(access.start(P2, Optional.empty())).startsWith("started a shell in " + eden);
        assertThat(running(P2)).isTrue();
        final AtomicReference<TerminalWidget> front = new AtomicReference<>();
        final AtomicReference<Path> dir = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            front.set(tabs.focused());
            dir.set(tabs.terminal(P2).directory());
        });
        assertThat(dir.get()).isEqualTo(eden);
        assertThat(front.get()).as("the focused panel's terminal stays in front").isSameAs(tabs.terminal(P1));
        assertThat(running(P1)).isFalse();
        assertThat(access.start(P2, Optional.empty())).startsWith("the shell of two already runs");
    }

    /// A start in a directory asked for opens the shell there; one that does not exist is refused.
    @Test
    void aStartOpensTheShellInTheDirectoryAskedFor() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final Path other = Files.createDirectory(root.resolve("other"));
        final TerminalAccess access = access(state(eden), List.of("/bin/sh", "-c", "sleep 30"));

        assertThat(access.start(P2, Optional.of(root.resolve("missing")))).startsWith("refused: no such directory");
        assertThat(running(P2)).isFalse();
        assertThat(access.start(P2, Optional.of(other))).startsWith("started a shell in " + other);
        assertThat(running(P2)).isTrue();
    }

    /// The list names every editor panel in order, with its title, whether its shell started and runs, and where it
    /// opens; a panel without a shell has no process id.
    @Test
    void theListNamesEveryEditorPanelWithWhetherItsShellStartedAndRuns() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final TerminalAccess access = access(state(eden), List.of("/bin/sh", "-c", "sleep 30"));
        access.start(P2, Optional.empty());

        final List<TerminalPort.Terminal> listed = access.list();
        assertThat(listed).extracting(TerminalPort.Terminal::panel).containsExactly(P1, P2);
        assertThat(listed).extracting(TerminalPort.Terminal::title).containsExactly("one", "two");
        assertThat(listed).extracting(TerminalPort.Terminal::started).containsExactly(false, true);
        assertThat(listed).extracting(TerminalPort.Terminal::running).containsExactly(false, true);
        assertThat(listed.getFirst().pid()).isEqualTo(-1);
        assertThat(listed.getLast().directory()).isEqualTo(eden);
    }

    /// A send to a shell that never started, or that was stopped, is refused and starts nothing; a stop ends the
    /// running shell, and a second stop says it was not running.
    @Test
    void aSendToAStoppedShellIsRefusedAndAStopEndsTheShell() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final TerminalAccess access = access(state(eden), List.of("/bin/sh", "-c", "sleep 30"));

        assertThat(access.send(P2, "ls", true)).isEqualTo("refused: the shell of two is not running");
        assertThat(tabs.terminal(P2)).as("no terminal made for a refused send").isNull();

        access.start(P2, Optional.empty());
        assertThat(access.stop(P2)).isEqualTo("stopped the shell of two");
        assertThat(running(P2)).isFalse();
        assertThat(access.stop(P2)).isEqualTo("the shell of two was not running");
        assertThat(access.send(P2, "ls", true)).isEqualTo("refused: the shell of two is not running");
        assertThat(running(P2)).as("the send started nothing").isFalse();
        assertThat(access.interrupt(P2)).isEqualTo("refused: the shell of two is not running");
    }

    /// Every action on a panel the state does not hold is refused, and no terminal is made for it.
    @Test
    void anUnknownPanelIsRefused() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final TerminalAccess access = access(state(eden), List.of("/bin/sh", "-c", "sleep 30"));
        final PanelId gone = new PanelId("gone");

        assertThat(access.start(gone, Optional.empty())).isEqualTo("refused: no such panel [panel=gone]");
        assertThat(access.send(gone, "ls", true)).isEqualTo("refused: no such panel [panel=gone]");
        assertThat(access.interrupt(gone)).isEqualTo("refused: no such panel [panel=gone]");
        assertThat(access.stop(gone)).isEqualTo("refused: no such panel [panel=gone]");
        assertThat(access.read(gone, -1, 10, 1_000)).isEmpty();
        assertThat(tabs.terminal(gone)).isNull();
    }

    /// Before the window is built every action is refused as not ready, and the list names the panels, none started.
    @Test
    void beforeTheWindowIsBuiltEveryActionIsRefused() throws Exception {
        final AppState s = state(Files.createDirectory(root.resolve("eden")));
        final TerminalAccess access = new TerminalAccess(() -> null, () -> s);

        assertThat(access.start(P1, Optional.empty())).isEqualTo("refused: terminals are not ready");
        assertThat(access.send(P1, "ls", true)).isEqualTo("refused: terminals are not ready");
        assertThat(access.interrupt(P1)).isEqualTo("refused: terminals are not ready");
        assertThat(access.stop(P1)).isEqualTo("refused: terminals are not ready");
        assertThat(access.read(P1, -1, 10, 1_000)).isEmpty();
        assertThat(access.lastOutputNanos(P1)).isEmpty();
        assertThat(access.list()).extracting(TerminalPort.Terminal::started).containsExactly(false, false);
    }

    /// A start the window began and is slow to finish is not refused: the answer says it is under way, and the shell
    /// runs once the window is free.
    @Test
    void aStartTheWindowBeganIsNeverAnsweredAsRefused() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final AppState s = state(eden);
        access(s, List.of("/bin/sh", "-c", "sleep 30"));
        final CountDownLatch begun = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final TerminalAccess access = new TerminalAccess(() -> tabs, () -> {
            begun.countDown();
            hold(release, 20_000);
            return s;
        });

        final String answer;
        try {
            answer = CompletableFuture.supplyAsync(() -> access.start(P2, Optional.empty())).get(15, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        assertThat(begun.getCount()).as("the window began the start").isZero();
        assertThat(running(P2)).as("the shell runs").isTrue();
        assertThat(answer).doesNotStartWith("refused").contains("under way", "may still take effect");
    }

    /// A stop the window began and ends after the first wait is answered with what it did.
    @Test
    void anActionThatEndsAfterTheFirstWaitIsAnsweredWithWhatItDid() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final AppState s = state(eden);
        access(s, List.of("/bin/sh", "-c", "sleep 30")).start(P2, Optional.empty());
        final TerminalAccess access = new TerminalAccess(() -> tabs, () -> {
            // never opened: the hold itself is the case, longer than the first wait of 2 s, shorter than both, 5 s
            hold(new CountDownLatch(1), 2_500);
            return s;
        });

        assertThat(access.stop(P2)).isEqualTo("stopped the shell of two");
        assertThat(running(P2)).isFalse();
    }

    /// A start the window never got to is refused, and does not start a shell when the window is free again.
    @Test
    void aStartTheWindowNeverBeganIsRefusedAndNeverTakesEffect() throws Exception {
        final Path eden = Files.createDirectory(root.resolve("eden"));
        final TerminalAccess access = access(state(eden), List.of("/bin/sh", "-c", "sleep 30"));
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        SwingUtilities.invokeLater(() -> {
            held.countDown();
            hold(release, 20_000);
        });
        assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();

        final String answer;
        try {
            answer = CompletableFuture.supplyAsync(() -> access.start(P2, Optional.empty())).get(15, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        assertThat(answer).startsWith("refused: the window did not answer");
        // runs after the start's own event, queued before it
        assertThat(running(P2)).isFalse();
        assertThat(tabs.terminal(P2)).as("no terminal made").isNull();
    }

    /// Keeps the calling thread, the EDT, until `release` opens, at most `boundMillis`.
    private static void hold(final CountDownLatch release, final long boundMillis) {
        try {
            release.await(boundMillis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /// Two panels, the first focused; the second bound to a session working in `eden`.
    private AppState state(final Path eden) {
        return AppState.initial(
                List.of(new PanelState(P1, "one", "", ""), new PanelState(P2, "two", "", "eden")), List.of(),
                List.of(SessionState.closed(SessionSpec.fresh("eden", eden.toString()))));
    }

    /// Terminals whose shell runs `command`, shown for the focused panel as the lower panel's render does.
    private TerminalAccess access(final AppState s, final List<String> command) throws Exception {
        tabs = new TerminalTabs(dir -> new TerminalWidget(dir, command));
        SwingUtilities.invokeAndWait(() -> tabs.render(s, false));
        return new TerminalAccess(() -> tabs, () -> s);
    }

    private boolean running(final PanelId panel) throws Exception {
        final AtomicBoolean running = new AtomicBoolean();
        SwingUtilities.invokeAndWait(() ->
                running.set(tabs.terminal(panel) != null && tabs.terminal(panel).isRunning()));
        return running.get();
    }
}
