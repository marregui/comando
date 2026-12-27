package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.AtomicFiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [SessionProcesses] keeps a file per running session process and ends what a crashed comando left.
///
/// - Finds a process by session name or by conversation, and ends no other.
/// - Never ends a process whose start time differs, or whose own comando still runs.
/// - Forces none of its files to the disk.
/// - Drops the files of ended processes and unreadable ones; leaves a later version's.
class SessionProcessesTest {

    private static final Duration WAIT = Duration.ofSeconds(15);

    private final List<Process> made = new ArrayList<>();
    @TempDir
    Path run;

    @AfterEach
    void tearDown() {
        made.forEach(Process::destroyForcibly);
    }

    /// A process kept by one comando and still alive for the next is ended by a start of its session, once.
    @Test
    void endsTheSessionsProcess() throws Exception {
        final Process p = sleeper();
        final Path file = file(p);
        SessionProcesses.in(run).started("work", "c-1", p.toHandle());
        assertThat(file).exists();

        final SessionProcesses next = SessionProcesses.in(run);
        assertThat(next.endLeft("work", "")).contains("[pid=" + p.pid() + ']');

        assertThat(p.waitFor(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(file).doesNotExist();
        assertThat(next.endLeft("work", "")).isEmpty();
    }

    /// A session renamed since the crash is found by its conversation; one with neither in common is left running.
    @Test
    void findsByConversationAndLeavesOthers() throws Exception {
        final Process mine = sleeper();
        final Process other = sleeper();
        final SessionProcesses crashed = SessionProcesses.in(run);
        crashed.started("old name", "c-1", mine.toHandle());
        crashed.started("other", "", other.toHandle());

        assertThat(SessionProcesses.in(run).endLeft("new name", "c-1")).contains("[pid=" + mine.pid() + ']');
        assertThat(SessionProcesses.in(run).endLeft("new name", "")).as("two unknown conversations").isEmpty();

        assertThat(other.isAlive()).isTrue();
        assertThat(file(other)).exists();
    }

    /// A process that ignores SIGTERM is killed.
    @Test
    void killsAProcessThatIgnoresTheTerminate() throws Exception {
        final Path ready = run.resolve("ready");
        final Process p = made(new ProcessBuilder("/bin/sh", "-c",
                "trap '' TERM; : > '" + ready + "'; while :; do sleep 1; done").start());
        Awaitility.await("the trap is set").atMost(WAIT).until(() -> Files.exists(ready));
        SessionProcesses.in(run).started("work", "", p.toHandle());

        assertThat(SessionProcesses.in(run).endLeft("work", "")).contains("[pid=" + p.pid() + ']');

        assertThat(p.isAlive()).isFalse();
    }

    /// The pid belongs to another process by now, as its start time tells: it is left running, the file dropped.
    @Test
    void leavesAReusedPid() throws Exception {
        final Process p = sleeper();
        SessionProcesses.in(run).started("work", "", p.toHandle());
        change(file(p), "startMillis", p.info().startInstant().orElseThrow().toEpochMilli() - 60_000);

        assertThat(SessionProcesses.in(run).endLeft("work", "")).isEmpty();

        assertThat(p.isAlive()).isTrue();
        assertThat(file(p)).doesNotExist();
    }

    /// A process whose parent is still the comando that started it is that comando's: left running, its file kept. A
    /// shell stands in for the other comando.
    @Test
    void leavesAProcessWhoseComandoRuns() throws Exception {
        final Process comando = made(new ProcessBuilder("/bin/sh", "-c", "sleep 61 & wait").start());
        Awaitility.await("the shell's child").atMost(WAIT).until(() -> comando.children().findAny().isPresent());
        final ProcessHandle session = comando.children().findAny().orElseThrow();
        try {
            SessionProcesses.in(run).started("work", "", session);
            final Path file = file(session);
            change(file, "comandoPid", comando.pid());

            assertThat(SessionProcesses.in(run).endLeft("work", "")).isEmpty();
            assertThat(session.isAlive()).isTrue();
            assertThat(file).exists();
        } finally {
            session.destroyForcibly();
        }
    }

    /// The comando that would end it runs inside it: refused before any signal, so the start fails with the reason.
    /// This JVM stands in for the session's process, as the JDK refuses to end it whatever the code under test does.
    @Test
    void refusesToEndTheProcessItRunsIn() {
        final ProcessHandle self = ProcessHandle.current();
        SessionProcesses.in(run).started("work", "", self);
        final SessionProcesses next = SessionProcesses.in(run);

        assertThatThrownBy(() -> next.endLeft("work", "")).isInstanceOf(IOException.class);

        assertThat(file(self)).exists();
    }

    /// A conversation known after the start is written, so a session renamed since finds the process by it.
    @Test
    void findsByAConversationLearntLater() throws Exception {
        final Process p = sleeper();
        SessionProcesses.in(run).started("old name", "", p.toHandle()).conversation("c-2");

        assertThat(SessionProcesses.in(run).endLeft("new name", "c-2")).contains("[pid=" + p.pid() + ']');
    }

    /// Neither a start nor a conversation forces the process's file to the disk: sessions start together on virtual
    /// threads, each force would hold a carrier, and no process outlives a power cut. A forced write after them shows
    /// that the recording sees a force.
    @Test
    void forcesNothingToTheDisk() throws Exception {
        final Process p = sleeper();
        final Path events = run.resolve("forces.jfr");
        final List<RecordedEvent> forces;
        try (final Recording recording = new Recording()) {
            recording.enable("jdk.FileForce").withoutThreshold();
            recording.start();
            SessionProcesses.in(run).started("work", "", p.toHandle()).conversation("c-5");
            AtomicFiles.writeString(run.resolve("control.json"), "{}");
            recording.stop();
            recording.dump(events);
            forces = RecordingFile.readAllEvents(events);
        }

        assertThat(Json.readTree(Files.readString(file(p))).path("conversation").asString()).isEqualTo("c-5");
        // the events name the temporary file, which holds the target's name; other tests' folders are not this one
        assertThat(forces).extracting(e -> Path.of(e.getString("path"))).filteredOn(f -> f.startsWith(run))
                .singleElement().satisfies(f -> assertThat(f.getFileName().toString()).startsWith(".control.json."));
    }

    /// A conversation that could not be written, here for a folder in the file's place, is written when it is next
    /// told.
    @Test
    void writesTheConversationAfterAFailedWrite() throws Exception {
        final Process p = sleeper();
        final SessionProcesses.Kept kept = SessionProcesses.in(run).started("old name", "", p.toHandle());
        final byte[] before = Files.readAllBytes(file(p));
        Files.delete(file(p));
        final Path inTheWay = Files.createDirectories(file(p).resolve("in-the-way"));
        kept.conversation("c-3");
        Files.delete(inTheWay);
        Files.delete(file(p));
        Files.write(file(p), before);

        kept.conversation("c-3");

        assertThat(SessionProcesses.in(run).endLeft("new name", "c-3")).contains("[pid=" + p.pid() + ']');
    }

    /// A conversation told once the process has ended, by a line read late, does not bring its file back.
    @Test
    void aLateConversationWritesNothing() throws Exception {
        final Process p = sleeper();
        final Path file = file(p);
        final SessionProcesses.Kept kept = SessionProcesses.in(run).started("work", "", p.toHandle());
        p.destroyForcibly();
        assertThat(p.waitFor(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        kept.release();

        kept.conversation("c-4");

        assertThat(file).doesNotExist();
    }

    /// The file goes when the process has ended, and stays while it lives, for the next comando to find.
    @Test
    void releaseKeepsTheFileOfALiveProcess() throws Exception {
        final Process p = sleeper();
        final SessionProcesses.Kept kept = SessionProcesses.in(run).started("work", "", p.toHandle());

        final Path file = file(p);
        kept.release();
        assertThat(file).exists();

        p.destroyForcibly();
        assertThat(p.waitFor(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        kept.release();
        assertThat(file).doesNotExist();
    }

    /// A file that is no JSON is dropped; one a later comando wrote is left as it is and ends nothing.
    @Test
    void dropsTheUnreadableAndLeavesALaterVersion() throws Exception {
        final Process p = sleeper();
        SessionProcesses.in(run).started("work", "", p.toHandle());
        change(file(p), "version", 2);
        final Path torn = Files.writeString(run.resolve("1.process.json"), "{\"version\"");

        assertThat(SessionProcesses.in(run).endLeft("work", "")).isEmpty();

        assertThat(p.isAlive()).isTrue();
        assertThat(file(p)).exists();
        assertThat(torn).doesNotExist();
    }

    private static void change(final Path file, final String key, final long value) throws IOException {
        final ObjectNode root = (ObjectNode) Json.readTree(Files.readString(file));
        root.put(key, value);
        Files.writeString(file, root.toString());
    }

    private Process sleeper() throws IOException {
        return made(new ProcessBuilder("sleep", "61").start());
    }

    private Process made(final Process p) {
        made.add(p);
        return p;
    }

    private Path file(final Process p) {
        return file(p.toHandle());
    }

    private Path file(final ProcessHandle p) {
        return run.resolve(p.pid() + "-" + p.info().startInstant().orElseThrow().toEpochMilli() + ".process.json");
    }
}
