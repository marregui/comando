package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.claude.ChildTree;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// What the tests of [CodexAdapter] share: each Codex session is one `codex app-server`, here `fake-codex.sh`, through
/// a recording [CodexEvents] in place of the mapper.
abstract class CodexAdapterFixture {

    static final Duration WAIT = Duration.ofSeconds(15);
    /** The adapter's answer wait in tests: production's 30 s, so no test runs into it. */
    static final long ANSWER_WAIT_MILLIS = TimeUnit.SECONDS.toMillis(30);
    /**
     * The answer wait of a test that runs into it: shorter than production's 30 s, and long enough for the fake's
     * start on a loaded build, which 500 ms was not.
     */
    static final long SHORT_ANSWER_WAIT_MILLIS = 3_000;
    final RecordingSink sink = new RecordingSink();
    final TranscriptRegistry transcripts = new TranscriptRegistry();
    final List<String> revoked = new CopyOnWriteArrayList<>();

    final McpGateway gateway = new McpGateway() {
        @Override
        public Ticket register(final String session) {
            return new Ticket("http://127.0.0.1:1/mcp", "token-" + session);
        }

        @Override
        public void unregister(final String session, final Ticket ticket) {
            if (ticket != null) {
                revoked.add(ticket.token());
            }
        }
    };
    final Events events = new Events();
    @TempDir
    Path tmp;
    CodexAdapter adapter;
    Path work;
    Path log;
    Path kit;
    /// The adapter's data root; none unless a test sets it before it starts the adapter.
    Path dataRoot;
    /// How long a start waits for a former process; a test shortens it before it makes the adapter.
    Duration formerWait = WAIT;
    /// Which processes the adapter's signals reach; a test refuses some before it makes the adapter.
    Predicate<ProcessHandle> reaches = ChildTree.ANY;

    @BeforeEach
    void setUp() throws IOException {
        work = Files.createDirectories(tmp.resolve("work"));
        log = tmp.resolve("received.jsonl");
        kit = Files.createDirectories(tmp.resolve("kit"));
        Files.createDirectories(kit.resolve("skills").resolve("reflect"));
        Files.writeString(kit.resolve("skills/reflect/SKILL.md"), "reflect\n");
        guard(kit, "kill-guard");
        guard(kit, "instance-guard");
        guard(kit, "standard-gate");
        final Path launcher = Files.createDirectories(kit.resolve("bin")).resolve("kit-python");
        Files.writeString(launcher, "#!/bin/sh\nexec python3 \"$@\"\n");
        assertThat(launcher.toFile().setExecutable(true)).isTrue();
    }

    @AfterEach
    void tearDown() {
        if (adapter != null) {
            adapter.close();
        }
    }

    /// Gives {@code kitRoot} the script of the guard hook {@code name}.
    static void guard(final Path kitRoot, final String name) throws IOException {
        final Path dir = Files.createDirectories(kitRoot.resolve("hooks").resolve(name));
        Files.writeString(dir.resolve(name + ".py"), "");
    }

    /// The adapter under test, its `codex` a wrapper that runs `fake-codex.sh` in {@code mode}.
    void start(final String mode, final Path codexConfig) throws IOException {
        start(mode, codexConfig, "", ANSWER_WAIT_MILLIS);
    }

    /// As above, the fake never answering {@code mute} (none when empty), the adapter waiting
    /// {@code answerWaitMillis} for each answer.
    void start(final String mode, final Path codexConfig, final String mute, final long answerWaitMillis)
            throws IOException {
        final Path fake = tmp.resolve("fake-codex.sh");
        try (final InputStream in = getClass().getResourceAsStream("/fake-codex.sh")) {
            Files.write(fake, in.readAllBytes());
        }
        final Path replay = tmp.resolve("turn.jsonl");
        try (final InputStream in = getClass().getResourceAsStream("/codex/turn.jsonl")) {
            Files.write(replay, in.readAllBytes());
        }
        final Path codex = tmp.resolve("codex");
        Files.writeString(codex, "#!/bin/sh\nFAKE_CODEX_LOG='" + log + "' FAKE_CODEX_MODE='" + mode
                + "' FAKE_CODEX_MUTE='" + mute + "' FAKE_CODEX_REPLAY='" + replay + "' exec '" + fake
                + "' \"$@\"\n");
        assertThat(fake.toFile().setExecutable(true)).isTrue();
        assertThat(codex.toFile().setExecutable(true)).isTrue();
        // never the user's ~/.codex/config.toml: an absent file when the test gives none
        final Path config = codexConfig == null ? tmp.resolve("no-config.toml") : codexConfig;
        adapter = new CodexAdapter(sink, transcripts, gateway,
                new CodexSettings(codex.toString(), kit, dataRoot, "Be a peer."), _ -> events,
                config, tmp.resolve("idea.json"), answerWaitMillis, formerWait, reaches);
    }

    /// The lines of a file the stand-in writes, none while it is absent.
    List<String> lines(final String file) throws IOException {
        final Path path = tmp.resolve(file);
        return Files.exists(path) ? Files.readAllLines(path) : List.of();
    }

    void awaitLine(final String line) {
        Awaitility.await().atMost(WAIT).until(() -> events.lines().contains(line));
    }

    /// A stopped session that resumes {@code threadId} when it starts.
    SessionSpec resumed(final String threadId) {
        return resumed("s", threadId);
    }

    /// As above, the session named {@code name}.
    SessionSpec resumed(final String name, final String threadId) {
        return new SessionSpec(name, work.toString(), "sol", "", 0.0, threadId, StartMode.RESUME,
                SessionSpec.DEFAULT_CHECKPOINT, "");
    }

    /// The params of every {@code method} the fake read, in order.
    List<ObjectNode> received(final String method) throws IOException {
        final List<ObjectNode> params = new ArrayList<>();
        for (final ObjectNode m : receivedLines()) {
            if (method.equals(m.path("method").asString("")) && m.path("params") instanceof ObjectNode p) {
                params.add(p);
            }
        }
        return params;
    }

    List<ObjectNode> receivedLines() throws IOException {
        final List<ObjectNode> messages = new ArrayList<>();
        if (!Files.exists(log)) {
            return messages;
        }
        for (final String line : Mapped.lines(log)) {
            if (Json.tryReadTree(line) instanceof ObjectNode m) {
                messages.add(m);
            }
        }
        return messages;
    }

    /// The calls the adapter made, one line each.
    static final class Events implements CodexEvents {
        private final List<String> lines = new CopyOnWriteArrayList<>();
        /// What each turn's end said of the prompts waiting behind it; -1 when it said nothing.
        private final List<Integer> queuedAtTurnEnds = new CopyOnWriteArrayList<>();
        private final CountDownLatch held = new CountDownLatch(1);
        /// Written by the test thread before the call that notes; read by the strand in [#note].
        private volatile CountDownLatch noteGate;

        @Override
        public void prompt(final String text, final String origin, final boolean delivered) {
            lines.add("prompt " + text + ' ' + origin + ' ' + delivered);
        }

        @Override
        public void threadStarted(final String threadId, final String model, final String effort) {
            lines.add("thread " + threadId + ' ' + model + ' ' + effort);
        }

        @Override
        public void notification(final String method, final ObjectNode params) {
            lines.add("notification " + method);
            if (method.equals("turn/completed")) {
                queuedAtTurnEnds.add(params.path(CodexMapper.QUEUED_TURNS).asInt(-1));
            }
        }

        @Override
        public void note(final String text) {
            final CountDownLatch gate = noteGate;
            if (gate != null) {
                held.countDown();
                try {
                    if (!gate.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                        throw new IllegalStateException("note gate not opened [waitSeconds=" + WAIT.toSeconds() + ']');
                    }
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            lines.add("note " + text);
        }

        @Override
        public void exited(final String error) {
            lines.add("exited " + error);
        }

        /// Makes every later note wait, on the thread that notes, until {@code gate} opens.
        void holdNotes(final CountDownLatch gate) {
            noteGate = gate;
        }

        /// Whether a note began waiting on the gate within the test's wait.
        boolean awaitHeld() throws InterruptedException {
            return held.await(WAIT.toSeconds(), TimeUnit.SECONDS);
        }

        List<String> lines() {
            return List.copyOf(lines);
        }

        List<Integer> queuedAtTurnEnds() {
            return List.copyOf(queuedAtTurnEnds);
        }
    }
}
