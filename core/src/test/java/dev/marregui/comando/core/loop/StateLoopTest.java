package dev.marregui.comando.core.loop;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// [StateLoop] applies intents in order, hands out their effects, tells listeners, and reports a slow or hung intent.
///
/// - effects precede listeners for each changed state
/// - queued work completes before close returns
/// - handler and observer failures do not halt later intents
/// - a handler's failure ends in the state what its effect was to start; a failed desktop notification does not
/// - an `Error` stops the loop loudly, later intents are refused with one error line, and the queue's reading goes
/// - the `Error` that stops the loop runs the stop callback off the loop's thread, also when logging it fails
/// - stalls identify their slowest part
/// - a hang is told by a notice once, also when showing that notice hangs too
/// - a loop that outlives its close is logged and hands out no more effects
class StateLoopTest {

    /// Two SQL intents are reduced in queue order, with each transition's effects delivered before its state listener.
    @Test
    void appliesIntentsInOrderPublishesStateAndHandsEffectsOutBeforeListeners() throws Exception {
        final List<String> order = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(2);
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()),
                e -> order.add("effect " + e.getClass().getSimpleName()))) {
            loop.addListener((_, next) -> {
                order.add("state " + next.nextId());
                done.countDown();
            });
            loop.start();
            loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            loop.dispatch(new Intent.RunText(States.P2, "SELECT 2", Target.AUTO));
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

            final AppState s = loop.state();
            assertThat(s.runs()).hasSize(2);
            assertThat(order).containsExactly(
                    "effect OpenDb", "effect ExecuteSql", "state 2",
                    "effect ExecuteSql", "state 3");
        }
    }

    /// An exception from `OpenDb` is contained, allowing the following SQL intent to reach its listener.
    @Test
    void aFailingEffectHandlerDoesNotStopTheLoop() throws Exception {
        final CountDownLatch done = new CountDownLatch(2);
        final StateLoop.EffectHandler failing = e -> {
            if (e instanceof Effect.OpenDb) {
                throw new IllegalStateException("adapter down");
            }
        };
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), failing)) {
            loop.addListener((_, _) -> done.countDown());
            loop.start();
            loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            loop.dispatch(new Intent.RunText(States.P2, "SELECT 2", Target.AUTO));
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    /// A port that throws on every effect leaves nothing under way: the connection it was to open is failed and the run
    /// queued on it has ended, with the port's message in a notice.
    @Test
    void aFailingEffectHandlerEndsWhatTheEffectWasToStart() {
        final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
            throw new IllegalStateException("adapter down");
        });
        loop.start();
        loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (loop.state().runOf(States.P1).map(r -> r.status() != RunStatus.FAILED).orElse(true)) {
            assertThat(deadline - System.nanoTime()).as("nanos left to wait").isPositive();
            Thread.onSpinWait();
        }
        loop.close();

        assertThat(loop.state().connections()).noneMatch(c -> c.status() == Status.OPENING)
                .anyMatch(c -> c.status() == Status.FAILED);
        assertThat(loop.state().notices()).anyMatch(n -> n.text().contains("adapter down"));
    }

    /// A notifier that throws on an error notice is not told back to the state, whose own error notice would ask for
    /// the next notification: with the queue drained, one notification was asked for.
    @Test
    void aFailingDesktopNotificationAsksForNoOther() {
        final List<Effect> handed = new CopyOnWriteArrayList<>();
        final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), e -> {
            handed.add(e);
            throw new IllegalStateException("no notifier");
        });
        // applied here, before the loop's thread starts: what it dispatches is queued ahead of the close
        loop.applyNow(new Intent.Notify(Notice.Level.ERROR, "disk full", true));
        loop.start();
        loop.close();

        assertThat(handed).singleElement().isInstanceOf(Effect.DesktopNotify.class);
    }

    /// An `Error` on the loop's thread runs the stop callback once, on another thread, after the failure is set.
    @Test
    void anErrorRunsTheStopCallbackOffTheLoopsThread() throws Exception {
        final CountDownLatch told = new CountDownLatch(1);
        final List<String> threads = new CopyOnWriteArrayList<>();
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        })) {
            loop.addObserver(_ -> {
                threads.add(Thread.currentThread().getName());
                throw new StackOverflowError("simulated");
            });
            loop.onStopped(() -> {
                threads.add(Thread.currentThread().getName());
                told.countDown();
            });
            loop.start();
            loop.dispatch(new Intent.FocusPanel(States.P2));
            assertThat(told.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(loop.failure()).isInstanceOf(StackOverflowError.class);
            assertThat(threads).containsExactly("comando-reducer", "comando-reducer-stopped");
        }
    }

    /// A log handler that fails on the stopping `Error`, as one out of memory does, does not keep the stop callback
    /// from running.
    @Test
    void aFailureToLogTheErrorStillRunsTheStopCallback() throws Exception {
        final CountDownLatch told = new CountDownLatch(1);
        final Handler failing = new Handler() {
            @Override
            public void publish(final LogRecord entry) {
                if (entry.getThrown() instanceof StackOverflowError) {
                    throw new OutOfMemoryError("simulated");
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger log = Logger.getLogger(StateLoop.class.getName());
        log.addHandler(failing);
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        })) {
            loop.addObserver(_ -> {
                throw new StackOverflowError("simulated");
            });
            loop.onStopped(told::countDown);
            loop.start();
            loop.dispatch(new Intent.FocusPanel(States.P2));
            assertThat(told.await(5, TimeUnit.SECONDS)).as("the stop callback ran").isTrue();
        } finally {
            log.removeHandler(failing);
        }
    }

    /// An observer that throws on the first intent is logged and skipped: both intents still reach the listener.
    @Test
    void aFailingObserverDoesNotStopTheLoop() throws Exception {
        final CountDownLatch done = new CountDownLatch(2);
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        })) {
            loop.addObserver(intent -> {
                if (intent instanceof Intent.FocusPanel f && f.panel().equals(States.P2)) {
                    throw new IllegalStateException("replay log full");
                }
            });
            loop.addListener((_, _) -> done.countDown());
            loop.start();
            loop.dispatch(new Intent.FocusPanel(States.P2));
            loop.dispatch(new Intent.FocusPanel(States.P1));
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(loop.failure()).isNull();
            assertThat(loop.state().focused()).isEqualTo(States.P1);
        }
    }

    /// A `StackOverflowError` from an observer stops the loop: the error is kept and logged, the state stays as it was,
    /// and the two intents dispatched after it are refused with one error line between them, not queued in silence.
    @Test
    void anErrorStopsTheLoopAndLaterIntentsAreRefusedWithOneErrorLine() throws Exception {
        final List<LogRecord> errors = new CopyOnWriteArrayList<>();
        final CountDownLatch stopped = new CountDownLatch(1);
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord entry) {
                if (entry.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    errors.add(entry);
                    if (entry.getThrown() instanceof StackOverflowError) {
                        stopped.countDown();
                    }
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger log = Logger.getLogger(StateLoop.class.getName());
        log.addHandler(capture);
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        })) {
            final AppState before = loop.state();
            loop.addObserver(_ -> {
                throw new StackOverflowError("simulated");
            });
            loop.start();
            loop.dispatch(new Intent.FocusPanel(States.P2));
            assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(loop.failure()).isInstanceOf(StackOverflowError.class);

            loop.dispatch(new Intent.FocusPanel(States.P2));
            loop.dispatch(new Intent.FocusPanel(States.P1));
            assertThat(loop.state()).isSameAs(before);
            assertThat(errors).extracting(LogRecord::getMessage)
                    .filteredOn(m -> m.startsWith("the reducer has stopped; intents are dropped"))
                    .hasSize(1);
        } finally {
            log.removeHandler(capture);
        }
    }

    /// An `Error` with three intents still queued behind it drops them, and the queue's reading goes with them: the
    /// metrics log shows no intents waiting for a loop that has stopped.
    @Test
    void anErrorTakesTheQueuesReadingWithTheIntentsItDrops() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch queued = new CountDownLatch(1);
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        })) {
            loop.addObserver(_ -> {
                entered.countDown();
                try {
                    queued.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                throw new StackOverflowError("simulated");
            });
            loop.start();
            loop.dispatch(new Intent.FocusPanel(States.P2));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 3; i++) {
                loop.dispatch(new Intent.FocusPanel(States.P1));
            }
            assertThat(Queues.read()).filteredOn(r -> r.name().equals("intents")).singleElement()
                    .satisfies(r -> assertThat(r.depth()).isEqualTo(3));
            queued.countDown();

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (waiting() == 3 && deadline - System.nanoTime() > 0) {
                Thread.onSpinWait();
            }
            assertThat(loop.failure()).isInstanceOf(StackOverflowError.class);
            assertThat(waiting()).isZero();
        }
    }

    /// Closing after one thousand queued focus changes drains them through the final focus before the loop stops.
    @Test
    void closeAppliesTheIntentsQueuedBeforeIt() {
        final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        }).start();
        for (int i = 0; i < 1_000; i++) {
            loop.dispatch(new Intent.FocusPanel(i % 2 == 0 ? States.P1 : States.P2));
        }
        loop.close();
        assertThat(loop.state().focused()).isEqualTo(States.P2);
    }

    /// Repeated closing is harmless, and an intent dispatched afterward leaves the published state object unchanged:
    /// the close saw the loop's thread end, so nothing dispatched later is still to be applied.
    @Test
    void closeIsIdempotentAndDropsLaterIntents() {
        final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), _ -> {
        }).start();
        loop.close();
        loop.close();
        final AppState before = loop.state();
        loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
        assertThat(loop.outlived()).as("the loop's thread went on after the close").isFalse();
        assertThat(loop.state()).isSameAs(before);
    }

    /// A loop held in an effect past the close's wait is logged with its stack, and from then on hands out no effect:
    /// neither the rest of the held intent's effects nor those of the intent queued behind it, which still applies.
    @Test
    void aLoopThatOutlivesItsCloseIsLoggedAndHandsOutNoMoreEffects() throws Exception {
        final List<String> handled = new CopyOnWriteArrayList<>();
        final List<String> warnings = new CopyOnWriteArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch applied = new CountDownLatch(1);
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord entry) {
                if (entry.getLevel() == Level.WARNING) {
                    warnings.add(entry.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger log = Logger.getLogger(StateLoop.class.getName());
        log.addHandler(capture);
        final StateLoop.EffectHandler held = e -> {
            handled.add(e.getClass().getSimpleName());
            if (e instanceof Effect.OpenDb) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), held).start();
        try {
            loop.addListener((_, next) -> {
                if (next.runs().size() == 2) {
                    applied.countDown();
                }
            });
            loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            loop.dispatch(new Intent.RunText(States.P2, "SELECT 2", Target.AUTO));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            loop.close();
            assertThat(loop.outlived()).isTrue();
            assertThat(warnings).anySatisfy(w -> assertThat(w).startsWith("the reducer did not stop within 2000 ms")
                    .contains("StateLoopTest"));

            release.countDown();
            assertThat(applied.await(5, TimeUnit.SECONDS)).as("the queued intent still applies").isTrue();
            assertThat(handled).containsExactly("OpenDb");
        } finally {
            release.countDown();
            log.removeHandler(capture);
        }
    }

    /// An `ExecuteSql` handler lasting 120 ms exceeds the 60 ms stall limit and reports that effect once after it ends.
    @Test
    void anIntentPastTheStallLimitIsToldOnceItEndsWithItsSlowestPart() {
        final List<StateLoop.Stall> stalls = new CopyOnWriteArrayList<>();
        final StateLoop.EffectHandler slow = e -> {
            if (e instanceof Effect.ExecuteSql) {
                hold(120);
            }
        };
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), slow, 60, 10_000,
                stalls::add)) {
            loop.applyNow(new Intent.FocusPanel(States.P2));
            assertThat(stalls).isEmpty();

            loop.applyNow(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            assertThat(stalls).hasSize(1);
            final StateLoop.Stall stall = stalls.getFirst();
            assertThat(stall.ended()).isTrue();
            assertThat(stall.part()).isEqualTo("effect ExecuteSql");
            assertThat(stall.millis()).isGreaterThanOrEqualTo(120);
            assertThat(stall.stack()).isEmpty();
        }
    }

    /// An `ExecuteSql` handler held for 700 ms reports one 300 ms hang with its stack, then one ended stall sharing the
    /// start time.
    @Test
    void anIntentHeldPastTheHangLimitIsToldOnceWhileHeldWithTheLoopsStackThenWhenItEnds() throws Exception {
        final List<StateLoop.Stall> stalls = new CopyOnWriteArrayList<>();
        final CountDownLatch ended = new CountDownLatch(1);
        // held 400 ms past the hang limit, so the watchdog looks at the same intent four more times
        final StateLoop.EffectHandler blocking = e -> {
            if (e instanceof Effect.ExecuteSql) {
                hold(700);
            }
        };
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), blocking, 50, 300,
                s -> {
            stalls.add(s);
            if (s.ended()) {
                ended.countDown();
            }
        }).start()) {
            loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(stalls).hasSize(2);
            final StateLoop.Stall told = stalls.getFirst();
            assertThat(told.ended()).isFalse();
            assertThat(told.part()).isEqualTo("effect ExecuteSql");
            assertThat(told.millis()).isGreaterThanOrEqualTo(300);
            assertThat(told.stack()).contains("StateLoopTest.hold");
            final StateLoop.Stall end = stalls.get(1);
            assertThat(end.ended()).isTrue();
            assertThat(end.part()).isEqualTo("effect ExecuteSql");
            assertThat(end.millis()).isGreaterThanOrEqualTo(700);
            assertThat(end.sinceNanos()).isEqualTo(told.sinceNanos());
        }
    }

    /// An SQL effect that hangs until its stack is logged creates a notice linked to the time of that log entry, not to
    /// the later time of the line that tells the hang's end.
    @Test
    void aHangsNoticeNamesTheLogEntryWithItsStack() throws Exception {
        final CountDownLatch noticed = new CountDownLatch(1);
        final CountDownLatch told = new CountDownLatch(1);
        final AtomicLong stackMillis = new AtomicLong();
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord entry) {
                if (told.getCount() > 0 && entry.getMessage().contains("StateLoopTest")) {
                    stackMillis.set(entry.getMillis());
                    told.countDown();
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger log = Logger.getLogger(StateLoop.class.getName());
        log.addHandler(capture);
        final StateLoop.EffectHandler blocking = e -> {
            if (e instanceof Effect.ExecuteSql) {
                holdUntil(told);
                hold(50); // so the end's line is written at a later millisecond than the stack
            }
        };
        final long before = System.currentTimeMillis();
        try (final StateLoop loop = new StateLoop(States.twoPanels(), new Reducer(new FakeClock()), blocking, 50, 300,
                null).start()) {
            loop.addListener((_, next) -> {
                if (next.notice().kind().equals("log")) {
                    noticed.countDown();
                }
            });
            loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            assertThat(noticed.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(Long.parseLong(loop.state().notice().key())).isBetween(before, stackMillis.get());
            assertThat(loop.state().notice().text()).startsWith("comando stopped updating for ");
        } finally {
            log.removeHandler(capture);
        }
    }

    /// A listener that needs 150 ms to show a notice, past the 100 ms hang limit, is told of the first hang once: the
    /// notice's own hang raises no second one. The second focus change is queued after the first was applied, so after
    /// any notice the first notice's hang could have raised.
    @Test
    void aHangInShowingTheNoticeOfAHangRaisesNoOtherNotice() throws Exception {
        final List<Intent> notices = new CopyOnWriteArrayList<>();
        final CountDownLatch noticed = new CountDownLatch(1);
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch second = new CountDownLatch(1);
        final StateLoop.EffectHandler blocking = e -> {
            if (e instanceof Effect.ExecuteSql) {
                hold(150);
            }
        };
        final Reducer reducer = new Reducer(new FakeClock());
        try (final StateLoop loop = new StateLoop(States.twoPanels(), reducer, blocking, 50, 100, null)) {
            loop.addObserver(intent -> {
                if (intent instanceof Intent.Notify) {
                    notices.add(intent);
                    hold(150);
                    noticed.countDown();
                } else if (intent instanceof Intent.FocusPanel f) {
                    (f.panel().equals(States.P2) ? first : second).countDown();
                }
            });
            loop.start();
            loop.dispatch(new Intent.RunText(States.P1, "SELECT 1", Target.AUTO));
            assertThat(noticed.await(5, TimeUnit.SECONDS)).isTrue();
            loop.dispatch(new Intent.FocusPanel(States.P2));
            assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
            loop.dispatch(new Intent.FocusPanel(States.P1));
            assertThat(second.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(notices).hasSize(1);
        }
    }

    /** What the newest loop's queue holds by its reading; 0 without one. */
    private static int waiting() {
        return Queues.read().stream().filter(r -> r.name().equals("intents")).mapToInt(Queues.Reading::depth).sum();
    }

    private static void holdUntil(final CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the hang was not logged");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while the hang was awaited", e);
        }
    }

    /** Work that takes {@code millis}: the loop's thread is held, as a port that blocks would hold it. */
    private static void hold(final long millis) {
        final long untilNanos = System.nanoTime() + millis * 1_000_000;
        while (untilNanos - System.nanoTime() > 0) {
            Thread.onSpinWait();
        }
    }
}
