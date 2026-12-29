package dev.marregui.comando.claude;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.testkit.FakeClock;

import static org.assertj.core.api.Assertions.assertThat;

/// [ClaudeAdapter] never runs two processes on one conversation, whenever its session is removed and created again: a
/// start waits for the former process and what it started, and fails when they do not end.
class ClaudeAdapterFormerProcessTest extends ClaudeAdapterFixture {

    /// A start's wait for a former process that outlasts it: a stop takes several times as long to kill one.
    private static final Duration SHORT_FORMER_WAIT = Duration.ofMillis(500);
    /// A start's wait for a former process past the stop's SIGKILL, 5 s in, and the time given to a killed process.
    private static final Duration PAST_THE_STOP = Duration.ofSeconds(8);

    /// A session removed while its process runs and created again on its conversation, whenever that is during the
    /// stop, starts its process once the removed one's has ended: the two never run together, and the first got every
    /// step of a stop, each once.
    @ParameterizedTest
    @ValueSource(strings = {"nothing", "eof", "term", "end"})
    void aConversationCreatedAgainWaitsForItsFormerProcess(final String after) throws Exception {
        final ClaudeAdapter a = startRival("while :; do sleep 0.05; done");
        final ProcessHandle former = rival(0);

        a.forget("work");
        Awaitility.await("the stop has come to: " + after).atMost(WAIT).until(() -> switch (after) {
            case "nothing" -> true;
            case "end" -> !former.isAlive();
            default -> lines("rungs").contains(after);
        });
        a.start(resumed("work"));
        awaitStarts(2);

        assertThat(former.isAlive()).as("the former process once the new one started").isFalse();
        Awaitility.await("the new process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);
        assertThat(tmp.resolve("beside")).as("a process that found another at its start").doesNotExist();
        assertThat(lines("rungs")).containsExactly("interrupt", "eof", "term");
    }

    /// A removed process that ends on its closed input holds the conversation's new process no longer than that: the
    /// session created again, here under another name, starts without waiting for the SIGTERM's turn.
    @Test
    void aConversationCreatedAgainStartsWhenItsFormerProcessEnds() throws Exception {
        final ClaudeAdapter a = startRival("sleep 0.5; exit 0");

        a.forget("work");
        a.start(resumed("again"));
        awaitStarts(2);
        Awaitility.await("the new process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);

        assertThat(tmp.resolve("beside")).as("a process that found another at its start").doesNotExist();
        assertThat(lines("rungs")).containsExactly("interrupt", "eof");
    }

    /// A session whose process had ended before it was removed starts again at once.
    @Test
    void aConversationWhoseProcessHadEndedStartsAgain() throws Exception {
        final ClaudeAdapter a = startRival("exit 0");
        rival(0).destroyForcibly();
        sink.await(Intent.SessionExited.class, WAIT);

        a.forget("work");
        a.start(resumed("work"));
        awaitStarts(2);
        Awaitility.await("the new process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);

        assertThat(tmp.resolve("beside")).as("a process that found another at its start").doesNotExist();
    }

    /// A session removed again while its start waits starts nothing; the one created after it waits for the first
    /// process as well.
    @Test
    void aStartRemovedDuringItsWaitStartsNothing() throws Exception {
        final ClaudeAdapter a = startRival("while :; do sleep 0.05; done");

        a.forget("work");
        a.start(resumed("work"));
        Awaitility.await("the stop is under way").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
        a.forget("work");
        a.start(resumed("work"));
        awaitStarts(2);
        Awaitility.await("the last process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);
        a.close();

        assertThat(sink.of(Intent.SessionStarted.class)).as("the first start and the last").hasSize(2);
        assertThat(lines("pids")).hasSize(2);
        assertThat(tmp.resolve("beside")).as("a process that found another at its start").doesNotExist();
    }

    /// Quitting while a start waits for the conversation's former process starts nothing and leaves nothing running.
    @Test
    void aCloseWhileAStartWaitsForTheFormerProcessStartsNothing() throws Exception {
        final ClaudeAdapter a = startRival("while :; do sleep 0.05; done");
        final ProcessHandle former = rival(0);

        a.forget("work");
        a.start(resumed("work"));
        Awaitility.await("the stop is under way").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
        a.close();

        Awaitility.await("the killed process's end").atMost(WAIT).until(() -> !former.isAlive());
        assertThat(sink.of(Intent.SessionStarted.class)).as("the first start alone").hasSize(1);
        assertThat(lines("pids")).hasSize(1);
        assertThat(lines("rungs")).containsExactly("interrupt", "eof", "term");
    }

    /// What the former process started ends before the conversation's new process starts as well: here a child that
    /// ignores SIGTERM, its Claude Code gone since its input closed.
    @Test
    void aConversationCreatedAgainWaitsForWhatItsFormerProcessStarted() throws Exception {
        final ClaudeAdapter a = adapter("fake-claude-stubborn-child.sh");
        a.start(resumed("work"));
        sink.await(Intent.SessionStarted.class, WAIT);
        final Path pidFile = tmp.resolve("child.pid");
        Awaitility.await("the child wrote its pid").atMost(WAIT).until(() -> Files.exists(pidFile));
        final ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip())).orElseThrow();
        try {
            a.forget("work");
            a.start(resumed("work"));
            awaitStarts(2);

            assertThat(child.isAlive()).as("the former process's child once the new one started").isFalse();
        } finally {
            child.destroyForcibly();
        }
    }

    /// comando asks for no start of a session that is stopping, the adapter's one case of a start beside a process
    /// about to end: neither its Start nor its fresh start has an effect until the exit is told, and a start then runs
    /// a process of its own.
    @Test
    void aStoppingSessionIsNotStartedUntilItsProcessExited() throws Exception {
        final ClaudeAdapter a = startRival("sleep 0.5; exit 0");
        final Reducer reducer = new Reducer(new FakeClock());
        final AppState open = reducer.apply(
                AppState.initial(List.of(new PanelState(new PanelId("p1"), "one", "", "")), List.of(),
                        List.of(SessionState.closed(resumed("work")))),
                new Intent.StartSession("work")).state();
        final AppState stopping = reducer.apply(
                reducer.apply(open, sink.await(Intent.SessionStarted.class, WAIT)).state(),
                new Intent.StopSession("work")).state();

        a.stop("work");

        assertThat(reducer.apply(stopping, new Intent.StartSession("work")).effects()).isEmpty();
        assertThat(reducer.apply(stopping, new Intent.StartFresh("work", "")).effects()).isEmpty();
        final AppState stopped = reducer.apply(stopping, sink.await(Intent.SessionExited.class, WAIT)).state();
        assertThat(reducer.apply(stopped, new Intent.StartSession("work")).effects())
                .containsExactly(new Effect.StartClaude(resumed("work")));
        a.start(resumed("work"));
        Awaitility.await("the new process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);
        assertThat(tmp.resolve("beside")).as("a process that found another at its start").doesNotExist();
    }

    /// A start whose conversation's former process outlasts the wait fails with a message and starts nothing; once that
    /// process ended, the next start succeeds.
    @Test
    void aStartFailsWhenItsFormerProcessDoesNotEnd() throws Exception {
        formerWait = SHORT_FORMER_WAIT;
        final ClaudeAdapter a = startRival("while :; do sleep 0.05; done");
        final ProcessHandle former = rival(0);

        a.forget("work");
        a.start(resumed("work"));
        final Intent.SessionExited failed = sink.await(Intent.SessionExited.class, WAIT);

        assertThat(former.isAlive()).as("the former process at the failure").isTrue();
        assertThat(failed.exitCode()).isEqualTo(-1);
        assertThat(failed.error())
                .isEqualTo("cannot start beside the conversation's former process, which has not ended");
        assertThat(sink.of(Intent.SessionStarted.class)).as("the first start alone").hasSize(1);
        Awaitility.await("the former process ends").atMost(WAIT).until(() -> !former.isAlive());
        assertThat(lines("pids")).hasSize(1);
        a.start(resumed("work"));
        awaitStarts(2);
    }

    /// A child that no signal ends, as another user's, does not keep its conversation from starting: once Claude Code
    /// has ended and its stop has run to the SIGKILL, the start proceeds, once, and the child's pid is logged once.
    @Test
    void aChildNoSignalEndsDoesNotKeepItsConversationFromStarting() throws Exception {
        final List<Long> refused = new CopyOnWriteArrayList<>();
        final Path pidFile = tmp.resolve("child.pid");
        reaches = h -> !holdsPid(pidFile, h, refused);
        final ClaudeAdapter a = startRival("sleep 61 > /dev/null 2>&1 & echo $! > child.tmp; mv child.tmp child.pid; "
                + "sleep 0.3; exit 0");
        final ProcessHandle former = rival(0);

        try (final LogLines log = LogLines.of(FormerProcesses.class)) {
            a.forget("work");
            a.start(resumed("work"));
            Awaitility.await("the child runs").atMost(WAIT).until(() -> Files.exists(pidFile));
            final long child = Long.parseLong(Files.readString(pidFile).strip());
            try {
                awaitStarts(2);

                assertThat(alive(child)).as("the child once the new process started").isTrue();
                assertThat(former.isAlive()).as("the former Claude Code").isFalse();
                assertThat(refused).as("the SIGTERM and the SIGKILL tried on the child").hasSize(2);
                Awaitility.await("the new process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);
                a.forget("work");
                a.start(resumed("work"));
                awaitStarts(3);
                Awaitility.await("the next one runs").atMost(WAIT).until(() -> lines("pids").size() == 3);

                assertThat(log.lines()).singleElement().asString().contains("pids=[" + child + "]");
                assertThat(sink.of(Intent.SessionExited.class)).as("starts refused").isEmpty();
                assertThat(tmp.resolve("beside")).as("a process that found another at its start").doesNotExist();
            } finally {
                ProcessHandle.of(child).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    /// A Claude Code that outlives every signal of its stop keeps its conversation from starting: the start is
    /// refused, and one after its end succeeds.
    @Test
    void aStartFailsWhenItsFormerProcessOutlivesEverySignal() throws Exception {
        formerWait = PAST_THE_STOP;
        final List<Long> refused = new CopyOnWriteArrayList<>();
        final Path pidFile = tmp.resolve("first.pid");
        reaches = h -> !holdsPid(pidFile, h, refused);
        final ClaudeAdapter a = startRival("while :; do sleep 0.05; done");
        final ProcessHandle former = rival(0);
        Files.writeString(pidFile, former.pid() + "\n");
        try {
            a.forget("work");
            a.start(resumed("work"));
            final Intent.SessionExited failed = sink.await(Intent.SessionExited.class, WAIT);

            assertThat(former.isAlive()).as("the former process at the failure").isTrue();
            assertThat(refused).as("the SIGTERM and the SIGKILL tried on it").hasSizeGreaterThanOrEqualTo(2);
            assertThat(failed.error())
                    .isEqualTo("cannot start beside the conversation's former process, which has not ended");
            assertThat(lines("pids")).as("the first process alone").hasSize(1);
            former.destroyForcibly();
            Awaitility.await("the former process ends").atMost(WAIT).until(() -> !former.isAlive());
            a.start(resumed("work"));
            awaitStarts(2);
        } finally {
            former.destroyForcibly();
        }
    }

    /// A session of another conversation starts while the removed one's process still has its time to end.
    @Test
    void aNewConversationDoesNotWaitForARemovedOne() throws Exception {
        final ClaudeAdapter a = startRival("while :; do sleep 0.05; done");
        final ProcessHandle former = rival(0);

        a.forget("work");
        a.start(SessionSpec.fresh("work", tmp.toString()));
        Awaitility.await("the new process runs").atMost(WAIT).until(() -> lines("pids").size() == 2);

        assertThat(lines("beside")).as("it found the removed one's process").hasSize(1);
        Awaitility.await("the removed one's process ends").atMost(WAIT).until(() -> !former.isAlive());
    }

    /// Whether `h` is the process whose pid is in `pidFile`, `h`'s pid then added to `asked`.
    private static boolean holdsPid(final Path pidFile, final ProcessHandle h, final List<Long> asked) {
        try {
            if (!Files.exists(pidFile) || Long.parseLong(Files.readString(pidFile).strip()) != h.pid()) {
                return false;
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        asked.add(h.pid());
        return true;
    }
}
