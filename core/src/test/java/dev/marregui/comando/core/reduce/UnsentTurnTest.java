package dev.marregui.comando.core.reduce;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// A prompt queued behind a running checkpoint that never left comando ends its own turn, not the checkpoint's.
class UnsentTurnTest {

    private final Reducer reducer = new Reducer(new FakeClock(), () -> 40);

    /// `/reflect` runs, another session's prompt queues behind it and its send fails: the reflect still holds the lock.
    @Test
    void aFailedPromptBehindACheckpointKeepsTheLock() {
        AppState s = States.twoPanels();
        s = reducer.apply(s, new Intent.StartSession("work")).state();
        s = reducer.apply(s, new Intent.SessionStarted("work")).state();
        s = reducer.apply(s, new Intent.RunText(States.P1, "/reflect", Target.CLAUDE)).state();
        assertThat(s.session("work").orElseThrow().isCheckpointing()).as("the reflect runs").isTrue();

        // what a prompt from another session leaves in the state: one more turn, behind the checkpoint's own
        s = s.withSession("work", x -> x.withTurns(x.pendingTurns() + 1, 0L));
        assertThat(s.session("work").orElseThrow().pendingTurns()).isEqualTo(2);

        s = reducer.apply(s, new Intent.EffectFailed(new Effect.SendToClaude("work", "why?", "one"), "down")).state();
        assertThat(s.session("work").orElseThrow().pendingTurns()).isEqualTo(1);
        assertThat(s.session("work").orElseThrow().isCheckpointing()).as("the reflect still runs").isTrue();
    }

    /// The same with the second turn queued by the other session's own prompt.
    @Test
    void aSessionsPromptThatFailsBehindACheckpointKeepsTheLock() {
        AppState s = States.twoPanels();
        s = reducer.apply(s, new Intent.StartSession("work")).state();
        s = reducer.apply(s, new Intent.SessionStarted("work")).state();
        s = reducer.apply(s, new Intent.RunText(States.P1, "/reflect", Target.CLAUDE)).state();
        final Transition sent = reducer.apply(s, new Intent.PromptSession("work", "why?", "other"));
        assertThat(sent.state().session("work").orElseThrow().pendingTurns()).as("the turns").isEqualTo(2);

        final Effect send = sent.effects().stream().filter(Effect.SendToClaude.class::isInstance).findFirst()
                .orElseThrow();
        s = reducer.apply(sent.state(), new Intent.EffectFailed(send, "down")).state();
        assertThat(s.session("work").orElseThrow().pendingTurns()).isEqualTo(1);
        assertThat(s.session("work").orElseThrow().isCheckpointing()).as("the reflect still runs").isTrue();
    }
}
