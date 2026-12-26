package dev.marregui.comando.ui.widgets.transcript.render;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/// [Forks] runs a task for every index, on the caller and other threads.
/// - each index runs once
/// - a task's failure reaches the caller as it was thrown, an `Error` too, whichever thread it ran on
class ForksTest {

    private static final int MANY = 4 * Forks.PARALLEL_FROM;

    /// Every one of 256 indices is run exactly once by the time the call returns.
    @Test
    void everyIndexRunsOnce() {
        final AtomicIntegerArray runs = new AtomicIntegerArray(MANY);
        Forks.each("forks-test", MANY, runs::incrementAndGet);
        for (int i = 0; i < MANY; i++) {
            assertThat(runs.get(i)).as("index %d", i).isEqualTo(1);
        }
    }

    /// Another thread's task throws an `Error` while the caller's own tasks succeed: the caller gets that error, and
    /// not a return as if all had run.
    @Test
    void anErrorReachesTheCaller() {
        assumeThat(Runtime.getRuntime().availableProcessors()).as("a second thread to fail").isGreaterThan(1);
        final Thread caller = Thread.currentThread();
        final CountDownLatch failing = new CountDownLatch(1);
        assertThatThrownBy(() -> Forks.each("forks-test", MANY, _ -> {
            if (Thread.currentThread() != caller) {
                failing.countDown();
                throw new StackOverflowError();
            }
            // the caller takes no second index before another thread took one
            try {
                assertThat(failing.await(10, TimeUnit.SECONDS)).as("another thread ran a task").isTrue();
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        })).isInstanceOf(StackOverflowError.class);
    }

    /// An unchecked exception is thrown on the caller as itself.
    @Test
    void anExceptionReachesTheCaller() {
        final IllegalStateException failure = new IllegalStateException("no");
        assertThatThrownBy(() -> Forks.each("forks-test", MANY, _ -> {
            throw failure;
        })).isSameAs(failure);
    }
}
