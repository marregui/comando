package dev.marregui.comando.mcp;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// [Turns] waits for a session's turns to end: it returns true once nothing more is to come and false at its deadline
/// or when it is interrupted.
class TurnsTest {

    private static final Block TEXT = new Block.AssistantText("m", 0, "hi", false, "");
    private static final Block END = new Block.TurnEnd(0, 1, 1, false, "");
    /// Longer than any wait here that returns by itself: a test that reaches it fails instead of hanging.
    private static final Duration LONG = Duration.ofSeconds(20);

    private final Transcript transcript = new Transcript();

    /// A turn end last, with nothing unfinished before it, ends the wait.
    @Test
    void aTurnEndLastEndsTheWait() {
        add(TEXT, END);
        assertThat(awaitEnd(Status.OPEN, 0, LONG)).isTrue();
    }

    /// Without a turn end last, with an unfinished block, or with no block past the cursor, the wait runs to its
    /// deadline.
    @Test
    void anUnfinishedTurnRunsToTheDeadline() {
        add(TEXT);
        assertThat(awaitEnd(Status.OPEN, 0, Duration.ZERO)).as("no turn end").isFalse();
        add(END);
        assertThat(awaitEnd(Status.OPEN, 2, Duration.ZERO)).as("nothing past the cursor").isFalse();
        transcript.replace(0, new Block.AssistantText("m", 0, "h", true, ""));
        assertThat(awaitEnd(Status.OPEN, 0, Duration.ZERO)).as("a block still streaming").isFalse();
    }

    /// A session that no longer runs sends no turn end, so its last block ends the wait.
    @Test
    void aStoppedSessionNeedsNoTurnEnd() {
        add(TEXT);
        assertThat(awaitEnd(Status.CLOSED, 0, LONG)).isTrue();
    }

    /// A session that is gone, or a transcript cleared since the cursor, has nothing to wait for.
    @Test
    void aSessionGoneOrATranscriptClearedEndsTheWait() {
        assertThat(Turns.awaitTurnEnd(States::twoPanels, "gone", transcript, 0, LONG)).isTrue();
        assertThat(awaitEnd(Status.OPEN, 3, LONG)).isTrue();
    }

    /// An interrupt ends the wait as not settled and stays set for the caller.
    @Test
    void anInterruptEndsTheWaitAndIsKept() {
        Thread.currentThread().interrupt();
        final boolean settled = awaitEnd(Status.OPEN, 0, LONG);
        assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
        assertThat(settled).isFalse();
    }

    private boolean awaitEnd(final Status status, final int after, final Duration within) {
        final AppState state = AppState.initial(States.twoPanels().panels(), List.of(),
                List.of(SessionState.closed(States.WORK).withStatus(status, "")));
        return Turns.awaitTurnEnd(() -> state, "work", transcript, after, within);
    }

    private void add(final Block... blocks) {
        for (final Block b : blocks) {
            transcript.append(b);
        }
    }
}
