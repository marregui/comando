package dev.marregui.comando.testkit;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Waits in a test until a condition holds; past the limit it fails and names what was awaited. */
public final class Await {

    /** Long enough for a loaded CI runner to start a child process or open a window; a wait that holds ends at once. */
    public static final Duration LIMIT = Duration.ofSeconds(20);

    /** Between two looks at the condition: short beside any limit, long enough not to load the thread looked at. */
    private static final long PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private Await() {
    }

    /** As {@link #until(String, Duration, Callable)}, for {@link #LIMIT}. */
    public static void until(final String what, final Callable<Boolean> condition) {
        until(what, LIMIT, condition);
    }

    /**
     * Returns once {@code condition}, looked at on the calling thread, holds. Fails with an {@link AssertionError} that
     * names {@code what} when {@code limit} passes first, when the condition throws, or when the thread is interrupted.
     */
    public static void until(final String what, final Duration limit, final Callable<Boolean> condition) {
        final long startNanos = System.nanoTime();
        while (!holds(what, condition)) {
            if (System.nanoTime() - startNanos >= limit.toNanos()) {
                throw new AssertionError("not in time [awaited=" + what + ", limitMs=" + limit.toMillis() + "]");
            }
            LockSupport.parkNanos(PAUSE_NANOS);
            if (Thread.currentThread().isInterrupted()) {
                throw new AssertionError("interrupted [awaited=" + what + "]");
            }
        }
    }

    private static boolean holds(final String what, final Callable<Boolean> condition) {
        try {
            return condition.call();
        } catch (final Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new AssertionError("the condition failed [awaited=" + what + "]", e);
        }
    }
}
