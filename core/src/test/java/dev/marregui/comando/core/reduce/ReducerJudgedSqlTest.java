package dev.marregui.comando.core.reduce;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

import static dev.marregui.comando.testkit.States.LOCAL;
import static dev.marregui.comando.testkit.States.P1;
import static dev.marregui.comando.testkit.States.P2;
import static org.assertj.core.api.Assertions.assertThat;

/// [Reducer] runs an agent's SQL only on the connection the SQL policy judged it for, and says so when it does not.
///
/// - judged SQL runs in its own panel, still open and on that connection, or nowhere
/// - the user's own run and a live plot's refresh, judged for none, run as they did
/// - an agent's run never replaces a statement it did not start
/// - a statement stays its sender's through a live plot's refresh and a rename of the session
/// - what would run nothing is refused when asked first
class ReducerJudgedSqlTest {

    private static final String DELETE = "DELETE FROM t";
    private static final ConnectionSpec PROD =
            new ConnectionSpec("prod", "db.internal", 5432, "sales", "app", "", true, "verify-full");

    private final Reducer reducer = new Reducer(new FakeClock());
    private AppState state = States.twoPanels().withConnections(List.of(ConnectionState.closed(LOCAL),
            ConnectionState.closed(PROD)));
    private List<Effect> effects = List.of();

    /// A panel bound to another connection, to none, or whose connection now points at another server or is marked
    /// production, runs no SQL judged before; the notice names the agent and the connection it was judged for.
    @Test
    void sqlJudgedForAConnectionThePanelIsNoLongerOnRunsNowhere() {
        final ConnectionSpec elsewhere = new ConnectionSpec(LOCAL.name(), "elsewhere", LOCAL.port(), LOCAL.database(),
                LOCAL.user(), LOCAL.password(), LOCAL.prod(), LOCAL.sslMode());
        final ConnectionSpec marked = new ConnectionSpec(LOCAL.name(), LOCAL.host(), LOCAL.port(), LOCAL.database(),
                LOCAL.user(), LOCAL.password(), true, LOCAL.sslMode());
        final AppState before = state;
        for (final Intent moved : List.of(new Intent.BindConnection(P2, "prod"), new Intent.BindConnection(P2, ""),
                new Intent.SaveConnection(LOCAL.name(), elsewhere), new Intent.SaveConnection(LOCAL.name(), marked))) {
            for (final Intent judged : List.of(run(LOCAL), refresh(LOCAL))) {
                state = before;
                apply(moved);
                apply(judged);
                assertThat(effects).as("%s after %s", judged, moved).noneMatch(Effect.ExecuteSql.class::isInstance);
                assertThat(state.runs()).isEmpty();
                assertThat(state.notice().level()).isEqualTo(Notice.Level.WARN);
                assertThat(state.notice().text()).isEqualTo("foreman: the SQL did not run: panel two is no longer on "
                        + "connection local as it was when the statement was sent");
            }
        }
    }

    /// Judged SQL whose panel is closed does not move to the panel in front, and its agent is told; the user's own run
    /// from a closed panel still goes to the panel in front.
    @Test
    void judgedSqlForAClosedPanelNeverMovesToThePanelInFront() {
        apply(new Intent.ClosePanel(P2));
        assertThat(state.focused()).isEqualTo(P1);
        for (final Intent judged : List.of(run(LOCAL), refresh(LOCAL))) {
            apply(judged);
            assertThat(effects).noneMatch(Effect.ExecuteSql.class::isInstance);
            assertThat(state.notice().text())
                    .isEqualTo("foreman: the SQL did not run: the panel it was for is closed");
        }
        apply(new Intent.RunText(P2, DELETE, Target.SQL));
        assertThat(executed()).containsExactly("local");
        assertThat(state.runOf(P1)).isPresent();
    }

    /// Judged SQL runs while its panel stays on the connection, a new password for it included; it runs on the
    /// connection as stored, with that password.
    @Test
    void judgedSqlRunsWhileItsPanelStaysOnTheConnection() {
        final ConnectionSpec renewed = LOCAL.withPassword("renewed");
        state = state.withConnection(ConnectionState.closed(renewed));
        apply(run(LOCAL.withPassword("old")));
        assertThat(effects).filteredOn(Effect.ExecuteSql.class::isInstance).singleElement()
                .isInstanceOfSatisfying(Effect.ExecuteSql.class, e -> assertThat(e.spec()).isEqualTo(renewed));
        final Intent.RefreshSql again = refresh(LOCAL);
        apply(new Intent.SqlCompleted(state.runOf(P2).orElseThrow().requestId(), 0, 1L, false, 1, 1, 2));
        apply(again);
        assertThat(executed()).containsExactly("local");
    }

    /// An agent's refresh overtaken by another statement after it was let through runs nothing and is told; a live
    /// plot's is dropped without a word.
    @Test
    void anOvertakenRefreshIsToldToItsAgentOnly() {
        apply(new Intent.RunText(P2, "SELECT 2", Target.SQL));
        final Notice before = state.notice();
        apply(new Intent.RefreshSql(P2, DELETE));
        assertThat(effects).isEmpty();
        assertThat(state.notice()).as("a live plot's").isEqualTo(before);

        apply(refresh(LOCAL));
        assertThat(effects).noneMatch(Effect.ExecuteSql.class::isInstance);
        assertThat(state.runOf(P2).orElseThrow().sql()).isEqualTo("SELECT 2");
        assertThat(state.notice().text())
                .isEqualTo("foreman: the SQL did not run: the last statement of panel two is another one");
    }

    /// An agent's refresh that fails in the database is told as a refresh: there is no live plot to blame.
    @Test
    void anAgentsFailedRefreshIsNotToldAsALivePlots() {
        ranInPanelTwo();
        apply(refresh(LOCAL));
        apply(new Intent.SqlFailed(state.runOf(P2).orElseThrow().requestId(), "no table t", 1));
        assertThat(state.notice().text()).isEqualTo("The refresh in two failed: no table t");
    }

    /// Asked first, a run or refresh that would run nothing is refused with the reason: comments only, no connection,
    /// a closed panel, another last statement, one still running; one that would run is not refused.
    @Test
    void whatWouldRunNothingIsRefusedWhenAskedFirst() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.SQL));
        apply(new Intent.SqlCompleted(state.runOf(P1).orElseThrow().requestId(), 1, -1L, false, 1, 1, 2));
        ranInPanelTwo();
        assertThat(Reducer.refusal(state, run(LOCAL))).isEmpty();
        assertThat(Reducer.refusal(state, refresh(LOCAL))).isEmpty();
        assertThat(Reducer.refusal(state, run(PROD))).as("judged for another").isPresent();
        final String comments = "Nothing to run: the block holds only comments";
        assertThat(Reducer.refusal(state, new Intent.RunText(P2, "-- x", Target.SQL))).contains(comments);
        assertThat(Reducer.refusal(state, new Intent.RefreshSql(P2, "-- x"))).contains(comments);

        apply(new Intent.RunText(P2, DELETE, Target.SQL));
        assertThat(Reducer.refusal(state, refresh(LOCAL))).contains("the statement is still running in panel two");
        apply(new Intent.RunText(P2, "SELECT 2", Target.SQL));
        assertThat(Reducer.refusal(state, refresh(LOCAL))).contains("the last statement of panel two is another one");

        apply(new Intent.BindConnection(P1, ""));
        assertThat(Reducer.refusal(state, new Intent.RunText(P1, "SELECT 1", Target.SQL))).hasValueSatisfying(
                r -> assertThat(r).startsWith("Panel one has no connection"));
        assertThat(Reducer.refusal(state, new Intent.RefreshSql(P1, "SELECT 1"))).hasValueSatisfying(
                r -> assertThat(r).startsWith("Panel one has no connection"));
        apply(new Intent.ClosePanel(P2));
        assertThat(Reducer.refusal(state, new Intent.RefreshSql(P2, "SELECT 2"))).contains("the panel is closed");
    }

    /// A panel that never ran anything has nothing to refresh: an agent's refresh is refused with that reason when
    /// asked first, and sent anyway runs nothing and is told; the same SQL refreshes once the panel has run it.
    @Test
    void aRefreshOfAPanelThatNeverRanAnythingIsRefused() {
        assertThat(Reducer.refusal(state, refresh(LOCAL))).contains("panel two has run no statement to refresh");
        apply(refresh(LOCAL));
        assertThat(effects).noneMatch(Effect.ExecuteSql.class::isInstance);
        assertThat(state.runs()).isEmpty();
        assertThat(state.notice().text())
                .isEqualTo("foreman: the SQL did not run: panel two has run no statement to refresh");

        ranInPanelTwo();
        assertThat(Reducer.refusal(state, refresh(LOCAL))).isEmpty();
        apply(refresh(LOCAL));
        assertThat(executed()).containsExactly("local");
    }

    /// An agent's run in a panel where the user's statement, a live plot's refresh of it or another agent's statement
    /// runs is refused when asked first; sent anyway it runs nothing, its sender is told, and the statement goes on.
    @Test
    void anAgentsRunNeverReplacesAStatementItDidNotStart() {
        final String reason = "a statement someone else started is still running in panel two";
        ranInPanelTwo();
        final AppState before = state;
        for (final Intent other : List.of(new Intent.RunText(P2, "SELECT 2", Target.SQL),
                new Intent.RefreshSql(P2, DELETE), new Intent.RunText(P2, "SELECT 2", Target.SQL, "other"))) {
            state = before;
            apply(other);
            final SqlRun running = state.runOf(P2).orElseThrow();
            assertThat(Reducer.refusal(state, run(LOCAL))).as("%s", other).contains(reason);
            apply(run(LOCAL));
            assertThat(effects).as("%s", other).noneMatch(Effect.CancelSql.class::isInstance)
                    .noneMatch(Effect.ExecuteSql.class::isInstance);
            assertThat(state.runOf(P2)).as("%s", other).contains(running);
            assertThat(state.notice().text()).isEqualTo("foreman: the SQL did not run: " + reason);
        }
    }

    /// A live plot repeats the statement an agent ran: the run it starts is still that agent's, for the same request.
    /// The agent may replace it, another agent may not.
    @Test
    void aLivePlotsRefreshStaysTheRunOfWhoSentItsStatement() {
        apply(new Intent.RunText(P2, DELETE, Target.SQL, "foreman", Optional.of(LOCAL), "request-1"));
        apply(new Intent.SqlCompleted(state.runOf(P2).orElseThrow().requestId(), 0, 1L, false, 1, 1, 2));
        apply(new Intent.RefreshSql(P2, DELETE));

        final SqlRun refresh = state.runOf(P2).orElseThrow();
        assertThat(refresh.status().isActive()).isTrue();
        assertThat(refresh.background()).isTrue();
        assertThat(refresh.from()).isEqualTo("foreman");
        assertThat(refresh.request()).isEqualTo("request-1");
        assertThat(Reducer.refusal(state, run(LOCAL))).as("its own").isEmpty();
        assertThat(Reducer.refusal(state, new Intent.RunText(P2, "SELECT 2", Target.SQL, "other"))).as("another's")
                .contains("a statement someone else started is still running in panel two");
        apply(run(LOCAL));
        assertThat(effects).contains(new Effect.CancelSql(refresh.requestId()));
        assertThat(executed()).containsExactly("local");
    }

    /// A session renamed while its statement runs, stopped as `work` is here, still owns that statement: it replaces it
    /// under its new name, and a new session that took the old name does not.
    @Test
    void aRenamedSessionStillOwnsItsRunningStatement() {
        final SessionSpec spec = state.session("work").orElseThrow().spec();
        apply(new Intent.RunText(P2, DELETE, Target.SQL, "work", Optional.of(LOCAL), "request-1"));
        apply(new Intent.SaveSession("work", spec.withName("renamed")));
        apply(new Intent.SaveSession("", SessionSpec.fresh("work", "/tmp")));

        assertThat(state.session("work")).as("the old name is another session's").isPresent();
        assertThat(state.runOf(P2).orElseThrow().request()).isEqualTo("request-1");
        assertThat(Reducer.refusal(state, new Intent.RunText(P2, "SELECT 2", Target.SQL, "renamed"))).isEmpty();
        assertThat(Reducer.refusal(state, new Intent.RunText(P2, "SELECT 2", Target.SQL, "work")))
                .contains("a statement someone else started is still running in panel two");
    }

    /// A session removed while its statement runs leaves that to nobody but the user: a new session of the same name
    /// does not own it, and it is not shown as the user's own.
    @Test
    void aNewSessionDoesNotOwnTheStatementOfARemovedOneOfItsName() {
        apply(new Intent.RunText(P2, DELETE, Target.SQL, "work", Optional.of(LOCAL), "request-1"));
        apply(new Intent.RemoveSession("work"));
        apply(new Intent.SaveSession("", SessionSpec.fresh("work", "/tmp")));

        assertThat(state.runOf(P2).orElseThrow().status().isActive()).isTrue();
        assertThat(state.runOf(P2).orElseThrow().from()).isNotEmpty();
        assertThat(Reducer.refusal(state, new Intent.RunText(P2, "SELECT 2", Target.SQL, "work")))
                .contains("a statement someone else started is still running in panel two");
        assertThat(Reducer.refusal(state, new Intent.RunText(P2, "SELECT 2", Target.SQL))).as("the user's").isEmpty();
    }

    /// A second run replaces the first while it runs when both are the same agent's, and the user's replaces any.
    @Test
    void aSecondRunReplacesItsSendersOwnAndTheUsersReplacesAny() {
        apply(run(LOCAL));
        for (final Intent next : List.of(run(LOCAL), new Intent.RunText(P2, "SELECT 2", Target.SQL),
                new Intent.RunText(P2, "SELECT 3", Target.SQL))) {
            final long running = state.runOf(P2).orElseThrow().requestId();
            assertThat(Reducer.refusal(state, next)).as("%s", next).isEmpty();
            apply(next);
            assertThat(effects).as("%s", next).contains(new Effect.CancelSql(running));
            assertThat(executed()).as("%s", next).containsExactly("local");
            assertThat(state.notice().text()).isEqualTo("Stopped the statement still running in two");
        }
    }

    /// A run says who sent it and for which request from its queueing to its end, whatever changes in it.
    @Test
    void aRunKeepsItsSenderAndRequestThroughEveryChange() {
        apply(new Intent.RunText(P2, DELETE, Target.SQL, "foreman", Optional.of(LOCAL), "request-1"));
        final SqlRun queued = state.runOf(P2).orElseThrow();
        assertThat(List.of(queued, queued.started(1), queued.withStatus(RunStatus.RUNNING),
                queued.withProgress(1, 1, 1, 2), queued.withNote("and one more", false),
                queued.completed(1, -1L, false, 1, 1, 2), queued.failed("no table t", 1))).allSatisfy(r -> {
                    assertThat(r.from()).isEqualTo("foreman");
                    assertThat(r.request()).isEqualTo("request-1");
                });
    }

    /// A live plot goes on while its panel's session runs its checkpoint: the refresh asks the database, not the
    /// session.
    @Test
    void aLivePlotRefreshesDuringItsSessionsCheckpoint() {
        apply(new Intent.RunText(P1, "SELECT 1", Target.SQL));
        apply(new Intent.SqlCompleted(state.runOf(P1).orElseThrow().requestId(), 1, -1L, false, 1, 1, 2));
        apply(new Intent.StartSession("work"));
        apply(new Intent.SessionStarted("work"));
        apply(new Intent.Checkpoint("work"));
        apply(new Intent.RefreshSql(P1, "SELECT 1"));
        assertThat(executed()).containsExactly("local");
    }

    private static Intent.RunText run(final ConnectionSpec judged) {
        return new Intent.RunText(P2, DELETE, Target.SQL, "foreman", Optional.of(judged));
    }

    private static Intent.RefreshSql refresh(final ConnectionSpec judged) {
        return new Intent.RefreshSql(P2, DELETE, "foreman", Optional.of(judged));
    }

    /// Panel two's last statement is the one [#refresh] sends, run by the user and finished.
    private void ranInPanelTwo() {
        apply(new Intent.RunText(P2, DELETE, Target.SQL));
        apply(new Intent.SqlCompleted(state.runOf(P2).orElseThrow().requestId(), 0, 1L, false, 1, 1, 2));
    }

    private void apply(final Intent i) {
        final Transition t = reducer.apply(state, i);
        state = t.state();
        effects = t.effects();
    }

    /// The connections the last intent's statements were sent to.
    private List<String> executed() {
        return effects.stream().filter(Effect.ExecuteSql.class::isInstance).map(Effect.ExecuteSql.class::cast)
                .map(e -> e.spec().name()).toList();
    }
}
