package dev.marregui.comando.db;

import java.util.HashMap;
import java.util.Map;

import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultView;

/**
 * The requests an adapter has accepted and not ended, and what the user has said about each since: cancelled, released,
 * or both, in either order. The adapter queues a request, its connection's thread starts and ends it, and any thread
 * cancels or releases it.
 *
 * <p>A request released while it is live (its panel closed) keeps its cancel, so it never runs if it was still queued,
 * and a result it brings later is not kept. One lock orders all of it: a cancel comes either before the start, which
 * then refuses, or after it, and then stops the statement.</p>
 */
final class Requests {

    private final Map<Long, Request> live = new HashMap<>(); // guarded by this
    private final ResultRegistry results;

    Requests(final ResultRegistry results) {
        this.results = results;
    }

    /** Makes the request live; called before its work is queued, so that a cancel always finds it. */
    synchronized void queue(final long id) {
        live.putIfAbsent(id, new Request());
    }

    /**
     * As {@link #queue(long)}, and a cancel that comes before the {@link #start} runs {@code whenCancelled} at once, on
     * its caller's thread, unless the request's end was {@link #tell told}: whoever asked need not wait for the turn or
     * the login of a statement that will not run.
     */
    synchronized void queue(final long id, final Runnable whenCancelled) {
        live.computeIfAbsent(id, _ -> new Request()).whenCancelled = whenCancelled;
    }

    /** True for the one caller that is to tell the request's end; false once it was told, or the request ended. */
    synchronized boolean tell(final long id) {
        final Request request = live.get(id);
        return request != null && request.claimTell();
    }

    /**
     * Says the lane is about to log in for the request: until the {@link #start}, a cancel also runs {@code endLogin},
     * on the caller's thread. False when it was cancelled before this, and needs no login.
     */
    synchronized boolean login(final long id, final Runnable endLogin) {
        final Request request = live.computeIfAbsent(id, _ -> new Request());
        request.stop = endLogin;
        return !request.cancelled;
    }

    /**
     * Says the request is about to run its statement: from now on a cancel runs {@code stop}, on the caller's thread.
     * False when it was cancelled before this, and it must not run.
     */
    synchronized boolean start(final long id, final Runnable stop) {
        final Request request = live.computeIfAbsent(id, _ -> new Request());
        request.stop = stop;
        request.whenCancelled = null;
        return !request.cancelled;
    }

    synchronized boolean isCancelled(final long id) {
        final Request request = live.get(id);
        return request != null && request.cancelled;
    }

    /** Cancels a live request; one that ended, or never was, is left alone. */
    void cancel(final long id) {
        final Runnable tell;
        final Runnable stop;
        synchronized (this) {
            final Request request = live.get(id);
            if (request == null) {
                return;
            }
            request.cancelled = true;
            tell = request.whenCancelled != null && request.claimTell() ? request.whenCancelled : null;
            stop = request.stop;
        }
        if (tell != null) {
            tell.run();
        }
        if (stop != null) {
            stop.run(); // outside the lock: it reaches the driver's or the database's own locks
        }
    }

    /** Drops the request's result, and the one it may still bring when it is live. */
    synchronized void release(final long id) {
        final Request request = live.get(id);
        if (request != null) {
            request.released = true;
        }
        results.release(id);
    }

    /** Keeps {@code result} for its request, unless that was released. */
    synchronized void publish(final ResultView result) {
        final Request request = live.get(result.requestId());
        if (request == null || !request.released) {
            results.put(result);
        }
    }

    /** Forgets the request: it completed, failed, was cancelled or was refused. */
    synchronized void end(final long id) {
        live.remove(id);
    }

    /** What is known of one live request. */
    private static final class Request {
        private boolean cancelled;
        private boolean released;
        private boolean told;
        /** Tells the cancel of a request that has not started; null when that waits for its turn, or it started. */
        private Runnable whenCancelled;
        /** Ends the login made for the request, or stops the statement it runs; null before both. */
        private Runnable stop;

        /** True once: for the caller that is to tell the end. Called under the lock of the requests. */
        private boolean claimTell() {
            final boolean first = !told;
            told = true;
            return first;
        }
    }
}
