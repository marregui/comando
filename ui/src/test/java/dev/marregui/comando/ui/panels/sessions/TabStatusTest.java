package dev.marregui.comando.ui.panels.sessions;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Attention;
import dev.marregui.comando.core.state.BackgroundTask;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;

import static org.assertj.core.api.Assertions.assertThat;

/// [TabStatus] derives a panel tab's mark from its bound session, its requests and, for a query, whether the tab was
/// looked at.
/// - no session is none; an open, quiet one is idle
/// - a running turn is working; its end, unread, is done
/// - background work handed off by a turn is waiting, and its return is no outcome within the grace for the reading
///   turn
/// - a later turn that ends, or a hand-off turn that fails, is an outcome while older work runs on
/// - a failed turn or a dead session, unread, is an error
/// - a query's end, unseen, marks the tab of a panel with no session
/// - a waiting request of this session outranks everything, seen or not
/// - which marks show and which ask for attention
class TabStatusTest {

    private static final PanelId P = new PanelId("p");
    private static final PanelState BOUND = new PanelState(P, "work", "", "s");
    private static final PanelState UNBOUND = new PanelState(P, "notes", "", "");

    /// An unbound panel and a panel bound to a session that no longer exists are `NONE`; one bound to an open, quiet
    /// session is `IDLE`.
    @Test
    void noSessionIsNoneAndAQuietSessionIsIdle() {
        assertThat(TabStatus.of(UNBOUND, state(UNBOUND, null), false, 0L)).isEqualTo(TabStatus.NONE);
        assertThat(TabStatus.of(BOUND, state(BOUND, open()), false, 0L)).isEqualTo(TabStatus.IDLE);
        assertThat(TabStatus.of(BOUND, state(BOUND, null), false, 0L)).as("a binding to a session that is gone")
                .isEqualTo(TabStatus.NONE);
    }

    /// A running turn is `WORKING` and describes its tool and elapsed seconds; once it ends it is `DONE` if unread and
    /// `IDLE` once looked at.
    @Test
    void aRunningTurnWorksAndItsEndUnseenIsDone() {
        final SessionState busy = open().withTurns(1, 1_000L).withActivity("Bash", 1_000L);
        assertThat(TabStatus.of(BOUND, state(BOUND, busy), false, 0L)).isEqualTo(TabStatus.WORKING);
        assertThat(TabStatus.describe(BOUND, state(BOUND, busy), TabStatus.WORKING, 13_000L))
                .isEqualTo(" · Bash · turn 12 s");
        final SessionState done = busy.withTurns(0, 2_000L);
        assertThat(TabStatus.of(BOUND, state(BOUND, unread(done)), false, 2_000L)).isEqualTo(TabStatus.DONE);
        assertThat(TabStatus.of(BOUND, state(BOUND, done), false, 0L)).as("looked at: nothing to say")
                .isEqualTo(TabStatus.IDLE);
    }

    /// After a turn hands work off, the tab is `WAITING` with the task and its time; a running turn outranks waiting.
    /// When the work returns, its mark shows after [Attention#REPORT_GRACE_MILLIS], unless a turn reads the work first.
    @Test
    void backgroundWorkAfterTheTurnWaitsAndItsReturnIsNotYetAnOutcome() {
        final SessionState waiting = open().withTurns(1, 1_000L).withTasks(List.of(task("a1", "review agent")), 1_000L)
                .withTurns(0, 2_000L);
        assertThat(TabStatus.of(BOUND, state(BOUND, waiting), false, 2_000L)).isEqualTo(TabStatus.WAITING);
        assertThat(TabStatus.describe(BOUND, state(BOUND, waiting), TabStatus.WAITING, 91_000L))
                .isEqualTo(" · waiting on review agent 1 min 30 s");
        assertThat(TabStatus.of(BOUND, state(BOUND, waiting.withTurns(1, 3_000L)), false, 3_000L))
                .as("a running turn outranks waiting")
                .isEqualTo(TabStatus.WORKING);

        // the work returns; the CLI starts a turn to read it, which takes a moment
        final SessionState returned = unread(waiting.withTasks(List.of(), 10_000L));
        assertThat(TabStatus.of(BOUND, state(BOUND, returned), false, 11_000L))
                .as("returned, its reading turn not started yet")
                .isEqualTo(TabStatus.IDLE);
        assertThat(TabStatus.of(BOUND, state(BOUND, returned), false, 10_000L + Attention.REPORT_GRACE_MILLIS))
                .as("no reading turn within the grace: the work is finished").isEqualTo(TabStatus.DONE);
        final SessionState reading = returned.withTurns(1, 11_500L);
        assertThat(reading.isReturning(11_500L, Attention.REPORT_GRACE_MILLIS)).as("the reading turn ends the return")
                .isFalse();
    }

    /// A turn that answers a later question while handed-off work still runs is an outcome: `DONE` unread, `WAITING`
    /// once looked at.
    @Test
    void aLaterTurnThatEndsWhileOlderWorkRunsOnIsAnOutcome() {
        final SessionState handedOff = open().withTurns(1, 1_000L).withTasks(List.of(task("b1", "build")), 1_500L)
                .withTurns(0, 2_000L);
        final SessionState answered = handedOff.withTurns(1, 3_000L).withTurns(0, 4_000L);
        assertThat(TabStatus.of(BOUND, state(BOUND, unread(answered)), false, 4_000L)).isEqualTo(TabStatus.DONE);
        assertThat(TabStatus.of(BOUND, state(BOUND, answered), false, 4_000L)).as("looked at: the build still runs")
                .isEqualTo(TabStatus.WAITING);
    }

    /// A hand-off turn that fails is an outcome: `ERROR` unread, `WAITING` once looked at while its work runs on.
    @Test
    void aHandOffTurnThatFailsIsAnOutcomeWhileItsWorkRunsOn() {
        final SessionState failed = open().withTurns(1, 1_000L).withTasks(List.of(task("a1", "review agent")), 1_500L)
                .withTurns(0, 2_000L)
                .withLastTurnError("rate limited");
        assertThat(TabStatus.of(BOUND, state(BOUND, unread(failed)), false, 2_000L)).isEqualTo(TabStatus.ERROR);
        assertThat(TabStatus.of(BOUND, state(BOUND, failed), false, 2_000L)).as("looked at: the work still runs")
                .isEqualTo(TabStatus.WAITING);
    }

    /// A failed turn unread is `ERROR` described with its error, and `IDLE` once looked at; a session that died is
    /// `ERROR` described with its exit.
    @Test
    void aFailedTurnOrADeadSessionUnseenIsAnError() {
        final SessionState failed = open().withTurns(1, 1L).withTurns(0, 2L).withLastTurnError("rate limited");
        assertThat(TabStatus.of(BOUND, state(BOUND, unread(failed)), false, 2L)).isEqualTo(TabStatus.ERROR);
        assertThat(TabStatus.describe(BOUND, state(BOUND, failed), TabStatus.ERROR, 0L))
                .isEqualTo(" · failed: rate limited");
        assertThat(TabStatus.of(BOUND, state(BOUND, failed), false, 0L)).as("looked at: the header chip says the rest")
                .isEqualTo(TabStatus.IDLE);
        final SessionState dead = open().withStatus(Status.FAILED, "exit 1");
        assertThat(TabStatus.of(BOUND, state(BOUND, unread(dead)), false, 2L)).isEqualTo(TabStatus.ERROR);
        assertThat(TabStatus.describe(BOUND, state(BOUND, dead), TabStatus.ERROR, 0L)).isEqualTo(" · failed: exit 1");
    }

    /// Requests of this tab's session make it `NEEDS_YOU`, seen or not, counted in the description; another session's
    /// request leaves it `WORKING`.
    @Test
    void aWaitingRequestOutranksEverythingWhetherOrNotTheTabWasLookedAt() {
        final SessionState busy = open().withTurns(1, 1L);
        final AppState asked = state(BOUND, busy).withApprovals(List.of(
                new Approval(1L, "s", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L),
                new Approval(2L, "s", ApprovalKind.QUESTION, "AskUserQuestion", "{}", "which?", 1L)));
        assertThat(TabStatus.of(BOUND, asked, false, 0L)).isEqualTo(TabStatus.NEEDS_YOU);
        assertThat(TabStatus.of(BOUND, asked.withSession(unread(busy)), false, 2L)).isEqualTo(TabStatus.NEEDS_YOU);
        assertThat(TabStatus.describe(BOUND, asked, TabStatus.NEEDS_YOU, 0L)).isEqualTo(" · needs you: 2 requests");
        final AppState other = state(BOUND, busy)
                .withApprovals(List.of(new Approval(3L, "t", ApprovalKind.TOOL, "Bash", "{}", "ls", 1L)));
        assertThat(TabStatus.of(BOUND, other, false, 0L)).as("another session's request is not this tab's")
                .isEqualTo(TabStatus.WORKING);
    }

    /// A panel with no session keeps the mark of its query's end: `unseen` says so, and a session has no part in it.
    @Test
    void aQueryThatEndedUnseenMarksThePanelsOwnTab() {
        assertThat(TabStatus.of(UNBOUND, state(UNBOUND, null), true, 0L)).isEqualTo(TabStatus.DONE);
    }

    /// Only `NEEDS_YOU` and `ERROR` ask for attention.
    @Test
    void onlyARequestAndAnErrorAskForAttention() {
        assertThat(TabStatus.NEEDS_YOU.wantsAttention()).isTrue();
        assertThat(TabStatus.ERROR.wantsAttention()).isTrue();
        assertThat(TabStatus.DONE.wantsAttention()).as("a finished turn does not bounce the Dock").isFalse();
    }

    private static AppState state(final PanelState panel, final SessionState session) {
        return AppState.initial(List.of(panel), List.of(), session == null ? List.of() : List.of(session));
    }

    private static SessionState open() {
        return SessionState.closed(SessionSpec.fresh("s", "/tmp")).withStatus(Status.OPEN, "");
    }

    /** {@code x} as the reducer leaves it when its work ends with the user elsewhere. */
    private static SessionState unread(final SessionState x) {
        return x.withSpec(x.spec().withUnread(1L));
    }

    private static BackgroundTask task(final String id, final String description) {
        return new BackgroundTask(id, "local_agent", description, 0L);
    }
}
