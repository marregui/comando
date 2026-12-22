package dev.marregui.comando.core.state;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;

/**
 * A configured session and its live status.
 *
 * @param pendingTurns      prompts sent and not yet answered by a {@code result}
 * @param costUsd           spend Claude Code reports for this process
 * @param contextTokens     the context size: input tokens, cache included, of the latest model call or turn
 * @param contextWindow     the model's context window as last reported, 0 when unknown
 * @param activity          what the session is doing now ("calling the model", "compacting", a tool name), empty when
 *                          idle
 * @param branch            git branch of the working directory, empty when unknown
 * @param turnStartedMillis when the running turn began (the first prompt of a busy stretch), 0 when idle
 * @param lastTurnError     why the last turn failed, empty when it finished, was interrupted, or a new turn has started
 * @param tasks             background work the session started and Claude Code reports still open, oldest first
 * @param returnedMillis    when the last background task ended while no turn ran, 0 otherwise: Claude Code starts a
 *                          turn of its own to read the result, and until it does the work is not finished
 * @param handedOff         the last turn added background work that is still open: that turn's outcome is the work's,
 *                          still to come
 * @param startedMillis     when the session's process started, 0 while it does not run
 * @param reflection        whether the session is due its checkpoint
 * @param checkpointCompacts the session_checkpoint tool's command, or the automatic checkpoint's, runs: when its turn
 *                          ends, the conversation is compacted
 * @param checkpointArmed   a model call has read the context below the checkpoint threshold since the last checkpoint
 *                          command: the next turn that ends at or above it runs the automatic checkpoint
 * @param checkpointTurns   the turns still to end, the session's queue up to and including a checkpoint command or the
 *                          {@code /compact} that follows it; 0 when none is under way. See {@link #isCheckpointing()}
 * @param checkpointContinues the automatic checkpoint runs, its command or the {@code /compact} that follows it: when
 *                          the compaction's turn ends normally, the session is prompted to carry on with its work
 *                          (record 129's amendment); cleared on every way the checkpoint can end otherwise
 * @param carriedOn         the automatic checkpoint's carry-on prompt was sent and neither a prompt of the user's or
 *                          of another session's has run since nor a model call has read the context below the
 *                          threshold: a turn that ends at or above it then runs no automatic checkpoint, so a
 *                          compaction that cannot get below it does not repeat the checkpoint and its carry-on
 * @param subject           what the session's own writes say it works on (record 138)
 * @param eta               when the session says its step and its task's goal end; kept across turns and the
 *                          process's restarts until its next estimate, not saved
 * @param stopped           someone stopped the session in this run of comando and nobody has started it since: only the
 *                          user or one of its creators starts it again (record 44's circuit breaker); a session closed
 *                          because comando quit, or whose process ended on its own, is not stopped
 */
public record SessionState(
        SessionSpec spec,
        Status status,
        String error,
        SessionInfo info,
        int pendingTurns,
        double costUsd,
        long contextTokens,
        long contextWindow,
        long lastActivityMillis,
        String activity,
        String branch,
        long turnStartedMillis,
        String lastTurnError,
        List<BackgroundTask> tasks,
        long returnedMillis,
        boolean handedOff,
        long startedMillis,
        Reflection reflection,
        boolean checkpointCompacts,
        boolean checkpointArmed,
        int checkpointTurns,
        boolean checkpointContinues,
        boolean carriedOn,
        SessionSubject subject,
        SessionEta eta,
        boolean stopped) {

    public SessionState {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(error, "error");
        Objects.requireNonNull(info, "info");
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(branch, "branch");
        Objects.requireNonNull(lastTurnError, "lastTurnError");
        Objects.requireNonNull(reflection, "reflection");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(eta, "eta");
        tasks = List.copyOf(tasks);
        if (pendingTurns < 0) {
            throw new IllegalArgumentException("pendingTurns is negative");
        }
        if (checkpointTurns < 0) {
            throw new IllegalArgumentException("checkpointTurns is negative");
        }
    }

    public static SessionState closed(final SessionSpec spec) {
        return new SessionState(spec, Status.CLOSED, "", SessionInfo.NONE, 0, 0.0, 0L, 0L, 0L, "", "", 0L, "",
                List.of(), 0L, false, 0L, Reflection.FRESH, false, true, 0, false, false, SessionSubject.NONE,
                SessionEta.NONE, false);
    }

    public String name() {
        return spec.name();
    }

    public boolean isBusy() {
        return pendingTurns > 0;
    }

    /**
     * A checkpoint runs: its command, typed or sent by any route, or the {@code /compact} that follows the Checkpoint
     * button's or the automatic one, is queued or running (record 130). The session's views are read-only meanwhile;
     * only an interrupt or a stop acts on it. Derived, never stored: a session with no turn running is never locked, so
     * a checkpoint whose turn ended in any way, interrupted, failed or with its process, has lifted it.
     */
    public boolean isCheckpointing() {
        return isBusy() && (checkpointTurns > 0 || checkpointCompacts);
    }

    /**
     * A checkpoint follows the running turn, or the next one, once it ends at or above the threshold: one already waits
     * behind the running turn, or the automatic one is to run, as the session is armed, has a checkpoint command, and
     * no carry-on or checkpoint of this crossing stands in the way (record 129).
     */
    public boolean awaitsCheckpoint() {
        return checkpointTurns > 1
                || checkpointArmed && !carriedOn && !isCheckpointing() && !spec.checkpoint().isBlank();
    }

    /** No turn runs, but background work the session started has not ended: its answer is still to come. */
    public boolean isWaiting() {
        return pendingTurns == 0 && !tasks.isEmpty();
    }

    /**
     * Waiting, and the last turn is what started that work: its outcome is the work's. A later turn that ends while
     * older work runs on is an outcome of its own.
     */
    public boolean isAwaitingHandOff() {
        return isWaiting() && handedOff;
    }

    /** What the session waits on: the task's description when there is one, else how many tasks; empty when none. */
    public String waitingFor() {
        if (tasks.isEmpty()) {
            return "";
        }
        if (tasks.size() == 1) {
            final String d = tasks.getFirst().description();
            return d.isBlank() ? "1 background task" : d;
        }
        return tasks.size() + " background tasks";
    }

    /**
     * The background work came back less than {@code graceMillis} ago and the turn that reads it has not started: the
     * work is not finished yet. Bounded, so a return that starts no turn does not keep the session going.
     */
    public boolean isReturning(final long nowMillis, final long graceMillis) {
        return returnedMillis > 0L && pendingTurns == 0 && nowMillis - returnedMillis < graceMillis;
    }

    /** When the oldest open background task started, 0 when none. */
    public long waitingSinceMillis() {
        return tasks.isEmpty() ? 0L : tasks.getFirst().startedMillis();
    }

    /**
     * The background tasks Claude Code reports open now, the whole set; a task already known keeps the time comando
     * first heard of it, a new one starts {@code now}. When the last one ends while no turn runs, the work has
     * returned.
     */
    public SessionState withTasks(final List<BackgroundTask> open, final long now) {
        final List<BackgroundTask> next = new ArrayList<>(open.size());
        for (final BackgroundTask t : open) {
            final long started = tasks.stream().filter(k -> k.id().equals(t.id())).mapToLong(BackgroundTask::startedMillis).findFirst().orElse(now);
            next.add(new BackgroundTask(t.id(), t.kind(), t.description(), started));
        }
        if (next.equals(tasks)) {
            return this;
        }
        final long returned = !tasks.isEmpty() && next.isEmpty() && !isBusy() ? now : next.isEmpty() ? returnedMillis : 0L;
        final boolean added = next.stream().anyMatch(t -> tasks.stream().noneMatch(k -> k.id().equals(t.id())));
        final boolean handed = !next.isEmpty() && (handedOff || added && isBusy());
        return new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow, lastActivityMillis, activity,
                branch, turnStartedMillis, lastTurnError, next, returned, handed, startedMillis, reflection,
                        checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject,
                        eta, stopped);
    }

    /** No background work: the session's process ended, and its tasks with it. */
    public SessionState withoutTasks() {
        return tasks.isEmpty() && returnedMillis == 0L && !handedOff ? this
                : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow, lastActivityMillis, activity,
                branch, turnStartedMillis, lastTurnError, List.of(), 0L, false, startedMillis, reflection,
                        checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject,
                        eta, stopped);
    }

    public SessionState withSpec(final SessionSpec newSpec) {
        return new SessionState(newSpec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis,
                        handedOff, startedMillis, reflection, checkpointCompacts, checkpointArmed, checkpointTurns,
                                checkpointContinues, carriedOn, subject, eta, stopped);
    }

    /**
     * A session that stopped, or failed to start, no longer has a start time, nor an automatic checkpoint to carry on
     * from: its process, and the checkpoint's turn with it, has ended.
     */
    public SessionState withStatus(final Status newStatus, final String newError) {
        final boolean ended = newStatus == Status.CLOSED || newStatus == Status.FAILED;
        final boolean stays = stopped && !newStatus.isUsable();
        return new SessionState(spec, newStatus, newError, info, pendingTurns, costUsd, contextTokens, contextWindow, lastActivityMillis, activity, branch,
                turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, ended ? 0L : startedMillis, reflection, checkpointCompacts,
                checkpointArmed, checkpointTurns, !ended && checkpointContinues, carriedOn, subject, eta, stays);
    }

    /** The session was stopped, so record 44's circuit breaker holds until a start; see {@link #stopped}. */
    public SessionState withStopped() {
        return stopped ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens,
                contextWindow, lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks,
                returnedMillis, handedOff, startedMillis, reflection, checkpointCompacts, checkpointArmed,
                checkpointTurns, checkpointContinues, carriedOn, subject, eta, true);
    }

    /** The process started at {@code at}; a start reported again for a process already running keeps the first time. */
    public SessionState withStarted(final long at) {
        return startedMillis > 0L ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow, lastActivityMillis, activity,
                branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, at, reflection,
                        checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject,
                        eta, stopped);
    }

    public SessionState withReflection(final Reflection newReflection) {
        return newReflection.equals(reflection) ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow, lastActivityMillis,
                activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis,
                        newReflection, checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues,
                                carriedOn, subject, eta, stopped);
    }

    /** Whether the end of the running turn compacts the conversation; see {@link #checkpointCompacts}. */
    public SessionState withCheckpointCompacts(final boolean compacts) {
        return compacts == checkpointCompacts ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection,
                compacts, checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject, eta, stopped);
    }

    /** Whether the next turn that ends at or above the threshold runs the automatic checkpoint; see {@link #checkpointArmed}. */
    public SessionState withCheckpointArmed(final boolean armed) {
        return armed == checkpointArmed ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection,
                checkpointCompacts, armed, checkpointTurns, checkpointContinues, carriedOn, subject, eta, stopped);
    }

    /** Whether the end of the automatic checkpoint's compaction prompts the session to go on; see {@link #checkpointContinues}. */
    public SessionState withCheckpointContinues(final boolean continues) {
        return continues == checkpointContinues ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection,
                checkpointCompacts, checkpointArmed, checkpointTurns, continues, carriedOn, subject, eta, stopped);
    }

    /** Whether the carry-on prompt has run with no prompt of someone's since; see {@link #carriedOn}. */
    public SessionState withCarriedOn(final boolean carried) {
        return carried == carriedOn ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection,
                checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues, carried, subject, eta,
                stopped);
    }

    /** The turns still to end before the running checkpoint, or its compaction, has; see {@link #checkpointTurns}. */
    public SessionState withCheckpointTurns(final int turns) {
        return turns == checkpointTurns ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection,
                checkpointCompacts, checkpointArmed, turns, checkpointContinues, carriedOn, subject, eta, stopped);
    }

    /**
     * {@code newInfo} in place of the info, the last activity's time left as it was: the info only changed in detail.
     */
    public SessionState withInfo(final SessionInfo newInfo) {
        return newInfo.equals(info) ? this : withInfo(newInfo, lastActivityMillis);
    }

    public SessionState withInfo(final SessionInfo newInfo, final long at) {
        return new SessionState(spec, status, error, newInfo, pendingTurns, costUsd, contextTokens, contextWindow, at,
                activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis,
                        reflection, checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues,
                                carriedOn, subject, eta, stopped);
    }

    /**
     * The pending turn count; a busy stretch starts its clock when it begins and stops it when it ends, and a turn
     * that starts clears the last turn's failure. A busy stretch that starts runs to the default deadline unless the
     * session's declared task still runs, which spans turns; one that ends adds its length to the turn history and ends
     * a run of its own.
     */
    public SessionState withTurns(final int pending, final long at) {
        final boolean starts = pendingTurns == 0 && pending > 0;
        final boolean ends = pendingTurns > 0 && pending == 0 && turnStartedMillis > 0L;
        final long started = pending == 0 ? 0L : starts ? at : turnStartedMillis;
        SessionEta nextEta = eta;
        if (starts && !(eta.run().running() && eta.run().source() != SessionEta.Run.Source.DEFAULT)) {
            nextEta = eta.withRun(new SessionEta.Run(at, at + eta.defaultTurnMillis(), SessionEta.Run.Source.DEFAULT, -1, 0L, 0L));
        } else if (ends) {
            nextEta = eta.withTurn(at - turnStartedMillis);
            if (nextEta.run().running() && nextEta.run().source() == SessionEta.Run.Source.DEFAULT) {
                nextEta = nextEta.withRun(nextEta.run().endedAt(at));
            }
        }
        return new SessionState(spec, status, error, info, pending, costUsd, contextTokens, contextWindow, at, activity, branch, started,
                starts ? "" : lastTurnError, tasks, starts ? 0L : returnedMillis, !starts && handedOff, startedMillis,
                        reflection, checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues,
                                carriedOn, subject, nextEta, stopped);
    }

    /** How the last turn ended: a message when it failed, empty when it finished or was interrupted. */
    public SessionState withLastTurnError(final String message) {
        return new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow, lastActivityMillis, activity,
                branch, turnStartedMillis, message, tasks, returnedMillis, handedOff, startedMillis, reflection,
                        checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject,
                        eta, stopped);
    }

    public SessionState withUsage(final double cost, final long tokens, final long window, final long at) {
        return new SessionState(spec, status, error, info, pendingTurns, cost, tokens, window, at, activity, branch,
                turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection,
                        checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject,
                        eta, stopped);
    }

    /** The context as a model call or the stored conversation reports it; a value at 0 or below keeps the one known. */
    public SessionState withContext(final long tokens, final long window) {
        final long t = tokens > 0 ? tokens : contextTokens;
        final long w = window > 0 ? window : contextWindow;
        return t == contextTokens && w == contextWindow ? this
                : new SessionState(spec, status, error, info, pendingTurns, costUsd, t, w, lastActivityMillis, activity, branch, turnStartedMillis,
                lastTurnError, tasks, returnedMillis, handedOff, startedMillis, reflection, checkpointCompacts,
                        checkpointArmed, checkpointTurns, checkpointContinues, carriedOn, subject, eta, stopped);
    }

    public SessionState withActivity(final String newActivity, final long at) {
        return new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow, at,
                newActivity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff,
                        startedMillis, reflection, checkpointCompacts, checkpointArmed, checkpointTurns,
                                checkpointContinues, carriedOn, subject, eta, stopped);
    }

    public SessionState withSubject(final SessionSubject newSubject) {
        return newSubject.equals(subject) ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd,
                contextTokens,
                contextWindow, lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks,
                        returnedMillis, handedOff,
                startedMillis, reflection, checkpointCompacts, checkpointArmed, checkpointTurns, checkpointContinues,
                        carriedOn, newSubject, eta, stopped);
    }

    public SessionState withBranch(final String newBranch) {
        return new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens, contextWindow,
                lastActivityMillis, activity, newBranch, turnStartedMillis, lastTurnError, tasks, returnedMillis,
                        handedOff, startedMillis, reflection, checkpointCompacts, checkpointArmed, checkpointTurns,
                                checkpointContinues, carriedOn, subject, eta, stopped);
    }

    public SessionState withEta(final SessionEta newEta) {
        return newEta.equals(eta) ? this : new SessionState(spec, status, error, info, pendingTurns, costUsd, contextTokens,
                contextWindow, lastActivityMillis, activity, branch, turnStartedMillis, lastTurnError, tasks, returnedMillis,
                handedOff, startedMillis, reflection, checkpointCompacts, checkpointArmed, checkpointTurns,
                checkpointContinues, carriedOn, subject, newEta, stopped);
    }
}
