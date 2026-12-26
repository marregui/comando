package dev.marregui.comando.core.reduce;

import java.util.Map;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.view.ViewSpec;

import static dev.marregui.comando.core.reduce.Shared.notice;

/**
 * An effect whose port threw. The port sends no event for it, so what the state shows as under way (a connection
 * opening, a run queued, a turn) is ended here as the port's own failure event ends it.
 */
final class EffectRules {

    private EffectRules() {
    }

    /** Ends what {@code i}'s effect was to start and says so; {@code percent} is {@link TurnRules#turnEnded}'s. */
    static Transition effectFailed(
            final Clock clock,
            final AppState s,
            final Intent.EffectFailed i,
            final int percent) {
        final String message = i.message();
        return switch (i.effect()) {
            case Effect.OpenDb(final ConnectionSpec spec) when connectionIs(s, spec.name(), Status.OPENING) ->
                    QueryRules.connectionFailed(clock, s, new Intent.ConnectionFailed(spec.name(), message));
            case Effect.CloseDb(final String name) when connectionIs(s, name, Status.CLOSING) ->
                    QueryRules.connectionFailed(clock, s, new Intent.ConnectionFailed(name, message));
            case Effect.TestDb(final ConnectionSpec spec) ->
                    QueryRules.connectionTested(clock, s, new Intent.ConnectionTested(spec.name(), false, message));
            case Effect.ExecuteSql(final long requestId, final ConnectionSpec _, final String _) ->
                    QueryRules.sqlFailed(clock, s, new Intent.SqlFailed(requestId, message, 0L));
            case Effect.StartClaude(final SessionSpec spec) when sessionIs(s, spec.name(), Status.OPENING) ->
                    SessionRules.sessionExited(clock, s, new Intent.SessionExited(spec.name(), -1, message));
            case Effect.StopClaude(final String name) when sessionIs(s, name, Status.CLOSING) ->
                    // nothing says the process ended: open again, so the user can stop it again
                    told(clock, s.withSession(name, x -> x.withStatus(Status.OPEN, "")), i, Notice.session(name));
            case Effect.SendToClaude(final String name, _, _, _, _) when isQueued(s, name) ->
                    // only its own turn goes: the one that runs, a checkpoint's perhaps, has not ended
                    Transition.of(notice(clock, s.withSession(name, x -> withoutQueuedTurn(clock, x)),
                            Notice.Level.ERROR, name + ": " + message, Notice.session(name)));
            case Effect.SendToClaude(final String name, _, _, _, _)
                    when s.session(name).map(SessionState::isBusy).orElse(false) ->
                    TurnRules.turnEnded(clock, s, unsent(s, name, message), percent);
            case Effect.RunGradle(final long runId, final String _, final String _) -> {
                final Transition ended = ViewRules.commandFinished(s,
                        new Intent.CommandFinished(runId, -1, 0L, false, ViewSpec.TreeNode.NONE, Map.of()));
                yield new Transition(told(clock, ended.state(), i, "").state(), ended.effects());
            }
            case Effect.OpenDb _, Effect.CloseDb _, Effect.StartClaude _, Effect.StopClaude _, Effect.SendToClaude _,
                    Effect.ForgetSchema _, Effect.CancelSql _, Effect.LoadSchema _, Effect.ReleaseResult _,
                    Effect.InterruptClaude _, Effect.ClearTranscript _, Effect.LoadHistory _, Effect.ForgetSession _,
                    Effect.ShowSubagent _, Effect.ResolveApproval _, Effect.EditPanelText _, Effect.DesktopNotify _,
                    Effect.ForgetPanel _, Effect.DeletePanel _, Effect.Arrange _, Effect.ShowFile _,
                    Effect.CancelCommand _, Effect.ForgetCommand _, Effect.ReadFolders _, Effect.WatchFolders _,
                    Effect.DeleteFiles _, Effect.RollBack _, Effect.RemoveFiles _, Effect.Unstage _,
                    Effect.ShowFolder _, Effect.WatchRepos _, Effect.ReadChange _, Effect.ShowRepos _,
                    Effect.ShowChange _, Effect.ShowPlanUsage _, Effect.SaveConnections _, Effect.SaveSessions _,
                    Effect.SaveFolders _, Effect.SavePanels _ -> told(clock, s, i, "");
        };
    }

    private static boolean connectionIs(final AppState s, final String name, final Status status) {
        return s.connection(name).map(c -> c.status() == status).orElse(false);
    }

    private static boolean sessionIs(final AppState s, final String name, final Status status) {
        return s.session(name).map(x -> x.status() == status).orElse(false);
    }

    /** Whether the prompt last sent to {@code name} waits behind another turn of a session that started. */
    private static boolean isQueued(final AppState s, final String name) {
        return s.session(name).map(x -> x.pendingTurns() > 1 && x.status() != Status.FAILED).orElse(false);
    }

    private static SessionState withoutQueuedTurn(final Clock clock, final SessionState x) {
        final int pending = x.pendingTurns() - 1;
        final long now = clock.millis();
        return x.withTurns(pending, now)
                .withCheckpointTurns(Math.min(x.checkpointTurns(), pending))
                .withActivity("", now);
    }

    /** The end of the turn whose prompt never left comando; a failed session's other turns stay counted. */
    private static Intent.SessionTurnEnded unsent(final AppState s, final String name, final String message) {
        final int queued = s.session(name).map(x -> x.pendingTurns() - 1).orElse(0);
        return new Intent.SessionTurnEnded(name, queued, -1, -1L, 0L, true, message);
    }

    private static Transition told(
            final Clock clock,
            final AppState s,
            final Intent.EffectFailed i,
            final String subject) {
        return Transition.of(notice(clock, s, Notice.Level.ERROR,
                i.effect().getClass().getSimpleName() + " failed: " + i.message(), subject));
    }
}
