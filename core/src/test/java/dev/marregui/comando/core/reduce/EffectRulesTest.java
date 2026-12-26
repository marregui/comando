package dev.marregui.comando.core.reduce;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// [EffectRules] ends what an effect was to start when its port threw, and tells the user.
/// - a connection opening, a session starting and a run queued have failed; a turn is over
/// - a session whose stop failed is open, so it can be stopped again
/// - a state the port already ended by an event of its own keeps that end
/// - an effect that starts nothing leaves a notice alone
class EffectRulesTest {

    private static final String DOWN = "adapter down";

    private final Reducer reducer = new Reducer(new FakeClock());

    /// `SELECT 1` on a closed connection opens it and queues the run; either effect failing ends its own part.
    @Test
    void aConnectionOpeningAndARunQueuedFail() {
        final Transition started = reducer.apply(States.twoPanels(),
                new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
        AppState s = started.state();
        assertThat(connection(s)).isEqualTo(Status.OPENING);

        for (final Effect effect : started.effects()) {
            s = failed(s, effect);
        }
        assertThat(connection(s)).isEqualTo(Status.FAILED);
        assertThat(s.runOf(States.P1).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertTold(s);
    }

    /// A start that failed leaves the session failed, not opening.
    @Test
    void aSessionStartingFails() {
        final AppState s = failed(session(Status.OPENING, 0), new Effect.StartClaude(States.WORK));
        assertThat(work(s).status()).isEqualTo(Status.FAILED);
        assertTold(s);
    }

    /// A stop that failed leaves the session open, not closing.
    @Test
    void aSessionStoppingIsOpenAgain() {
        final AppState s = failed(session(Status.CLOSING, 0), new Effect.StopClaude("work"));
        assertThat(work(s).status()).isEqualTo(Status.OPEN);
        assertTold(s);
    }

    /// Of two turns pending, the one whose prompt was not sent ends; when it was the only one the session is idle.
    @Test
    void theTurnOfAPromptNotSentEnds() {
        final Effect send = new Effect.SendToClaude("work", "why?", "one");
        assertThat(work(failed(session(Status.OPEN, 2), send)).pendingTurns()).isEqualTo(1);

        final AppState s = failed(session(Status.OPEN, 1), send);
        assertThat(work(s).isBusy()).isFalse();
        assertTold(s);
    }

    /// The connection opened before the failure arrived, and the session is idle: both stay as they are, with a notice.
    @Test
    void anEndThePortAlreadyReportedStands() {
        final AppState opened = reducer.apply(States.twoPanels(), new Intent.ConnectionOpened("local")).state();
        final AppState s = failed(opened, new Effect.OpenDb(States.LOCAL));
        assertThat(connection(s)).isEqualTo(connection(opened));
        assertTold(s);

        final AppState idle = failed(session(Status.OPEN, 0), new Effect.SendToClaude("work", "why?", "one"));
        assertThat(work(idle).status()).isEqualTo(Status.OPEN);
        assertTold(idle);
    }

    /// An interrupt that failed starts nothing: the turn runs on, and the notice names the effect.
    @Test
    void anEffectThatStartsNothingIsToldAlone() {
        final AppState s = failed(session(Status.OPEN, 1), new Effect.InterruptClaude("work"));
        assertThat(work(s).isBusy()).isTrue();
        assertThat(s.notice().text()).isEqualTo("InterruptClaude failed: " + DOWN);
    }

    private static AppState session(final Status status, final int turns) {
        return States.twoPanels().withSession("work", x -> x.withStatus(status, "").withTurns(turns, 0L));
    }

    private static SessionState work(final AppState s) {
        return s.session("work").orElseThrow();
    }

    private static Status connection(final AppState s) {
        return s.connection("local").orElseThrow().status();
    }

    private static void assertTold(final AppState s) {
        assertThat(s.notices()).anySatisfy(n -> {
            assertThat(n.level()).isEqualTo(Notice.Level.ERROR);
            assertThat(n.text()).contains(DOWN);
        });
    }

    private AppState failed(final AppState s, final Effect effect) {
        return reducer.apply(s, new Intent.EffectFailed(effect, DOWN)).state();
    }
}
