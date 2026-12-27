package dev.marregui.comando.core.state;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;

/**
 * A configured session and its live status.
 *
 * @param pendingTurns      prompts sent and not yet answered by a {@code result}
 * @param usage             what the session has spent and how full its context is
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
 * @param checkpoint        where the session stands with its checkpoint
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
        Usage usage,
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
        Checkpoint checkpoint,
        SessionSubject subject,
        SessionEta eta,
        boolean stopped) {

    public SessionState {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(error, "error");
        Objects.requireNonNull(info, "info");
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(branch, "branch");
        Objects.requireNonNull(lastTurnError, "lastTurnError");
        Objects.requireNonNull(reflection, "reflection");
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(eta, "eta");
        tasks = List.copyOf(tasks);
        if (pendingTurns < 0) {
            throw new IllegalArgumentException("pendingTurns is negative");
        }
    }

    public static SessionState closed(final SessionSpec spec) {
        return new SessionState(spec, Status.CLOSED, "", SessionInfo.NONE, 0, Usage.NONE, 0L, "", "", 0L, "",
                List.of(), 0L, false, 0L, Reflection.FRESH, Checkpoint.FRESH, SessionSubject.NONE,
                SessionEta.NONE, false);
    }

    public String name() {
        return spec.name();
    }

    /** See {@link Usage#costUsd}. */
    public double costUsd() {
        return usage.costUsd();
    }

    /** See {@link Usage#contextTokens}. */
    public long contextTokens() {
        return usage.contextTokens();
    }

    /** See {@link Usage#contextWindow}. */
    public long contextWindow() {
        return usage.contextWindow();
    }

    /** See {@link Checkpoint#compacts}. */
    public boolean checkpointCompacts() {
        return checkpoint.compacts();
    }

    /** See {@link Checkpoint#armed}. */
    public boolean checkpointArmed() {
        return checkpoint.armed();
    }

    /** See {@link Checkpoint#turns}. */
    public int checkpointTurns() {
        return checkpoint.turns();
    }

    /** See {@link Checkpoint#continues}. */
    public boolean checkpointContinues() {
        return checkpoint.continues();
    }

    /** See {@link Checkpoint#carriedOn}. */
    public boolean carriedOn() {
        return checkpoint.carriedOn();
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
        return isBusy() && (checkpoint.turns() > 0 || checkpoint.compacts());
    }

    /**
     * A checkpoint follows the running turn, or the next one, once it ends at or above the threshold: one already waits
     * behind the running turn, or the automatic one is to run, as the session is armed, has a checkpoint command, and
     * no carry-on or checkpoint of this crossing stands in the way (record 129).
     */
    public boolean awaitsCheckpoint() {
        return checkpoint.turns() > 1
                || checkpoint.armed() && !checkpoint.carriedOn() && !isCheckpointing()
                && !spec.checkpoint().isBlank();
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
     * first heard of it, a new one starts {@code nowMillis}. When the last one ends while no turn runs, the work
     * has returned.
     */
    public SessionState withTasks(final List<BackgroundTask> open, final long nowMillis) {
        final List<BackgroundTask> next = new ArrayList<>(open.size());
        for (final BackgroundTask t : open) {
            final long heardMillis = tasks.stream().filter(k -> k.id().equals(t.id()))
                    .mapToLong(BackgroundTask::startedMillis).findFirst().orElse(nowMillis);
            next.add(new BackgroundTask(t.id(), t.kind(), t.description(), heardMillis));
        }
        if (next.equals(tasks)) {
            return this;
        }
        final long returnedAtMillis = !tasks.isEmpty() && next.isEmpty() && !isBusy() ? nowMillis
                : next.isEmpty() ? returnedMillis : 0L;
        final boolean added = next.stream().anyMatch(t -> tasks.stream().noneMatch(k -> k.id().equals(t.id())));
        final boolean handed = !next.isEmpty() && (handedOff || added && isBusy());
        return with(c -> {
            c.tasks = next;
            c.returnedMillis = returnedAtMillis;
            c.handedOff = handed;
        });
    }

    /** No background work: the session's process ended, and its tasks with it. */
    public SessionState withoutTasks() {
        return tasks.isEmpty() && returnedMillis == 0L && !handedOff ? this
                : with(c -> {
                    c.tasks = List.of();
                    c.returnedMillis = 0L;
                    c.handedOff = false;
                });
    }

    public SessionState withSpec(final SessionSpec newSpec) {
        return with(c -> c.spec = newSpec);
    }

    /**
     * A session that stopped, or failed to start, no longer has a start time, nor an automatic checkpoint to carry on
     * from: its process, and the checkpoint's turn with it, has ended.
     */
    public SessionState withStatus(final Status newStatus, final String newError) {
        final boolean ended = newStatus == Status.CLOSED || newStatus == Status.FAILED;
        final boolean stays = stopped && !newStatus.isUsable();
        return with(c -> {
            c.status = newStatus;
            c.error = newError;
            c.startedMillis = ended ? 0L : startedMillis;
            c.checkpoint = checkpoint.withContinues(!ended && checkpoint.continues());
            c.stopped = stays;
        });
    }

    /** The session was stopped, so record 44's circuit breaker holds until a start; see {@link #stopped}. */
    public SessionState withStopped() {
        return stopped ? this : with(c -> c.stopped = true);
    }

    /**
     * The process started at {@code atMillis}; a start reported again for a process already running keeps the first
     * time.
     */
    public SessionState withStarted(final long atMillis) {
        return startedMillis > 0L ? this : with(c -> c.startedMillis = atMillis);
    }

    public SessionState withReflection(final Reflection newReflection) {
        return newReflection.equals(reflection) ? this : with(c -> c.reflection = newReflection);
    }

    /** Whether the end of the running turn compacts the conversation; see {@link #checkpointCompacts}. */
    public SessionState withCheckpointCompacts(final boolean compacts) {
        return withCheckpoint(checkpoint.withCompacts(compacts));
    }

    /**
     * Whether the next turn that ends at or above the threshold runs the automatic checkpoint; see
     * {@link #checkpointArmed}.
     */
    public SessionState withCheckpointArmed(final boolean armed) {
        return withCheckpoint(checkpoint.withArmed(armed));
    }

    /**
     * Whether the end of the automatic checkpoint's compaction prompts the session to go on; see
     * {@link #checkpointContinues}.
     */
    public SessionState withCheckpointContinues(final boolean continues) {
        return withCheckpoint(checkpoint.withContinues(continues));
    }

    /** Whether the carry-on prompt has run with no prompt of someone's since; see {@link #carriedOn}. */
    public SessionState withCarriedOn(final boolean carried) {
        return withCheckpoint(checkpoint.withCarriedOn(carried));
    }

    /** The turns still to end before the running checkpoint, or its compaction, has; see {@link #checkpointTurns}. */
    public SessionState withCheckpointTurns(final int turns) {
        return withCheckpoint(checkpoint.withTurns(turns));
    }

    /**
     * {@code newInfo} in place of the info, the last activity's time left as it was: the info only changed in detail.
     */
    public SessionState withInfo(final SessionInfo newInfo) {
        return newInfo.equals(info) ? this : withInfo(newInfo, lastActivityMillis);
    }

    public SessionState withInfo(final SessionInfo newInfo, final long atMillis) {
        return with(c -> {
            c.info = newInfo;
            c.lastActivityMillis = atMillis;
        });
    }

    /**
     * The pending turn count; a busy stretch starts its clock when it begins and stops it when it ends, and a turn
     * that starts clears the last turn's failure. A busy stretch that starts runs to the default deadline unless the
     * session's declared task still runs, which spans turns; one that ends adds its length to the turn history and ends
     * a run of its own.
     */
    public SessionState withTurns(final int pending, final long atMillis) {
        final boolean starts = pendingTurns == 0 && pending > 0;
        final boolean ends = pendingTurns > 0 && pending == 0 && turnStartedMillis > 0L;
        final long beganMillis = pending == 0 ? 0L : starts ? atMillis : turnStartedMillis;
        SessionEta nextEta = eta;
        if (starts && !(eta.run().running() && eta.run().source() != SessionEta.Run.Source.DEFAULT)) {
            nextEta = eta.withRun(new SessionEta.Run(atMillis, atMillis + eta.defaultTurnMillis(),
                    SessionEta.Run.Source.DEFAULT, -1, 0L, 0L));
        } else if (ends) {
            nextEta = eta.withTurn(atMillis - turnStartedMillis);
            if (nextEta.run().running() && nextEta.run().source() == SessionEta.Run.Source.DEFAULT) {
                nextEta = nextEta.withRun(nextEta.run().endedAt(atMillis));
            }
        }
        final SessionEta changedEta = nextEta;
        return with(c -> {
            c.pendingTurns = pending;
            c.lastActivityMillis = atMillis;
            c.turnStartedMillis = beganMillis;
            c.lastTurnError = starts ? "" : lastTurnError;
            c.returnedMillis = starts ? 0L : returnedMillis;
            c.handedOff = !starts && handedOff;
            c.eta = changedEta;
        });
    }

    /** How the last turn ended: a message when it failed, empty when it finished or was interrupted. */
    public SessionState withLastTurnError(final String message) {
        return with(c -> c.lastTurnError = message);
    }

    public SessionState withUsage(final double cost, final long tokens, final long window, final long atMillis) {
        return with(c -> {
            c.usage = new Usage(cost, tokens, window);
            c.lastActivityMillis = atMillis;
        });
    }

    /** The context as a model call or the stored conversation reports it; a value at 0 or below keeps the one known. */
    public SessionState withContext(final long tokens, final long window) {
        final Usage next = usage.withContext(tokens, window);
        return next.equals(usage) ? this : with(c -> c.usage = next);
    }

    public SessionState withActivity(final String newActivity, final long atMillis) {
        return with(c -> {
            c.lastActivityMillis = atMillis;
            c.activity = newActivity;
        });
    }

    public SessionState withSubject(final SessionSubject newSubject) {
        return newSubject.equals(subject) ? this : with(c -> c.subject = newSubject);
    }

    public SessionState withBranch(final String newBranch) {
        return with(c -> c.branch = newBranch);
    }

    public SessionState withEta(final SessionEta newEta) {
        return newEta.equals(eta) ? this : with(c -> c.eta = newEta);
    }

    private SessionState withCheckpoint(final Checkpoint next) {
        return next.equals(checkpoint) ? this : with(c -> c.checkpoint = next);
    }

    /** This state with the components {@code change} sets, and every other one as it is. */
    private SessionState with(final Consumer<Copy> change) {
        final Copy copy = new Copy(this);
        change.accept(copy);
        return copy.build();
    }

    /** The components of a state while a copy of it is made. */
    private static final class Copy {
        private SessionSpec spec;
        private Status status;
        private String error;
        private SessionInfo info;
        private int pendingTurns;
        private Usage usage;
        private long lastActivityMillis;
        private String activity;
        private String branch;
        private long turnStartedMillis;
        private String lastTurnError;
        private List<BackgroundTask> tasks;
        private long returnedMillis;
        private boolean handedOff;
        private long startedMillis;
        private Reflection reflection;
        private Checkpoint checkpoint;
        private SessionSubject subject;
        private SessionEta eta;
        private boolean stopped;

        private Copy(final SessionState s) {
            spec = s.spec;
            status = s.status;
            error = s.error;
            info = s.info;
            pendingTurns = s.pendingTurns;
            usage = s.usage;
            lastActivityMillis = s.lastActivityMillis;
            activity = s.activity;
            branch = s.branch;
            turnStartedMillis = s.turnStartedMillis;
            lastTurnError = s.lastTurnError;
            tasks = s.tasks;
            returnedMillis = s.returnedMillis;
            handedOff = s.handedOff;
            startedMillis = s.startedMillis;
            reflection = s.reflection;
            checkpoint = s.checkpoint;
            subject = s.subject;
            eta = s.eta;
            stopped = s.stopped;
        }

        private SessionState build() {
            return new SessionState(spec, status, error, info, pendingTurns, usage, lastActivityMillis, activity,
                    branch, turnStartedMillis, lastTurnError, tasks, returnedMillis, handedOff, startedMillis,
                    reflection, checkpoint, subject, eta, stopped);
        }
    }
}
