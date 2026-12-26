package dev.marregui.comando.core.loop;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.reduce.Transition;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;

/**
 * The single thread that owns the state. Intents from every producer enter one queue; the loop applies
 * each with the reducer, publishes the new state, hands the effects out in order, then tells listeners.
 *
 * <p>The state is published through a volatile field, so any thread reads a complete, consistent
 * snapshot. Effect handlers and listeners run on this thread and must only hand work off.</p>
 *
 * <p>An intent that takes {@link #STALL_MILLIS} or more is a stall, told once it ends with the part that took
 * longest (the observers, the reducer, an effect, the listeners). The shared {@link Watchdog} looks at the loop every
 * {@link #PERIOD_MILLIS}; an intent still applying at {@link #HANG_MILLIS} is a hang, told then with the loop's stack,
 * so a part that blocks is seen while it blocks, not only if it ever ends.</p>
 *
 * <p>A {@link RuntimeException} from any part ends that part only; the loop goes on with the next, and an effect that
 * failed comes back as an {@link Intent.EffectFailed}, so the state does not wait for an event that never comes. An
 * {@link Error} leaves the state it was building unknown, so it stops the loop for good: it is logged with its stack,
 * the callback of {@link #onStopped} runs so the user is told, and every later {@link #dispatch} is refused with an
 * error line, once, rather than queued for a thread that is gone.</p>
 */
public final class StateLoop implements IntentSink, AutoCloseable {

    /** The shared watchdog's own period (records 66, 82). */
    public static final long PERIOD_MILLIS = Watchdog.PERIOD_MILLIS;
    /** An intent this long is told as a stall: the EDT's own limit (records 48, 66), chosen, not measured. */
    public static final long STALL_MILLIS = 200;
    /** An intent still applying this long is reported with the loop's stack. */
    public static final long HANG_MILLIS = 1_000;

    /** How long {@link #close} waits for the loop to apply what was queued before it. */
    static final long CLOSE_MILLIS = 2_000;
    private static final System.Logger LOG = System.getLogger(StateLoop.class.getName());
    private static final Intent STOP = new Intent.Notify(Notice.Level.INFO, "stop", false);

    private final LinkedBlockingQueue<Intent> queue = new LinkedBlockingQueue<>();
    /** The queue's depth and peak, for the metrics log ({@link Queues}). */
    private final Queues.Gauge queued = Queues.gauge("intents");
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<IntentObserver> observers = new CopyOnWriteArrayList<>();
    private final Reducer reducer;
    private final EffectHandler effects;
    private final Thread thread;
    /** Runs {@link #stopped} once an {@link Error} ended the loop; made with it, so telling allocates nothing. */
    private final Thread stoppedTeller;
    private final long stallMillis;
    private final long hangMillis;
    private final Consumer<Stall> stalls;
    private final AtomicBoolean failureTold = new AtomicBoolean();
    /** Intents whose reduction failed, by class: the first failure's stack is logged, the later ones counted. */
    private final Watchdog.Repeats reduceFailures = new Watchdog.Repeats(LOG, Watchdog.Repeats.TELL_EVERY_NANOS);
    /** As {@link #reduceFailures}, for a failure outside the reducer while an intent is applied. */
    private final Watchdog.Repeats applyFailures = new Watchdog.Repeats(LOG, Watchdog.Repeats.TELL_EVERY_NANOS);
    /**
     * The look at the loop on the shared {@link Watchdog}, from the start to the close. Written by the thread that
     * starts the loop; read by the thread that closes it.
     */
    private volatile AutoCloseable watchdog;
    /** Written by the thread that applies an intent, the loop's once it runs; read by any thread. */
    private volatile AppState state;
    /** Written by the thread that closes the loop; read by {@link #dispatch} on any thread. */
    private volatile boolean halted;
    /**
     * Set by {@link #close} when the loop's thread outlives the wait for it: the parts that close after the loop are
     * going, so the intents still applied hand out no effects from then on. Read by the loop's thread per effect.
     */
    private volatile boolean outlived;
    /**
     * The {@link Error} that stopped the loop's thread; null while it runs. Written once, by the loop's thread as it
     * stops; read by {@link #dispatch} on any thread, to refuse intents from then on, and by tests.
     */
    private volatile Error failure;
    /** Runs when an {@link Error} stops the loop. Written by the thread that wires the loop; read by the loop's. */
    private volatile Runnable stopped = () -> {
    };
    /** Written by the thread that applies an intent; read by it and by the watchdog's thread. */
    private volatile Busy busy;
    // confined to the thread applying an intent
    private long partStartNanos;
    private String slowestPart;
    private long slowestNanos = -1;
    private Intent applying;
    /** The last notice of a hang the loop gave itself: a hang in applying it is logged, not told by another. */
    private Intent hangNotice;
    // the watchdog's own: the start of the intent last told as a hang
    private long hangTold = Long.MIN_VALUE;
    // written by the watchdog's log of a hang, read by the log of its end on the loop's thread
    private volatile Logged hangLogged;

    public StateLoop(final AppState initial, final Reducer reducer, final EffectHandler effects) {
        this(initial, reducer, effects, STALL_MILLIS, HANG_MILLIS, null);
    }

    /** With other limits and a receiver of every stall in place of the log; for tests. */
    StateLoop(final AppState initial, final Reducer reducer, final EffectHandler effects, final long stallMillis,
            final long hangMillis, final Consumer<Stall> stalls) {
        this.state = initial;
        this.reducer = reducer;
        this.effects = effects;
        this.stallMillis = stallMillis;
        this.hangMillis = hangMillis;
        this.stalls = stalls == null ? this::log : stalls;
        this.thread = Thread.ofPlatform().name("comando-reducer").daemon(true).unstarted(this::run);
        this.stoppedTeller = Thread.ofPlatform().name("comando-reducer-stopped").daemon(true)
                .unstarted(() -> stopped.run());
    }

    public StateLoop start() {
        thread.start();
        watchdog = Watchdog.shared().watch(this::look);
        return this;
    }

    @Override
    public void dispatch(final Intent intent) {
        final Error failed = failure;
        if (failed != null) {
            if (failureTold.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.ERROR, "the reducer has stopped; intents are dropped from now on [intent="
                        + intent.getClass().getSimpleName() + ", cause=" + failed + ']');
            }
            return;
        }
        if (!halted) {
            queued.added();
            queue.add(intent);
        }
    }

    public AppState state() {
        return state;
    }

    public void addListener(final Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(final Listener listener) {
        listeners.remove(listener);
    }

    public void addObserver(final IntentObserver observer) {
        observers.add(observer);
    }

    /** Has {@code callback} run, on a thread of its own, if an {@link Error} stops the loop; set before the start. */
    public void onStopped(final Runnable callback) {
        stopped = callback;
    }

    /** Applies one intent on the caller's thread; for tests that drive the loop without its thread. */
    @TestOnly
    public void applyNow(final Intent intent) {
        apply(intent);
    }

    /**
     * Stops after the intents already queued, waiting {@link #CLOSE_MILLIS} at most. A loop still running then is
     * logged with its stack and hands out no effects from then on. Idempotent.
     */
    @Override
    public void close() {
        if (halted) {
            return;
        }
        halted = true; // later dispatches are dropped; everything queued before the marker still applies
        queued.added();
        queue.add(STOP);
        try {
            thread.join(CLOSE_MILLIS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            // the parts after the loop close now: what it still applies reaches none of them
            outlived = true;
            LOG.log(System.Logger.Level.WARNING, "the reducer did not stop within " + CLOSE_MILLIS
                    + " ms; its effects are dropped from now on:\n" + format(thread.getStackTrace()));
        }
        // a failure counted since its last line is told before the loop goes
        reduceFailures.flush();
        applyFailures.flush();
        final AutoCloseable w = watchdog;
        if (w != null) {
            try {
                w.close();
            } catch (final Exception e) {
                LOG.log(System.Logger.Level.WARNING, "cannot stop watching the loop", e);
            }
        }
    }

    /** The {@link Error} that stopped the loop, or null while it runs; for tests. */
    @TestOnly
    Error failure() {
        return failure;
    }

    /** Whether the loop's thread outlived {@link #close}, so its effects are dropped; for tests. */
    @TestOnly
    boolean outlived() {
        return outlived;
    }

    private static String format(final StackTraceElement[] frames) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(frames.length, 40); i++) {
            sb.append("\tat ").append(frames[i]).append('\n');
        }
        return sb.toString();
    }

    private void run() {
        // ends at the STOP marker, not at the halt flag, so the intents queued before close still apply
        while (true) {
            Intent intent;
            try {
                intent = queue.take();
                queued.removed();
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
            if (intent == STOP) {
                Queues.drop("intents", queued);
                return;
            }
            try {
                apply(intent);
            } catch (final RuntimeException e) {
                applyFailures.failed(intent.getClass(), "cannot apply an intent",
                        "intent=" + intent.getClass().getSimpleName(), e, System.nanoTime());
            } catch (final Error e) {
                // the state the intent was building is unknown: no later intent may build on it
                failure = e;
                try {
                    queue.clear();
                    Queues.drop("intents", queued); // else the metrics log shows the dropped intents as waiting
                    LOG.log(System.Logger.Level.ERROR, "the reducer stopped on an error; comando no longer updates"
                            + " [intent=" + intent.getClass().getSimpleName() + ']', e);
                } finally {
                    stoppedTeller.start(); // also when the log itself fails: the user is still told
                }
                return;
            }
        }
    }

    private void apply(final Intent intent) {
        final long start = System.nanoTime();
        applying = intent;
        try {
            enter(start, "observe");
            for (final IntentObserver o : observers) {
                try {
                    o.observe(intent);
                } catch (final RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "cannot tell an observer [observer=" + o.getClass().getName()
                            + ", intent=" + intent.getClass().getSimpleName() + ']', e);
                }
            }
            final AppState previous = state;
            Transition t;
            enter(start, "reduce " + intent.getClass().getSimpleName());
            try {
                t = reducer.apply(previous, intent);
            } catch (final RuntimeException e) {
                reduceFailures.failed(intent.getClass(), "reducer failed",
                        "intent=" + intent.getClass().getSimpleName(), e, System.nanoTime());
                return;
            }
            state = t.state();
            for (final Effect effect : t.effects()) {
                if (outlived) {
                    LOG.log(System.Logger.Level.DEBUG, "effect dropped, the loop outlived its close [effect="
                            + effect.getClass().getSimpleName() + ']');
                    continue;
                }
                enter(start, "effect " + effect.getClass().getSimpleName());
                try {
                    effects.handle(effect);
                } catch (final RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "effect failed [effect=" + effect.getClass().getSimpleName()
                            + ']', e);
                    // an error notice asks for a desktop notification: one that fails must not ask for the next
                    if (!(effect instanceof Effect.DesktopNotify)) {
                        dispatch(new Intent.EffectFailed(effect, e.getMessage()));
                    }
                }
            }
            if (previous != t.state()) {
                enter(start, "listeners");
                for (final Listener l : listeners) {
                    try {
                        l.onState(previous, t.state());
                    } catch (final RuntimeException e) {
                        LOG.log(System.Logger.Level.ERROR, "cannot notify a listener [listener=" + l.getClass()
                                .getName() + ']', e);
                    }
                }
            }
        } finally {
            finish(start);
        }
    }

    /** Ends the part under way, keeping it if it is the slowest so far, and starts {@code part}. */
    private void enter(final long start, final String part) {
        final long now = System.nanoTime();
        final Busy b = busy;
        if (b != null && b.sinceNanos() == start && now - partStartNanos > slowestNanos) {
            slowestNanos = now - partStartNanos;
            slowestPart = b.part();
        }
        partStartNanos = now;
        busy = part == null ? null : new Busy(start, part, Thread.currentThread());
    }

    private void finish(final long start) {
        enter(start, null);
        final long millis = (System.nanoTime() - start) / 1_000_000;
        if (millis >= stallMillis) {
            stalls.accept(new Stall(slowestPart, millis, true, "", start));
        }
        slowestPart = null;
        slowestNanos = -1;
        applying = null;
    }

    /**
     * One look at the loop, on the watchdog's thread every period until the close, which comes after the loop has
     * applied what was queued, so the shutdown is watched too.
     */
    private void look() {
        final Busy b = busy;
        if (b != null && b.sinceNanos() != hangTold) {
            final long millis = (System.nanoTime() - b.sinceNanos()) / 1_000_000;
            if (millis >= hangMillis) {
                hangTold = b.sinceNanos();
                stalls.accept(new Stall(b.part(), millis, false, format(b.thread().getStackTrace()), b.sinceNanos()));
            }
        }
    }

    /**
     * A stall below the hang limit is a line, a hang a warning with the stack while it holds and a warning when it
     * ends; the user hears of one that lasted the hang limit or more, since nothing in the window changed meanwhile,
     * unless what hung was the notice of the hang before. A click on the notice opens the log at the hang's stack, or
     * at the end's line when the hang ended before the watchdog looked.
     */
    private void log(final Stall stall) {
        if (!stall.ended()) {
            // known before the entry is written: the intent can end while the log writes it
            hangLogged = new Logged(stall.sinceNanos(), System.currentTimeMillis());
            LOG.log(System.Logger.Level.WARNING, "the reducer has not finished an intent for " + stall.millis()
                    + " ms [part="
                    + stall.part() + "]:\n" + stall.stack());
        } else if (stall.millis() >= hangMillis) {
            final long at = System.currentTimeMillis();
            LOG.log(System.Logger.Level.WARNING, "the reducer finished an intent after " + stall.millis() + " ms [part="
                    + stall.part() + ']');
            if (applying == hangNotice) {
                return; // a window too slow to show the notice would raise the next one for ever
            }
            final Logged hang = hangLogged;
            final long where = hang != null && hang.sinceNanos() == stall.sinceNanos() ? hang.atMillis() : at;
            hangNotice = new Intent.Notify(Notice.Level.WARN, "comando stopped updating for " + stall.millis()
                    + " ms; click to see where in the log", false, Notice.log(where));
            dispatch(hangNotice);
        } else {
            LOG.log(System.Logger.Level.INFO, "the reducer was busy for " + stall.millis() + " ms [part=" + stall.part()
                    + ']');
        }
    }

    /** Receives every state change: {@code previous} and {@code next} differ by one intent. */
    @FunctionalInterface
    public interface Listener {
        void onState(AppState previous, AppState next);
    }

    /** Receives the effects of each transition. */
    @FunctionalInterface
    public interface EffectHandler {
        void handle(Effect effect);
    }

    /** Sees every intent before it is applied: the replay log. */
    @FunctionalInterface
    public interface IntentObserver {
        void observe(Intent intent);
    }

    /**
     * A stall as the loop tells it.
     *
     * @param part   what the loop was applying: {@code observe}, {@code reduce <Intent>}, {@code effect <Effect>} or
     *               {@code listeners}; when ended, the part that took longest
     * @param millis how long the intent had been applying, or took when ended
     * @param ended  false for a hang told while the intent still applies, true once the intent is done
     * @param stack  the loop's stack at the hang; empty when ended
     * @param sinceNanos the {@link System#nanoTime} the intent started at, which ties a hang to its end
     */
    record Stall(String part, long millis, boolean ended, String stack, long sinceNanos) {
    }

    /** The hang whose stack the log holds: the intent's start and the time just before the entry was written. */
    private record Logged(long sinceNanos, long atMillis) {
    }

    /** What the loop applies now: the intent's start, the part, the thread; null when idle. */
    private record Busy(long sinceNanos, String part, Thread thread) {
    }
}
