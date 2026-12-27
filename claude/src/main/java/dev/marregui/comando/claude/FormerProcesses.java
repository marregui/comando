package dev.marregui.comando.claude;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * What an adapter's start waits for so that two processes never write one conversation: the runs asked to end and not
 * seen ended, and the sessions removed whose run may not have been asked yet. A run whose engine has ended is waited
 * for no longer once every step of its stop was made: what it started and no signal ends, another user's process for
 * one, writes no conversation. Thread-safe: each session's strand adds its own and waits for the others'.
 *
 * @param <S> the adapter's session
 * @param <R> the adapter's run, one engine process of a session with what it started
 */
public final class FormerProcesses<S, R> {

    /** How long a killed process is given to be gone: a choice, ample for the system to end it. */
    static final long KILLED_WAIT_MILLIS = 500;
    private static final System.Logger LOG = System.getLogger(FormerProcesses.class.getName());
    /** How often a wait looks: a choice, too short for a user to notice. */
    private static final long LOOK_MILLIS = 20;

    private final Function<S, String> conversationOfSession;
    private final Function<R, String> conversationOfRun;
    private final Predicate<R> ended;
    private final Predicate<R> engineAlive;
    private final Function<R, List<ProcessHandle>> living;
    private final long waitNanos;
    private final ConcurrentHashMap<R, Stop> asked = new ConcurrentHashMap<>();
    private final Set<S> leaving = ConcurrentHashMap.newKeySet();

    /**
     * All but {@code wait}, which bounds each {@link #await}, are read from the strands of other sessions: both
     * conversations, empty while unknown; {@code ended}, whether a run's engine process and all it started have ended;
     * {@code engineAlive}, whether the engine process itself still runs; {@code living}, what it started and still
     * runs.
     */
    public FormerProcesses(
            final Function<S, String> conversationOfSession,
            final Function<R, String> conversationOfRun,
            final Predicate<R> ended,
            final Predicate<R> engineAlive,
            final Function<R, List<ProcessHandle>> living,
            final Duration wait
    ) {
        this.conversationOfSession = conversationOfSession;
        this.conversationOfRun = conversationOfRun;
        this.ended = ended;
        this.engineAlive = engineAlive;
        this.living = living;
        this.waitNanos = wait.toNanos();
    }

    /** Adds {@code run}, about to be asked to end; the ones that have ended go. */
    public void asked(final R run) {
        asked.keySet().removeIf(ended);
        asked.putIfAbsent(run, Stop.ASKED);
    }

    /** The runs asked to end and not seen ended: one whose program exited stays while something it started runs. */
    public Set<R> asked() {
        return Set.copyOf(asked.keySet());
    }

    /** Every step of the stop of {@code run}, one of the asked, was made: what is left of it was sent SIGKILL. */
    public void killed(final R run) {
        asked.computeIfPresent(run, (_, stop) -> new Stop(true, System.nanoTime(), stop.told));
    }

    /** Adds {@code session}, removed just now; {@link #left} once its run, if it has one, is among the asked. */
    public void leaving(final S session) {
        leaving.add(session);
    }

    public void left(final S session) {
        leaving.remove(session);
    }

    /** The sessions removed whose run may not have been asked to end, or is being ended. */
    public Set<S> leaving() {
        return Set.copyOf(leaving);
    }

    /**
     * Waits until no run of {@code conversation} that was asked to end, or whose session was removed, still runs; what
     * a run's engine left running after every step of its stop is logged once and not waited for. False when one still
     * runs after the bound; true at once for no conversation, and when {@code dropped} says that {@code self}'s start
     * is to start nothing. An interrupt, which must make {@code dropped} true, stays set.
     */
    public boolean await(final String conversation, final S self, final BooleanSupplier dropped) {
        final long startNanos = System.nanoTime();
        while (!dropped.getAsBoolean() && runs(conversation, self)) {
            if (System.nanoTime() - startNanos >= waitNanos) {
                return false;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(LOOK_MILLIS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt(); // the close cuts the strand: dropped from now on
            }
        }
        return true;
    }

    private boolean runs(final String conversation, final S self) {
        if (conversation.isEmpty()) {
            return false;
        }
        // the sessions first: a removed one leaves that set only once its run is in the other
        return leaving.stream().anyMatch(s -> s != self && conversationOfSession.apply(s).equals(conversation))
                || asked.entrySet().stream().anyMatch(e -> conversationOfRun.apply(e.getKey()).equals(conversation)
                        && holds(conversation, e.getKey(), e.getValue()));
    }

    /** Whether {@code run} keeps a start of its conversation waiting; logs what it leaves running at the first no. */
    private boolean holds(final String conversation, final R run, final Stop stop) {
        if (ended.test(run)) {
            return false;
        }
        if (!stop.killed || engineAlive.test(run)
                || System.nanoTime() - stop.killedNanos < TimeUnit.MILLISECONDS.toNanos(KILLED_WAIT_MILLIS)) {
            return true;
        }
        if (stop.told) {
            return false;
        }
        final List<Long> pids = living.apply(run).stream().map(ProcessHandle::pid).toList();
        if (pids.isEmpty()) {
            return false; // the last of it ended since the look above
        }
        if (!asked.replace(run, stop, new Stop(true, stop.killedNanos, true))) {
            return true; // another start told it just now, or the stop went on: the next look decides
        }
        LOG.log(System.Logger.Level.WARNING, "a former process has ended but not all it started, which no signal ends; "
                + "its conversation starts beside it [conversation=" + conversation + ", pids=" + pids + ']');
        return false;
    }

    /**
     * How far the stop of a run has come.
     *
     * @param killed      whether every step of it was made
     * @param killedNanos when, from {@link System#nanoTime}; 0 until then
     * @param told        whether what it could not end was logged
     */
    private record Stop(boolean killed, long killedNanos, boolean told) {
        static final Stop ASKED = new Stop(false, 0, false);
    }
}
