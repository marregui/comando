package dev.marregui.comando.ui.shell;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.ui.kit.async.Coalescer;

import static org.assertj.core.api.Assertions.assertThat;

/// The transcript in front is drawn as its session writes.
/// - What is written while the window renders, after the transcript was drawn and before it is followed, is drawn too.
/// - Another transcript followed ends the drawing for the one before.
class TranscriptFollowerTest {

    /// A render draws the transcript, its session then writes a block, and only then is the transcript followed: the
    /// block is drawn once the render is over, though the session writes nothing more.
    @Test
    void whatIsWrittenBetweenTheDrawingAndTheFollowingIsDrawn() throws Exception {
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "p", "", "")), List.of(),
                List.of());
        final Transcript transcript = new Transcript();
        final AtomicInteger drawn = new AtomicInteger();
        final Coalescer draw = new Coalescer(() -> drawn.set(transcript.size()));
        final TranscriptFollower follower = new TranscriptFollower(draw::request);
        final Renderer renderer = new Renderer();
        renderer.add("lower panel", _ -> drawn.set(transcript.size()));
        renderer.add("the session writes meanwhile", _ -> write(transcript));
        renderer.add("transcript followed", _ -> follower.follow(transcript));

        write(transcript);
        SwingUtilities.invokeAndWait(() -> renderer.render(state));
        settle();
        assertThat(drawn).as("the block written during the render").hasValue(2);

        write(transcript);
        settle();
        assertThat(drawn).as("the block written after it").hasValue(3);
    }

    /// Once another transcript is followed, or none, a change to the one before asks for no drawing. Listeners run on
    /// the thread that changes the transcript, so the count is final when the write returns.
    @Test
    void theOneBeforeIsFollowedNoMore() {
        final AtomicInteger asked = new AtomicInteger();
        final TranscriptFollower follower = new TranscriptFollower(asked::incrementAndGet);
        final Transcript first = new Transcript();
        final Transcript second = new Transcript();
        follower.follow(first);
        follower.follow(second);
        final int before = asked.get();
        write(first);
        assertThat(asked).as("the one before").hasValue(before);
        write(second);
        assertThat(asked).as("the one followed").hasValue(before + 1);

        follower.follow(null);
        write(second);
        assertThat(asked).as("none followed").hasValue(before + 1);
    }

    /// Appends a block and tells the listeners, as a session's strand does.
    private static void write(final Transcript transcript) {
        transcript.append(new Block.Note(Block.NoteKind.INFO, "line", ""));
        transcript.changed();
    }

    /// Lets the drawings asked for so far run.
    private static void settle() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
        });
    }
}
