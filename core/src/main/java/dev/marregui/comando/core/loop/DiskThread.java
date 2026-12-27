package dev.marregui.comando.core.loop;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The one platform thread that waits for the disk. A force to the disk blocks in the kernel: made on a virtual thread
 * it holds that thread's carrier, and the scheduler starts another in its place, so writers that force at once grow the
 * carriers past the cores. Here they hand the force over and park until it is done.
 * <p>
 * A caller waits until its work has ended, for a bound: past it the caller gets a failure and the work is given up. A
 * finish that has begun cannot be, and the caller waits until it ends, so what it hears is what happened. The event
 * thread, which {@link #eventThreadIs} names, must not wait that long: past a short bound of its own it returns and the
 * work goes on behind it, a failure logged and told to {@link #onLateFailure}'s listener. The tasks waiting are bounded
 * too: a caller that finds no place within its bound gets a failure. Work that does not complete is undone, whoever
 * hears of it, and tasks run in the order they were handed over. An interrupt neither ends the wait nor is lost.
 * <p>
 * Like the {@link Watchdog} it belongs to the process and nobody closes it: the thread starts with the first task and
 * ends once it has had none for {@link #IDLE_MILLIS}. It is a daemon, so a process about to end calls {@link #drain}
 * for what callers left behind. Any thread may call.
 */
public final class DiskThread {

    /** Tasks waiting or running at once; chosen: more writers than comando has sessions, stores and panels. */
    private static final int CAPACITY = 64;
    /** Half of the 200 ms an event may hold the event thread. */
    private static final long EVENT_WAIT_MILLIS = 100;
    /** Chosen: a burst of writes shares one thread, and a comando at rest has none. */
    private static final long IDLE_MILLIS = 5_000;
    private static final System.Logger LOG = System.getLogger(DiskThread.class.getName());
    /** Chosen: longer than the pause between the writes of one event, shorter than that between two of a person's. */
    private static final long SLOW_MILLIS = 1_000;
    /** A force took this long at most when measured: a wait within it does not count as a slow disk's. */
    private static final long USUAL_MILLIS = 30;
    /** Chosen: a caller goes on with what it wrote, so only a disk that has stopped answering ends its wait. */
    private static final long WAIT_MILLIS = 10_000;
    private static final DiskThread SHARED = new DiskThread("disk-force", CAPACITY, IDLE_MILLIS, WAIT_MILLIS,
            EVENT_WAIT_MILLIS);

    private final int capacity;
    private final EventWait eventWait;
    private final String name;
    /** Held from before a task is handed over until it has ended, so the executor's queue is never full. */
    private final Semaphore places;
    private final long waitMillis;
    private final Executor worker;
    /** Written by the thread that starts the application, read by every caller on a platform thread. */
    private volatile BooleanSupplier onEventThread = () -> false;
    /** Written by the thread that starts or closes the application, read by the disk thread. */
    private volatile BiConsumer<String, Throwable> lateFailures = (_, _) -> { };

    DiskThread(final String name, final int capacity, final long idleMillis, final long waitMillis,
            final long eventWaitMillis) {
        this.capacity = capacity;
        this.eventWait = new EventWait(TimeUnit.MILLISECONDS.toNanos(eventWaitMillis));
        this.name = name;
        this.places = new Semaphore(capacity, true);
        this.waitMillis = waitMillis;
        this.worker = Threads.platformStrand(name, capacity, idleMillis);
    }

    public static DiskThread shared() {
        return SHARED;
    }

    /**
     * Waits until every task handed over before this call has ended, {@code waitMillis} at most; for a process about
     * to end, which would cut short what callers left behind.
     *
     * @return false when some had not ended by then, which is logged
     */
    public boolean drain(final long waitMillis) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        final Job last = new Job("drain", () -> { }, () -> { }, _ -> { });
        if (handOver(last, deadlineNanos) && last.endsBy(deadlineNanos)) {
            eventWait.over();
            return true;
        }
        LOG.log(System.Logger.Level.WARNING, "the disk did not take every write in time [thread=" + name
                + ", unfinished=" + unfinished() + ", waitedMillis=" + waitMillis + ']');
        return false;
    }

    /**
     * Has {@code onEventThread} say whether the thread that calls it is the event thread, the one caller that leaves a
     * slow disk's work behind. The application says so as it starts; until then no thread is taken for it.
     */
    public void eventThreadIs(final BooleanSupplier onEventThread) {
        this.onEventThread = onEventThread;
    }

    /**
     * Has {@code listener}, in place of the one before, told of each failure of a task whose caller had returned
     * without one: the task's name and why it failed. It is called once per task, on the disk thread, which waits for
     * it; a caller that got a failure of its own is told nothing twice.
     */
    public void onLateFailure(final BiConsumer<String, Throwable> listener) {
        lateFailures = listener;
    }

    /**
     * Runs {@code task} and then {@code finish} on the disk thread, and returns once both have run. The event thread
     * alone returns after 100 ms at most even so, and both still run behind it; its calls that follow one that waited
     * long share its bound, so the writes of one event do not add their waits up.
     *
     * @param what   names the task in the log and to the listener of late failures
     * @param finish what makes the task's work visible; it runs only after a {@code task} that did not fail
     * @param undo   takes back what the task did, given why; called once when {@code finish} did not complete, on the
     *               disk thread or, for a task never handed over, on the caller's
     * @throws IOException the task's own failure when the caller still waits for it (an unchecked one is thrown as it
     *                     is); no place among the waiting tasks; or, on any but the event thread, a disk that did
     *                     not answer within 10 s: {@code finish} does not run after that. Once it has begun the
     *                     caller waits until it ends, however long that takes
     */
    public void run(final String what, final Task task, final Task finish, final Consumer<Throwable> undo)
            throws IOException {
        final Job job = new Job(what, task, finish, undo);
        // the event thread is a platform thread, so a virtual one need not ask the toolkit
        if (!Thread.currentThread().isVirtual() && onEventThread.getAsBoolean()) {
            runLeaving(job);
        } else {
            runWaiting(job);
        }
    }

    /** Waits until {@code condition} holds or the deadline passes; an interrupt meanwhile is set again on return. */
    private static boolean await(final long deadlineNanos, final Condition condition) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return condition.within(Math.max(0L, deadlineNanos - System.nanoTime()));
                } catch (final InterruptedException _) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** For a caller that can wait: it hears how the job ended, or that it was given up. */
    private void runWaiting(final Job job) throws IOException {
        final long waitNanos = TimeUnit.MILLISECONDS.toNanos(waitMillis);
        final long deadlineNanos = System.nanoTime() + waitNanos;
        handOverOrFail(job, deadlineNanos);
        if (!job.endsBy(deadlineNanos)) {
            if (job.giveUp()) {
                throw new IOException("the disk did not answer, task given up [thread=" + name + ", task="
                        + about(job) + ']');
            }
            // its finish has begun and cannot be called back: a failure told now would be false once it completes
            for (boolean told = false; !job.endsBy(System.nanoTime() + waitNanos); told = true) {
                if (!told) {
                    LOG.log(System.Logger.Level.WARNING, "the disk did not answer, task still finishing [thread=" + name
                            + ", task=" + about(job) + ']');
                }
            }
        }
        job.rethrow();
    }

    /** For the event thread: it leaves the job behind once its wait is spent. */
    private void runLeaving(final Job job) throws IOException {
        final long startNanos = System.nanoTime();
        final long waitNanos = eventWait.leftNanos(startNanos);
        final boolean left;
        try {
            handOverOrFail(job, startNanos + waitNanos);
            left = !job.endsBy(startNanos + waitNanos) && job.leave();
        } finally {
            eventWait.waited(startNanos, System.nanoTime());
        }
        if (left) {
            LOG.log(System.Logger.Level.WARNING, "the disk is slow, task goes on behind its caller [thread=" + name
                    + ", task=" + about(job) + ']');
            return;
        }
        job.rethrow();
    }

    private void handOverOrFail(final Job job, final long deadlineNanos) throws IOException {
        if (!handOver(job, deadlineNanos)) {
            final IOException full = new IOException("the disk thread's queue stayed full, task left out [thread="
                    + name + ", task=" + about(job) + ']');
            job.undo(full);
            throw full;
        }
    }

    /** Queues {@code job}; false when no place came free by the deadline. */
    private boolean handOver(final Job job, final long deadlineNanos) {
        if (!await(deadlineNanos, leftNanos -> places.tryAcquire(leftNanos, TimeUnit.NANOSECONDS))) {
            return false;
        }
        try {
            worker.execute(job);
        } catch (final RuntimeException | Error e) {
            places.release(); // it never started
            job.undo(e);
            throw e;
        }
        return true;
    }

    /** The job's name and what goes with it in a message: how full the queue is and how long ago it was asked for. */
    private String about(final Job job) {
        return job.what + ", unfinished=" + unfinished() + ", capacity=" + capacity + ", waitedMillis="
                + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - job.askedNanos);
    }

    private int unfinished() {
        return capacity - places.availablePermits();
    }

    /** What the disk thread runs. */
    @FunctionalInterface
    public interface Task {
        void run() throws IOException;
    }

    @FunctionalInterface
    private interface Condition {
        boolean within(long leftNanos) throws InterruptedException;
    }

    /** Where a job stands between its caller and the disk thread. */
    private enum Stage {
        /** Its caller waits, and may still give it up. */
        WAITED_FOR,
        /** Its caller waits, and its finish has begun. */
        FINISHING,
        /** Its caller has returned; it goes on. */
        LEFT,
        /** Its caller got a failure; its finish must not run. */
        GIVEN_UP,
        ENDED
    }

    /**
     * How long the event thread may still wait. What a wait takes beyond a force's usual time is counted against one
     * bound until the disk has not been slow for {@link #SLOW_MILLIS}; once that is spent it does not wait.
     */
    private static final class EventWait {

        private final long boundNanos;
        private final long usualNanos;
        private long slowNanos;
        private long slowSinceNanos;

        EventWait(final long boundNanos) {
            this.boundNanos = boundNanos;
            this.usualNanos = Math.min(boundNanos / 2, TimeUnit.MILLISECONDS.toNanos(USUAL_MILLIS));
        }

        synchronized long leftNanos(final long nowNanos) {
            if (nowNanos - slowSinceNanos > TimeUnit.MILLISECONDS.toNanos(SLOW_MILLIS)) {
                slowNanos = 0L;
            }
            final long leftNanos = boundNanos - slowNanos;
            return leftNanos > usualNanos ? leftNanos : 0L;
        }

        /** The disk has taken all it was given: the next caller has the whole bound. */
        synchronized void over() {
            slowNanos = 0L;
        }

        synchronized void waited(final long startNanos, final long endNanos) {
            final long overNanos = endNanos - startNanos - usualNanos;
            if (overNanos > 0L) {
                slowNanos += overNanos;
                slowSinceNanos = endNanos;
            }
        }
    }

    /** One task handed over: its outcome goes to the caller, or to the log and the listener once that has left. */
    private final class Job implements Runnable {

        private final long askedNanos = System.nanoTime();
        private final CountDownLatch done = new CountDownLatch(1);
        private final Task finish;
        /** Moved on by the disk thread and by the caller; each step is a compare-and-set, so one of them decides. */
        private final AtomicReference<Stage> stage = new AtomicReference<>(Stage.WAITED_FOR);
        private final Task task;
        private final Consumer<Throwable> undo;
        private final String what;
        /** Written by the disk thread before the stage is {@link Stage#ENDED}, read by the caller after that. */
        private Throwable failure;

        Job(final String what, final Task task, final Task finish, final Consumer<Throwable> undo) {
            this.finish = finish;
            this.task = task;
            this.undo = undo;
            this.what = what;
        }

        @Override
        public void run() {
            try {
                boolean finished = false;
                try {
                    finished = work();
                } catch (final IOException | RuntimeException | Error e) {
                    failure = e;
                }
                if (!finished) {
                    final Throwable why = failure != null ? failure
                            : new IOException("the caller gave the task up [thread=" + name + ", task="
                                    + about(this) + ']');
                    undo(why);
                    if (why.getSuppressed().length > 0) {
                        failure = why; // the caller has told of the rest
                    }
                }
                final Stage last = stage.getAndSet(Stage.ENDED);
                if (failure != null && (last == Stage.LEFT || last == Stage.GIVEN_UP)) {
                    LOG.log(System.Logger.Level.WARNING, "a task its caller no longer waits for failed [thread="
                            + name + ", task=" + about(this) + ']', failure);
                }
                if (failure != null && last == Stage.LEFT) {
                    tellLate();
                }
            } finally {
                places.release();
                done.countDown();
            }
        }

        boolean endsBy(final long deadlineNanos) {
            return await(deadlineNanos, leftNanos -> done.await(leftNanos, TimeUnit.NANOSECONDS));
        }

        /** The caller tells of a failure; false when the finish has begun or the task has ended. */
        boolean giveUp() {
            return stage.compareAndSet(Stage.WAITED_FOR, Stage.GIVEN_UP);
        }

        /** The caller waits no longer and hears of no failure; false when the task has ended after all. */
        boolean leave() {
            return stage.compareAndSet(Stage.WAITED_FOR, Stage.LEFT)
                    || stage.compareAndSet(Stage.FINISHING, Stage.LEFT);
        }

        void rethrow() throws IOException {
            switch (failure) {
                case null -> { }
                case final IOException e -> throw e;
                case final RuntimeException e -> throw e;
                case final Error e -> throw e;
                default -> throw new IllegalStateException("a task failed as none can [task=" + what + ']', failure);
            }
        }

        /** Takes the work back because of {@code why}, which keeps a failure to do so as suppressed. */
        void undo(final Throwable why) {
            try {
                undo.accept(why);
            } catch (final RuntimeException | Error e) {
                why.addSuppressed(e);
            }
        }

        /** Tells the listener; its own failure is logged, so the disk thread goes on. */
        private void tellLate() {
            try {
                lateFailures.accept(what, failure);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "the listener of late failures failed [thread=" + name + ", task="
                        + what + ']', e);
            }
        }

        /** Runs the task and its finish; false when its caller gave it up before the finish. */
        private boolean work() throws IOException {
            if (stage.get() == Stage.GIVEN_UP) {
                return false;
            }
            task.run();
            if (!stage.compareAndSet(Stage.WAITED_FOR, Stage.FINISHING) && stage.get() == Stage.GIVEN_UP) {
                return false;
            }
            finish.run();
            return true;
        }
    }
}
