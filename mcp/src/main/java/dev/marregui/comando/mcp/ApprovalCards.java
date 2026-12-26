package dev.marregui.comando.mcp;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.WaitLog;
import dev.marregui.comando.mcp.McpTools.Outcome;

/**
 * A card's wait: puts a card in the inbox and parks the calling (virtual) thread until the user's answer, the
 * session's end, the client's cancel or the deadline ends it.
 */
final class ApprovalCards {

    /** The answer to every card of a session that ended while the card waited. */
    private static final ApprovalDecision.Deny SESSION_ENDED =
            new ApprovalDecision.Deny("The session ended before the user answered.");
    /** The answer to a card whose call Claude Code cancelled. */
    private static final ApprovalDecision.Deny CANCELLED = new ApprovalDecision.Deny("The call was cancelled.");
    /** The cancellation signal the request thread passes to its eventual card. */
    private static final ScopedValue<CompletableFuture<ApprovalDecision>> CALL_CANCELLATION = ScopedValue.newInstance();
    private final IntentSink sink;
    private final Clock clock;
    private final Duration approvalTimeout;
    private final AtomicLong approvalIds = new AtomicLong(1_000_000L);
    private final ConcurrentHashMap<Long, CompletableFuture<ApprovalDecision>> pending = new ConcurrentHashMap<>();
    /** Cancellation signals for in-flight JSON-RPC calls, including calls still preparing their approval. */
    private final ConcurrentHashMap<McpServer.CallKey, CompletableFuture<ApprovalDecision>> cancellations =
            new ConcurrentHashMap<>();
    /** The session each pending approval was asked by, so a session's exit denies what it still waits on. */
    private final ConcurrentHashMap<Long, String> askedBy = new ConcurrentHashMap<>();
    /**
     * Whether a session's process still runs; written by the thread that starts the server, which knows its tickets,
     * and read by the request threads that wait on cards.
     */
    private volatile Predicate<String> live = _ -> true;
    /**
     * Where each card's wait goes once it closes; written once by the application thread when its metrics log is
     * built, read by the request threads that wait on cards, which keep nothing before then.
     */
    private volatile WaitLog waits = WaitLog.NONE;

    ApprovalCards(final IntentSink sink, final Clock clock, final Duration approvalTimeout) {
        this.sink = sink;
        this.clock = clock;
        this.approvalTimeout = approvalTimeout;
    }

    /** How long a card waited, as its denial says it: whole hours in h, else whole minutes in min, else in ms. */
    static String waited(final Duration d) {
        final long ms = d.toMillis();
        return ms >= 3_600_000 && ms % 3_600_000 == 0 ? ms / 3_600_000 + " h"
                : ms >= 60_000 && ms % 60_000 == 0 ? ms / 60_000 + " min" : ms + " ms";
    }

    void waits(final WaitLog waits) {
        this.waits = waits;
    }

    void live(final Predicate<String> live) {
        this.live = live;
    }

    /**
     * Runs {@code invoke} for a cancellable JSON-RPC request, with the signal {@link #cancelled} completes bound for
     * the card it may put up.
     */
    Outcome call(final McpServer.CallKey callKey, final Supplier<Outcome> invoke) {
        final CompletableFuture<ApprovalDecision> cancellation = new CompletableFuture<>();
        if (cancellations.putIfAbsent(callKey, cancellation) != null) {
            return Outcome.fail("A tool call with this request ID is already pending.");
        }
        try {
            return ScopedValue.where(CALL_CANCELLATION, cancellation).call(invoke::get);
        } finally {
            cancellations.remove(callKey, cancellation);
        }
    }

    void cancelled(final McpServer.CallKey callKey) {
        final CompletableFuture<ApprovalDecision> f = callKey == null ? null : cancellations.get(callKey);
        if (f != null) {
            f.complete(CANCELLED);
        }
    }

    /** Puts a card in the inbox and waits for the user's answer, or denies at the deadline. */
    ApprovalDecision ask(
            final String session,
            final ApprovalKind kind,
            final String tool,
            final String inputJson,
            final String summary,
            final String toolUseId
    ) {
        final long id = approvalIds.incrementAndGet();
        final CompletableFuture<ApprovalDecision> answer = new CompletableFuture<>();
        pending.put(id, answer);
        askedBy.put(id, session);
        if (CALL_CANCELLATION.isBound()) {
            CALL_CANCELLATION.get().thenAccept(answer::complete);
        }
        Approval card = null;
        long shownNanos = 0L;
        WaitLog.Outcome outcome = WaitLog.Outcome.FAILED;
        try {
            // a session that ended before its card was shown gets none: its process is gone and nothing it asked runs
            if (!live.test(session)) {
                return SESSION_ENDED;
            }
            if (answer.getNow(null) == CANCELLED) {
                return CANCELLED;
            }
            card = new Approval(id, session, kind, tool, inputJson, summary, clock.millis(), toolUseId);
            shownNanos = System.nanoTime();
            sink.dispatch(new Intent.ApprovalRequested(card));
            final ApprovalDecision d = answer.get(approvalTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (d == SESSION_ENDED) {
                sink.dispatch(new Intent.ApprovalWithdrawn(id, "the session ended"));
            } else if (d == CANCELLED) {
                // Publish and withdraw on the waiter so cancellation cannot overtake the card.
                sink.dispatch(new Intent.ApprovalWithdrawn(id, "the client cancelled the call"));
            }
            outcome = outcomeOf(d);
            return d;
        } catch (final TimeoutException _) {
            // nothing is kept for later: a question the session still needs is asked again as a new card
            outcome = WaitLog.Outcome.NO_ANSWER;
            final String waited = waited(approvalTimeout);
            sink.dispatch(new Intent.ApprovalWithdrawn(id, "no answer within " + waited));
            return new ApprovalDecision.Deny("No answer from the user within " + waited + ".");
        } catch (final InterruptedException _) {
            outcome = WaitLog.Outcome.SHUTDOWN;
            Thread.currentThread().interrupt();
            sink.dispatch(new Intent.ApprovalWithdrawn(id, "comando is shutting down"));
            return new ApprovalDecision.Deny("comando is shutting down.");
        } catch (final ExecutionException e) {
            return new ApprovalDecision.Deny("Approval failed: " + e.getCause().getMessage());
        } finally {
            pending.remove(id);
            askedBy.remove(id);
            if (card != null) {
                waits.waited(card, outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - shownNanos));
            }
        }
    }

    void sessionEnded(final String session) {
        askedBy.forEach((id, asker) -> {
            if (asker.equals(session)) {
                final CompletableFuture<ApprovalDecision> answer = pending.get(id);
                if (answer != null) {
                    answer.complete(SESSION_ENDED);
                }
            }
        });
    }

    void resolve(final Approval approval, final ApprovalDecision decision) {
        final CompletableFuture<ApprovalDecision> f = pending.get(approval.id());
        if (f != null) {
            f.complete(decision);
        }
    }

    void denyAll(final String reason) {
        for (final CompletableFuture<ApprovalDecision> f : pending.values()) {
            f.complete(new ApprovalDecision.Deny(reason));
        }
    }

    @TestOnly
    Map<Long, CompletableFuture<ApprovalDecision>> pending() {
        return pending;
    }

    /** How a wait that got a decision ended: the session's end and a cancel are told by their own answers. */
    private static WaitLog.Outcome outcomeOf(final ApprovalDecision d) {
        if (d == SESSION_ENDED) {
            return WaitLog.Outcome.SESSION_ENDED;
        }
        if (d == CANCELLED) {
            return WaitLog.Outcome.CANCELLED;
        }
        return switch (d) {
            case ApprovalDecision.Allow _ -> WaitLog.Outcome.ALLOWED;
            case ApprovalDecision.Deny _ -> WaitLog.Outcome.DENIED;
            case ApprovalDecision.Answer _ -> WaitLog.Outcome.ANSWERED;
        };
    }
}
