package dev.marregui.comando.db;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import dev.marregui.comando.core.port.QueryPort;

/** Orders withdrawal against the start of direct SQL, without losing the database's answer to an active statement. */
final class QueryFuture extends CompletableFuture<QueryPort.Rows> {

    private static final Runnable WITHDRAWN = () -> {};
    private static final Runnable STOP_REQUESTED = () -> {};

    /** The lane publishes the stop action with CAS. A caller reads it once when requesting a stop. */
    private final AtomicReference<Runnable> cancellation = new AtomicReference<>();

    @Override
    public boolean cancel(final boolean mayInterruptIfRunning) {
        final Runnable prior = cancellation.getAndUpdate(action ->
                action == null || action == WITHDRAWN ? WITHDRAWN : STOP_REQUESTED);
        if (prior == null || prior == WITHDRAWN) {
            return super.cancel(false);
        }
        if (prior != STOP_REQUESTED && !isDone()) {
            prior.run();
        }
        return false;
    }

    boolean start(final Runnable stop) {
        return !isDone() && cancellation.compareAndSet(null, stop);
    }

    void failBeforeStart(final RuntimeException failure) {
        if (cancellation.compareAndSet(null, STOP_REQUESTED)) {
            completeExceptionally(failure);
        }
    }
}
