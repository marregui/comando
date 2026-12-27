package dev.marregui.comando.ui.shell;

import dev.marregui.comando.core.transcript.Transcript;

/** Has the transcript in front drawn again as its session writes. EDT only. */
final class TranscriptFollower {

    /** Asks for the drawing, from any thread: run by the one that changed the transcript, and as one is followed. */
    private final Runnable draw;
    /** The transcript followed; null when none is. */
    private Transcript followed;

    TranscriptFollower(final Runnable draw) {
        this.draw = draw;
    }

    /** Follows {@code transcript} in place of the one before, and has it drawn once more; null follows none. */
    void follow(final Transcript transcript) {
        if (transcript == followed) {
            return;
        }
        if (followed != null) {
            followed.removeListener(draw);
        }
        followed = transcript;
        if (transcript != null) {
            transcript.addListener(draw);
            // what was written since it was last drawn, before this listened, told nobody
            draw.run();
        }
    }
}
