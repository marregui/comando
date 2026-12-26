package dev.marregui.comando.mcp;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;

/** Waits for a session's turns to end when {@code session_read} requests a wait. */
final class Turns {

    /** How often a wait looks at the session again, so the most an answer lags its turn; no measurement recorded. */
    static final Duration POLL_INTERVAL = Duration.ofMillis(200);

    private Turns() {
    }

    /**
     * Waits until the session has blocks after {@code after}, none of them still streaming or running, and its turns
     * are over (a turn end last, or the session no longer running); false at the deadline or on an interrupt. A
     * session that is gone, or a transcript shorter than the cursor (cleared since), returns at once: no block will
     * come past a cursor that no longer applies.
     */
    static boolean awaitTurnEnd(final Supplier<AppState> state, final String session, final Transcript t,
                                final int after, final Duration within) {
        final long deadlineNanos = System.nanoTime() + within.toNanos();
        while (true) {
            final Optional<SessionState> x = state.get().session(session);
            if (x.isEmpty()) {
                return true;
            }
            final int size = t.size();
            if (size < after) {
                return true;
            }
            if (!x.get().isBusy() && settled(t, after, size)
                    && (t.get(size - 1) instanceof Block.TurnEnd || !x.get().status().isUsable())) {
                return true;
            }
            // nanoTime values compare by their difference: they may wrap
            if (System.nanoTime() - deadlineNanos > 0) {
                return false;
            }
            try {
                Thread.sleep(POLL_INTERVAL);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static boolean settled(final Transcript t, final int after, final int size) {
        if (size <= after) {
            return false;
        }
        for (int i = after; i < size; i++) {
            final Block b = t.get(i);
            if (b == null || !TranscriptText.finished(b)) {
                return false;
            }
        }
        return true;
    }
}
