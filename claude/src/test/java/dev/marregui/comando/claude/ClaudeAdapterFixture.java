package dev.marregui.comando.claude;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// What the tests of [ClaudeAdapter] share: an adapter on scripts that stand in for `claude`, over a recording sink.
abstract class ClaudeAdapterFixture {

    static final Duration WAIT = Duration.ofSeconds(15);
    final RecordingSink sink = new RecordingSink();
    final TranscriptRegistry transcripts = new TranscriptRegistry();
    final List<String> registered = new ArrayList<>();
    final List<String> revoked = new CopyOnWriteArrayList<>();

    final McpGateway gateway = new McpGateway() {
        private int issued;

        @Override
        public synchronized Ticket register(final String session) {
            registered.add("+" + session);
            issued++;
            return new Ticket("http://127.0.0.1:1/mcp", "token-" + session + (issued == 1 ? "" : "-" + issued));
        }

        @Override
        public synchronized void unregister(final String session, final Ticket ticket) {
            registered.add("-" + session);
            if (ticket != null) {
                revoked.add(ticket.token());
            }
        }
    };
    @TempDir
    Path tmp;
    ClaudeAdapter adapter;
    Path runDir;
    /// How long a start waits for a former process; a test shortens it before it makes the adapter.
    Duration formerWait = WAIT;
    /// Which processes the adapter's signals reach; a test refuses some before it makes the adapter.
    Predicate<ProcessHandle> reaches = ChildTree.ANY;

    @BeforeEach
    void setUp() {
        runDir = tmp.resolve("run");
    }

    @AfterEach
    void tearDown() {
        if (adapter != null) {
            adapter.close();
        }
    }

    static boolean alive(final long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    ClaudeAdapter adapter(final String script) throws IOException {
        final Path exe = tmp.resolve(script);
        try (final InputStream in = getClass().getResourceAsStream("/" + script)) {
            Files.write(exe, in.readAllBytes());
        }
        exe.toFile().setExecutable(true);
        adapter = new ClaudeAdapter(sink, transcripts, gateway,
                new ClaudeSettings(exe.toString(), runDir, tmp.resolve("projects"), UiInstructions.text("")));
        return adapter;
    }

    ClaudeAdapter adapterAt(final String executable, final Path run) {
        adapter = new ClaudeAdapter(sink, transcripts, gateway,
                new ClaudeSettings(executable, run, tmp.resolve("projects"), UiInstructions.text("")),
                Duration.ofMillis(ClaudeProcess.DRAIN_MILLIS), formerWait, reaches);
        return adapter;
    }

    /// Starts `work`, which resumes the conversation of [#resumed(String)], on a stand-in that adds its pid to `pids`
    /// and, when a process already named there still lives, a line to `beside`. The first one writes to `rungs` what
    /// it is asked to end by, runs `onEof` once its input closed and ignores SIGTERM; a later one ends when asked.
    /// Returns once the first one runs.
    ClaudeAdapter startRival(final String onEof) throws IOException {
        final Path exe = tmp.resolve("rival.sh");
        Files.writeString(exe, """
                #!/bin/sh
                first=yes
                [ -f pids ] && first=no
                [ $first = yes ] && trap 'echo term >> rungs' TERM
                for p in $(cat pids 2>/dev/null); do
                  kill -0 "$p" 2>/dev/null && echo "$$ beside $p" >> beside
                done
                echo $$ >> pids
                while IFS= read -r line; do
                  case "$line" in
                    *'"subtype":"interrupt"'*) [ $first = yes ] && echo interrupt >> rungs ;;
                  esac
                done
                [ $first = no ] && exit 0
                echo eof >> rungs
                %s
                """.formatted(onEof));
        assertThat(exe.toFile().setExecutable(true)).isTrue();
        final ClaudeAdapter a = adapterAt(exe.toString(), runDir);
        a.start(resumed("work"));
        awaitStarts(1);
        Awaitility.await("the first process runs").atMost(WAIT).until(() -> lines("pids").size() == 1);
        return a;
    }

    /// The process that [#startRival(String)]'s stand-in named `at` lines into `pids`.
    ProcessHandle rival(final int at) {
        return ProcessHandle.of(Long.parseLong(lines("pids").get(at))).orElseThrow();
    }

    /// The whole lines of `file` in [#tmp]; none while it does not exist.
    List<String> lines(final String file) {
        final Path path = tmp.resolve(file);
        try {
            final String text = Files.exists(path) ? Files.readString(path) : "";
            return text.substring(0, text.lastIndexOf('\n') + 1).lines().toList();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Session `name` resuming one conversation, the same for every name.
    SessionSpec resumed(final String name) {
        return new SessionSpec(name, tmp.toString(), "", "", 0.0, "conversation-1", StartMode.RESUME, "", "", "", "",
                0L);
    }

    /// Waits until the sessions have started `count` times in all.
    void awaitStarts(final int count) {
        sink.await(Intent.SessionStarted.class, _ -> sink.of(Intent.SessionStarted.class).size() >= count, WAIT);
    }
}
