package dev.marregui.comando.claude;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// What [MetricsSink] does with events after an [Error] ended the errand that sends them.
class MetricsSinkErrorTest {

    private static final Duration WITHIN = Duration.ofSeconds(5);

    /// The first batch meets an `Error`; an event offered after it is sent, failed or dropped, and counted as one of
    /// them: a sink whose errand is gone must not take it in silence.
    @Test
    void anEventAfterAnErrorIsNotTakenInSilence() {
        final AtomicInteger asked = new AtomicInteger();
        final MetricsEndpoint failing = new MetricsEndpoint() {
            @Override
            public Optional<URI> ensureUp() {
                return Optional.empty();
            }

            @Override
            public Optional<URI> live() {
                if (asked.incrementAndGet() == 1) {
                    throw new StackOverflowError("the first look at the server");
                }
                return Optional.empty();
            }

            @Override
            public Optional<String> secret() {
                return Optional.empty();
            }
        };
        try (final MetricsSink sink = new MetricsSink(failing, new MetricsLines("/data"), System::nanoTime,
                new RecordingSink())) {
            sink.offer(MetricsSinkTest.usage("a"));
            await().dontCatchUncaughtExceptions().atMost(WITHIN).until(() -> asked.get() == 1);
            sink.offer(MetricsSinkTest.usage("b"));
            await().dontCatchUncaughtExceptions().atMost(WITHIN)
                    .untilAsserted(() -> assertThat(sink.failedLines() + sink.sentLines() + sink.droppedEvents())
                            .as("the event after the error is accounted for").isPositive());
        }
    }
}
