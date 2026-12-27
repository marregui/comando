package dev.marregui.comando.core.loop;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [DiskThread] runs what blocks on the disk on one platform thread, its caller waiting for a bound.
/// - A task and its finish run on the named thread, and a failure of either, an [Error] too, is undone and reaches the
///   caller.
/// - The event thread leaves a held disk after its bound, while every other caller, platform or virtual, waits on; the
///   event thread's next calls share that bound.
/// - What the event thread left runs behind it, and its failure is undone, logged and told to the listener, which
///   hears of no failure a caller got itself.
/// - Any other caller past its bound gets a failure, and the finish does not run; one that had begun is waited for.
/// - A task that finds no place within the bound is left out, undone, and its caller told.
/// - A drain returns once the tasks before it have ended, or after its bound.
/// - An interrupt neither ends the wait nor is lost.
/// - The thread ends once it has had nothing to do, and no task is lost while it does.
class DiskThreadTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    /// Long enough for the thread to outlive the pauses inside one test.
    private static final long IDLE_MILLIS = 30_000;
    private static final long SHORT_WAIT_MILLIS = 50;
    /// A bound within which even a slow machine has begun a task on a disk thread with nothing else to do.
    private static final long BEGUN_WAIT_MILLIS = 500;

    /// The task and its finish see a daemon platform thread of the given name, not their caller, and have run in that
    /// order when the call returns; nothing is undone.
    @Test
    void aTaskRunsOnTheNamedPlatformThreadBeforeTheCallReturns() throws Exception {
        final List<Thread> ran = new CopyOnWriteArrayList<>();
        final List<String> steps = new CopyOnWriteArrayList<>();
        disk("disk-runs", 4, IDLE_MILLIS, WAIT.toMillis()).run("t", () -> {
            ran.add(Thread.currentThread());
            steps.add("task");
        }, () -> {
            ran.add(Thread.currentThread());
            steps.add("finish");
        }, _ -> steps.add("undo"));
        assertThat(steps).containsExactly("task", "finish");
        assertThat(ran).hasSize(2).allSatisfy(t -> {
            assertThat(t.getName()).isEqualTo("disk-runs");
            assertThat(t.isVirtual()).isFalse();
            assertThat(t.isDaemon()).isTrue();
        });
    }

    /// A checked failure, an unchecked one and an [Error], from the task or from its finish, are each undone once and
    /// thrown to the caller as they are, to the event thread too while its bound lasts. The one place of the disk
    /// thread is free again and the same thread goes on.
    @ParameterizedTest(name = "on the event thread: {0}")
    @ValueSource(booleans = {false, true})
    void aFailureIsUndoneAndReachesItsCaller(final boolean onEventThread) throws Exception {
        final DiskThread disk = disk("disk-fails", 1, IDLE_MILLIS, WAIT.toMillis());
        disk.eventThreadIs(() -> onEventThread);
        final List<Thread> ran = new CopyOnWriteArrayList<>();
        ask(disk, () -> ran.add(Thread.currentThread()));
        for (final Throwable failure : List.of(new IOException("no space"), new IllegalStateException("broken"),
                new StackOverflowError("test"))) {
            for (final boolean inFinish : List.of(false, true)) {
                final List<Object> steps = new CopyOnWriteArrayList<>();
                assertThatThrownBy(() -> disk.run("t", () -> {
                    if (!inFinish) {
                        raise(failure);
                    }
                }, () -> {
                    steps.add("finish");
                    raise(failure);
                }, steps::add)).isSameAs(failure);
                assertThat(steps).as("%s in finish %s", failure, inFinish)
                        .isEqualTo(inFinish ? List.of("finish", failure) : List.of(failure));
            }
        }
        ask(disk, () -> ran.add(Thread.currentThread()));
        assertThat(ran).hasSize(2);
        assertThat(ran.getLast()).isSameAs(ran.getFirst());
    }

    /// An undo that fails itself does not hide the failure it was called for, which keeps it as suppressed.
    @Test
    void aFailingUndoDoesNotHideTheFailure() {
        final IOException failure = new IOException("no space");
        final IllegalStateException second = new IllegalStateException("cannot delete");
        assertThatThrownBy(() -> disk("disk-undo", 4, IDLE_MILLIS, WAIT.toMillis()).run("t", () -> {
            throw failure;
        }, () -> { }, _ -> {
            throw second;
        })).isSameAs(failure).hasSuppressedException(second);
    }

    /// While the disk is held, the event thread returns with its task still to run, and a virtual and a platform thread
    /// that asked before it are still waiting; once the disk answers, all three tasks run and those two return.
    @Test
    void theEventThreadLeavesAHeldDiskWhileOtherCallersWait() throws Exception {
        final DiskThread disk = disk("disk-held", 4, IDLE_MILLIS, SHORT_WAIT_MILLIS);
        eventThreadIs(disk, Thread.currentThread());
        final List<String> ran = new CopyOnWriteArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = hold(disk, release);
        final CountDownLatch asking = new CountDownLatch(2);
        final Thread virtual = Thread.ofVirtual().name("test-waiter").start(() -> {
            asking.countDown();
            run(disk, () -> ran.add("virtual"));
        });
        final Thread platform = Thread.ofPlatform().daemon().name("test-platform-waiter").start(() -> {
            asking.countDown();
            run(disk, () -> ran.add("platform"));
        });
        try {
            assertThat(asking.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            ask(disk, () -> ran.add("event"));
            assertThat(ran).as("run while the disk is held").isEmpty();
            assertThat(virtual.isAlive()).as("the virtual caller waits on").isTrue();
            assertThat(platform.join(Duration.ofMillis(3 * SHORT_WAIT_MILLIS))).as("the platform caller returned")
                    .isFalse();
        } finally {
            release.countDown();
        }
        assertThat(virtual.join(WAIT)).isTrue();
        assertThat(platform.join(WAIT)).isTrue();
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(ran).containsExactlyInAnyOrder("virtual", "platform", "event");
    }

    /// While no thread is said to be the event thread, a platform caller waits for a disk held for longer than the
    /// event thread's bound, and its task has run when the call returns.
    @Test
    void aPlatformCallerWaitsWhileNoEventThreadIsNamed() throws Exception {
        final DiskThread disk = disk("disk-unnamed", 4, IDLE_MILLIS, SHORT_WAIT_MILLIS);
        final List<String> ran = new CopyOnWriteArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = hold(disk, release);
        final Thread releaser = Thread.ofVirtual().name("test-releaser").start(() -> {
            try {
                Thread.sleep(6 * SHORT_WAIT_MILLIS); // how long the disk is held
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        ask(disk, () -> ran.add("task"));
        assertThat(ran).as("as the call returns").containsExactly("task");
        assertThat(releaser.join(WAIT)).isTrue();
        assertThat(holder.join(WAIT)).isTrue();
    }

    /// Ten calls of the event thread while the disk is held take less than three bounds together, where each would
    /// take one, and all ten tasks run in their order once the disk answers.
    @Test
    void theCallsOfTheEventThreadShareOneBound() throws Exception {
        final long boundMillis = 300;
        final DiskThread disk = disk("disk-shared", 16, IDLE_MILLIS, boundMillis);
        eventThreadIs(disk, Thread.currentThread());
        final List<Integer> ran = new CopyOnWriteArrayList<>();
        final List<Integer> asked = new ArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = hold(disk, release);
        final long tookMillis;
        try {
            final long startNanos = System.nanoTime();
            for (int i = 0; i < 10; i++) {
                final int task = i;
                asked.add(task);
                ask(disk, () -> ran.add(task));
            }
            tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        } finally {
            release.countDown();
        }
        assertThat(tookMillis).isBetween(boundMillis, 3 * boundMillis);
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(ran).isEqualTo(asked);
    }

    /// A task or a finish that fails after its caller has left is undone and logged with its exception, since nobody
    /// else hears of it.
    @Test
    void aFailureAfterItsCallerLeftIsUndoneAndLogged() throws Exception {
        final DiskThread disk = disk("disk-late", 4, IDLE_MILLIS, SHORT_WAIT_MILLIS);
        eventThreadIs(disk, Thread.currentThread());
        final IOException inTask = new IOException("gone");
        final StackOverflowError inFinish = new StackOverflowError("test");
        final List<Throwable> undone = new CopyOnWriteArrayList<>();
        final List<Throwable> logged = loggedWhile(() -> {
            final CountDownLatch release = new CountDownLatch(1);
            final Thread holder = hold(disk, release);
            try {
                disk.run("t", () -> {
                    throw inTask;
                }, () -> { }, undone::add);
                disk.run("t", () -> { }, () -> {
                    throw inFinish;
                }, undone::add);
                assertThat(undone).as("undone while the disk is held").isEmpty();
            } finally {
                release.countDown();
            }
            assertThat(holder.join(WAIT)).isTrue();
            assertThat(disk.drain(WAIT.toMillis())).isTrue();
        });
        assertThat(undone).containsExactly(inTask, inFinish);
        assertThat(logged).containsExactly(inTask, inFinish);
    }

    /// The listener is told of each failure of a task or a finish whose caller had left, once, with the task's name,
    /// and not of one its caller got, nor of a task that ran. One that throws itself does not stop the disk thread.
    @Test
    void aFailureAfterItsCallerLeftIsToldToTheListener() throws Exception {
        final DiskThread disk = disk("disk-told", 4, IDLE_MILLIS, SHORT_WAIT_MILLIS);
        eventThreadIs(disk, Thread.currentThread());
        final IOException failure = new IOException("gone");
        final List<String> told = new CopyOnWriteArrayList<>();
        disk.onLateFailure((what, why) -> {
            told.add(what + ": " + why.getMessage());
            throw new IllegalStateException("a listener that fails");
        });
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = hold(disk, release);
        try {
            disk.run("in task", () -> {
                throw failure;
            }, () -> { }, _ -> { });
            disk.run("in finish", () -> { }, () -> {
                throw failure;
            }, _ -> { });
            disk.run("no failure", () -> { }, () -> { }, _ -> { });
            assertThat(told).as("told while the disk is held").isEmpty();
        } finally {
            release.countDown();
        }
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(told).containsExactly("in task: gone", "in finish: gone");
        assertThat(failureOn(Thread.ofVirtual(), disk, () -> {
            throw failure;
        }, () -> { }, new CopyOnWriteArrayList<>())).isSameAs(failure);
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(told).as("after a failure its caller got").hasSize(2);
    }

    /// A finish that fails long after its caller's bound reaches that caller as it is, for it still waits; so
    /// it is neither logged nor told to the listener.
    @Test
    void aFinishThatFailsPastTheBoundReachesItsCaller() throws Exception {
        final DiskThread disk = new DiskThread("disk-told-once", 4, IDLE_MILLIS, BEGUN_WAIT_MILLIS, WAIT.toMillis());
        final IOException failure = new IOException("gone");
        final List<String> told = new CopyOnWriteArrayList<>();
        disk.onLateFailure((what, _) -> told.add(what));
        final List<Throwable> undone = new CopyOnWriteArrayList<>();
        final List<Throwable> logged = loggedWhile(() -> {
            assertThat(outcomeOfAFinishHeldPastTheBound(Thread.ofVirtual(), disk, () -> {
                throw failure;
            }, undone)).containsExactly(failure);
            assertThat(disk.drain(WAIT.toMillis())).isTrue();
        });
        assertThat(undone).containsExactly(failure);
        assertThat(logged).isEmpty();
        assertThat(told).isEmpty();
    }

    /// With its one place taken, a second task is left out once its caller's bound has passed, for the event thread and
    /// for a virtual and a platform thread: it is undone before the call returns and the caller gets an [IOException].
    /// The place is free again after the first, and a third task runs.
    @Test
    void aTaskThatFindsNoPlaceIsLeftOutAndItsCallerTold() throws Exception {
        final DiskThread disk = new DiskThread("disk-full", 1, IDLE_MILLIS, SHORT_WAIT_MILLIS, SHORT_WAIT_MILLIS);
        final List<String> ran = new CopyOnWriteArrayList<>();
        final List<Throwable> undone = new CopyOnWriteArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = holdFromTheEventThread(disk, release);
        eventThreadIs(disk, Thread.currentThread());
        try {
            assertThatThrownBy(() -> disk.run("t", () -> ran.add("second"), () -> { }, undone::add))
                    .isInstanceOf(IOException.class)
                    .satisfies(e -> assertThat(undone).containsExactly(e));
            for (final Thread.Builder kind : List.of(Thread.ofVirtual(), Thread.ofPlatform().daemon())) {
                assertThat(failureOn(kind, disk, () -> ran.add("second"), () -> { }, undone))
                        .isInstanceOf(IOException.class).isSameAs(undone.getLast());
            }
            assertThat(undone).hasSize(3);
        } finally {
            release.countDown();
        }
        assertThat(holder.join(WAIT)).isTrue();
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        ask(disk, () -> ran.add("third"));
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(ran).as("in order, so the second would come first").containsExactly("third");
    }

    /// A caller on a virtual or a platform thread whose bound passes while the disk is held gets an [IOException]; its
    /// task never runs and is undone once the disk answers. The caller has told of it, so it is not logged as well.
    @ParameterizedTest(name = "virtual: {0}")
    @ValueSource(booleans = {true, false})
    void aCallerPastItsBoundFailsAndItsTaskNeverRuns(final boolean virtual) throws Exception {
        final DiskThread disk = new DiskThread("disk-given-up", 4, IDLE_MILLIS, SHORT_WAIT_MILLIS, WAIT.toMillis());
        final List<String> ran = new CopyOnWriteArrayList<>();
        final List<Throwable> undone = new CopyOnWriteArrayList<>();
        final List<Throwable> logged = loggedWhile(() -> {
            final CountDownLatch release = new CountDownLatch(1);
            final Thread holder = holdFromTheEventThread(disk, release);
            try {
                assertThat(failureOn(kind(virtual), disk, () -> ran.add("task"), () -> ran.add("finish"), undone))
                        .isInstanceOf(IOException.class);
            } finally {
                release.countDown();
            }
            assertThat(holder.join(WAIT)).isTrue();
            assertThat(disk.drain(WAIT.toMillis())).isTrue();
        });
        assertThat(ran).isEmpty();
        assertThat(undone).hasSize(1);
        assertThat(logged).isEmpty();
    }

    /// A virtual caller whose bound passes while its own task holds the disk gets an [IOException], and the finish does
    /// not run after the task: what the caller was told failed never takes effect.
    @Test
    void theFinishOfATaskGivenUpWhileItRunsNeverRuns() throws Exception {
        final DiskThread disk = new DiskThread("disk-in-task", 4, IDLE_MILLIS, BEGUN_WAIT_MILLIS, WAIT.toMillis());
        final List<String> ran = new CopyOnWriteArrayList<>();
        final List<Throwable> undone = new CopyOnWriteArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        try {
            assertThat(failureOn(Thread.ofVirtual(), disk, () -> {
                ran.add("task");
                awaitOpen(release);
            }, () -> ran.add("finish"), undone)).isInstanceOf(IOException.class);
            assertThat(undone).as("while the task runs").isEmpty();
        } finally {
            release.countDown();
        }
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(ran).containsExactly("task");
        assertThat(undone).hasSize(1);
    }

    /// A finish that has begun is not called back, so its caller, on a virtual or a platform thread, is not told that
    /// it failed: it waits past its bound, however often that passes, and returns without a failure once the finish has
    /// completed.
    @ParameterizedTest(name = "virtual: {0}")
    @ValueSource(booleans = {true, false})
    void aFinishThatHasBegunIsWaitedForPastTheBound(final boolean virtual) throws Exception {
        final DiskThread disk = new DiskThread("disk-in-finish", 4, IDLE_MILLIS, BEGUN_WAIT_MILLIS, WAIT.toMillis());
        final List<String> ran = new CopyOnWriteArrayList<>();
        final List<Throwable> undone = new CopyOnWriteArrayList<>();
        assertThat(outcomeOfAFinishHeldPastTheBound(kind(virtual), disk, () -> ran.add("finish"), undone)).isEmpty();
        assertThat(ran).as("when the caller returned").containsExactly("finish");
        assertThat(undone).isEmpty();
    }

    /// A drain returns false after its bound while the disk is held, and true once the tasks left behind have run.
    @Test
    void aDrainWaitsForWhatCallersLeftBehind() throws Exception {
        final DiskThread disk = disk("disk-drained", 4, IDLE_MILLIS, SHORT_WAIT_MILLIS);
        eventThreadIs(disk, Thread.currentThread());
        final List<String> ran = new CopyOnWriteArrayList<>();
        assertThat(disk.drain(WAIT.toMillis())).as("nothing to wait for").isTrue();
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = hold(disk, release);
        try {
            ask(disk, () -> ran.add("left behind"));
            assertThat(disk.drain(SHORT_WAIT_MILLIS)).as("while the disk is held").isFalse();
            assertThat(ran).isEmpty();
        } finally {
            release.countDown();
        }
        assertThat(disk.drain(WAIT.toMillis())).isTrue();
        assertThat(ran).containsExactly("left behind");
        assertThat(holder.join(WAIT)).isTrue();
    }

    /// A caller interrupted before it asks still has its task run, and its interrupt is pending afterwards.
    @Test
    void anInterruptIsKeptAndTheTaskRuns() throws Exception {
        final List<String> ran = new CopyOnWriteArrayList<>();
        final DiskThread disk = disk("disk-interrupted", 4, IDLE_MILLIS, WAIT.toMillis());
        final boolean pending;
        Thread.currentThread().interrupt();
        try {
            ask(disk, () -> ran.add("task"));
        } finally {
            pending = Thread.interrupted();
        }
        assertThat(ran).containsExactly("task");
        assertThat(pending).as("the interrupt is still pending").isTrue();
    }

    /// The thread is gone soon after its last task, and the next task starts another.
    @Test
    void theThreadEndsOnceIdleAndStartsAgain() throws Exception {
        final DiskThread disk = disk("disk-idle", 4, 20, WAIT.toMillis());
        final List<Thread> ran = new CopyOnWriteArrayList<>();
        ask(disk, () -> ran.add(Thread.currentThread()));
        assertThat(ran.getFirst().join(WAIT)).as("the idle thread ended").isTrue();
        ask(disk, () -> ran.add(Thread.currentThread()));
        assertThat(ran).hasSize(2).doesNotHaveDuplicates();
    }

    /// Tasks that come while the thread ends of idleness all run, once each: its idle time is 1 ms, and eight callers
    /// with two places between them keep asking.
    @Test
    void noTaskIsLostWhileTheThreadEnds() throws Exception {
        final DiskThread disk = disk("disk-ends", 2, 1, WAIT.toMillis());
        final AtomicInteger ran = new AtomicInteger();
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            callers.add(Thread.ofVirtual().name("test-caller-" + i).start(() -> {
                try {
                    for (int n = 0; n < 400; n++) {
                        ask(disk, ran::incrementAndGet);
                    }
                } catch (final IOException e) {
                    failures.add(e);
                }
            }));
        }
        for (final Thread caller : callers) {
            assertThat(caller.join(WAIT)).as(caller.getName()).isTrue();
        }
        assertThat(failures).isEmpty();
        assertThat(ran).hasValue(8 * 400);
    }

    private static DiskThread disk(final String name, final int capacity, final long idleMillis,
            final long eventWaitMillis) {
        return new DiskThread(name, capacity, idleMillis, WAIT.toMillis(), eventWaitMillis);
    }

    private static void eventThreadIs(final DiskThread disk, final Thread thread) {
        disk.eventThreadIs(() -> Thread.currentThread() == thread);
    }

    private static Thread.Builder kind(final boolean virtual) {
        return virtual ? Thread.ofVirtual() : Thread.ofPlatform().daemon();
    }

    /// Has a virtual thread, whose bound is long, hold `disk` until `release` opens; returns once it does.
    private static Thread hold(final DiskThread disk, final CountDownLatch release) throws InterruptedException {
        return hold(Thread.ofVirtual(), disk, release);
    }

    /// As [#hold(DiskThread, CountDownLatch)], for a disk whose bound is short: the holder is its event thread, which
    /// leaves the task that holds the disk behind and gets no failure.
    private static Thread holdFromTheEventThread(final DiskThread disk, final CountDownLatch release)
            throws InterruptedException {
        disk.eventThreadIs(() -> Thread.currentThread().getName().equals("test-holder"));
        return hold(Thread.ofPlatform().daemon(), disk, release);
    }

    private static Thread hold(final Thread.Builder kind, final DiskThread disk, final CountDownLatch release)
            throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final Thread holder = kind.name("test-holder").start(() -> run(disk, () -> {
            held.countDown();
            awaitOpen(release);
        }));
        assertThat(held.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).as("the disk is held").isTrue();
        return holder;
    }

    private static void awaitOpen(final CountDownLatch release) {
        try {
            release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /// What a thread of `kind` gets from asking `disk`; null when it gets no [IOException].
    private static IOException failureOn(final Thread.Builder kind, final DiskThread disk, final DiskThread.Task task,
            final DiskThread.Task finish, final List<Throwable> undone) throws InterruptedException {
        final List<IOException> failures = new CopyOnWriteArrayList<>();
        final Thread caller = kind.name("test-caller").start(() -> {
            try {
                disk.run("t", task, finish, undone::add);
            } catch (final IOException e) {
                failures.add(e);
            }
        });
        assertThat(caller.join(WAIT)).as("the caller returned").isTrue();
        return failures.isEmpty() ? null : failures.getFirst();
    }

    /// Holds the finish of a caller on a thread of `kind` for three of its bounds, checks that the caller still waits,
    /// then lets `finish` run; returns what the caller got, nothing when it got no [IOException].
    private static List<IOException> outcomeOfAFinishHeldPastTheBound(final Thread.Builder kind, final DiskThread disk,
            final DiskThread.Task finish, final List<Throwable> undone) throws InterruptedException {
        final CountDownLatch release = new CountDownLatch(1);
        final List<IOException> failures = new CopyOnWriteArrayList<>();
        final Thread caller = kind.name("test-caller").start(() -> {
            try {
                disk.run("t", () -> { }, () -> {
                    awaitOpen(release);
                    finish.run();
                }, undone::add);
            } catch (final IOException e) {
                failures.add(e);
            }
        });
        try {
            assertThat(caller.join(Duration.ofMillis(3 * BEGUN_WAIT_MILLIS))).as("returned before the finish ended")
                    .isFalse();
        } finally {
            release.countDown();
        }
        assertThat(caller.join(WAIT)).as("the caller returned").isTrue();
        return failures;
    }

    /// The exceptions [DiskThread] logs while `body` runs.
    private static List<Throwable> loggedWhile(final Body body) throws Exception {
        final List<Throwable> logged = new CopyOnWriteArrayList<>();
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord line) {
                if (line.getThrown() != null) {
                    logged.add(line.getThrown());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger log = Logger.getLogger(DiskThread.class.getName());
        log.addHandler(handler);
        try {
            body.run();
        } finally {
            log.removeHandler(handler);
        }
        return logged;
    }

    /// A task with no finish and nothing to undo.
    private static void ask(final DiskThread disk, final DiskThread.Task task) throws IOException {
        disk.run("t", task, () -> { }, _ -> { });
    }

    private static void run(final DiskThread disk, final DiskThread.Task task) {
        try {
            ask(disk, task);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void raise(final Throwable failure) throws IOException {
        switch (failure) {
            case final IOException e -> throw e;
            case final RuntimeException e -> throw e;
            case final Error e -> throw e;
            default -> throw new IllegalArgumentException(failure);
        }
    }

    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }
}
