package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.comando.claude.ChildTree;
import dev.marregui.comando.claude.FormerProcesses;
import dev.marregui.comando.claude.LogLines;
import dev.marregui.comando.claude.SessionProcesses;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// [CodexAdapter] runs each Codex session as one `codex app-server`, here `fake-codex.sh`, through a recording
/// [CodexEvents] in place of the mapper.
///
/// - Starts the thread with comando's permission profile and names it, so Codex keeps it, or resumes the session's
///   thread.
/// - Sends prompts as turns, one at a time, with the session's model and effort.
/// - Compacts the thread on `/compact`, starts a new one on `/clear`, and answers the commands Codex lacks with a
///   note; declines what the server asks.
/// - Reads a stopped session's stored thread with a server of its own.
/// - Stops, revokes the ticket, and reports a crash with its stderr.
class CodexAdapterTest {

    private static final Duration WAIT = Duration.ofSeconds(15);
    /// What a server does after its input closed that ends on no request: it keeps running until it is killed.
    private static final String KEEPS_RUNNING = "while :; do sleep 0.05; done";
    /// A start's wait for a former process that outlasts it: a stop takes several times as long to kill one.
    private static final Duration SHORT_FORMER_WAIT = Duration.ofMillis(500);
    /// A start's wait for a former server past the whole stop: its four waits of 2 s each at most, and the time
    /// given to a killed process.
    private static final Duration PAST_THE_STOP = Duration.ofSeconds(10);
    /** The adapter's answer wait in tests: production's 30 s, so no test runs into it. */
    private static final long ANSWER_WAIT_MILLIS = TimeUnit.SECONDS.toMillis(30);
    /**
     * The answer wait of a test that runs into it: shorter than production's 30 s, and long enough for the fake's
     * start on a loaded build, which 500 ms was not.
     */
    private static final long SHORT_ANSWER_WAIT_MILLIS = 3_000;

    private final RecordingSink sink = new RecordingSink();
    private final TranscriptRegistry transcripts = new TranscriptRegistry();
    private final List<String> revoked = new CopyOnWriteArrayList<>();
    private final McpGateway gateway = new McpGateway() {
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
    private final Events events = new Events();
    @TempDir
    Path tmp;
    private CodexAdapter adapter;
    private Path work;
    private Path log;
    private Path kit;
    /// The adapter's data root; none unless a test sets it before it starts the adapter.
    private Path dataRoot;
    /// How long a start waits for a former process; a test shortens it before it makes the adapter.
    private Duration formerWait = WAIT;
    /// Which processes the adapter's signals reach; a test refuses some before it makes the adapter.
    private Predicate<ProcessHandle> reaches = ChildTree.ANY;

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

    /// The thread starts on the session's model with approval `never`, the peer profile (a Claude Code session's
    /// rights: the whole disk written, the network on), plugins and apps off, the user's MCP servers off and comando's
    /// on with the session's ticket; the thread's id reaches the session as its conversation id.
    @Test
    void threadStartCarriesThePeerProfile() throws IOException {
        final Path config = tmp.resolve("config.toml");
        Files.writeString(config, """
                model = "gpt-6.2-sol"
                [mcp_servers.github]
                command = "gh-mcp"
                [mcp_servers.github.env]
                TOKEN = "x"
                [mcp_servers."local docs"]
                url = "http://localhost:9"
                [mcp_servers.comando]
                url = "http://old"
                [profiles.fast]
                """);
        start("", config);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        final Intent.SessionInit init = sink.await(Intent.SessionInit.class, WAIT);
        assertThat(init.info().claudeSessionId()).isEqualTo("thr-1");
        assertThat(init.info().cliVersion()).isEqualTo("0.172.0");
        awaitLine("thread thr-1 gpt-6.2-sol medium"); // the strand tells the events after it dispatched the init
        final ObjectNode params = received("thread/start").getFirst();
        assertThat(params.path("model").asString()).isEqualTo("gpt-6.2-sol");
        assertThat(params.path("cwd").asString()).isEqualTo(work.toString());
        assertThat(params.path("approvalPolicy").asString()).isEqualTo("never");
        assertThat(params.path("developerInstructions").asString()).startsWith("Be a peer.")
                .contains("session's configured effort as your default (normally medium)",
                        "invoke deep FIRST", "for the rest of the turn",
                        "For every spawn_agent call, explicitly set reasoning_effort to medium",
                        "Use xhigh for a security or concurrency review lens.",
                        "Never use low, minimal or max.");
        final JsonNode cfg = params.path("config");
        assertThat(cfg.path("default_permissions").asString()).isEqualTo("peer");
        final JsonNode profile = cfg.path("permissions").path("peer");
        final List<String> writable = new ArrayList<>();
        for (final Map.Entry<String, JsonNode> e : profile.path("filesystem").properties()) {
            if ("write".equals(e.getValue().asString())) {
                writable.add(e.getKey());
            }
        }
        assertThat(writable).containsExactly(":root");
        assertThat(profile.path("network").path("enabled").asBoolean()).isTrue();
        assertThat(profile.path("network").path("enabled").isBoolean()).isTrue();
        assertThat(cfg.path("features").path("plugins").asBoolean(true)).isFalse();
        assertThat(cfg.path("features").path("apps").asBoolean(true)).isFalse();
        final JsonNode servers = cfg.path("mcp_servers");
        assertThat(servers.path("github").path("enabled").asBoolean(true)).isFalse();
        assertThat(servers.path("local docs").path("enabled").asBoolean(true)).isFalse();
        assertThat(servers.path("comando").path("url").asString()).isEqualTo("http://127.0.0.1:1/mcp");
        assertThat(servers.path("comando").path("enabled").isMissingNode()).isTrue();
        assertThat(servers.path("comando").path("http_headers").path("Authorization").asString())
                .isEqualTo("Bearer token-s");
        assertThat(servers.path("comando").path("default_tools_approval_mode").asString())
                .as("approval is never: comando's tools must not need one").isEqualTo("approve");
        assertThat(servers.path("comando").path("tool_timeout_sec").asLong())
                .as("the question card's deadline comes first").isGreaterThan(McpGateway.APPROVAL_TIMEOUT.toSeconds());
        assertThat(servers.size()).isEqualTo(3);
        assertThat(received("initialize").getFirst().path("clientInfo").path("name").asString()).isEqualTo("comando");
        assertThat(sink.of(Intent.SessionStarted.class)).hasSize(1);
    }

    /// After `initialized` and before the thread, Codex is given the kit's `skills/` to list; the thread's config runs
    /// the kit's shell guards (kill-guard, instance-guard, the commit gate), through the kit's Python, on every shell
    /// command, trusted unreviewed.
    @Test
    void theKitsSkillsAndGuardsReachTheThread() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        final List<String> methods = new ArrayList<>();
        for (final ObjectNode m : receivedLines()) {
            methods.add(m.path("method").asString(""));
        }
        assertThat(methods).containsSubsequence("initialized", "skills/extraRoots/set", "thread/start");
        final JsonNode roots = received("skills/extraRoots/set").getFirst().path("extraRoots");
        assertThat(roots.size()).isEqualTo(1);
        assertThat(roots.get(0).asString()).isEqualTo(kit.resolve("skills").toString());
        final JsonNode cfg = received("thread/start").getFirst().path("config");
        assertThat(cfg.path("bypass_hook_trust").isBoolean()).isTrue();
        assertThat(cfg.path("bypass_hook_trust").asBoolean()).isTrue();
        final JsonNode pre = cfg.path("hooks").path("PreToolUse");
        assertThat(pre.size()).isEqualTo(1);
        assertThat(pre.get(0).path("matcher").asString()).isEqualTo("Bash|shell|exec_command");
        final String python = "CLAUDE_CONFIG_DIR='" + kit + "' '" + kit.resolve("bin").resolve("kit-python") + "'";
        assertThat(guardCommands(cfg)).containsExactly(
                python + " '" + kit.resolve("hooks/kill-guard/kill-guard.py") + "'",
                python + " '" + kit.resolve("hooks/instance-guard/instance-guard.py") + "'",
                python + " '" + kit.resolve("hooks/standard-gate/standard-gate.py") + "' commit");
        for (final JsonNode hook : pre.get(0).path("hooks").values()) {
            assertThat(hook.path("type").asString()).isEqualTo("command");
            assertThat(hook.path("timeout").asInt()).isEqualTo(5);
        }
    }

    /// The kit's IntelliJ server avoids the user's IntelliJ settings, and reads and edits get kit hooks.
    @Test
    void theKitsIntelliJAndFileHooksReachTheThread() throws IOException {
        guard(kit, "code-intel");
        guard(kit, "codex-edit");
        guard(kit, "day-folder-guard");
        Files.writeString(kit.resolve("hooks/code-intel/idea-read-tools.txt"), "search_symbol\nread_file\n");
        Files.writeString(tmp.resolve("idea.json"), """
                {"mcpServers":{"idea":{"url":"http://127.0.0.1:42/stream"}}}
                """);
        final Path config = tmp.resolve("config.toml");
        Files.writeString(config, """
                [mcp_servers.idea]
                command = "/usr/bin/false"
                """);
        start("", config);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        final JsonNode cfg = received("thread/start").getFirst().path("config");
        final JsonNode servers = cfg.path("mcp_servers");
        assertThat(servers.path("idea").path("enabled").asBoolean(true)).isFalse();
        final JsonNode idea = servers.path("comando_idea_1");
        assertThat(idea.path("url").asString()).isEqualTo("http://127.0.0.1:42/stream");
        assertThat(idea.path("enabled").asBoolean()).isTrue();
        assertThat(idea.path("enabled_tools").values()).extracting(JsonNode::asString)
                .containsExactly("search_symbol", "read_file");
        final JsonNode hooks = cfg.path("hooks");
        final JsonNode pre = hooks.path("PreToolUse");
        assertThat(pre.get(1).path("matcher").asString()).contains("comando_idea_", "__read_file");
        assertThat(pre.get(1).path("hooks").get(0).path("command").asString()).contains("code-intel.py");
        assertThat(pre.get(2).path("matcher").asString()).isEqualTo("^apply_patch$");
        assertThat(pre.get(2).path("hooks").values()).extracting(h -> h.path("command").asString())
                .allSatisfy(command -> assertThat(command).contains("codex-edit.py"))
                .anySatisfy(command -> assertThat(command).endsWith("standard-gate pre"));
        assertThat(hooks.path("PostToolUse").get(0).path("matcher").asString()).isEqualTo("^apply_patch$");
    }

    /// A kit with the memory-index hook gives every thread start the memory index: a `SessionStart` group for every
    /// source, whose context limit lets the whole index through instead of its head and tail.
    @Test
    void theMemoryIndexHookStartsEveryThread() throws IOException {
        guard(kit, "memory-index");
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        final JsonNode cfg = received("thread/start").getFirst().path("config");
        final List<JsonNode> groups = new ArrayList<>();
        for (final JsonNode group : cfg.path("hooks").path("SessionStart").values()) {
            if (group.path("hooks").get(0).path("command").asString().contains("memory-index.py")) {
                groups.add(group);
            }
        }
        assertThat(groups).hasSize(1);
        assertThat(groups.getFirst().path("matcher").asString()).isEmpty();
        final JsonNode hook = groups.getFirst().path("hooks").get(0);
        assertThat(hook.path("command").asString())
                .endsWith("'" + kit.resolve("hooks/memory-index/memory-index.py") + "'");
        assertThat(hook.path("timeout").asInt()).isEqualTo(10);
        assertThat(hook.path("additionalContextLimit").asInt()).isEqualTo(8000);
        assertThat(cfg.path("bypass_hook_trust").asBoolean()).isTrue();
    }

    /// A kit without `skills/` sends no skills request, and a guard whose script is missing is left out of the hooks.
    @Test
    void aKitWithoutSkillsOrAGuardLeavesThemOut() throws IOException {
        kit = Files.createDirectories(tmp.resolve("bare-kit"));
        guard(kit, "kill-guard");
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("skills/extraRoots/set")).isEmpty();
        final JsonNode cfg = received("thread/start").getFirst().path("config");
        assertThat(guardCommands(cfg)).as("no launcher: the PATH's python3")
                .containsExactly("CLAUDE_CONFIG_DIR='" + kit + "' python3 '"
                        + kit.resolve("hooks/kill-guard/kill-guard.py") + "'");
        assertThat(cfg.path("bypass_hook_trust").asBoolean()).isTrue();
    }

    /// A kit with no guard script gives the thread no hooks and no trust bypass.
    @Test
    void aKitWithoutGuardsGivesNoHooks() throws IOException {
        kit = Files.createDirectories(tmp.resolve("empty-kit"));
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        final JsonNode cfg = received("thread/start").getFirst().path("config");
        assertThat(cfg.path("hooks").isMissingNode()).isTrue();
        assertThat(cfg.path("bypass_hook_trust").isMissingNode()).isTrue();
    }

    /// A server that refuses the kit's skills still starts the thread; the session hears why with a note.
    @Test
    void refusedSkillsAreANoteNotAStop() throws IOException {
        start("noskills", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("thread/start")).hasSize(1);
        assertThat(events.lines()).anyMatch(l -> l.startsWith("note Codex did not take the kit's skills ("
                + kit.resolve("skills") + "): "));
    }

    /// A started thread is named after the session before its id reaches the session: Codex writes a new thread to
    /// disk only at its first turn or its naming, and resumes only a written one, so a session stopped before its
    /// first turn still resumes.
    @Test
    void aStartedThreadIsNamedBeforeItIsTheSessions() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("thread/name/set")).singleElement().satisfies(p -> {
            assertThat(p.path("threadId").asString()).isEqualTo("thr-1");
            assertThat(p.path("name").asString()).isEqualTo("s");
        });
    }

    /// A server that refuses the name still gives the session its thread; the session hears that the thread is kept
    /// only from its first turn.
    @Test
    void aRefusedNameIsANoteNotAStop() throws IOException {
        start("noname", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        final Intent.SessionInit init = sink.await(Intent.SessionInit.class, WAIT);
        assertThat(init.info().claudeSessionId()).isEqualTo("thr-1");
        assertThat(events.lines()).anyMatch(l -> l.startsWith(
                "note Codex did not name the new thread, so it is kept only from its first turn: "));
        assertThat(sink.of(Intent.SessionExited.class)).isEmpty();
    }

    /// A session whose thread exists resumes it by id, with the same profile.
    @Test
    void aStartedSessionResumesItsThread() throws IOException {
        start("", null);
        Files.writeString(kit.resolve("skills/reflect/SKILL.md"), """
                ---
                name: reflect
                description: Capture the work before compaction.
                ---
                """);
        adapter.start(new SessionSpec("s", work.toString(), "sol", "", 0.0, "thr-old", StartMode.RESUME,
                SessionSpec.DEFAULT_CHECKPOINT, ""));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("thread/start")).isEmpty();
        final ObjectNode params = received("thread/resume").getFirst();
        assertThat(params.path("threadId").asString()).isEqualTo("thr-old");
        assertThat(params.path("developerInstructions").asString())
                .contains("- reflect: Capture the work before compaction.");
        assertThat(params.path("config").path("default_permissions").asString()).isEqualTo("peer");
        assertThat(received("thread/name/set")).as("a resumed thread is already written").isEmpty();
    }

    /// Only a turn that needs promotion gets the current run's command, including after a resume.
    @ParameterizedTest
    @ValueSource(strings = {"medium", "high", "xhigh", "ultra"})
    void aResumedTurnUsesItsConfiguredEffort(final String effort) throws IOException {
        start("", null);
        Files.createDirectories(kit.resolve("skills/deep"));
        Files.writeString(kit.resolve("skills/deep/SKILL.md"), """
                ---
                name: deep
                description: Raise effort for demanding work.
                ---
                """);
        adapter.start(new SessionSpec("s", work.toString(), "sol", effort, 0.0, "thr-old", StartMode.RESUME,
                SessionSpec.DEFAULT_CHECKPOINT, ""));
        adapter.send("s", "Review the change", "user", "");

        awaitLine("notification turn/completed");
        final JsonNode turn = received("turn/start").getFirst();
        assertThat(turn.path("effort").asString()).isEqualTo(effort);
        final JsonNode guidance = received("thread/inject_items").getFirst();
        assertThat(guidance.path("threadId").asString()).isEqualTo(turn.path("threadId").asString());
        final JsonNode message = guidance.path("items").get(0);
        assertThat(message.path("role").asString()).isEqualTo("developer");
        final String instructions = message.path("content").get(0).path("text").asString();
        assertThat(instructions).contains("This turn starts at " + effort + " effort");
        if ("medium".equals(effort)) {
            assertThat(instructions).contains("in place of any earlier effort command", "/dev/tcp/127.0.0.1/");
        } else {
            assertThat(instructions).contains("proceed without a promotion request").doesNotContain("/dev/tcp/");
        }
        assertThat(received("thread/resume").getFirst().path("developerInstructions").asString())
                .doesNotContain("/dev/tcp/");
    }

    /// An older server that rejects the effort guidance still starts the turn at its configured effort.
    @Test
    void aTurnStartsEvenWhenTheServerCannotInjectGuidance() throws IOException {
        start("noguidance", null);
        adapter.start(new SessionSpec("s", work.toString(), "sol", "high", 0.0, "thr-old", StartMode.RESUME,
                SessionSpec.DEFAULT_CHECKPOINT, ""));
        adapter.send("s", "Review the change", "user", "");

        awaitLine("notification turn/completed");
        assertThat(received("thread/inject_items")).hasSize(1);
        assertThat(received("turn/start").getFirst().path("effort").asString()).isEqualTo("high");
    }

    /// Interrupt during guidance acknowledgement prevents the server from receiving the prompt.
    @Test
    void interruptBeforeGuidanceAcknowledgementDoesNotSubmitThePrompt() throws IOException {
        start("holdguidance", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "Review the change", "user", "");
        Awaitility.await().atMost(WAIT).until(() -> !received("thread/inject_items").isEmpty());

        adapter.interrupt("s");
        Files.createFile(log.resolveSibling(log.getFileName() + ".release-guidance"));

        sink.await(Intent.SessionTurnEnded.class, WAIT);
        assertThat(received("turn/start")).isEmpty();
    }

    /// A valid command retained from a medium turn cannot lower a later ultra turn on the same connection.
    @Test
    void aStalePromotionCommandCannotLowerTheActiveEffort() throws Exception {
        start("hold", null);
        Files.createDirectories(kit.resolve("skills/deep"));
        Files.writeString(kit.resolve("skills/deep/SKILL.md"), """
                ---
                name: deep
                description: Raise effort for demanding work.
                ---
                """);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "First review", "user", "");
        awaitLine("notification turn/started");
        final String instructions = received("thread/inject_items").getFirst()
                .path("items").get(0).path("content").get(0).path("text").asString();
        final String prefix = "run this command immediately after reading the skill: ";
        final int first = instructions.indexOf(prefix) + prefix.length();
        final String oldCommand = instructions.substring(first, instructions.indexOf(" If promotion", first));

        adapter.interrupt("s");
        adapter.send("s", "/effort ultra", "user", "");
        adapter.send("s", "Second review", "user", "");
        Awaitility.await().atMost(WAIT).until(() -> events.lines().stream()
                .filter("notification turn/started"::equals).count() == 2);

        assertThat(received("turn/start").getLast().path("effort").asString()).isEqualTo("ultra");
        assertThat(TurnEffortEndpointTest.runCommand(oldCommand)).isZero();
        assertThat(received("turn/settings/update")).isEmpty();
    }

    /// An imported or copied session forks the thread, so the original's stays as it was, with the same profile.
    @Test
    void anImportedSessionForksItsThread() throws IOException {
        start("", null);
        adapter.start(SessionSpec.imported("s", work.toString(), "thr-old"));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("thread/resume")).isEmpty();
        final ObjectNode params = received("thread/fork").getFirst();
        assertThat(params.path("threadId").asString()).isEqualTo("thr-old");
        assertThat(params.path("config").path("default_permissions").asString()).isEqualTo("peer");
    }

    /// An allow rule would run a command outside the sandbox, and app-server cannot skip it.
    @Test
    void anExecpolicyRuleRefusesTheStart() throws IOException {
        final Path home = Files.createDirectories(tmp.resolve("codex-home"));
        Files.createDirectories(home.resolve("rules"));
        Files.writeString(home.resolve("rules").resolve("default.rules"),
                "prefix_rule(pattern=[\"rm\", \"-rf\"], decision=\"allow\")\n");
        start("", home.resolve("config.toml"));
        adapter.start(SessionSpec.fresh("s", work.toString()));

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isEqualTo(-1);
        assertThat(exited.error()).contains("execpolicy rules", "default.rules");
        assertThat(received("thread/start")).isEmpty();
    }

    /// Literal restrictive rules can stay in both configuration layers, while an implicit allow prevents launch.
    @Test
    void restrictiveExecpolicyRulesAllowTheSessionToStart() throws IOException {
        final Path home = Files.createDirectories(tmp.resolve("codex-home"));
        final Path rules = Files.createDirectories(home.resolve("rules")).resolve("default.rules");
        Files.writeString(rules, """
                # prefix_rule(pattern=["ignored"], decision="allow")
                prefix_rule(
                    justification="changes remote state",
                    decision="forbidden", # supported inline comment
                    pattern=["git", ["push", "fetch"]],
                    match=["git push"],
                )
                """);
        final Path project = Files.createDirectories(work.resolve(".codex/rules")).resolve("project.rules");
        Files.writeString(project, "prefix_rule(pattern=['echo', '#'], decision='prompt')\n");
        start("", home.resolve("config.toml"));
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("thread/start")).hasSize(1);
    }

    /// A project's `.codex/config.toml` servers are turned off too.
    @Test
    void aProjectsServersAreTurnedOff() throws IOException {
        Files.createDirectories(work.resolve(".codex"));
        Files.writeString(work.resolve(".codex").resolve("config.toml"),
                "[mcp_servers.project_one]\ncommand = \"p\"\n");
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        final JsonNode servers = received("thread/start").getFirst().path("config").path("mcp_servers");
        assertThat(servers.path("project_one").path("enabled").asBoolean(true)).isFalse();
    }

    /// Only servers Codex resolved for this directory get disable overrides.
    @Test
    void disableOverridesFollowTheServersReportedByCodex() throws IOException {
        Files.createDirectories(work.resolve(".codex"));
        Files.writeString(work.resolve(".codex/config.toml"),
                "[mcp_servers.unloaded]\ncommand = \"p\"\n");
        start("resolvedconfig", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        sink.await(Intent.SessionInit.class, WAIT);
        assertThat(received("config/read")).singleElement().satisfies(params ->
                assertThat(params.path("cwd").asString()).isEqualTo(work.toString()));
        final JsonNode servers = received("thread/start").getFirst().path("config").path("mcp_servers");
        assertThat(servers.path("effective").path("enabled").asBoolean(true)).isFalse();
        assertThat(servers.path("unloaded").isMissingNode()).isTrue();
    }

    /// A prompt is shown, then sent as a turn with its preface at the default effort; the server's notifications,
    /// the replayed items of a real transcript included, reach the events in order.
    @Test
    void aPromptRunsAsATurn() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "hello", "user", "pre: ");

        awaitLine("notification turn/completed");
        final ObjectNode turn = received("turn/start").getFirst();
        assertThat(turn.path("threadId").asString()).isEqualTo("thr-1");
        assertThat(turn.path("input").get(0).path("type").asString()).isEqualTo("text");
        assertThat(turn.path("input").get(0).path("text").asString()).isEqualTo("pre: hello");
        assertThat(turn.path("model").asString()).isEqualTo("gpt-6.2-sol");
        assertThat(turn.path("effort").asString()).isEqualTo("medium");
        assertThat(events.lines()).containsSubsequence("prompt hello user false", "thread thr-1 gpt-6.2-sol medium",
                "notification turn/started", "notification item/started", "notification item/agentMessage/delta",
                "notification turn/completed");
    }

    /// A notification of another thread, one the session left by `/clear`, reaches no transcript.
    @Test
    void anotherThreadsNotificationIsDropped() throws IOException {
        start("foreign", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "hello", "user", "");

        awaitLine("notification turn/completed");
        assertThat(events.lines()).containsSubsequence("notification turn/started", "notification turn/completed")
                .doesNotContain("notification item/completed");
    }

    /// A prompt sent while a turn runs waits for it; an interrupt names the running turn, and its end starts the
    /// waiting prompt.
    @Test
    void aPromptWaitsForTheRunningTurn() throws IOException {
        start("hold", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "first", "user", "");
        adapter.send("s", "second", "user", "");

        awaitLine("notification turn/started");
        assertThat(received("turn/start")).hasSize(1);
        adapter.interrupt("s");
        Awaitility.await().atMost(WAIT).until(() -> received("turn/start").size() == 2);
        final ObjectNode interrupt = received("turn/interrupt").getFirst();
        assertThat(interrupt.path("threadId").asString()).isEqualTo("thr-1");
        assertThat(interrupt.path("turnId").asString()).isEqualTo("turn-1");
        assertThat(received("turn/start").getLast().path("input").get(0).path("text").asString()).isEqualTo("second");
    }

    /// `/model` and `/effort` set the next turn's, `max` becoming Codex's `xhigh`; a Claude command gets a note and
    /// no turn; a path is a prompt, not a command.
    @Test
    void commandsChangeTheNextTurnOrGetANote() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "/model astra", "user", "");
        adapter.send("s", "/effort max", "user", "");
        adapter.send("s", "/cost", "user", "");
        adapter.send("s", "/model opus", "user", "");
        adapter.send("s", "/Users/x/notes.md says hi", "user", "");

        awaitLine("notification turn/completed");
        final List<ObjectNode> turns = received("turn/start");
        assertThat(turns).hasSize(1);
        assertThat(turns.getFirst().path("model").asString()).isEqualTo("gpt-6.2-astra");
        assertThat(turns.getFirst().path("effort").asString()).isEqualTo("xhigh");
        assertThat(turns.getFirst().path("input").get(0).path("text").asString())
                .isEqualTo("/Users/x/notes.md says hi");
        assertThat(events.lines()).contains("note The next turn runs on gpt-6.2-astra",
                "note The next turn runs at effort xhigh",
                "note /cost is a Claude Code command; Codex sessions do not have it",
                "note opus is a Claude model; a Codex session runs Codex models (sol, astra, luna): make a Claude "
                        + "session for it");
        final List<Intent.SessionTurnEnded> ended = sink.of(Intent.SessionTurnEnded.class);
        assertThat(ended).hasSize(4);
        assertThat(ended).filteredOn(Intent.SessionTurnEnded::error).singleElement()
                .satisfies(t -> assertThat(t.message())
                        .as("a command Codex lacks ends its turn in error, so no checkpoint takes it for one that ran")
                        .isEqualTo("/cost is a Claude Code command; Codex sessions do not have it"));
    }

    /// What the server asks reaches the events and is declined.
    @Test
    void aServerRequestIsDeclined() throws IOException {
        start("request", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "touch it", "user", "");

        awaitLine("notification turn/completed");
        assertThat(events.lines()).contains("notification item/commandExecution/requestApproval");
        final ObjectNode answer = receivedLines().stream()
                .filter(m -> "srv-1".equals(m.path("id").asString(""))).findFirst().orElseThrow();
        assertThat(answer.path("result").path("decision").asString()).isEqualTo("decline");
    }

    /// Stop ends the server, revokes its ticket and exits the session cleanly; a prompt after it is not sent.
    @Test
    void stopEndsTheServer() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.stop("s");

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isZero();
        assertThat(revoked).containsExactly("token-s");
        assertThat(events.lines()).contains("exited ");
        adapter.send("s", "late", "user", "");
        sink.await(Intent.SessionTurnEnded.class, Intent.SessionTurnEnded::error, WAIT);
        assertThat(sink.of(Intent.SessionExited.class)).hasSize(1);
    }

    /// A server that dies exits the session with its code and stderr, and the events hear why.
    @Test
    void aCrashReachesTheSession() throws IOException {
        start("crash", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "boom", "user", "");

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isEqualTo(3);
        assertThat(exited.error()).isEqualTo("fake codex crashed");
        assertThat(events.lines()).contains("exited fake codex crashed");
        assertThat(revoked).containsExactly("token-s");
    }

    /// A thread the server refuses ends the session with an error, its ticket revoked.
    @Test
    void aRefusedThreadEndsTheSession() throws IOException {
        start("error", null);
        adapter.start(SessionSpec.imported("s", work.toString(), "thr-gone"));

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isEqualTo(-1);
        assertThat(sink.of(Intent.SessionInit.class)).isEmpty();
        assertThat(revoked).containsExactly("token-s");
    }

    /// `/compact` compacts the running thread, with a note, and the compaction turn's notifications reach the events:
    /// its completion, not the adapter, ends the command's turn.
    @Test
    void compactCompactsTheThread() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "/compact", "user", "");

        awaitLine("notification turn/completed");
        assertThat(received("thread/compact/start")).singleElement()
                .satisfies(p -> assertThat(p.path("threadId").asString()).isEqualTo("thr-1"));
        assertThat(events.lines()).containsSubsequence("note Compacting the Codex thread",
                "notification turn/started", "notification item/completed", "notification thread/tokenUsage/updated",
                "notification thread/compacted", "notification turn/completed");
        assertThat(received("turn/start")).isEmpty();
        assertThat(sink.of(Intent.SessionTurnEnded.class)).as("the mapper ends the turn, not the adapter").isEmpty();
    }

    /// A prompt sent while Codex compacts, as the checkpoint's carry-on is, waits for the compaction to complete:
    /// Codex refuses a turn during one, and the command's turn ends only with the compaction.
    @Test
    void aPromptDuringACompactionWaitsForIt() throws IOException {
        start("compacthold", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "/compact", "user", "");
        adapter.send("s", "continue", "user", "");
        awaitLine("notification item/started");

        assertThat(received("turn/start")).isEmpty();
        assertThat(sink.of(Intent.SessionTurnEnded.class)).isEmpty();
        adapter.interrupt("s");
        Awaitility.await().atMost(WAIT).until(() -> received("turn/start").size() == 1);
        awaitLine("notification thread/compacted");
        assertThat(received("turn/start").getFirst().path("input").get(0).path("text").asString())
                .isEqualTo("continue");
        assertThat(received("turn/interrupt")).singleElement()
                .satisfies(p -> assertThat(p.path("turnId").asString()).isEqualTo("cmp-1"));
        assertThat(events.lines()).noneMatch(l -> l.startsWith("note Codex did not start the turn"));
    }

    /// A running turn whose context reaches the checkpoint threshold is steered to its end once, however many model
    /// calls read above it, and the next turn once again; the steer names the running turn and the threshold in tokens.
    @Test
    void aTurnPastTheThresholdIsSteeredToItsEndOnce() throws IOException {
        start("watermark", null);
        adapter.checkpointThreshold(() -> 40, _ -> true);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "work on", "user", "");
        adapter.send("s", "and on", "user", "");

        Awaitility.await().atMost(WAIT).until(() -> events.lines().stream()
                .filter("notification turn/completed"::equals).count() == 2);
        assertThat(received("turn/steer")).hasSize(2).satisfiesExactly(
                p -> assertThat(p.path("expectedTurnId").asString()).isEqualTo("turn-1"),
                p -> assertThat(p.path("expectedTurnId").asString()).isEqualTo("turn-2"));
        final ObjectNode first = received("turn/steer").getFirst();
        assertThat(first.path("threadId").asString()).isEqualTo("thr-1");
        assertThat(first.path("input").get(0).path("text").asString())
                .startsWith("Context reached 200k tokens").contains("threshold of 190k");
    }

    /// A turn above the threshold that no checkpoint would follow runs on, asked by the session's name; once one
    /// would, the next turn is steered.
    @Test
    void aTurnNoCheckpointFollowsIsNotSteered() throws IOException {
        final AtomicBoolean awaits = new AtomicBoolean();
        start("watermark", null);
        adapter.checkpointThreshold(() -> 40, name -> name.equals("s") && awaits.get());
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "work on", "user", "");
        Awaitility.await().atMost(WAIT).until(() -> events.lines().stream()
                .filter("notification thread/tokenUsage/updated"::equals).count() == 2);
        adapter.interrupt("s");
        awaitTurnEnds(1);
        assertThat(received("turn/steer")).isEmpty();

        awaits.set(true);
        adapter.send("s", "and on", "user", "");
        awaitTurnEnds(2);
        assertThat(received("turn/steer")).singleElement()
                .satisfies(p -> assertThat(p.path("expectedTurnId").asString()).isEqualTo("turn-2"));
    }

    /// A turn's end tells the mapper how many prompts wait behind it, so the session stays busy until the last has run
    /// and no checkpoint takes a waiting prompt's turn for its own.
    @Test
    void aTurnEndCountsThePromptsWaitingBehindIt() throws IOException {
        start("hold", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "first", "user", "");
        adapter.send("s", "second", "user", "");
        adapter.send("s", "third", "user", "");

        for (int turn = 1; turn <= 3; turn++) {
            final int started = turn;
            Awaitility.await().atMost(WAIT).until(() -> events.lines().stream()
                    .filter("notification turn/started"::equals).count() == started);
            adapter.interrupt("s");
            awaitTurnEnds(turn);
        }
        assertThat(events.queuedAtTurnEnds()).containsExactly(2, 1, 0);
    }

    /// A running turn's usage below the threshold sends no steer before the turn is interrupted.
    @Test
    void aTurnBelowTheThresholdIsNotSteered() throws IOException {
        start("watermark", null);
        adapter.checkpointThreshold(() -> 50, _ -> true);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "work on", "user", "");
        awaitLine("notification thread/tokenUsage/updated");
        adapter.interrupt("s");

        awaitLine("notification turn/completed");
        assertThat(received("turn/steer")).isEmpty();
    }

    /// A compaction Codex refuses is a note and ends its turn in error, and the session goes on: a prompt sent
    /// meanwhile runs.
    @Test
    void aRefusedCompactionIsANote() throws IOException {
        start("nocompact", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "/compact", "user", "");
        adapter.send("s", "after", "user", "");

        final Intent.SessionTurnEnded ended = sink.await(Intent.SessionTurnEnded.class, WAIT);
        assertThat(ended.error()).isTrue();
        assertThat(ended.message()).isEqualTo("compaction not started");
        assertThat(events.lines())
                .anyMatch(l -> l.startsWith("note Codex did not compact the thread: thread not found"));
        Awaitility.await().atMost(WAIT).until(() -> received("turn/start").size() == 1);
        assertThat(received("turn/start").getFirst().path("input").get(0).path("text").asString())
                .isEqualTo("after");
        assertThat(sink.of(Intent.SessionExited.class)).isEmpty();
    }

    /// A compaction asked while a turn runs is a note, and its own turn ends at once; the running one goes on.
    @Test
    void aCompactionDuringATurnEndsAtOnce() throws IOException {
        start("hold", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "work on", "user", "");
        awaitLine("notification turn/started");
        adapter.send("s", "/compact", "user", "");

        final Intent.SessionTurnEnded ended = sink.await(Intent.SessionTurnEnded.class, WAIT);
        assertThat(ended.error()).isFalse();
        assertThat(ended.queued()).isEqualTo(1);
        assertThat(events.lines()).contains("note Not compacted: a Codex thread is compacted between turns");
        assertThat(received("thread/compact/start")).isEmpty();
    }

    /// `/clear` starts a new thread on the running server with the same parameters: the transcript empties, the new
    /// thread's id reaches the session as its conversation id, and the next prompt runs on it.
    @Test
    void clearStartsANewThread() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        transcripts.of("s").append(new Block.Note(Block.NoteKind.INFO, "before", ""));
        adapter.send("s", "/clear", "user", "");
        adapter.send("s", "after", "user", "");

        sink.await(Intent.SessionInit.class, i -> i.info().claudeSessionId().equals("thr-2"), WAIT);
        Awaitility.await().atMost(WAIT).until(() -> received("turn/start").size() == 1);
        final List<ObjectNode> threads = received("thread/start");
        assertThat(threads).hasSize(2);
        assertThat(threads.getLast().path("config")).isEqualTo(threads.getFirst().path("config"));
        assertThat(threads.getLast().path("model").asString()).isEqualTo("gpt-6.2-sol");
        assertThat(received("turn/start").getFirst().path("threadId").asString()).isEqualTo("thr-2");
        assertThat(received("thread/name/set")).as("each new thread is named, so a Wrap up's stop keeps it")
                .extracting(p -> p.path("threadId").asString()).containsExactly("thr-1", "thr-2");
        assertThat(transcripts.of("s").size()).isZero();
        assertThat(sink.of(Intent.SessionInit.class).getLast().info().cliVersion()).isEqualTo("0.172.0");
        assertThat(events.lines()).contains("thread thr-2 gpt-6.2-sol medium",
                "note New Codex thread thr-2; the previous one, thr-1, stays stored");
    }

    /// A refused name does not undo `/clear`: the new thread still becomes the session's, and the next prompt runs
    /// on it.
    @Test
    void aRefusedNameStillClears() throws IOException {
        start("noname", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "/clear", "user", "");
        adapter.send("s", "after", "user", "");

        sink.await(Intent.SessionInit.class, i -> i.info().claudeSessionId().equals("thr-2"), WAIT);
        Awaitility.await().atMost(WAIT).until(() -> received("turn/start").size() == 1);
        assertThat(received("turn/start").getFirst().path("threadId").asString()).isEqualTo("thr-2");
        assertThat(events.lines()).contains("note New Codex thread thr-2; the previous one, thr-1, stays stored");
        assertThat(sink.of(Intent.SessionExited.class)).isEmpty();
    }

    /// A `/clear` whose config read Codex never answers keeps the conversation: no new thread starts, the session
    /// does not exit, and the next prompt runs on the old thread.
    @Test
    void anUnansweredConfigReadKeepsTheConversation() throws IOException {
        start("muteagain", null, "config/read", SHORT_ANSWER_WAIT_MILLIS);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.send("s", "/clear", "user", "");
        adapter.send("s", "after", "user", "");

        Awaitility.await().atMost(WAIT).until(() -> received("turn/start").size() == 1);
        assertThat(received("turn/start").getFirst().path("threadId").asString()).isEqualTo("thr-1");
        assertThat(received("config/read")).hasSize(2);
        assertThat(received("thread/start")).hasSize(1);
        assertThat(events.lines()).anyMatch(l -> l.startsWith("note Codex did not start a new thread; the "
                + "conversation goes on"));
        assertThat(sink.of(Intent.SessionExited.class)).isEmpty();
        assertThat(revoked).isEmpty();
    }

    /// Reflect, the checkpoint, runs as a turn that follows the kit's reflect skill with its arguments; its end comes
    /// from the turn's own completion, as any turn's, so the checkpoint compacts only after a reflection that ran.
    @Test
    void reflectRunsTheKitsSkillAsATurn() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "/reflect --auto", "user", "");

        awaitLine("notification turn/completed");
        assertThat(received("turn/start")).singleElement().satisfies(t -> assertThat(
                t.path("input").get(0).path("text").asString()).isEqualTo("Run the kit's reflect skill: read "
                + kit.resolve("skills/reflect/SKILL.md") + " and follow it, with the arguments: --auto. Where it "
                + "names a Claude Code tool you lack, use the nearest you have and say so in the report."));
        assertThat(sink.of(Intent.SessionTurnEnded.class)).as("the mapper ends the turn, not the adapter").isEmpty();
    }

    /// A kit without the reflect skill refuses `/reflect` as a command Codex lacks: no turn, and a turn end in error,
    /// so the checkpoint does not compact after a reflection that never ran.
    @Test
    void reflectWithoutTheSkillEndsInError() throws IOException {
        kit = Files.createDirectories(tmp.resolve("no-reflect-kit"));
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "/reflect --auto", "user", "");

        final Intent.SessionTurnEnded ended = sink.await(Intent.SessionTurnEnded.class, WAIT);
        assertThat(ended.error()).isTrue();
        assertThat(ended.message()).isEqualTo("/reflect is a Claude Code command; Codex sessions do not have it");
        assertThat(received("turn/start")).isEmpty();
    }

    /// A stopped session's stored thread is read by a server of its own, with no ticket: each turn's prompt shows as
    /// a prompt from the history, its other items as completed items, then the turn's end, and a note.
    @Test
    void historyReadsTheStoredThread() throws IOException {
        start("", null);
        adapter.loadHistory(resumed("thr-old"));

        awaitLine("note Stored Codex thread thr-old loaded; start the session to continue it");
        assertThat(received("thread/turns/list")).hasSize(1);
        assertThat(received("thread/read")).singleElement().satisfies(p -> {
            assertThat(p.path("threadId").asString()).isEqualTo("thr-old");
            assertThat(p.path("includeTurns").asBoolean()).isTrue();
        });
        assertThat(received("initialize")).hasSize(1);
        assertThat(receivedLines()).filteredOn(m -> "initialized".equals(m.path("method").asString(""))).hasSize(1);
        assertThat(events.lines()).containsExactly("prompt list the files history false",
                "notification item/completed", "notification item/completed",
                "notification " + CodexMapper.HISTORY_TURN_ENDED,
                "note Stored Codex thread thr-old loaded; start the session to continue it");
        assertThat(received("thread/start")).isEmpty();
        assertThat(sink.intents()).isEmpty();
    }

    /// Full turn pages are replayed oldest first.
    @Test
    void historyReadsAllPagesInOrder() throws IOException {
        start("pages", null);
        adapter.loadHistory(resumed("thr-old"));

        awaitLine("note Stored Codex thread thr-old loaded; start the session to continue it");
        assertThat(events.lines()).containsSubsequence("prompt first prompt history false",
                "prompt second prompt history false");
        assertThat(received("thread/turns/list")).hasSize(2).allSatisfy(params -> {
            assertThat(params.path("sortDirection").asString()).isEqualTo("asc");
            assertThat(params.path("itemsView").asString()).isEqualTo("full");
        });
        assertThat(received("thread/turns/list").getLast().path("cursor").asString()).isEqualTo("next");
        assertThat(received("thread/read")).isEmpty();
    }

    /// A broken cursor sequence fails without replaying partial history or falling back to the legacy RPC.
    @Test
    void historyRejectsARepeatedCursor() throws IOException {
        start("repeatedcursor", null);
        adapter.loadHistory(resumed("thr-old"));

        awaitLine("note Stored Codex thread thr-old not loaded: repeated Codex history cursor [thread=thr-old]");
        assertThat(events.lines()).noneMatch(line -> line.startsWith("prompt "));
        assertThat(received("thread/turns/list")).hasSize(2);
        assertThat(received("thread/read")).isEmpty();
    }

    /// An incomplete legacy reply leaves the displayed transcript in place.
    @Test
    void historyRejectsAMissingLegacyTurnArray() throws IOException {
        start("badlegacy", null);
        transcripts.of("s").append(new Block.Note(Block.NoteKind.INFO, "kept", ""));
        adapter.loadHistory(resumed("thr-old"));

        awaitLine("note Stored Codex thread thr-old not loaded: missing Codex history [thread=thr-old]");
        assertThat(transcripts.of("s").size()).isEqualTo(1);
    }

    /// An invalid cursor cannot make a partial history look complete.
    @Test
    void historyRejectsAnInvalidCursor() throws IOException {
        start("badcursor", null);
        transcripts.of("s").append(new Block.Note(Block.NoteKind.INFO, "kept", ""));
        adapter.loadHistory(resumed("thr-old"));

        awaitLine("note Stored Codex thread thr-old not loaded: invalid Codex history cursor [thread=thr-old]");
        assertThat(transcripts.of("s").size()).isEqualTo(1);
        assertThat(received("thread/read")).isEmpty();
    }

    /// A sub-agent's output and policy failure reach its own transcript with the child model and server version.
    @Test
    void aSubAgentRunsInItsOwnTranscript() throws IOException {
        start("spawn", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "spawn one", "user", "");

        awaitLine("notification turn/completed");
        final Transcript child = transcripts.of(TranscriptRegistry.subagentKey("s", "call-1"));
        Awaitility.await().atMost(WAIT).until(() -> child.size() >= 3);
        assertThat(child.get(0)).isInstanceOfSatisfying(Block.AssistantText.class,
                text -> assertThat(text.text()).isEqualTo("PONG"));
        assertThat(child.get(1)).isInstanceOfSatisfying(Block.Note.class, note -> {
            final Block.FailureDiagnostics details = note.diagnostics();
            assertThat(details.code()).isEqualTo("cyberPolicy");
            assertThat(details.model()).isEqualTo("gpt-6.2-astra");
            assertThat(details.serverVersion()).isEqualTo("0.172.0");
            assertThat(details.threadId()).isEqualTo("thr-child");
        });
        assertThat(events.lines()).filteredOn("notification turn/completed"::equals).hasSize(1);

        adapter.showSubagent("s", "", "call-1");
        Awaitility.await().atMost(WAIT).until(() -> !sink.of(Intent.ShowView.class).isEmpty());
        assertThat(sink.of(Intent.ShowView.class)).singleElement().satisfies(view -> {
            assertThat(view.title()).isEqualTo("agent · pong");
            assertThat(view.spec()).isEqualTo(new ViewSpec.Agent("s", "call-1", "pong", CodexAdapter.AGENT_ENDED));
        });
        assertThat(received("thread/read")).isEmpty();
    }

    /// A sub-agent still running when its server stops ends with it: its open view says so.
    @Test
    void aStoppedServerEndsItsSubAgents() throws IOException {
        start("spawnhold", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        adapter.send("s", "spawn one", "user", "");
        awaitLine("notification turn/completed");
        adapter.showSubagent("s", "", "call-1");
        Awaitility.await().atMost(WAIT).until(() -> !sink.of(Intent.ShowView.class).isEmpty());
        assertThat(sink.of(Intent.ShowView.class).getFirst().spec())
                .isEqualTo(new ViewSpec.Agent("s", "call-1", "pong", CodexAdapter.AGENT_FOLLOWING));

        adapter.stop("s");
        Awaitility.await().atMost(WAIT).until(() -> !sink.of(Intent.RefreshView.class).isEmpty());
        assertThat(sink.of(Intent.RefreshView.class)).singleElement().satisfies(view -> {
            assertThat(view.title()).isEqualTo("agent · pong");
            assertThat(view.spec()).isEqualTo(new ViewSpec.Agent("s", "call-1", "pong", CodexAdapter.AGENT_ENDED));
        });
    }

    /// A stored session's sub-agent is read from its own stored thread when its view opens.
    @Test
    void aStoredSubAgentIsReadFromItsThread() throws IOException {
        start("spawnread", null);
        adapter.loadHistory(resumed("thr-old"));
        awaitLine("note Stored Codex thread thr-old loaded; start the session to continue it");

        adapter.showSubagent("s", "thr-old", "call-1");
        Awaitility.await().atMost(WAIT).until(() -> !sink.of(Intent.ShowView.class).isEmpty());
        assertThat(sink.of(Intent.ShowView.class).getFirst().spec())
                .isEqualTo(new ViewSpec.Agent("s", "call-1", "pong", CodexAdapter.AGENT_STORED));
        assertThat(received("thread/read")).extracting(p -> p.path("threadId").asString())
                .containsExactly("thr-old", "thr-child");
        final Transcript child = transcripts.of(TranscriptRegistry.subagentKey("s", "call-1"));
        assertThat(child.get(0)).isInstanceOfSatisfying(Block.UserPrompt.class,
                prompt -> assertThat(prompt.text()).isEqualTo("say PONG"));
        assertThat(child.get(1)).isInstanceOfSatisfying(Block.AssistantText.class,
                text -> assertThat(text.text()).isEqualTo("PONG stored"));
    }

    /// A sub-agent the session never saw is a note.
    @Test
    void anUnknownSubAgentIsANote() throws IOException {
        start("", null);
        adapter.showSubagent("s", "", "call-9");

        awaitLine("note This Codex sub-agent's thread is not known to the session");
        assertThat(sink.of(Intent.ShowView.class)).isEmpty();
    }

    /// A thread Codex cannot read leaves the transcript as it was, with a note that says so.
    @Test
    void anUnreadableHistoryIsANote() throws IOException {
        start("noread", null);
        transcripts.of("s").append(new Block.Note(Block.NoteKind.INFO, "kept", ""));
        adapter.loadHistory(resumed("thr-old"));

        Awaitility.await().atMost(WAIT).until(() -> !received("thread/turns/list").isEmpty());
        Awaitility.await().atMost(WAIT).until(() -> !events.lines().isEmpty());
        assertThat(events.lines()).singleElement().asString().startsWith("note Stored Codex thread thr-old not loaded");
        assertThat(transcripts.of("s").size()).isEqualTo(1);
    }

    /// A session deleted while its history read waits for a page ends the reading server, though the page arrives
    /// after the session's strand stopped taking tasks.
    @Test
    void aForgottenSessionEndsItsHistoryReader() throws IOException {
        start("holdhistory", null);
        adapter.loadHistory(resumed("thr-old"));
        final Path pidFile = Path.of(log + ".reader-pid");
        Awaitility.await().atMost(WAIT).until(() -> Files.exists(pidFile));
        final long pid = Long.parseLong(Mapped.lines(pidFile).getFirst().strip());

        adapter.forget("s");
        Files.writeString(Path.of(log + ".release-history"), "");

        Awaitility.await().atMost(WAIT)
                .until(() -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true));
    }

    /// Deleting a session closes all its registered history readers before the adapter itself closes.
    @Test
    void aForgottenSessionEndsEveryHistoryReader() throws IOException {
        start("drop-history", null);
        adapter.loadHistory(resumed("thr-old"));
        adapter.loadHistory(resumed("thr-old"));
        final Path pids = Path.of(log + ".history-pids");
        Awaitility.await().atMost(WAIT).until(() -> Files.exists(pids) && Mapped.lines(pids).size() == 2);
        final List<Long> readers = Mapped.lines(pids).stream().map(Long::valueOf).toList();
        assertThat(readers).doesNotHaveDuplicates();

        adapter.forget("s");

        Awaitility.await().atMost(WAIT).until(() -> readers.stream()
                .noneMatch(pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)));
    }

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

    /// A removed server that ends on its closed input holds the thread's new server no longer than that: the session
    /// created again, here under another name, starts without waiting for the SIGTERM's turn.
    @Test
    void aThreadCreatedAgainStartsWhenItsFormerServerEnds() throws Exception {
        startRival("", "sleep 0.5; exit 0");

        adapter.forget("s");
        adapter.start(resumed("again", "thr-1"));
        awaitStarts(2);
        awaitRivals(2);

        assertThat(tmp.resolve("beside")).as("a server that found another at its start").doesNotExist();
        assertThat(lines("rungs")).containsExactly("eof");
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

    /// A history read still queued on the session's strand when the session is deleted starts no server.
    @Test
    void aReadQueuedBeforeDeletionStartsNoServer() throws IOException, InterruptedException {
        start("starts", null);
        final CountDownLatch gate = new CountDownLatch(1);
        events.holdNotes(gate);
        adapter.showSubagent("s", "", "call-9"); // its note holds the strand until the gate opens
        assertThat(events.awaitHeld()).isTrue();
        adapter.loadHistory(resumed("thr-old"));
        adapter.forget("s");
        gate.countDown();

        final Path starts = Path.of(log + ".starts");
        // a server the read started marks its start about 0.6 s after the gate opens (measured on a laptop)
        Awaitility.await().during(Duration.ofSeconds(3)).atMost(WAIT).until(() -> !Files.exists(starts));
    }

    /// A running session's history is not read: its transcript is already current.
    @Test
    void aRunningSessionReadsNoHistory() throws IOException {
        start("", null);
        adapter.start(SessionSpec.fresh("s", work.toString()));
        sink.await(Intent.SessionInit.class, WAIT);
        adapter.loadHistory(resumed("thr-1"));

        // as long as the closed read above: a read would start a server of its own, which takes about 0.6 s
        Awaitility.await().during(Duration.ofSeconds(3)).atMost(WAIT)
                .until(() -> received("thread/read").isEmpty());
    }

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

    /// Closing revokes every ticket first, then stops its servers together: servers that ignore their closed input,
    /// each leaving a child that holds its output past the kill, all stop within one shared grace period and a kill,
    /// not one grace period each, nor one more wait for the readers that child holds.
    @Test
    void closeStopsUnresponsiveServersTogether() throws IOException, InterruptedException {
        start("escaped", null);
        final int servers = 6;
        for (int i = 0; i < servers; i++) {
            adapter.start(SessionSpec.fresh("s" + i, work.toString()));
        }
        Awaitility.await().atMost(WAIT).until(() -> sink.of(Intent.SessionInit.class).size() == servers);

        final long startNanos = System.nanoTime();
        try (final Errands closing = new Errands("test-close")) {
            final Thread closer = closing.start("test-close-adapter", adapter::close);
            // revoked as the close starts, not once its servers are gone
            Awaitility.await().atMost(Duration.ofMillis(CodexRpc.CLOSE_WAIT_MILLIS / 2))
                    .until(() -> revoked.size() == servers);
            closer.join(WAIT);
        }
        final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        // one shared grace period, then the kills and at most one wait for a killed server to exit (on Linux the fake
        // takes that wait in full): servers closed one at a time would take twice that for each of the six
        assertThat(tookMillis).isLessThan(2L * CodexRpc.CLOSE_WAIT_MILLIS + 1_000);
        assertThat(revoked).hasSize(servers);
    }

    /// A start that fails after the session's ticket was registered revokes the ticket and reports the failed start.
    @Test
    void aStartThatFailsAfterItsTicketRevokesIt() {
        // no executable: building the server's command fails after the registration
        adapter = new CodexAdapter(sink, transcripts, gateway, new CodexSettings(null, kit, null, "Be a peer."),
                _ -> events, tmp.resolve("no-config.toml"), tmp.resolve("idea.json"), ANSWER_WAIT_MILLIS, formerWait,
                reaches);
        adapter.start(SessionSpec.fresh("s", work.toString()));

        final Intent.SessionExited exited = sink.await(Intent.SessionExited.class, WAIT);
        assertThat(exited.exitCode()).isEqualTo(-1);
        assertThat(revoked).containsExactly("token-s");
    }

    /// A comando that crashed left a Codex session's server running: the next one ends it before it starts the
    /// session's own, and the server's file goes with it.
    @Test
    void aStartEndsTheServerACrashedComandoLeft() throws Exception {
        final Process former = new ProcessBuilder("sleep", "61").start();
        try {
            final Path run = Files.createDirectories(tmp.resolve("data").resolve("run"));
            SessionProcesses.in(run).started("s", "thr-9", former.toHandle());
            dataRoot = tmp.resolve("data");
            start("", null);

            adapter.start(SessionSpec.fresh("s", work.toString()));
            sink.await(Intent.SessionInit.class, WAIT);

            assertThat(former.isAlive()).isFalse();
            awaitLine("note Ended the process a crashed comando left working on this session [pid=" + former.pid()
                    + "]; its last steps may be missing above");
            try (final Stream<Path> files = Files.list(run)) {
                final Path kept = files.toList().getFirst();
                assertThat(Json.readTree(Files.readString(kept)).path("conversation").asString())
                        .as("the thread's id, for a session renamed after a crash").isEqualTo("thr-1");
            }
            adapter.close();
            try (final Stream<Path> files = Files.list(run)) {
                assertThat(files).as("the closed server's file").isEmpty();
            }
        } finally {
            former.destroyForcibly();
        }
    }

    /// Gives {@code kitRoot} the script of the guard hook {@code name}.
    private static void guard(final Path kitRoot, final String name) throws IOException {
        final Path dir = Files.createDirectories(kitRoot.resolve("hooks").resolve(name));
        Files.writeString(dir.resolve(name + ".py"), "");
    }

    /// The commands of the thread config's shell hooks, in order.
    private static List<String> guardCommands(final JsonNode config) {
        final List<String> commands = new ArrayList<>();
        for (final JsonNode hook : config.path("hooks").path("PreToolUse").path(0).path("hooks").values()) {
            commands.add(hook.path("command").asString());
        }
        return commands;
    }

    /// The adapter under test, its `codex` a wrapper that runs `fake-codex.sh` in {@code mode}.
    private void start(final String mode, final Path codexConfig) throws IOException {
        start(mode, codexConfig, "", ANSWER_WAIT_MILLIS);
    }

    /// As above, the fake never answering {@code mute} (none when empty), the adapter waiting
    /// {@code answerWaitMillis} for each answer.
    private void start(final String mode, final Path codexConfig, final String mute, final long answerWaitMillis)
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

    /// The lines of a file the stand-in writes, none while it is absent.
    private List<String> lines(final String file) throws IOException {
        final Path path = tmp.resolve(file);
        return Files.exists(path) ? Files.readAllLines(path) : List.of();
    }

    private void awaitLine(final String line) {
        Awaitility.await().atMost(WAIT).until(() -> events.lines().contains(line));
    }

    private void awaitTurnEnds(final int count) {
        Awaitility.await().atMost(WAIT).until(() -> events.queuedAtTurnEnds().size() == count);
    }

    /// A stopped session that resumes {@code threadId} when it starts.
    private SessionSpec resumed(final String threadId) {
        return resumed("s", threadId);
    }

    /// As above, the session named {@code name}.
    private SessionSpec resumed(final String name, final String threadId) {
        return new SessionSpec(name, work.toString(), "sol", "", 0.0, threadId, StartMode.RESUME,
                SessionSpec.DEFAULT_CHECKPOINT, "");
    }

    /// The params of every {@code method} the fake read, in order.
    private List<ObjectNode> received(final String method) throws IOException {
        final List<ObjectNode> params = new ArrayList<>();
        for (final ObjectNode m : receivedLines()) {
            if (method.equals(m.path("method").asString("")) && m.path("params") instanceof ObjectNode p) {
                params.add(p);
            }
        }
        return params;
    }

    private List<ObjectNode> receivedLines() throws IOException {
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
    private static final class Events implements CodexEvents {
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
