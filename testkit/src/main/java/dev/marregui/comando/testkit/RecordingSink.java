package dev.marregui.comando.testkit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;

/** An intent sink that records what adapters send and lets a test wait for a matching intent. */
public final class RecordingSink implements IntentSink {

    private final List<Intent> intents = new ArrayList<>();

    @Override
    public synchronized void dispatch(final Intent intent) {
        intents.add(intent);
        notifyAll();
    }

    public synchronized List<Intent> intents() {
        return List.copyOf(intents);
    }

    public synchronized <T extends Intent> List<T> of(final Class<T> type) {
        return intents.stream().filter(type::isInstance).map(type::cast).toList();
    }

    /** Waits until an intent of {@code type} matching {@code match} arrives; fails after {@code timeout}. */
    public synchronized <T extends Intent> T await(
            final Class<T> type,
            final Predicate<T> match,
            final Duration timeout
    ) {
        final long deadlineNanos = System.nanoTime() + timeout.toNanos();
        int seen = 0;
        while (true) {
            for (; seen < intents.size(); seen++) {
                final Intent i = intents.get(seen);
                if (type.isInstance(i) && match.test(type.cast(i))) {
                    return type.cast(i);
                }
            }
            final long leftNanos = deadlineNanos - System.nanoTime();
            if (leftNanos <= 0) {
                throw new AssertionError("no intent arrived in time [type=" + type.getSimpleName()
                        + ", timeout=" + timeout + ", got=" + intents + ']');
            }
            try {
                wait(Math.max(1, leftNanos / 1_000_000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", e);
            }
        }
    }

    public <T extends Intent> T await(final Class<T> type, final Duration timeout) {
        return await(type, _ -> true, timeout);
    }

    public synchronized void clear() {
        intents.clear();
    }
}
