package dev.marregui.comando.core.reduce;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionState;

import static dev.marregui.comando.core.reduce.Shared.clear;
import static dev.marregui.comando.core.reduce.Shared.finished;
import static dev.marregui.comando.core.reduce.Shared.notice;
import static dev.marregui.comando.core.reduce.Shared.sessionSpecs;

/**
 * A session's turns: prompts, commands and the checkpoint (the button's, and the automatic one at the threshold),
 * interrupts, a turn's progress and end, and clearing the transcript.
 */
final class TurnRules {

    private TurnRules() {
    }

    /** The message of a turn the user interrupted, as the stream mapper reports it. */
    static final String INTERRUPTED = "interrupted";

    /** The user's own prompt from {@code panel}. */
    static Transition runPrompt(final Clock clock, final AppState s, final PanelState panel, final String prompt) {
        return runPrompt(clock, s, panel, prompt, "");
    }

    /**
     * A prompt from {@code panel}, sent by {@code from} (empty for the user). A session that is not running starts for
     * it; a stopped session starts only for the user or one of its creators (record 44: stopping is the user's circuit
     * breaker, whichever tool reaches the session).
     */
    static Transition runPrompt(final Clock clock, final AppState s, final PanelState panel, final String prompt, final String from) {
        final String subject = Notice.panel(panel.id().value());
        if (panel.session().isEmpty()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, "Panel " + panel.title()
                    + " has no session: pick one from its header, or add one with Session settings… (⌘⇧K)", subject));
        }
        final Optional<SessionState> found = s.session(panel.session());
        if (found.isEmpty()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, "No session called " + panel.session(), subject));
        }
        SessionState session = found.get();
        if (session.status() == Status.CLOSING) {
            // the old process still reads stdin until it exits; a start now would reuse it and lose the prompt
            return Transition.of(notice(clock, s, Notice.Level.WARN, "Session " + session.name() + " is stopping; send the prompt again once it has stopped",
                    subject));
        }
        final List<Effect> effects = new ArrayList<>();
        if (!session.status().isUsable()) {
            final Optional<String> breaker = startRefusal(s, session, from);
            if (breaker.isPresent()) {
                return Transition.of(notice(clock, s, Notice.Level.WARN, breaker.get(), subject));
            }
            effects.add(new Effect.StartClaude(session.spec()));
            session = session.withStatus(Status.OPENING, "");
        }
        // read below a sender's [from …] header too: a reflect another session relays locks the session as the user's
        // does, so no second one follows it (Miguel, 2026-11-30)
        final boolean checkpoint = asksCheckpoint(s, session.name(), prompt);
        boolean dropsCompaction = false;
        final String carried = session.spec().carried();
        // a command (the checkpoint, /compact) leaves the carried summary for the next prompt that is not one
        final boolean carries = !carried.isEmpty() && !prompt.strip().startsWith("/");
        effects.add(new Effect.SendToClaude(session.name(), prompt, panel.title(), carries ? Reducer.preface(carried) : ""));
        final long now = clock.millis();
        session = session.withTurns(session.pendingTurns() + 1, now).withActivity("sending", now);
        if (checkpoint) {
            // typed, sent by the button or by another session alike: the session is no longer due, and the automatic
            // checkpoint waits for the context to drop below its threshold again; the session is locked until the
            // command's turn, and every turn queued before it, has ended (record 130)
            session = session.withReflection(Reflection.checkpointed())
                    .withCheckpointArmed(false)
                    .withCheckpointTurns(session.pendingTurns());
        } else {
            // a prompt after the checkpoint: the user goes on in this conversation, which is not compacted
            dropsCompaction = session.checkpointCompacts();
            session = session.withCheckpointCompacts(false);
        }
        // a prompt sent or queued meanwhile runs in place of the carry-on prompt; the automatic checkpoint, and its
        // /compact, set it again (see checkpoint and turnEnded)
        session = session.withCheckpointContinues(false);
        if (!prompt.equals(Reducer.CONTINUE_PROMPT)) {
            // someone's prompt, not the carry-on: the automatic checkpoint may follow a turn again
            session = session.withCarriedOn(false);
        }
        if (carries) {
            session = session.withSpec(session.spec().withCarried(""));
        }
        AppState next = clear(s.withSession(session), subject);
        if (dropsCompaction) {
            // the compaction a checkpoint was to end with gives way to this prompt: say so, as the notice of a held
            // compaction promised it
            next = notice(clock, next, Notice.Level.WARN, session.name()
                    + ": a prompt arrived before the checkpoint ended; the conversation is not compacted", subject);
        }
        if (carries) {
            effects.add(new Effect.SaveSessions(sessionSpecs(next)));
        }
        // the Session tab follows a prompt run from the panel the user looks at; one another session sends to a panel
        // in the background leaves the user's lower panel alone
        if (panel.id().equals(s.focused())) {
            next = next.withLowerTab(LowerTab.SESSION);
        }
        return new Transition(next, effects);
    }

    /**
     * The session_checkpoint tool, and the automatic checkpoint at the threshold: the checkpoint command runs from the
     * session's panel and, once its turn has finished, the conversation is compacted (see {@link #turnEnded}). A summary
     * still carried, from a checkpoint that cleared the conversation (record 86), means the conversation has had no
     * prompt since its clear: there is nothing new to compact, and the command runs alone.
     */
    static Transition checkpoint(final Clock clock, final AppState s, final String name) {
        return checkpoint(clock, s, name, false, "");
    }

    /**
     * The checkpoint; {@code automatic} adds {@link SessionSpec#AUTO_ARGUMENT} to the command, so a command that knows it
     * asks the user nothing and leaves its decisions in its scratchpad task entry, and, once the compaction that
     * follows has ended normally, the session is prompted to carry on ({@link Reducer#CONTINUE_PROMPT}, record 129's
     * amendment).
     */
    static Transition checkpoint(final Clock clock, final AppState s, final String name, final boolean automatic, final String from) {
        final Optional<SessionState> found = s.session(name);
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        final String command = found.get().spec().checkpoint();
        final Transition t = sessionCommand(clock, s, name, automatic && !command.isBlank() ? command + ' ' + SessionSpec.AUTO_ARGUMENT : command, from);
        final boolean sent = t.effects().stream().anyMatch(e -> e instanceof Effect.SendToClaude);
        if (!sent || !found.get().spec().carried().isEmpty()) {
            return t;
        }
        return t.state().session(name)
                .map(x -> new Transition(t.state().withSession(x.withCheckpointCompacts(true).withCheckpointContinues(automatic)), t.effects()))
                .orElse(t);
    }

    /**
     * Whether {@code i} acts on a session whose checkpoint runs (record 130): a run from one of its panels, the
     * checkpoint or a command other than {@code /compact} (held for the checkpoint's end, see {@link #holdCompaction}),
     * a fresh start, its settings, model or effort, removing it or its own panel, clearing its Session tab. Refused
     * without a notice: the window offers none of them meanwhile. An interrupt, a stop and a prompt another session
     * sends ({@link Intent.PromptSession}, which queues) go through, unless that prompt is the checkpoint command
     * itself: no reflect interrupts or follows a running one (Miguel, 2026-11-30).
     */
    static boolean refused(final AppState s, final Intent i) {
        return switch (i) {
            case Intent.PromptSession(final String session, final String text, _, _) ->
                    locked(s, session) && asksCheckpoint(s, session, text);
            case Intent.RunText r -> s.panel(r.panel() != null && s.panel(r.panel()).isPresent() ? r.panel()
                    : s.focused()).map(p -> locked(s, p.session())).orElse(false);
            case Intent.Checkpoint c -> locked(s, c.name());
            // a compaction asked for meanwhile is held for the checkpoint's end, not refused (see holdCompaction)
            case Intent.SessionCommand c -> locked(s, c.name()) && !isCompact(c.command());
            case Intent.StartFresh f -> locked(s, f.name());
            case Intent.SaveSession v -> locked(s, v.previousName());
            case Intent.SetSessionModel m -> locked(s, m.name());
            case Intent.SetSessionEffort e -> locked(s, e.name());
            case Intent.RemoveSession r -> locked(s, r.name());
            // a session's own panel goes with the session (record 88); a document attached to it goes alone
            case Intent.RemovePanel r -> s.panel(r.panel()).or(() -> s.closedPanel(r.panel()))
                    .filter(p -> !p.document()).map(p -> locked(s, p.session())).orElse(false);
            case Intent.ClearTranscript c -> locked(s, c.name());
            case Intent.AddPanel _, Intent.PlacePanel _, Intent.PinPanel _, Intent.PlaceView _, Intent.ClosePanel _,
                    Intent.RenamePanel _, Intent.MovePanel _, Intent.ReopenPanel _, Intent.FocusPanel _,
                    Intent.BindConnection _, Intent.BindSession _, Intent.OpenSession _, Intent.RefreshSql _,
                    Intent.RefreshView _, Intent.CancelRun _, Intent.SqlStarted _, Intent.SqlRows _,
                    Intent.SqlCompleted _, Intent.SqlFailed _, Intent.SqlCancelled _, Intent.SqlWarning _,
                    Intent.SaveConnection _, Intent.RemoveConnection _, Intent.AddFolder _, Intent.SaveFolders _,
                    Intent.FoldersRead _, Intent.LogbookRead _, Intent.OpenConnection _, Intent.CloseConnection _,
                    Intent.TestConnection _, Intent.ConnectionOpened _, Intent.ConnectionClosed _,
                    Intent.ConnectionFailed _, Intent.ExploreSchema _, Intent.SchemaChanged _, Intent.ConnectionLost _,
                    Intent.ConnectionTested _, Intent.ImportSessions _, Intent.StartSession _, Intent.StopSession _,
                    Intent.OrderSessions _, Intent.InterruptSession _, Intent.SessionStarted _, Intent.SessionRanAt _,
                    Intent.SessionInit _, Intent.SessionActivity _, Intent.SessionTasksChanged _,
                    Intent.SessionTurnRunning _, Intent.SessionTurnEnded _, Intent.SessionExited _,
                    Intent.SessionBranch _, Intent.SessionSubjectRead _, Intent.SessionEta _, Intent.SessionContext _,
                    Intent.ApprovalRequested _, Intent.ApprovalAnswered _, Intent.ApprovalWithdrawn _,
                    Intent.ShowView _, Intent.CloseView _, Intent.PinView _, Intent.SelectLowerTab _, Intent.Arrange _,
                    Intent.SessionLayout _, Intent.SessionFocus _, Intent.EditPanel _,
                    Intent.OpenFile _, Intent.OpenSubagent _, Intent.RunGradle _, Intent.CommandFinished _,
                    Intent.CancelCommand _, Intent.BrowseFolders _, Intent.WatchFolders _, Intent.FolderLoaded _,
                    Intent.ReposLoaded _, Intent.OpenChange _, Intent.ChangeRead _, Intent.DeleteFiles _,
                    Intent.RollBack _, Intent.RemoveFiles _, Intent.Unstage _, Intent.InstancesChanged _,
                    Intent.PlanUsageRead _, Intent.Notify _, Intent.DismissNotice _ -> false;
        };
    }

    /**
     * Whether text sent to {@code session} asks for a checkpoint: below the {@code [from …]} lines that head a prompt
     * from another session or instance, it is the session's checkpoint command or {@code /reflect}, alone or with
     * arguments. {@code /reflect} counts beside a command of the session's own, as a sender asks for a reflect by it.
     */
    static boolean asksCheckpoint(final AppState s, final String session, final String text) {
        final String checkpoint = s.session(session).map(x -> x.spec().checkpoint()).orElse("");
        String body = text.strip();
        int end = body.indexOf('\n');
        while (body.startsWith("[from ") && end > 0 && body.substring(0, end).strip().endsWith("]")) {
            body = body.substring(end + 1).strip();
            end = body.indexOf('\n');
        }
        return Reducer.isCheckpoint(body, checkpoint) || Reducer.isCheckpoint(body, SessionSpec.DEFAULT_CHECKPOINT);
    }

    /**
     * The notice for a checkpoint request the running checkpoint refuses: the checkpoint itself, the checkpoint
     * command sent as a session command, or a prompt from another session or instance that asks for it; empty for any
     * other intent. Every sender is refused alike; the reducer tells all but the window, whose controls are off
     * (Miguel, 2026-11-30).
     */
    static Optional<String> checkpointRefusal(final AppState s, final Intent i) {
        final boolean refuses = refused(s, i);
        return switch (i) {
            case Intent.Checkpoint(final String name, final String from) ->
                    refuses ? Optional.of(checkpointRefusal(name, from)) : Optional.empty();
            case Intent.SessionCommand(final String name, final String command, final String from) ->
                    refuses && asksCheckpoint(s, name, command)
                            ? Optional.of(checkpointRefusal(name, from)) : Optional.empty();
            case Intent.PromptSession(final String session, _, final String from, _) ->
                    refuses ? Optional.of(checkpointRefusal(session, from)) : Optional.empty();
            case Intent.RunText _, Intent.StartFresh _, Intent.SaveSession _, Intent.SetSessionModel _,
                    Intent.SetSessionEffort _, Intent.RemoveSession _, Intent.RemovePanel _,
                    Intent.ClearTranscript _,
                    Intent.AddPanel _, Intent.PlacePanel _, Intent.PinPanel _, Intent.PlaceView _, Intent.ClosePanel _,
                    Intent.RenamePanel _, Intent.MovePanel _, Intent.ReopenPanel _, Intent.FocusPanel _,
                    Intent.BindConnection _, Intent.BindSession _, Intent.OpenSession _, Intent.RefreshSql _,
                    Intent.RefreshView _, Intent.CancelRun _, Intent.SqlStarted _, Intent.SqlRows _,
                    Intent.SqlCompleted _, Intent.SqlFailed _, Intent.SqlCancelled _, Intent.SqlWarning _,
                    Intent.SaveConnection _, Intent.RemoveConnection _, Intent.AddFolder _, Intent.SaveFolders _,
                    Intent.FoldersRead _, Intent.LogbookRead _, Intent.OpenConnection _, Intent.CloseConnection _,
                    Intent.TestConnection _, Intent.ConnectionOpened _, Intent.ConnectionClosed _,
                    Intent.ConnectionFailed _, Intent.ExploreSchema _, Intent.SchemaChanged _, Intent.ConnectionLost _,
                    Intent.ConnectionTested _, Intent.ImportSessions _, Intent.StartSession _, Intent.StopSession _,
                    Intent.OrderSessions _, Intent.InterruptSession _, Intent.SessionStarted _, Intent.SessionRanAt _,
                    Intent.SessionInit _, Intent.SessionActivity _, Intent.SessionTasksChanged _,
                    Intent.SessionTurnRunning _, Intent.SessionTurnEnded _, Intent.SessionExited _,
                    Intent.SessionBranch _, Intent.SessionSubjectRead _, Intent.SessionEta _, Intent.SessionContext _,
                    Intent.ApprovalRequested _, Intent.ApprovalAnswered _, Intent.ApprovalWithdrawn _,
                    Intent.ShowView _, Intent.CloseView _, Intent.PinView _, Intent.SelectLowerTab _, Intent.Arrange _,
                    Intent.SessionLayout _, Intent.SessionFocus _, Intent.EditPanel _,
                    Intent.OpenFile _, Intent.OpenSubagent _, Intent.RunGradle _, Intent.CommandFinished _,
                    Intent.CancelCommand _, Intent.BrowseFolders _, Intent.WatchFolders _, Intent.FolderLoaded _,
                    Intent.ReposLoaded _, Intent.OpenChange _, Intent.ChangeRead _, Intent.DeleteFiles _,
                    Intent.RollBack _, Intent.RemoveFiles _, Intent.Unstage _, Intent.InstancesChanged _,
                    Intent.PlanUsageRead _, Intent.Notify _, Intent.DismissNotice _ -> Optional.empty();
        };
    }

    private static String checkpointRefusal(final String session, final String from) {
        return (from.isEmpty() ? "" : from + ": ") + "checkpoint not sent to " + session
                + ": its checkpoint is running, and no checkpoint interrupts or follows another (record 130)";
    }

    /**
     * Why a prompt from {@code from} must not start {@code session}, which is not running: only the user or one of its
     * creators starts a stopped session again (record 44); empty when it may, as for a session closed because comando
     * quit or whose process ended on its own.
     */
    private static Optional<String> startRefusal(final AppState s, final SessionState session, final String from) {
        if (from.isEmpty() || session.status().isUsable() || !session.stopped()
                || s.creators(session.name()).contains(from)) {
            return Optional.empty();
        }
        return Optional.of(from + " did not create session " + session.name()
                + ", which was stopped; only the user or its creator starts it "
                + "(record 44)");
    }

    /**
     * Why a prompt from {@code from} in {@code panel} is not sent, as {@link #runPrompt} says it; empty when it would be.
     */
    static Optional<String> promptRefusal(final AppState s, final PanelState panel, final String from) {
        if (panel.session().isEmpty()) {
            return Optional.of("Panel " + panel.title() + " has no session");
        }
        final Optional<SessionState> found = s.session(panel.session());
        if (found.isEmpty()) {
            return Optional.of("No session called " + panel.session());
        }
        if (found.get().status() == Status.CLOSING) {
            return Optional.of("Session " + found.get().name() + " is stopping");
        }
        return startRefusal(s, found.get(), from);
    }

    /**
     * Why {@code command} from {@code from} does not reach session {@code name}, as {@link #sessionCommand} decides it;
     * empty when it would be sent.
     */
    static Optional<String> commandRefusal(final AppState s, final String name, final String command, final String from) {
        final Optional<SessionState> found = s.session(name);
        if (found.isEmpty()) {
            return Optional.of("No session called " + name);
        }
        if (command.isBlank()) {
            return Optional.of("Session " + name + " has no command to send: its checkpoint command is empty");
        }
        if (found.get().status() == Status.CLOSING) {
            return Optional.of("Session " + name + " is stopping");
        }
        final Optional<PanelState> panel = s.panelsBoundToSession(name).stream().findFirst().or(() -> s.closedPanelOfSession(name));
        if (panel.isEmpty()) {
            return Optional.of("Session " + name + " has no panel; open it to send " + command);
        }
        return promptRefusal(s, panel.get(), from);
    }

    /** The agent an intent came from through an action tool; empty for the user's gestures and every other intent. */
    static String from(final Intent i) {
        return switch (i) {
            case Intent.RunText r -> r.from();
            case Intent.Checkpoint c -> c.from();
            case Intent.SessionCommand c -> c.from();
            case Intent.StartFresh f -> f.from();
            case Intent.SaveSession v -> v.from();
            case Intent.SetSessionModel m -> m.from();
            case Intent.SetSessionEffort e -> e.from();
            case Intent.RemoveSession r -> r.from();
            case Intent.RemovePanel r -> r.from();
            case Intent.ClearTranscript c -> c.from();
            case Intent.PromptSession p -> p.from();
            case Intent.AddPanel _, Intent.PlacePanel _, Intent.PinPanel _, Intent.PlaceView _, Intent.ClosePanel _,
                    Intent.RenamePanel _, Intent.MovePanel _, Intent.ReopenPanel _, Intent.FocusPanel _,
                    Intent.BindConnection _, Intent.BindSession _, Intent.OpenSession _, Intent.RefreshSql _,
                    Intent.RefreshView _, Intent.CancelRun _, Intent.SqlStarted _, Intent.SqlRows _,
                    Intent.SqlCompleted _, Intent.SqlFailed _, Intent.SqlCancelled _, Intent.SqlWarning _,
                    Intent.SaveConnection _, Intent.RemoveConnection _, Intent.AddFolder _, Intent.SaveFolders _,
                    Intent.FoldersRead _, Intent.LogbookRead _, Intent.OpenConnection _, Intent.CloseConnection _,
                    Intent.TestConnection _, Intent.ConnectionOpened _, Intent.ConnectionClosed _,
                    Intent.ConnectionFailed _, Intent.ExploreSchema _, Intent.SchemaChanged _, Intent.ConnectionLost _,
                    Intent.ConnectionTested _, Intent.ImportSessions _, Intent.StartSession _, Intent.StopSession _,
                    Intent.OrderSessions _, Intent.InterruptSession _, Intent.SessionStarted _, Intent.SessionRanAt _,
                    Intent.SessionInit _, Intent.SessionActivity _, Intent.SessionTasksChanged _,
                    Intent.SessionTurnRunning _, Intent.SessionTurnEnded _, Intent.SessionExited _,
                    Intent.SessionBranch _, Intent.SessionSubjectRead _, Intent.SessionEta _, Intent.SessionContext _,
                    Intent.ApprovalRequested _, Intent.ApprovalAnswered _, Intent.ApprovalWithdrawn _,
                    Intent.ShowView _, Intent.CloseView _, Intent.PinView _, Intent.SelectLowerTab _, Intent.Arrange _,
                    Intent.SessionLayout _, Intent.SessionFocus _, Intent.EditPanel _,
                    Intent.OpenFile _, Intent.OpenSubagent _, Intent.RunGradle _, Intent.CommandFinished _,
                    Intent.CancelCommand _, Intent.BrowseFolders _, Intent.WatchFolders _, Intent.FolderLoaded _,
                    Intent.ReposLoaded _, Intent.OpenChange _, Intent.ChangeRead _, Intent.DeleteFiles _,
                    Intent.RollBack _, Intent.RemoveFiles _, Intent.Unstage _, Intent.InstancesChanged _,
                    Intent.PlanUsageRead _, Intent.Notify _, Intent.DismissNotice _ -> "";
        };
    }

    static boolean isCompact(final String command) {
        return SessionSpec.COMPACT_COMMAND.equals(command.strip());
    }

    /**
     * {@code /compact} asked for while the session's checkpoint runs (the Compact action, the palette, an agent's
     * session_command): held, and sent once the checkpoint's turn has ended, as the session_checkpoint tool's is; a
     * checkpoint that fails, is interrupted or gives no summary drops it (Miguel, 2026-11-20).
     */
    static Transition holdCompaction(final Clock clock, final AppState s, final String name) {
        final AppState held = s.withSession(name, x -> x.withCheckpointCompacts(true));
        return Transition.of(notice(clock, held, Notice.Level.INFO, name + ": compacts once its checkpoint ends",
                Notice.session(name)));
    }

    static boolean locked(final AppState s, final String name) {
        return !name.isEmpty() && s.session(name).map(SessionState::isCheckpointing).orElse(false);
    }

    /**
     * A command (the checkpoint, {@code /compact}) runs as a prompt from the session's panel, as if the user had typed
     * it there.
     */
    static Transition sessionCommand(final Clock clock, final AppState s, final String name, final String command) {
        return sessionCommand(clock, s, name, command, "");
    }

    /** As {@link #sessionCommand(Clock, AppState, String, String)}, sent by {@code from}: see {@link #runPrompt}. */
    static Transition sessionCommand(final Clock clock, final AppState s, final String name, final String command, final String from) {
        final Optional<SessionState> found = s.session(name);
        if (found.isEmpty() || command.isBlank() || found.get().status() == Status.CLOSING) {
            return Transition.of(s);
        }
        // its own panel, else a document attached to it, else its own panel closed: the command shows in a panel
        final Optional<PanelState> panel = s.panelsBoundToSession(name).stream().findFirst().or(() -> s.closedPanelOfSession(name));
        if (panel.isEmpty()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, "Session " + name + " has no panel; open it to send "
                    + command, Notice.session(name)));
        }
        return runPrompt(clock, s, panel.get(), command, from);
    }

    /**
     * Empties the session's Session tab; the conversation itself is untouched. Refused while a turn runs: its blocks
     * are still being written.
     */
    static Transition clearTranscript(final Clock clock, final AppState s, final String name) {
        final Optional<SessionState> found = s.session(name);
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        if (found.get().isBusy()) {
            return Transition.of(notice(clock, s, Notice.Level.WARN, "Session " + name + " is working; clear it once the turn has ended",
                    Notice.session(name)));
        }
        return new Transition(s, List.of(new Effect.ClearTranscript(name)));
    }

    /** The chip and the sidebar say "interrupting" at once; the next activity or the turn's end replaces it. */
    static Transition interruptSession(final Clock clock, final AppState s, final String name) {
        return s.session(name)
                .filter(SessionState::isBusy)
                .map(x -> new Transition(s.withSession(x.withActivity("interrupting", clock.millis())),
                        List.<Effect>of(new Effect.InterruptClaude(name))))
                .orElse(Transition.of(s));
    }

    /**
     * A turn ended. The checkpoint's turn, once finished, sends {@code /compact}; the automatic checkpoint's compaction,
     * once it has ended normally with nothing queued, sends {@link Reducer#CONTINUE_PROMPT}; a turn that leaves the
     * context at or above {@code percent} of the session's context window (0 or below: never) runs the checkpoint, once
     * per crossing, at the turn the session falls due (records 129, 131). A crossing starts at a turn whose last model
     * call read less than the threshold, and the carry-on is followed by no automatic checkpoint until someone prompts
     * the session again.
     */
    static Transition turnEnded(final Clock clock, AppState s, final Intent.SessionTurnEnded i, final int percent) {
        Optional<SessionState> found = s.session(i.name());
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        // what the turn ran at no longer holds: the next turn starts at the session's own model and effort
        found = Optional.of(found.get().withInfo(found.get().info().turnEnded()));
        s = s.withSession(found.get());
        final long now = clock.millis();
        // a result while no turn ran made no model call (Claude Code sends one after a background agent's report): it
        // finished nothing
        final boolean ran = found.get().isBusy();
        if (i.error() && found.get().status() == Status.FAILED) {
            // a prompt to a session whose start failed: the start's error already stands, once
            final SessionState ended = found.get().withTurns(Math.max(0, i.queued()), now).withActivity("", now);
            return Transition.of(s.withSession(ran && !ended.isBusy() ? finished(s, ended, now) : ended));
        }
        SessionState x = found.get()
                .withTurns(Math.max(0, i.queued()), now)
                .withUsage(i.costUsd() >= 0 ? i.costUsd() : found.get().costUsd(),
                        i.contextTokens() >= 0 ? i.contextTokens() : found.get().contextTokens(),
                        i.contextWindow() > 0 ? i.contextWindow() : found.get().contextWindow(), now)
                .withActivity("", now);
        // a context a model call read: a compaction's own count leaves out the system prompt and the tools, which the
        // next call reads again, so neither the session falling due nor the automatic checkpoint goes by it (record 129)
        final boolean read = i.contextTokens() > 0 && !i.estimated();
        x = x.withReflection(x.reflection().afterTurn(read ? x.contextTokens() : -1L, x.contextWindow(), percent));
        AppState next = s.withSession(x);
        final List<Effect> effects = new ArrayList<>();
        // the user's own interrupt is an outcome, not a failure
        final boolean interrupted = i.error() && INTERRUPTED.equals(i.message());
        x = x.withLastTurnError(i.error() && !interrupted ? i.message() : "");
        // the checkpoint has finished once nothing runs, is queued or was handed to the background; a result that made
        // no model call and carries no text finished nothing
        final boolean checkpointDone = x.checkpointCompacts() && !x.isBusy() && !x.isAwaitingHandOff() && (ran || !i.result().isBlank());
        // a turn whose end reads no context is a compaction's: one held while it ran ends with it, never a second one
        final boolean compacts = checkpointDone && read && !i.error() && !i.result().isBlank();
        if (checkpointDone) {
            x = x.withCheckpointCompacts(false);
        }
        // the automatic checkpoint's /compact has ended once nothing runs: the session carries on when it ended
        // normally; an error or an interrupt keeps the session where it stopped (record 129's amendment)
        final boolean compaction = found.get().checkpointContinues() && (!found.get().checkpointCompacts() || !read)
                && !x.isBusy();
        final boolean continues = compaction && ran && !i.error() && !x.isAwaitingHandOff() && x.status().isUsable();
        // the automatic origin goes on to the compaction only when it is sent; every other end of the checkpoint ends it
        final boolean compactionContinues = compacts && x.checkpointContinues();
        if (compaction || checkpointDone) {
            x = x.withCheckpointContinues(false);
        }
        // the turns that ended count down to the checkpoint's own, interrupted or failed alike; with nothing left to
        // run, none is under way (record 130)
        final int ended = Math.max(0, found.get().pendingTurns() - x.pendingTurns());
        x = x.withCheckpointTurns(x.isBusy() ? Math.max(0, x.checkpointTurns() - ended) : 0);
        // the context a model call read fell below the threshold (after a compaction, in a new conversation): the next
        // crossing checkpoints again; a compaction's own count never re-arms, or the checkpoint would follow its own
        // carry-on without end
        final boolean above = Reflection.above(x.contextTokens(), x.contextWindow(), percent);
        if (read && Reflection.below(x.contextTokens(), x.contextWindow(), percent)) {
            x = x.withCheckpointArmed(true);
        }
        // at the threshold, the session's own turn finished: nothing queued, no background work out, no checkpoint
        // under way, a checkpoint command to run, and since the last carry-on someone's prompt or a call below the
        // threshold
        // a checkpoint command sent by hand (typed, Reflect, another session) whose own turn ended at or above the
        // threshold, read by a model call: the crossing's checkpoint has run, so only its compaction follows, with no
        // carry-on, as the user's reflect leaves the session waiting (Miguel, 2026-11-20). A compaction's own end reads
        // no context, and the tool's and the automatic checkpoint already compact.
        // work queued behind it runs instead, as it does after the automatic checkpoint: the reflect is done, nothing
        // compacts and no second checkpoint follows that work
        final boolean handCompacts = above && read && !i.error()
                && found.get().checkpointTurns() > 0 && x.checkpointTurns() == 0
                && !found.get().checkpointCompacts() && !found.get().checkpointContinues() && !checkpointDone
                && !x.isBusy() && !x.isAwaitingHandOff() && x.status().isUsable();
        final boolean automatic = !i.estimated() && !handCompacts && above && x.checkpointArmed() && !x.carriedOn()
                && !checkpointDone && !x.checkpointCompacts() && !i.error()
                && !x.isBusy() && !x.isAwaitingHandOff() && x.status().isUsable() && !x.spec().checkpoint().isBlank();
        next = next.withSession(x);
        if (interrupted) {
            next = notice(clock, next, Notice.Level.INFO, i.name() + ": interrupted", Notice.session(i.name()));
        } else if (i.error()) {
            next = notice(clock, next, Notice.Level.ERROR, i.name() + ": " + i.message(), Notice.session(i.name()));
        } else if (checkpointDone && !compacts && read) {
            // a compaction's own end reads no context: one held during it ends with it and warns of nothing
            next = notice(clock, next, Notice.Level.WARN, i.name() + ": the checkpoint ended without a summary; the conversation is kept",
                    Notice.session(i.name()));
        } else {
            next = clear(next, Notice.session(i.name()));
        }
        // the compaction, or the automatic checkpoint, runs from the session's panel as the Compact and Checkpoint
        // buttons do: the Session tab shows it
        final Transition follow = compacts || handCompacts
                ? sessionCommand(clock, next, i.name(), SessionSpec.COMPACT_COMMAND)
                : continues ? sessionCommand(clock, next, i.name(), Reducer.CONTINUE_PROMPT)
                : automatic ? checkpoint(clock, next, i.name(), true, "") : null;
        if (follow != null) {
            next = follow.state();
            effects.addAll(follow.effects());
            x = next.session(i.name()).orElse(x);
            if (automatic) {
                // sent or refused (no panel to send it from), this crossing has had its checkpoint
                x = x.withCheckpointArmed(false);
                next = next.withSession(x);
            }
            if (continues) {
                // sent or refused, the next automatic checkpoint waits for a prompt of the user's or another session's
                x = x.withCarriedOn(true);
                next = next.withSession(x);
            }
            if (handCompacts) {
                // this crossing has had its checkpoint; the compaction locks the session until it ends
                x = x.withCheckpointArmed(false).withCheckpointTurns(x.pendingTurns());
                next = next.withSession(x);
            }
            if (compacts) {
                // the compaction is the checkpoint's last turn: the session stays locked until it ends; the automatic
                // checkpoint's carries on after it
                x = x.withCheckpointTurns(x.pendingTurns()).withCheckpointContinues(compactionContinues);
                next = next.withSession(x);
            }
        }
        if (!x.isBusy()) {
            // a turn that hands work to the background has not finished it: the turn Claude Code starts when the work
            // ends notifies; a later turn that ends while older work runs on has finished; a failure always notifies
            if (!interrupted && (i.error() || ran && !x.isAwaitingHandOff())) {
                effects.add(new Effect.DesktopNotify(i.name(), i.error() ? "Turn failed: " + i.message() : "Turn finished"));
            }
            // the same outcome for the user to read; an interrupt is one too, though nothing tells the desktop of it
            if (i.error() && !interrupted || ran && !x.isAwaitingHandOff()) {
                next = next.withSession(finished(next, x, now));
            }
            // These tools can leave a call waiting after an interrupt. Other cards can belong to a Claude Code
            // background agent, and Claude Code cancels its abandoned calls. Keep cards while background work runs.
            if (!x.isWaiting()) {
                next = ApprovalRules.withdrawApprovals(next, i.name(), "the turn ended", effects,
                        a -> a.kind() == ApprovalKind.SQL_WRITE || a.kind() == ApprovalKind.TERMINAL
                                || ApprovalKind.ASK_USER.equals(a.toolName()));
            }
        }
        return new Transition(next, effects);
    }

    /**
     * A prompt from {@code i.from()} (empty for the user) to a session in its own panel: appended there and run, as
     * {@link Intent.EditPanel} and {@link Intent.RunText} from that sender would. A stopped session starts only for
     * the user or one of its creators (record 44); a prompt refused so is not appended either.
     */
    static Transition promptSession(final Clock clock, final AppState s, final Intent.PromptSession i) {
        final Optional<String> providerRefusal = providerRefusal(s, i);
        if (providerRefusal.isPresent()) {
            return Transition.of(notice(clock, s, Notice.Level.WARN,
                    providerRefusal.get(), Notice.session(i.session())));
        }
        final Optional<PanelState> home = s.homePanel(i.session());
        if (home.isEmpty()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, "Session " + i.session() + " has no open panel for the prompt from " + i.from(),
                    Notice.session(i.session())));
        }
        final PanelId panel = home.get().id();
        // refused before the edit, so the panel holds no prompt the sender may not run; a session stopping keeps the
        // run's own notice, which asks for the prompt again once it has stopped
        final Optional<String> breaker = s.session(i.session()).filter(x -> x.status() != Status.CLOSING)
                .flatMap(x -> startRefusal(s, x, i.from()));
        if (breaker.isPresent()) {
            return Transition.of(notice(clock, s, Notice.Level.WARN, breaker.get(), Notice.panel(panel.value())));
        }
        final Transition edited = PanelRules.editPanel(clock, s, new Intent.EditPanel(panel, i.text(), EditMode.APPEND, i.from()));
        final Transition ran = QueryRules.runText(clock, edited.state(),
                new Intent.RunText(panel, i.text(), Target.CLAUDE, i.from()));
        final List<Effect> effects = new ArrayList<>(edited.effects());
        // the sender is the mark the transcript draws the prompt by: a header the user types is the user's
        final boolean delivered = !i.from().isEmpty();
        for (final Effect e : ran.effects()) {
            effects.add(delivered && e instanceof Effect.SendToClaude send ? send.asDelivered() : e);
        }
        return new Transition(ran.state(), effects);
    }

    /** Why {@code i} is not sent, as {@link #promptSession} decides it; empty when it would be. */
    static Optional<String> promptSessionRefusal(final AppState s, final Intent.PromptSession i) {
        final Optional<String> refusal = providerRefusal(s, i);
        return refusal.isPresent() ? refusal : s.homePanel(i.session()).map(p -> promptRefusal(s, p, i.from()))
                .orElseGet(() -> Optional.of("Session " + i.session() + " has no open panel for the prompt from "
                        + i.from()));
    }

    static Transition sessionActivity(final Clock clock, final AppState s, final Intent.SessionActivity i) {
        return Transition.of(s.withSession(i.name(), x -> x.withActivity(i.activity(), clock.millis())));
    }

    static Transition sessionTasksChanged(final Clock clock, final AppState s, final Intent.SessionTasksChanged i) {
        return Transition.of(s.withSession(i.name(), x -> {
            final SessionState y = x.withTasks(i.open(), clock.millis());
            // the session's background work has returned, whichever turn left it: an outcome, once no reading turn
            // takes over (see Attention)
            return x.isWaiting() && !y.isWaiting() && !y.isBusy() && y.lastTurnError().isEmpty()
                    ? finished(s, y, clock.millis()) : y;
        }));
    }

    static Transition sessionTurnRunning(final Clock clock, final AppState s, final Intent.SessionTurnRunning i) {
        return Transition.of(s.withSession(i.name(), x -> x.isBusy() ? x : x.withTurns(1, clock.millis())));
    }

    private static Optional<String> providerRefusal(final AppState s, final Intent.PromptSession i) {
        if (i.provider().isEmpty()) {
            return Optional.empty();
        }
        final Intent.PromptSession.ProviderRun run = i.provider().orElseThrow();
        final boolean current = s.session(i.session()).filter(x -> x.status() == Status.OPEN
                && x.startedMillis() == run.startedMillis() && Engine.of(x.spec().model()) == run.engine()).isPresent();
        return current ? Optional.empty()
                : Optional.of("provider changed before dispatch [session=" + i.session() + ']');
    }
}
