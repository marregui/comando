package dev.marregui.comando.claude;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [FormerProcesses] keeps a start waiting for the conversation's former runs.
///
/// - Waits for the engine however far its stop has come.
/// - Waits for what the engine started until every step of the stop was made, then logs it once and goes on.
class FormerProcessesTest {

    /// Past the time a killed process is given to be gone, short enough for the waits that run into it.
    private static final Duration WAIT = Duration.ofMillis(3 * FormerProcesses.KILLED_WAIT_MILLIS);

    private final Run run = new Run();
    private final FormerProcesses<String, Run> former = new FormerProcesses<>(_ -> "", _ -> "conversation-1",
            r -> !r.engine && r.left.isEmpty(), r -> r.engine, r -> r.left, WAIT);

    /// An engine alive after every step of its stop holds the start back, and nothing is logged.
    @Test
    void anEngineAliveAfterItsWholeStopIsWaitedFor() {
        run.engine = true;
        run.left = List.of(ProcessHandle.current());
        former.asked(run);
        former.killed(run);

        try (final LogLines log = LogLines.of(FormerProcesses.class)) {
            assertThat(starts()).isFalse();
            assertThat(log.lines()).isEmpty();
        }
    }

    /// What the engine left holds the start back while a step of the stop is still to come.
    @Test
    void whatIsLeftIsWaitedForUntilTheStopHasRun() {
        run.left = List.of(ProcessHandle.current());
        former.asked(run);

        assertThat(starts()).as("before the last step").isFalse();
        former.killed(run);
        assertThat(starts()).as("after it").isTrue();
    }

    /// What no signal ended is logged at the first start that goes on without it, not at the next, and stays among
    /// the asked, for the application's close.
    @Test
    void whatNoSignalEndedIsLoggedOnce() {
        run.left = List.of(ProcessHandle.current());
        former.asked(run);
        former.killed(run);

        try (final LogLines log = LogLines.of(FormerProcesses.class)) {
            assertThat(starts()).isTrue();
            assertThat(starts()).isTrue();
            assertThat(log.lines()).singleElement().asString()
                    .contains("conversation=conversation-1", "pids=[" + ProcessHandle.current().pid() + "]");
        }
        assertThat(former.asked()).containsExactly(run);
    }

    /// A stop that ended everything holds nothing back and logs nothing.
    @Test
    void aRunThatEndedIsNotWaitedFor() {
        former.asked(run);
        former.killed(run);

        try (final LogLines log = LogLines.of(FormerProcesses.class)) {
            assertThat(starts()).isTrue();
            assertThat(log.lines()).isEmpty();
        }
    }

    private boolean starts() {
        return former.await("conversation-1", "next", () -> false);
    }

    /// A run as the test says it is; only the test thread uses it.
    private static final class Run {
        private boolean engine;
        private List<ProcessHandle> left = List.of();
    }
}
