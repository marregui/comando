package dev.marregui.comando.claude;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.SessionSpec;

import static org.assertj.core.api.Assertions.assertThat;

/// How [ClaudeAdapter] ends a process, at a stop and at its close: it is asked first, by its closed input and then by
/// SIGTERM, and killed when it ignores both; what it started ends with it.
class ClaudeAdapterStopTest extends ClaudeAdapterFixture {

    /// How long a process the close killed is given to be gone: ample for the system, short of anything's own end.
    private static final Duration LATE_END = Duration.ofSeconds(5);

    /// A child of Claude Code that ignores SIGTERM is killed at close although Claude Code itself exits on the
    /// SIGTERM within the grace: once Claude Code is gone the child is no longer its descendant, so only the kill of
    /// the signalled tree ends it.
    @Test
    void closeKillsAChildThatIgnoredTheTerminate() throws Exception {
        final ClaudeAdapter a = adapter("fake-claude-stubborn-child.sh");
        a.start(SessionSpec.fresh("work", tmp.toString()));
        sink.await(Intent.SessionStarted.class, WAIT);
        final Path pidFile = tmp.resolve("child.pid");
        Awaitility.await("the child wrote its pid").atMost(WAIT).until(() -> Files.exists(pidFile));
        final long child = Long.parseLong(Files.readString(pidFile).strip());
        try {
            a.close();
            Awaitility.await("the child ended").atMost(WAIT)
                    .until(() -> ProcessHandle.of(child).map(h -> !h.isAlive()).orElse(true));
        } finally {
            ProcessHandle.of(child).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /// Stopping a session kills a child that ignores SIGTERM although Claude Code exits on its closed input before the
    /// grace ends: the tree was recorded before the input closed, so the child is still found once it is orphaned.
    @Test
    void stopKillsAChildThatOutlivesClaudeExitingOnItsInput() throws Exception {
        final ClaudeAdapter a = adapter("fake-claude-stubborn-child.sh");
        a.start(SessionSpec.fresh("work", tmp.toString()));
        sink.await(Intent.SessionStarted.class, WAIT);
        final Path pidFile = tmp.resolve("child.pid");
        Awaitility.await("the child wrote its pid").atMost(WAIT).until(() -> Files.exists(pidFile));
        final long child = Long.parseLong(Files.readString(pidFile).strip());
        try {
            a.stop("work");
            sink.await(Intent.SessionExited.class, WAIT);
            Awaitility.await("the child ended").atMost(WAIT)
                    .until(() -> ProcessHandle.of(child).map(h -> !h.isAlive()).orElse(true));
        } finally {
            ProcessHandle.of(child).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /// Claude Code that works on after the interrupt and its closed input gets SIGTERM, with the time to clean up after
    /// it: `cleaned` is written half a second after the signal.
    @Test
    void stopAsksAProcessThatIgnoresItsClosedInputToEnd() throws Exception {
        final ClaudeAdapter a = startStubborn("sleep 0.5; echo cleaned >> rungs; exit 0");

        a.stop("work");
        sink.await(Intent.SessionExited.class, WAIT);

        assertThat(Files.readAllLines(tmp.resolve("rungs"))).containsExactly("interrupt", "eof", "term", "cleaned");
    }

    /// Claude Code that ignores the interrupt, its closed input and the SIGTERM is killed.
    @Test
    void stopKillsAProcessThatIgnoresTheTerminate() throws Exception {
        final ClaudeAdapter a = startStubborn("");

        a.stop("work");
        sink.await(Intent.SessionExited.class, WAIT);

        assertThat(Files.readAllLines(tmp.resolve("rungs"))).containsExactly("interrupt", "eof", "term");
    }

    /// Removing a running session, which stops it and then forgets it, gives Claude Code the time a stop gives: it is
    /// asked once to end, and cleans up after the SIGTERM.
    @Test
    void forgetGivesAStoppedProcessItsTimeToEnd() throws Exception {
        final ClaudeAdapter a = startStubborn("sleep 0.5; echo cleaned >> rungs; exit 0");
        final ProcessHandle claude = ProcessHandle.of(Long.parseLong(Files.readString(tmp.resolve("ready")).strip()))
                .orElseThrow();

        a.stop("work");
        a.forget("work");

        Awaitility.await("the removed session's process ends").atMost(WAIT).until(() -> !claude.isAlive());
        assertThat(Files.readAllLines(tmp.resolve("rungs"))).containsExactly("interrupt", "eof", "term", "cleaned");
    }

    /// What Claude Code starts while it ends, here from its closed input to its exit, ends with it although it ignores
    /// SIGTERM, before the conversation's new process starts; so does what such a child starts once Claude Code has
    /// exited, the child itself gone by the SIGTERM.
    @ParameterizedTest
    @ValueSource(strings = {
            "./late.sh & sleep 0.3; exit 0",
            // long enough for a look at the children on a loaded machine
            "./child.sh & sleep 0.4; exit 0"})
    void whatIsStartedDuringAStopEndsWithIt(final String onEof) throws Exception {
        writeLateChild();
        final ClaudeAdapter a = startRival(onEof);

        a.forget("work");
        a.start(resumed("work"));
        final long late = lateChild();
        try {
            awaitStarts(2);

            assertThat(alive(late)).as("the late child once the new process started").isFalse();
        } finally {
            ProcessHandle.of(late).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /// What Claude Code starts between the SIGTERM of comando's close and its exit is running no more after the close.
    @Test
    void whatIsStartedDuringTheCloseEndsWithIt() throws Exception {
        writeLateChild();
        final ClaudeAdapter a = startStubborn("sleep 0.3; ./late.sh & sleep 0.6; exit 0");

        a.close();

        final long late = lateChild();
        try {
            Awaitility.await("the killed child's end").atMost(LATE_END).until(() -> !alive(late));
        } finally {
            ProcessHandle.of(late).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /// The application's close sends SIGTERM at once, with the time to clean up after it.
    @Test
    void closeGivesAProcessTimeToEndOnTheTerminate() throws Exception {
        final ClaudeAdapter a = startStubborn("sleep 0.5; echo cleaned >> rungs; exit 0");

        a.close();

        assertThat(Files.readAllLines(tmp.resolve("rungs"))).containsExactly("term", "cleaned");
    }

    /// The application's close kills Claude Code when it ignores the SIGTERM.
    @Test
    void closeKillsAProcessThatIgnoresTheTerminate() throws Exception {
        final ClaudeAdapter a = startStubborn("");
        final ProcessHandle claude = ProcessHandle.of(Long.parseLong(Files.readString(tmp.resolve("ready")).strip()))
                .orElseThrow();
        try {
            a.close();

            assertThat(Files.readAllLines(tmp.resolve("rungs"))).startsWith("term");
            Awaitility.await("the killed process's end").atMost(WAIT).until(() -> !claude.isAlive());
        } finally {
            claude.destroyForcibly();
        }
    }

    /// Quitting while a stopped session's child still has its time to end leaves nothing running: Claude Code has
    /// exited on its closed input, the child it started ignores SIGTERM, and comando closes before the stop's kill.
    @Test
    void closeEndsTheChildOfASessionBeingStopped() throws Exception {
        final Path exe = tmp.resolve("fake-claude-stubborn-child.sh");
        try (final InputStream in = getClass().getResourceAsStream("/fake-claude-stubborn-child.sh")) {
            Files.write(exe, in.readAllBytes());
        }
        assertThat(exe.toFile().setExecutable(true)).isTrue();
        // a short drain: the exit is handled while the child, which holds the output, still has its time
        adapter = new ClaudeAdapter(sink, transcripts, gateway,
                new ClaudeSettings(exe.toString(), runDir, tmp.resolve("projects"), UiInstructions.text("")),
                Duration.ofMillis(50), formerWait, reaches);
        adapter.start(SessionSpec.fresh("work", tmp.toString()));
        sink.await(Intent.SessionStarted.class, WAIT);
        final Path pidFile = tmp.resolve("child.pid");
        Awaitility.await("the child wrote its pid").atMost(WAIT).until(() -> Files.exists(pidFile));
        final ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip())).orElseThrow();
        try {
            adapter.stop("work");
            sink.await(Intent.SessionExited.class, WAIT);

            adapter.close();

            Awaitility.await("the child ended").atMost(WAIT).until(() -> !child.isAlive());
        } finally {
            child.destroyForcibly();
        }
    }

    /// A session stopped or removed just before comando quits keeps the rest of its time: Claude Code, still at work a
    /// second after its input closed, ends by itself, not by the SIGTERM a quit sends to the others at once.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closeLeavesASessionJustStoppedItsTimeToEnd(final boolean removed) throws Exception {
        final ClaudeAdapter a = startStubborn("sleep 1; echo cleaned >> rungs; exit 0", "exit 1");

        if (removed) {
            a.forget("work");
        } else {
            a.stop("work");
        }
        Awaitility.await("its input closed").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
        a.close();

        assertThat(lines("rungs")).containsExactly("interrupt", "eof", "cleaned");
    }

    /// A session stopped just before comando quits that ignores its closed input and the SIGTERM gets each once, and
    /// is gone after the close.
    @Test
    void closeKillsASessionJustStoppedThatIgnoresTheTerminate() throws Exception {
        final ClaudeAdapter a = startStubborn("");
        final ProcessHandle claude = ProcessHandle.of(Long.parseLong(Files.readString(tmp.resolve("ready")).strip()))
                .orElseThrow();
        try {
            a.stop("work");
            Awaitility.await("its input closed").atMost(WAIT).until(() -> lines("rungs").contains("eof"));
            a.close();

            Awaitility.await("the killed process's end").atMost(WAIT).until(() -> !claude.isAlive());
            assertThat(lines("rungs")).containsExactly("interrupt", "eof", "term");
        } finally {
            claude.destroyForcibly();
        }
    }

    /// Starts `work` on a stand-in that writes to `rungs` each thing it is asked to end by and goes on, but for what
    /// `onTerm` does after a SIGTERM; returns once its trap is set and its pid is in `ready`.
    private ClaudeAdapter startStubborn(final String onTerm) throws IOException {
        return startStubborn("", onTerm);
    }

    /// As [#startStubborn(String)], with `onEof` run once its input closed.
    private ClaudeAdapter startStubborn(final String onEof, final String onTerm) throws IOException {
        final Path exe = tmp.resolve("stubborn.sh");
        Files.writeString(exe, """
                #!/bin/sh
                trap 'echo term >> rungs; %s' TERM
                echo $$ > ready.tmp && mv ready.tmp ready
                while IFS= read -r line; do
                  case "$line" in
                    *'"subtype":"interrupt"'*) echo interrupt >> rungs ;;
                  esac
                done
                echo eof >> rungs
                %s
                while :; do sleep 0.05; done
                """.formatted(onTerm.isEmpty() ? ":" : onTerm, onEof));
        assertThat(exe.toFile().setExecutable(true)).isTrue();
        final ClaudeAdapter a = adapterAt(exe.toString(), runDir);
        a.start(SessionSpec.fresh("work", tmp.toString()));
        sink.await(Intent.SessionStarted.class, WAIT);
        Awaitility.await("the trap is set").atMost(WAIT).until(() -> Files.exists(tmp.resolve("ready")));
        return a;
    }

    /// Writes what a stand-in may start while it ends: `late.sh` writes its pid to `late.pid` and ignores SIGTERM;
    /// `child.sh` starts it once the stand-in that started `child.sh` has exited, and ends by itself soon after.
    private void writeLateChild() throws IOException {
        final Path late = tmp.resolve("late.sh");
        Files.writeString(late, """
                #!/bin/sh
                trap '' TERM HUP
                echo $$ > late.tmp && mv late.tmp late.pid
                exec sleep 61 > /dev/null 2>&1
                """);
        final Path child = tmp.resolve("child.sh");
        Files.writeString(child, """
                #!/bin/sh
                exec > /dev/null 2>&1
                while kill -0 $PPID; do sleep 0.05; done
                ./late.sh &
                sleep 0.5
                """);
        assertThat(late.toFile().setExecutable(true) && child.toFile().setExecutable(true)).isTrue();
    }

    /// The pid of `late.sh`, once it has written it.
    private long lateChild() throws IOException {
        final Path pidFile = tmp.resolve("late.pid");
        Awaitility.await("the late child runs").atMost(WAIT).until(() -> Files.exists(pidFile));
        return Long.parseLong(Files.readString(pidFile).strip());
    }
}
