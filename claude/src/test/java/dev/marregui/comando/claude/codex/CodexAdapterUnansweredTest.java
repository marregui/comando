package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.SessionSpec;

import static org.assertj.core.api.Assertions.assertThat;

/// [CodexAdapter] with a server that leaves a request unanswered: the run fails past the answer wait, except on an
/// interrupt, which leaves the session running.
class CodexAdapterUnansweredTest extends CodexAdapterFixture {

    /// A request the server never answers fails the run once the answer wait passes: the session exits with a
    /// message that names the request, and its ticket is revoked.
    @ParameterizedTest
    @ValueSource(strings = {"initialize", "config/read", "thread/start", "thread/resume", "thread/fork",
            "thread/name/set", "turn/start", "thread/compact/start"})
    void anUnansweredRequestFailsTheRun(final String method) throws IOException {
        start("", null, method, SHORT_ANSWER_WAIT_MILLIS);
        adapter.start(switch (method) {
            case "thread/resume" -> resumed("thr-old");
            case "thread/fork" -> SessionSpec.imported("s", work.toString(), "thr-old");
            default -> SessionSpec.fresh("s", work.toString());
        });
        if ("turn/start".equals(method) || "thread/compact/start".equals(method)) {
            sink.await(Intent.SessionInit.class, WAIT);
            adapter.send("s", "turn/start".equals(method) ? "hello" : "/compact", "user", "");
        }

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isEqualTo(-1);
        assertThat(exited.error()).contains("method=" + method);
        Awaitility.await().atMost(WAIT).until(() -> revoked.contains("token-s"));
    }

    /// An interrupt Codex does not answer, as when its turn takes long to stop, leaves the session running.
    @Test
    void anUnansweredInterruptLeavesTheSessionRunning() throws Exception {
        start("hold", null, "turn/interrupt", SHORT_ANSWER_WAIT_MILLIS);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "work on", "user", "");
        awaitLine("notification turn/started");
        adapter.interrupt("s");
        Awaitility.await().atMost(WAIT).until(() -> received("turn/interrupt").size() == 1);
        // an exit would follow the answer wait at once: three of them leave two for it to arrive
        Awaitility.await().during(Duration.ofMillis(SHORT_ANSWER_WAIT_MILLIS * 3L))
                .atMost(Duration.ofMillis(SHORT_ANSWER_WAIT_MILLIS * 3L + 5_000L))
                .until(() -> sink.of(Intent.SessionExited.class).isEmpty());
    }

    /// The requests sent while a session runs fail it the same way when unanswered: setting the kit's skill roots,
    /// steering a turn to its checkpoint and raising its effort.
    @ParameterizedTest
    @ValueSource(strings = {"skills/extraRoots/set", "turn/steer", "turn/settings/update"})
    void anUnansweredRunningRequestFailsTheRun(final String method) throws Exception {
        start("turn/steer".equals(method) ? "watermark" : "hold", null, method, SHORT_ANSWER_WAIT_MILLIS);
        adapter.checkpointThreshold(() -> 40, _ -> true);
        if ("turn/settings/update".equals(method)) {
            Files.createDirectories(kit.resolve("skills/deep"));
            Files.writeString(kit.resolve("skills/deep/SKILL.md"), """
                    ---
                    name: deep
                    description: Raise effort for demanding work.
                    ---
                    """);
        }
        adapter.start(SessionSpec.fresh("s", work.toString()));
        if (!"skills/extraRoots/set".equals(method)) {
            sink.await(Intent.SessionInit.class, WAIT);
            adapter.send("s", "work on", "user", "");
            awaitLine("notification turn/started");
        }
        if ("turn/settings/update".equals(method)) {
            final String instructions = received("thread/inject_items").getFirst()
                    .path("items").get(0).path("content").get(0).path("text").asString();
            final String prefix = "run this command immediately after reading the skill: ";
            final int first = instructions.indexOf(prefix) + prefix.length();
            TurnEffortEndpointTest.runCommand(instructions.substring(first, instructions.indexOf(" If promotion",
                    first)));
        }

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isEqualTo(-1);
        assertThat(exited.error()).contains("method=" + method);
        assertThat(received(method)).isNotEmpty();
        Awaitility.await().atMost(WAIT).until(() -> revoked.contains("token-s"));
    }
}
