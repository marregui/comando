package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.claude.FormerProcesses;
import dev.marregui.comando.claude.LogLines;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.SessionSpec;

import static org.assertj.core.api.Assertions.assertThat;

/// [CodexAdapter] never runs two servers on one thread: a start waits for the server a removed or stopped session left
/// on it, and for what that server started, and fails when they do not end.
class CodexAdapterFormerServerTest extends CodexAdapterFixture {

    /// What a server does after its input closed that ends on no request: it keeps running until it is killed.
    private static final String KEEPS_RUNNING = "while :; do sleep 0.05; done";
    /// A start's wait for a former process that outlasts it: a stop takes several times as long to kill one.
    private static final Duration SHORT_FORMER_WAIT = Duration.ofMillis(500);
    /// A start's wait for a former server past the whole stop: its four waits of 2 s each at most, and the time
    /// given to a killed process.
    private static final Duration PAST_THE_STOP = Duration.ofSeconds(10);

    /// A session removed while its server runs and created again on its thread, whenever that is during the stop,
    /// starts its server once the removed one's has ended, here by the SIGKILL: the two never run together, and the
    /// first got every step of a stop, each once.
    @ParameterizedTest
    @ValueSource(strings = {"nothing", "eof", "term", "end"})
    void aThreadCreatedAgainWaitsForItsFormerServer(final String after) throws Exception {
        startRival("", KEEPS_RUNNING);
        final ProcessHandle former = rival(0);

        adapter.forget("s");
        Awaitility.await("the stop has come to: " + after).atMost(WAIT).until(() -> switch (after) {
            case "nothing" -> true;
            case "end" -> !former.isAlive();
            default -> lines("rungs").contains(after);
        });
        adapter.start(resumed("thr-1"));
        awaitStarts(2);

        assertThat(former.isAlive()).as("the former server once the new one started").isFalse();
        awaitRivals(2);
        assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
        assertThat(lines("rungs")).containsExactly("eof", "term");
    }

    /// A removed server that ends on the SIGTERM holds the thread's new server no longer than that.
    @Test
    void aThreadCreatedAgainStartsWhenItsFormerServerEndsOnTheTerminate() throws Exception {
        startRival("echo cleaned >> rungs; exit 0", KEEPS_RUNNING);

        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        awaitStarts(2);
        awaitRivals(2);

        assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
        assertThat(lines("rungs")).containsExactly("eof", "term", "cleaned");
    }

    /// A stopped session's server holds its thread as a removed one's does: another session that resumes the thread
    /// waits for its end.
    @Test
    void aStoppedSessionsThreadWaitsForItsServer() throws Exception {
        startRival("", KEEPS_RUNNING);

        adapter.stop("s");
        Awaitility.await("the stop is under way").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
        adapter.start(resumed("again", "thr-1"));
        awaitStarts(2);
        awaitRivals(2);

        assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
        assertThat(lines("rungs")).containsExactly("eof", "term");
    }

    /// A session whose server had ended before it was removed starts again at once.
    @Test
    void aThreadWhoseServerHadEndedStartsAgain() throws Exception {
        startRival("", "exit 0");
        rival(0).destroyForcibly();
        sink.await(Intent.SessionExited.class, WAIT);

        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        awaitStarts(2);
        awaitRivals(2);

        assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
    }

    /// A session removed again while its start waits starts nothing; the one created after it waits for the first
    /// server as well.
    @Test
    void aStartRemovedDuringItsWaitStartsNoServer() throws Exception {
        startRival("", KEEPS_RUNNING);

        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        Awaitility.await("the stop is under way").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        awaitStarts(2);
        awaitRivals(2);
        adapter.close();

        assertThat(sink.of(Intent.SessionStarted.class)).as("the first start and the last").hasSize(2);
        assertThat(lines("pids")).hasSize(2);
        assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
    }

    /// Quitting while a start waits for the thread's former server starts nothing, and the former server is running
    /// no more after the close.
    @Test
    void aCloseWhileAStartWaitsForTheFormerServerStartsNothing() throws Exception {
        startRival("", KEEPS_RUNNING);
        final ProcessHandle former = rival(0);

        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        Awaitility.await("the stop is under way").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
        adapter.close();

        // the system's time to end a killed process, far below what the stop had left
        Awaitility.await("the killed server's end").atMost(Duration.ofSeconds(1)).until(() -> !former.isAlive());
        assertThat(sink.of(Intent.SessionStarted.class)).as("the first start alone").hasSize(1);
        assertThat(lines("pids")).hasSize(1);
    }

    /// What the former server started ends before the thread's new server starts as well: here a child that ignores
    /// SIGTERM, its server gone since its input closed.
    @Test
    void aThreadCreatedAgainWaitsForWhatItsFormerServerStarted() throws Exception {
        startRival("", "(trap '' TERM HUP; exec sleep 61 >/dev/null 2>&1) & echo $! > child.tmp; "
                + "mv child.tmp child.pid; sleep 0.3; exit 0");

        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        final Path pidFile = tmp.resolve("child.pid");
        Awaitility.await("the child runs").atMost(WAIT).until(() -> Files.exists(pidFile));
        final ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip())).orElseThrow();
        try {
            awaitStarts(2);

            assertThat(child.isAlive()).as("the former server's child once the new one started").isFalse();
        } finally {
            child.destroyForcibly();
        }
    }

    /// A start whose thread's former server outlasts the wait fails with a message and starts nothing; once that server
    /// ended, the next start succeeds.
    @Test
    void aStartFailsWhenItsFormerServerDoesNotEnd() throws Exception {
        formerWait = SHORT_FORMER_WAIT;
        startRival("", KEEPS_RUNNING);
        final ProcessHandle former = rival(0);

        adapter.forget("s");
        adapter.start(resumed("thr-1"));
        final Intent.SessionExited failed = sink.await(Intent.SessionExited.class, WAIT);

        assertThat(former.isAlive()).as("the former server at the failure").isTrue();
        assertThat(failed.exitCode()).isEqualTo(-1);
        assertThat(failed.error())
                .isEqualTo("cannot start beside the conversation's former process, which has not ended");
        assertThat(sink.of(Intent.SessionStarted.class)).as("the first start alone").hasSize(1);
        Awaitility.await("the former server ends").atMost(WAIT).until(() -> !former.isAlive());
        assertThat(lines("pids")).hasSize(1);
        adapter.start(resumed("thr-1"));
        awaitStarts(2);
    }

    /// A child that no signal ends, as another user's, does not keep its thread from starting: once the server has
    /// ended and its stop has run to the SIGKILL, the start proceeds, once, and the child's pid is logged once.
    @Test
    void aChildNoSignalEndsDoesNotKeepItsThreadFromStarting() throws Exception {
        final AtomicLong untouched = new AtomicLong();
        final List<Long> refused = new CopyOnWriteArrayList<>();
        reaches = h -> h.pid() != untouched.get() || !refused.add(h.pid());
        // the child runs from the start, so its pid is known before the stop
        startRival("", "exit 0", "sleep 61 >/dev/null 2>&1 & echo $! > child.tmp; mv child.tmp child.pid");
        final ProcessHandle former = rival(0);
        final long child = Long.parseLong(Files.readString(tmp.resolve("child.pid")).strip());
        untouched.set(child);

        try (final LogLines warnings = LogLines.of(FormerProcesses.class)) {
            adapter.forget("s");
            adapter.start(resumed("thr-1"));
            awaitStarts(2);

            assertThat(ProcessHandle.of(child)).as("the child once the new server started").get()
                    .matches(ProcessHandle::isAlive);
            assertThat(former.isAlive()).as("the former server").isFalse();
            assertThat(refused).as("the SIGTERM and the SIGKILL tried on the child").hasSizeGreaterThanOrEqualTo(2);
            awaitRivals(2);
            adapter.forget("s");
            adapter.start(resumed("thr-1"));
            awaitStarts(3);
            awaitRivals(3);

            assertThat(warnings.lines()).singleElement().asString().contains("pids=[" + child + "]");
            assertThat(sink.of(Intent.SessionExited.class)).as("starts refused").isEmpty();
            assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
        } finally {
            ProcessHandle.of(child).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /// A server that outlives every signal of its stop keeps its thread from starting: the start is refused, and one
    /// after its end succeeds.
    @Test
    void aStartFailsWhenItsFormerServerOutlivesEverySignal() throws Exception {
        formerWait = PAST_THE_STOP;
        final AtomicLong untouched = new AtomicLong();
        final List<Long> refused = new CopyOnWriteArrayList<>();
        reaches = h -> h.pid() != untouched.get() || !refused.add(h.pid());
        startRival("", KEEPS_RUNNING);
        final ProcessHandle former = rival(0);
        untouched.set(former.pid());
        try {
            adapter.forget("s");
            adapter.start(resumed("thr-1"));
            final Intent.SessionExited failed = sink.await(Intent.SessionExited.class, WAIT);

            assertThat(former.isAlive()).as("the former server at the failure").isTrue();
            assertThat(refused).as("the SIGTERM and the SIGKILL tried on it").hasSizeGreaterThanOrEqualTo(2);
            assertThat(failed.error())
                    .isEqualTo("cannot start beside the conversation's former process, which has not ended");
            assertThat(lines("pids")).as("the first server alone").hasSize(1);
            former.destroyForcibly();
            Awaitility.await("the former server ends").atMost(WAIT).until(() -> !former.isAlive());
            adapter.start(resumed("thr-1"));
            awaitStarts(2);
        } finally {
            former.destroyForcibly();
        }
    }

    /// A session of a new thread starts while the removed one's server still has its time to end.
    @Test
    void aNewThreadDoesNotWaitForARemovedOne() throws Exception {
        startRival("", KEEPS_RUNNING);
        final ProcessHandle former = rival(0);

        adapter.forget("s");
        adapter.start(SessionSpec.fresh("s", work.toString()));
        awaitRivals(2);

        assertThat(lines("beside")).as("it found the removed one's server").hasSize(1);
        Awaitility.await("the removed one's server ends").atMost(WAIT).until(() -> !former.isAlive());
    }

    /// The adapter under test and its session `s` running on thread `thr-1`. Its `codex` answers as `fake-codex.sh`,
    /// names itself in `pids`, and in `beside` each server it finds running at its start. The first one also marks
    /// in `rungs` its closed input, after which it runs {@code onEof}, and the SIGTERM, on which it runs
    /// {@code onTerm}.
    private void startRival(final String onTerm, final String onEof) throws IOException {
        startRival(onTerm, onEof, "");
    }

    /// As above, the first one running {@code atStart} before it answers.
    private void startRival(final String onTerm, final String onEof, final String atStart) throws IOException {
        start("", null);
        final Path loop = tmp.resolve("fake-loop.sh");
        final String fake = Files.readString(tmp.resolve("fake-codex.sh"));
        assertThat(fake).endsWith("exit 0\n");
        Files.writeString(loop, fake.substring(0, fake.length() - "exit 0\n".length()));
        final Path codex = tmp.resolve("codex");
        Files.writeString(codex, """
                #!/bin/sh
                cd '%s' || exit 1
                rival_first=yes
                [ -f pids ] && rival_first=no
                [ $rival_first = yes ] && trap 'echo term >> rungs; %s' TERM
                for p in $(cat pids 2>/dev/null); do
                  kill -0 "$p" 2>/dev/null && echo "$$ beside $p" >> beside
                done
                echo $$ >> pids
                if [ $rival_first = yes ]; then :; %s; fi
                FAKE_CODEX_LOG='%s'
                . '%s'
                [ $rival_first = no ] && exit 0
                echo eof >> rungs
                %s
                """.formatted(tmp, onTerm, atStart.isEmpty() ? ":" : atStart, log, loop, onEof));
        assertThat(codex.toFile().setExecutable(true)).isTrue();
        adapter.start(resumed("thr-1"));
        sink.await(Intent.SessionInit.class, WAIT);
    }

    /// The server that [#startRival(String, String)]'s stand-in named `at` lines into `pids`.
    private ProcessHandle rival(final int at) throws IOException {
        return ProcessHandle.of(Long.parseLong(lines("pids").get(at))).orElseThrow();
    }

    private void awaitRivals(final int count) {
        Awaitility.await("server " + count + " runs").atMost(WAIT).until(() -> lines("pids").size() == count);
    }

    private void awaitStarts(final int count) {
        Awaitility.await("start " + count).atMost(WAIT)
                .until(() -> sink.of(Intent.SessionStarted.class).size() >= count);
    }
}
