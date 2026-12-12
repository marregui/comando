package dev.marregui.comando.claude.codex;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.port.ClaudePort;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * The Codex sessions (ADR 0197): one {@code codex app-server} per running session, its thread started or resumed with
 * comando's permission profile, its prompts sent as turns. Each session has a strand, the only writer of its state;
 * the server's messages and exit hop onto it, so the session's {@link CodexEvents} sees one call at a time.
 */
public final class CodexAdapter implements ClaudePort, AutoCloseable {

    /** The prompts a session holds while a turn runs; one more is refused with a note. Unmeasured, a choice. */
    static final int QUEUED_PROMPTS = 16;
    static final String AGENT_FOLLOWING = "Updating while the sub-agent runs.";
    static final String AGENT_ENDED = "The sub-agent ended.";
    static final String AGENT_STORED = "Read from the sub-agent's stored thread.";

    private static final System.Logger LOG = System.getLogger(CodexAdapter.class.getName());
    /** The version comando's client reports in {@code initialize}, as the plan-usage read does. */
    private static final String CLIENT_VERSION = "1";
    /** A Claude Code session's rights: the whole disk written, the network on, the kit's guards on commands. */
    private static final String PERMISSION_PROFILE = "peer";
    private static final String MCP_SERVERS_TABLE = "[mcp_servers.";
    private static final String RULE_STRING = "(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*+\""
            + "|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*+')";
    private static final String RULE_TRIVIA = "(?:\\s++|#[^\\r\\n]*+)*+";
    private static final String RULE_STRINGS = ruleList(RULE_STRING);
    private static final String RULE_PATTERN = ruleList("(?:" + RULE_STRING + '|' + RULE_STRINGS + ')');
    private static final Pattern RULE_START = Pattern.compile(RULE_TRIVIA + "prefix_rule" + RULE_TRIVIA + "\\(");
    private static final Pattern RULE_END = Pattern.compile(RULE_TRIVIA + "\\)");
    private static final Pattern RULE_TAIL = Pattern.compile(RULE_TRIVIA);
    private static final Pattern RULE_ARGUMENT = Pattern.compile(RULE_TRIVIA
            + "(pattern|decision|justification|match|not_match)" + RULE_TRIVIA + '=' + RULE_TRIVIA
            + '(' + RULE_PATTERN + '|' + RULE_STRING + ')' + RULE_TRIVIA + "(?:,|(?=\\)))");
    private static final Set<String> RESTRICTIVE_DECISIONS = Set.of(
            "\"prompt\"", "'prompt'", "\"forbidden\"", "'forbidden'");
    /**
     * The kit's guards a session's commands pass, each at {@code <kit>/hooks/<name>/<name>.py}, with its arguments: the
     * ones the kit's settings run on a Claude session's shell commands, the commit gate among them (ADR 0197 §4).
     */
    private static final List<List<String>> GUARD_HOOKS = List.of(List.of("kill-guard"), List.of("instance-guard"),
            List.of("pr-assign-guard"), List.of("day-folder-guard"), List.of("standard-gate", "commit"));
    /** The tool names Codex gives its shell commands, as the probe of 2026-11-27 on 0.172.0 matched them. */
    private static final String SHELL_MATCHER = "Bash|shell|exec_command";
    private static final String PATCH_MATCHER = "^apply_patch$";
    private static final String HISTORY_METHOD = "thread/turns/list";
    /** The documented app-server history page size. */
    private static final int HISTORY_PAGE_SIZE = 50;
    /** JSON-RPC method not found, and invalid request, which 0.172.0 sends for an unknown method. */
    private static final Set<Integer> LEGACY_REQUEST_CODES = Set.of(-32601, -32600);
    private static final List<List<String>> PATCH_PRE_HOOKS = List.of(
            List.of("instance-guard"), List.of("day-folder-guard"), List.of("standard-gate", "pre"));
    private static final List<List<String>> PATCH_POST_HOOKS = List.of(
            List.of("standard-gate", "post"), List.of("brain-events", "post"),
            List.of("index-watch"), List.of("task-open"));
    /** Codex's limit on one guard run; the value the probe of 2026-11-27 ran kill-guard with. */
    private static final int HOOK_TIMEOUT_SECONDS = 5; // the kit's settings.json gives its guards 5 s
    /**
     * The tokens of hook context Codex shows whole before it keeps only the head and tail: the memory index (2,664
     * tokens on 2026-12-12) lost its middle at Codex 0.173.0's default of about 2,500 and arrived whole at 8000.
     */
    private static final int MEMORY_INDEX_CONTEXT_TOKENS = 8000;
    /** How long a history read waits for each answer before it gives up; a choice, ample for a slow disk. */
    private static final long HISTORY_WAIT_SECONDS = 30;
    /** The origin a stored thread's prompts are shown with. */
    private static final String HISTORY_ORIGIN = "history";
    /** A history reader's listener: what its server sends besides the answers is not shown. */
    private static final CodexRpc.Listener IGNORED = new CodexRpc.Listener() {
        @Override
        public void notification(final String method, final ObjectNode params) {
            // only the answers are read
        }

        @Override
        public ObjectNode request(final String method, final ObjectNode params) {
            return null;
        }

        @Override
        public void exited(final int code, final String error) {
            // the reader closes the server once the read is answered or fails
        }
    };

    private final IntentSink sink;
    private final TranscriptRegistry transcripts;
    private final McpGateway mcp;
    private final CodexSettings settings;
    private final Function<String, CodexEvents> mapperFactory;
    /** The user's Codex configuration, whose MCP servers each thread turns off; it may not exist. */
    private final Path codexConfig;
    /** The kit's IntelliJ MCP configuration, which may be absent. */
    private final Path ideaConfig;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    /** Each run's session, from its start to its end; read by {@link #close} after the strands stop. */
    private final Map<Run, String> started = new ConcurrentHashMap<>();
    /**
     * The servers reading a stored thread, each with the session it reads for, from their start to their close; closed
     * by {@link #forget} and {@link #close} as well.
     */
    private final Map<CodexRpc, Session> readers = new ConcurrentHashMap<>();
    private final TurnEffortEndpoint deep = new TurnEffortEndpoint(TurnEffortEndpoint.TIMEOUT);
    /** Written by {@link #close}; read by any thread that makes a session and by the strands' starts. */
    private volatile boolean closed;
    /**
     * The checkpoint threshold in percent of the context window, as comando's window sets it (record 129). Written
     * once by the app's start; read on the session strands.
     */
    private volatile IntSupplier checkpointPercent = () -> Reflection.DEFAULT_PERCENT;

    public CodexAdapter(
            final IntentSink sink,
            final TranscriptRegistry transcripts,
            final McpGateway mcp,
            final CodexSettings settings,
            final Function<String, CodexEvents> mapperFactory
    ) {
        this(sink, transcripts, mcp, settings, mapperFactory, userCodexConfig(), userIdeaConfig());
    }

    /** As the public constructor, with explicit configuration paths for tests. */
    CodexAdapter(
            final IntentSink sink,
            final TranscriptRegistry transcripts,
            final McpGateway mcp,
            final CodexSettings settings,
            final Function<String, CodexEvents> mapperFactory,
            final Path codexConfig,
            final Path ideaConfig
    ) {
        this.sink = sink;
        this.transcripts = transcripts;
        this.mcp = mcp;
        this.settings = settings;
        this.mapperFactory = mapperFactory;
        this.codexConfig = codexConfig;
        this.ideaConfig = ideaConfig;
    }

    /**
     * Reads the checkpoint threshold from {@code percent}: a running turn whose context reaches it is asked once to
     * end, so the checkpoint runs at the turn's end as the kit's watermark hook makes a Claude session do.
     */
    public void checkpointThreshold(final IntSupplier percent) {
        checkpointPercent = percent;
    }

    @Override
    public void start(final SessionSpec spec) {
        final Session s = session(spec.name());
        s.run(() -> startServer(s, spec));
    }

    @Override
    public void stop(final String name) {
        final Session s = sessions.get(name);
        if (s == null) {
            sink.dispatch(new Intent.SessionExited(name, 0, ""));
            return;
        }
        s.run(() -> stopServer(s));
    }

    @Override
    public void send(final String name, final String text, final String origin, final String preface) {
        send(name, text, origin, preface, false);
    }

    @Override
    public void send(
            final String name,
            final String text,
            final String origin,
            final String preface,
            final boolean delivered
    ) {
        final Session s = session(name);
        s.run(() -> {
            s.events.prompt(text, origin, delivered);
            s.transcript.changed();
            if (s.current == null || !s.current.rpc.isAlive()) {
                note(s, "Session is not running; the prompt was not sent");
                sink.dispatch(new Intent.SessionTurnEnded(name, 0, -1.0, -1L, 0L, true, "session not running"));
                return;
            }
            final String reflect = reflectPrompt(text.strip());
            if (reflect.isEmpty()) {
                if (isCompact(text.strip())) {
                    compact(s, s.current);
                    return;
                }
                final String refused = command(s, text.strip());
                if (refused != null) {
                    // a command Codex lacks ends its turn in error, so no checkpoint takes it for one that ran
                    sink.dispatch(new Intent.SessionTurnEnded(name, pending(s), -1.0, -1L, 0L, !refused.isEmpty(),
                            refused));
                    return;
                }
            }
            final String prompt = (preface == null ? "" : preface) + (reflect.isEmpty() ? text : reflect);
            if (!s.ready || s.turnRunning) {
                if (s.queued.size() >= QUEUED_PROMPTS) {
                    note(s, "Not sent: " + QUEUED_PROMPTS + " prompts already wait for the running turn");
                    sink.dispatch(new Intent.SessionTurnEnded(name, pending(s), -1.0, -1L, 0L, true,
                            "prompt queue full"));
                    return;
                }
                s.queued.add(prompt);
                return;
            }
            startTurn(s, s.current, prompt);
        });
    }

    @Override
    public void interrupt(final String name) {
        final Session s = sessions.get(name);
        if (s == null) {
            return;
        }
        s.run(() -> {
            if (s.current == null || !s.turnRunning) {
                return;
            }
            if (s.turnId.isEmpty()) {
                s.interruptAsked = true; // sent once the turn's id arrives
                return;
            }
            sendInterrupt(s, s.current);
        });
    }

    @Override
    public void clearTranscript(final String name) {
        final Session s = sessions.get(name);
        if (s == null) {
            return;
        }
        s.run(() -> {
            s.transcript.clear();
            s.transcript.changed();
        });
    }

    /**
     * Shows the stored thread of a session that is not running, read by a short-lived {@code codex app-server} of its
     * own (no MCP ticket); a failure is a log line and a note after what the transcript held.
     */
    @Override
    public void loadHistory(final SessionSpec spec) {
        if (spec.claudeSessionId().isEmpty()) {
            return;
        }
        final Session s = session(spec.name());
        s.run(() -> readHistory(s, spec));
    }

    @Override
    public void forget(final String name) {
        final Session s = sessions.remove(name);
        if (s == null) {
            return;
        }
        s.run(() -> {
            final Run run = s.current;
            s.current = null;
            try {
                if (run != null) {
                    end(s.name, run);
                }
            } finally {
                // a read still waiting for its answer: the strand refuses the answer's task once shut down
                for (final CodexRpc rpc : List.copyOf(readers.keySet())) {
                    if (readers.remove(rpc, s)) {
                        closeReader(rpc, s);
                    }
                }
            }
        });
        s.strand.shutdown();
        transcripts.forget(name);
    }

    @Override
    public void showSubagent(final String name, final String claudeSessionId, final String toolUseId) {
        final Session s = session(name);
        s.run(() -> openSubagent(s, toolUseId));
    }

    /** Stops every server and the strands. Idempotent. */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        deep.close();
        final Map<String, ExecutorService> strands = new LinkedHashMap<>();
        for (final Session s : sessions.values()) {
            strands.put(s.name, s.strand);
        }
        ExecutorStop.drain("codex", ExecutorStop.WAIT, strands);
        // what still runs after the strands stopped: no exit handler runs for it any more
        try {
            for (final Map.Entry<Run, String> e : Map.copyOf(started).entrySet()) {
                end(e.getValue(), e.getKey());
            }
        } finally {
            for (final CodexRpc rpc : List.copyOf(readers.keySet())) {
                final Session owner = readers.remove(rpc);
                if (owner != null) {
                    closeReader(rpc, owner);
                }
            }
        }
    }

    /**
     * Why a Codex session must not start in {@code workDir}, empty when it may (ADR 0197): a configuration it cannot
     * read, whose MCP servers it then cannot turn off, or an execpolicy rule, which runs a command outside the sandbox
     * and which {@code codex app-server}, unlike {@code codex exec --ignore-rules}, cannot be told to skip.
     */
    static String unsafe(final Path config, final Path workDir) {
        for (final Path file : configLayers(config, workDir)) {
            if (!Files.isReadable(file) || Files.isDirectory(file)) {
                return "cannot read the Codex configuration " + file + ", so its MCP servers cannot be turned off";
            }
        }
        final List<Path> ruleDirs = new ArrayList<>();
        if (config != null && config.getParent() != null) {
            ruleDirs.add(config.getParent().resolve("rules"));
        }
        for (Path dir = workDir.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            ruleDirs.add(dir.resolve(".codex").resolve("rules"));
        }
        for (final Path dir : ruleDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> files = Files.list(dir)) {
                for (final Path file : files.filter(p -> p.toString().endsWith(".rules")).toList()) {
                    if (!restrictiveRules(Mapped.text(file))) {
                        return "cannot show that the Codex execpolicy rules in " + file + " only restrict commands; "
                                + "use an isolated CODEX_HOME or keep only literal prompt/forbidden rules there";
                    }
                }
            } catch (final IOException e) {
                return "cannot read the Codex rules in " + dir + ": " + e.getMessage();
            }
        }
        return "";
    }

    static String watermarkText(final long tokens, final long threshold) {
        return "Context reached " + tokens / 1000 + "k tokens during this turn, past the checkpoint threshold of "
                + threshold / 1000 + "k. If this turn is itself a /reflect, ignore this. Otherwise finish the step in "
                + "progress, start no new work, and end the turn with one line saying where the task stands: comando "
                + "then runs the automatic checkpoint (/reflect --auto, which asks nothing) and compacts.";
    }

    private static void closeReader(final CodexRpc rpc, final Session owner) {
        try {
            rpc.close();
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot close codex history reader [session=" + owner.name + ']', e);
        }
    }

    private static String ruleList(final String element) {
        return "\\[" + RULE_TRIVIA + "(?:" + element + RULE_TRIVIA + "," + RULE_TRIVIA + ")*+"
                + "(?:" + element + RULE_TRIVIA + ")?\\]";
    }

    /** Proves the decision of each literal rule. The CLI checks the rule grammar and its example commands. */
    private static boolean restrictiveRules(final String rules) {
        final Matcher start = RULE_START.matcher(rules);
        final Matcher argument = RULE_ARGUMENT.matcher(rules);
        final Matcher end = RULE_END.matcher(rules);
        int cursor = 0;
        while (start.region(cursor, rules.length()).lookingAt()) {
            cursor = start.end();
            final Set<String> seen = new LinkedHashSet<>();
            while (argument.region(cursor, rules.length()).lookingAt()) {
                final String name = argument.group(1);
                if (!seen.add(name) || "decision".equals(name) && !RESTRICTIVE_DECISIONS.contains(argument.group(2))) {
                    return false;
                }
                cursor = argument.end();
            }
            if (!seen.contains("pattern") || !seen.contains("decision")
                    || !end.region(cursor, rules.length()).lookingAt()) {
                return false;
            }
            cursor = end.end();
        }
        return RULE_TAIL.matcher(rules).region(cursor, rules.length()).matches();
    }

    /**
     * The names of the MCP servers Codex would start in {@code workDir}: those {@code config} and every
     * {@code .codex/config.toml} from {@code workDir} up declare, comando's left out. A file that cannot be read
     * declares none here; {@link #unsafe} refuses the start before.
     */
    private static List<String> mcpServers(final Path config, final Path workDir) {
        final Set<String> names = new LinkedHashSet<>();
        for (final Path file : configLayers(config, workDir)) {
            try {
                for (final String raw : Mapped.lines(file)) {
                    final String name = serverName(raw.strip());
                    if (!name.isEmpty() && !"comando".equals(name)) {
                        names.add(name);
                    }
                }
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot read a Codex configuration [file=" + file + ']', e);
            }
        }
        return List.copyOf(names);
    }

    /** The server a {@code [mcp_servers.<name>…]} table header names; empty for any other line. */
    private static String serverName(final String line) {
        if (!line.startsWith(MCP_SERVERS_TABLE) || !line.endsWith("]")) {
            return "";
        }
        final String rest = line.substring(MCP_SERVERS_TABLE.length(), line.length() - 1).strip();
        if (rest.startsWith("\"")) {
            final int close = rest.indexOf('"', 1);
            return close < 0 ? "" : rest.substring(1, close);
        }
        final int dot = rest.indexOf('.');
        return (dot < 0 ? rest : rest.substring(0, dot)).strip();
    }

    /** The configuration files Codex reads for {@code workDir}: the user's, then each project layer that exists. */
    private static List<Path> configLayers(final Path config, final Path workDir) {
        final List<Path> files = new ArrayList<>();
        if (config != null && Files.exists(config)) {
            files.add(config);
        }
        for (Path dir = workDir.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            final Path project = dir.resolve(".codex").resolve("config.toml");
            if (Files.exists(project)) {
                files.add(project);
            }
        }
        return files;
    }

    /** {@code text} as one POSIX shell word: single-quoted, each {@code '} written {@code '\\''}. */
    private static String shellQuoted(final String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    /** The effort a turn runs at: empty is Codex's default, and Claude's {@code max} is Codex's {@code xhigh}. */
    private static String effortOf(final String effort) {
        final String e = effort == null ? "" : effort.strip();
        if (e.isEmpty()) {
            return Engine.CODEX_EFFORT;
        }
        return "max".equals(e) ? "xhigh" : e;
    }

    /** {@code $CODEX_HOME/config.toml}, else {@code ~/.codex/config.toml}: where the Codex CLI reads its settings. */
    private static Path userCodexConfig() {
        final String home = System.getenv("CODEX_HOME");
        if (home != null && !home.isBlank()) {
            return Path.of(home, "config.toml");
        }
        return Path.of(System.getProperty("user.home"), ".codex", "config.toml");
    }

    /** The same IntelliJ endpoint source as the kit's code-reading guard. */
    private static Path userIdeaConfig() {
        final String configured = System.getenv("CODE_INTEL_CONFIG");
        final Path home = Path.of(System.getProperty("user.home"));
        if (configured == null || configured.isBlank()) {
            return home.resolve(".claude.json");
        }
        return configured.startsWith("~/") ? home.resolve(configured.substring(2)) : Path.of(configured);
    }

    private static void addHookGroup(
            final ArrayNode groups, final String matcher, final List<String> commands, final int timeoutSeconds
    ) {
        addHookGroup(groups, matcher, commands, timeoutSeconds, 0);
    }

    /** As above; a positive {@code contextTokens} raises the tokens of context Codex shows whole from each hook. */
    private static void addHookGroup(
            final ArrayNode groups,
            final String matcher,
            final List<String> commands,
            final int timeoutSeconds,
            final int contextTokens
    ) {
        if (commands.isEmpty()) {
            return;
        }
        final ArrayNode hooks = groups.addObject().put("matcher", matcher).putArray("hooks");
        for (final String command : commands) {
            final ObjectNode hook = hooks.addObject().put("type", "command").put("command", command)
                    .put("timeout", timeoutSeconds);
            if (contextTokens > 0) {
                hook.put("additionalContextLimit", contextTokens);
            }
        }
    }

    /** The Codex CLI's version in an {@code initialize} result's user agent ({@code name/version (os...)}). */
    private static String cliVersion(final ObjectNode result) {
        final String agent = result.path("userAgent").asString("");
        final int slash = agent.indexOf('/');
        if (slash < 0) {
            return "";
        }
        final int space = agent.indexOf(' ', slash);
        return agent.substring(slash + 1, space < 0 ? agent.length() : space);
    }

    private static String lastLine(final String text) {
        final List<String> lines = text.strip().lines().toList();
        return lines.isEmpty() ? "" : lines.getLast();
    }

    /** The text parts of a stored {@code userMessage} item, one per line. */
    private static String userText(final JsonNode item) {
        final StringBuilder sb = new StringBuilder();
        for (final JsonNode part : item.path("content")) {
            if ("text".equals(part.path("type").asString(""))) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(part.path("text").asString(""));
            }
        }
        return sb.toString();
    }

    private static String messageOf(final Throwable t) {
        final Throwable cause = t.getCause() != null ? t.getCause() : t;
        return cause.getMessage() == null ? cause.toString() : cause.getMessage();
    }

    /** Each stored turn's items, as the live turn showed them ({@code seen} sees each first), then a turn end. */
    private static void replay(
            final CodexEvents events,
            final JsonNode turns,
            final String origin,
            final String threadId,
            final Consumer<JsonNode> seen
    ) {
        for (final JsonNode turn : turns) {
            for (final JsonNode item : turn.path("items")) {
                if ("userMessage".equals(item.path("type").asString(""))) {
                    events.prompt(userText(item), origin, false);
                } else {
                    seen.accept(item);
                    events.notification("item/completed", Json.object().set("item", item));
                }
            }
            events.notification(CodexMapper.HISTORY_TURN_ENDED,
                    Json.object().put("threadId", threadId).set("turn", turn));
        }
    }

    /** A view title no other sub-agent of the session has. */
    private static String agentTitle(final Session s, final Child c) {
        final String base = "agent · " + c.description;
        String title = base;
        for (int n = 2; titleTaken(s, title); n++) {
            title = base + " (" + n + ')';
        }
        return title;
    }

    private static boolean titleTaken(final Session s, final String title) {
        for (final Child other : s.children.values()) {
            if (other.title.equals(title)) {
                return true;
            }
        }
        return false;
    }

    /** Reads complete turns oldest first; older servers only offer the one-shot history method. */
    private static CompletableFuture<JsonNode> readTurns(final CodexRpc rpc, final String threadId) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(HISTORY_WAIT_SECONDS);
        final Set<String> seen = new LinkedHashSet<>();
        return readPage(rpc, threadId, "", Json.array(), seen, deadlineNanos)
                .exceptionallyCompose(error -> {
                    if (seen.isEmpty() && legacyRequestError(error)) {
                        final ObjectNode params = Json.object().put("threadId", threadId).put("includeTurns", true);
                        return rpc.request("thread/read", params)
                                .orTimeout(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)
                                .thenApply(result -> {
                                    if (result.path("thread").path("turns") instanceof ArrayNode legacyTurns) {
                                        return legacyTurns;
                                    }
                                    throw new IllegalStateException("missing Codex history [thread=" + threadId + ']');
                                });
                    }
                    return CompletableFuture.failedFuture(error);
                });
    }

    private static boolean legacyRequestError(final Throwable error) {
        final Throwable cause = error instanceof CompletionException ? error.getCause() : error;
        return cause instanceof CodexRpc.Failure failure && LEGACY_REQUEST_CODES.contains(failure.code());
    }

    private static CompletableFuture<JsonNode> readPage(
            final CodexRpc rpc,
            final String threadId,
            final String cursor,
            final ArrayNode turns,
            final Set<String> seen,
            final long deadlineNanos
    ) {
        final long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            return CompletableFuture.failedFuture(new TimeoutException(
                    "Codex history read timed out [thread=" + threadId + ']'));
        }
        final ObjectNode params = Json.object().put("threadId", threadId).put("sortDirection", "asc")
                .put("itemsView", "full").put("limit", HISTORY_PAGE_SIZE);
        if (!cursor.isEmpty()) {
            params.put("cursor", cursor);
        }
        final CompletableFuture<ObjectNode> pendingPage = rpc.request(HISTORY_METHOD, params)
                .orTimeout(remainingNanos, TimeUnit.NANOSECONDS);
        return pendingPage.thenCompose(result -> {
            if (!(result.path("data") instanceof ArrayNode page)) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "missing Codex history page [thread=" + threadId + ']'));
            }
            final JsonNode nextCursor = result.path("nextCursor");
            if (!nextCursor.isMissingNode() && !nextCursor.isNull() && !nextCursor.isString()) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "invalid Codex history cursor [thread=" + threadId + ']'));
            }
            turns.addAll(page);
            final String next = nextCursor.asString("");
            if (next.isEmpty()) {
                return CompletableFuture.completedFuture(turns);
            }
            if (!seen.add(next)) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "repeated Codex history cursor [thread=" + threadId + ']'));
            }
            return readPage(rpc, threadId, next, turns, seen, deadlineNanos);
        });
    }

    private static boolean isCompact(final String text) {
        return text.equals("/compact") || text.startsWith("/compact ");
    }

    /**
     * The session, made on first use; one made during or after {@link #close} takes no task, so no server starts then.
     */
    private Session session(final String name) {
        final Session known = sessions.get(name);
        if (known != null) {
            return known;
        }
        final boolean[] made = new boolean[1];
        final Session s = sessions.computeIfAbsent(name, n -> {
            made[0] = true;
            return new Session(n);
        });
        if (made[0] && closed) {
            s.strand.shutdown();
        }
        return s;
    }

    /** The parameters of {@code thread/start}, and of {@code thread/resume} beside its thread id. */
    private ObjectNode threadParams(
            final Session s,
            final Run run,
            final SessionSpec spec,
            final List<String> serverNames
    ) {
        final ObjectNode params = Json.object();
        params.put("model", s.model);
        params.put("cwd", spec.workDir());
        params.put("approvalPolicy", "never");
        final Path kit = settings.kitRoot();
        if (run.deep == null && kit != null && Files.isRegularFile(kit.resolve("skills/deep/SKILL.md"))) {
            try {
                run.deep = deep.register(s::run, (turn, result) -> raiseEffort(s, run, turn, result));
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot start effort endpoint [session=" + s.name + ']', e);
            }
        }
        final String instructions = CodexInstructions.forThread(settings.developerInstructions(), kit);
        final ObjectNode config = params.putObject("config");
        config.put("model_reasoning_effort", effortOf(spec.effort()));
        config.put("default_permissions", PERMISSION_PROFILE);
        final ObjectNode profile = config.putObject("permissions").putObject(PERMISSION_PROFILE);
        final ObjectNode filesystem = profile.putObject("filesystem");
        filesystem.put(":root", "write");
        profile.putObject("network").put("enabled", true);
        config.putObject("features").put("plugins", false).put("apps", false);
        final ObjectNode environment = Json.object();
        if (settings.kitRoot() != null) {
            environment.put("CLAUDE_CONFIG_DIR", settings.kitRoot().toString());
        }
        if (settings.dataRoot() != null) {
            environment.put("COMANDO_HOME", settings.dataRoot().toString());
        }
        if (!environment.isEmpty()) {
            config.putObject("shell_environment_policy").set("set", environment);
        }
        kitHooks(config);
        final ObjectNode servers = config.putObject("mcp_servers");
        for (final String name : serverNames) {
            if (!"comando".equals(name)) {
                servers.putObject(name).put("enabled", false);
            }
        }
        final String ideaName = addIdeaServer(servers);
        params.put("developerInstructions", ideaName.isEmpty() || "idea".equals(ideaName) ? instructions
                : instructions + "\nThe kit's IntelliJ MCP server is named " + ideaName + " in this session.");
        final McpGateway.Ticket ticket = run.ticket;
        if (ticket != null) {
            final ObjectNode comando = servers.putObject("comando");
            comando.put("url", ticket.url());
            comando.putObject("http_headers").put("Authorization", "Bearer " + ticket.token());
            // Let the card's deadline expire first, as with Claude Code's MCP timeout.
            comando.put("tool_timeout_sec", McpGateway.APPROVAL_TIMEOUT.toSeconds() + TimeUnit.MINUTES.toSeconds(5));
            // approval is never, so a tool that needs one fails; comando's write tools ask the user through its cards
            comando.put("default_tools_approval_mode", "approve");
        }
        return params;
    }

    /** Adds the read-only IntelliJ tools shared with the kit's non-interactive Codex runner. */
    private String addIdeaServer(final ObjectNode servers) {
        final Path kit = settings.kitRoot();
        if (kit == null || ideaConfig == null || !Files.isRegularFile(ideaConfig)) {
            return "";
        }
        final Path allowlist = kit.resolve("hooks/code-intel/idea-read-tools.txt");
        if (!Files.isRegularFile(allowlist)) {
            return "";
        }
        try {
            final JsonNode source = Json.tryReadTree(Mapped.text(ideaConfig));
            if (source == null) {
                return "";
            }
            final String url = source.path("mcpServers").path("idea").path("url").asString("").strip();
            final List<String> tools = Mapped.lines(allowlist).stream().map(String::strip)
                    .filter(tool -> !tool.isEmpty()).toList();
            if (!url.isEmpty() && !tools.isEmpty()) {
                String name = "idea";
                for (int suffix = 1; !servers.path(name).isMissingNode(); suffix++) {
                    // The app-server merges MCP tables with the user's configuration.
                    name = "comando_idea_" + suffix;
                }
                final ObjectNode idea = servers.putObject(name).put("url", url).put("enabled", true);
                idea.put("default_tools_approval_mode", "approve");
                final ArrayNode allowed = idea.putArray("enabled_tools");
                for (final String tool : tools) {
                    allowed.add(tool);
                }
                return name;
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot configure IntelliJ MCP [file=" + ideaConfig + ']', e);
        }
        return "";
    }

    /** Routes Codex shell, IntelliJ reads and file edits through the active kit's hooks. */
    private void kitHooks(final ObjectNode config) {
        final ObjectNode hooks = Json.object();
        final ArrayNode pre = hooks.putArray("PreToolUse");
        addHookGroup(pre, SHELL_MATCHER, guardCommands(GUARD_HOOKS, false), HOOK_TIMEOUT_SECONDS);
        addHookGroup(pre, SHELL_MATCHER + "|^mcp__(idea|comando_idea_[0-9]+)__read_file$",
                guardCommands(List.of(List.of("code-intel")), false), 10);
        addHookGroup(pre, PATCH_MATCHER, guardCommands(PATCH_PRE_HOOKS, true), 15);
        addHookGroup(pre, SHELL_MATCHER, guardCommands(List.of(List.of("standard-gate", "pre")), true), 15);
        addHookGroup(pre, SHELL_MATCHER, guardCommands(List.of(List.of("brain-events", "pre")), false), 10);
        final ArrayNode post = hooks.putArray("PostToolUse");
        addHookGroup(post, PATCH_MATCHER, guardCommands(PATCH_POST_HOOKS, true), 120);
        addHookGroup(post, SHELL_MATCHER, guardCommands(List.of(List.of("standard-gate", "post")), true), 120);
        addHookGroup(post, SHELL_MATCHER, guardCommands(
                List.of(List.of("brain-events", "post"), List.of("index-watch"), List.of("task-open")), false), 10);
        final ArrayNode start = hooks.putArray("SessionStart");
        addHookGroup(start, "^compact$", guardCommands(List.of(List.of("standard-gate", "reset")), true), 15);
        // Claude Code loads the memory index itself; a Codex thread gets it from this hook at every start
        addHookGroup(start, "", guardCommands(List.of(List.of("memory-index")), false), 10,
                MEMORY_INDEX_CONTEXT_TOKENS);
        final ArrayNode stop = hooks.putArray("Stop");
        final Path kit = settings.kitRoot();
        final boolean bridgedStop = kit != null && Files.isRegularFile(kit.resolve("bin/kit-exec"));
        addHookGroup(stop, "", guardCommands(List.of(List.of("standard-gate", "stop")), bridgedStop), 15);
        if (pre.size() + post.size() + start.size() + stop.size() > 0) {
            // These are active kit hooks installed by comando's launcher.
            config.put("bypass_hook_trust", true);
            config.set("hooks", hooks);
        }
    }

    /** Builds commands for the present kit scripts, optionally through the native file-hook adapter. */
    private List<String> guardCommands(final List<List<String>> guards, final boolean adaptEdits) {
        final Path kit = settings.kitRoot();
        final List<String> commands = new ArrayList<>();
        if (kit == null) {
            return commands;
        }
        final Path launcher = kit.resolve("bin").resolve("kit-python");
        final Path adapter = kit.resolve("hooks/codex-edit/codex-edit.py");
        if (adaptEdits && !Files.isRegularFile(adapter)) {
            return commands;
        }
        // without the kit's launcher the guard still runs, on the PATH's python3, rather than failing open in Codex
        final String python = Files.isExecutable(launcher) ? shellQuoted(launcher.toString()) : "python3";
        for (final List<String> guard : guards) {
            final String name = guard.getFirst();
            final Path script = kit.resolve("hooks").resolve(name).resolve(name + ".py");
            if (Files.isRegularFile(script)) {
                final StringBuilder command = new StringBuilder("CLAUDE_CONFIG_DIR=")
                        .append(shellQuoted(kit.toString())).append(' ');
                if (settings.dataRoot() != null) {
                    command.append("COMANDO_HOME=").append(shellQuoted(settings.dataRoot().toString())).append(' ');
                }
                command.append(python).append(' ');
                if (adaptEdits) {
                    command.append(shellQuoted(adapter.toString())).append(' ').append(name);
                } else {
                    command.append(shellQuoted(script.toString()));
                }
                for (final String arg : guard.subList(1, guard.size())) {
                    command.append(' ').append(arg);
                }
                commands.add(command.toString());
            }
        }
        return commands;
    }

    /** The kit's skills folder, which Codex lists beside its own; null when the kit has none. */
    private Path skillsRoot() {
        final Path kit = settings.kitRoot();
        if (kit == null) {
            return null;
        }
        final Path skills = kit.resolve("skills");
        return Files.isDirectory(skills) ? skills : null;
    }

    // ---- strand work

    private void readHistory(final Session s, final SessionSpec spec) {
        if (closed || s.current != null) {
            return; // a running session's transcript is already current
        }
        final String threadId = spec.claudeSessionId();
        s.workDir = spec.workDir();
        readStored(s, spec.workDir(), threadId, (turns, error) -> showHistory(s, threadId, turns, error));
    }

    /** Shows each stored turn's items as the live turn showed them, then a turn end. */
    private void showHistory(final Session s, final String threadId, final JsonNode turns, final Throwable error) {
        if (error != null) {
            LOG.log(System.Logger.Level.INFO, "codex history not read [session=" + s.name + ", thread=" + threadId
                    + ']', error);
            if (s.current == null) {
                note(s, "Stored Codex thread " + threadId + " not loaded: " + messageOf(error));
            }
            return;
        }
        if (s.current != null) {
            return; // started meanwhile: the live thread is what the transcript shows
        }
        s.transcript.clear();
        replay(s.events, turns, HISTORY_ORIGIN, threadId,
                item -> child(s, "item/completed", item, false));
        note(s, "Stored Codex thread " + threadId + " loaded; start the session to continue it");
    }

    /**
     * Keeps track of the sub-agents a parent thread's items name: a {@code started} activity gives the spawn call's id
     * and the child thread, whose notifications then reach a mapper of their own when {@code live}; an ended one
     * refreshes its open view.
     */
    private void child(final Session s, final String method, final JsonNode item, final boolean live) {
        if (!"subAgentActivity".equals(item.path("type").asString("")) || !method.startsWith("item/")) {
            return;
        }
        final String thread = item.path("agentThreadId").asString("");
        final Child known = s.childByThread.get(thread);
        switch (item.path("kind").asString("")) {
            case "started" -> {
                if (thread.isEmpty()) {
                    return;
                }
                final Child c;
                if (known == null) {
                    c = new Child(s, item.path("id").asString(""), thread, CodexMapper.agentName(item));
                    c.live = live;
                    s.children.put(c.callId, c);
                    s.childByThread.put(thread, c);
                } else {
                    c = known;
                }
                final String model = item.path("model").asString("");
                if (!model.isEmpty()) {
                    c.events.turnModel(model);
                }
            }
            case "completed", "interrupted" -> {
                if (known != null && !known.ended) {
                    known.ended = true;
                    if (!known.title.isEmpty() && known.live) {
                        sink.dispatch(new Intent.RefreshView(known.title, known.spec(AGENT_ENDED)));
                    }
                }
            }
            default -> {
                // "interacted": nothing changes
            }
        }
    }

    /** The server is gone: its live sub-agents run no more, and their open views say so. */
    private void endChildren(final Session s) {
        for (final Child c : s.children.values()) {
            if (c.live && !c.ended) {
                c.ended = true;
                if (!c.title.isEmpty()) {
                    sink.dispatch(new Intent.RefreshView(c.title, c.spec(AGENT_ENDED)));
                }
            }
        }
    }

    /**
     * Shows a sub-agent's transcript in a view: as it ran, when this server ran it; else read from its stored thread,
     * by the running server or a short-lived one.
     */
    private void openSubagent(final Session s, final String callId) {
        final Child c = s.children.get(callId);
        if (c == null) {
            note(s, "This Codex sub-agent's thread is not known to the session");
            return;
        }
        if (c.title.isEmpty()) {
            c.title = agentTitle(s, c);
        }
        if (c.live) {
            sink.dispatch(new Intent.ShowView("", c.title, c.spec(c.ended ? AGENT_ENDED : AGENT_FOLLOWING),
                    Placement.LOWER));
            return;
        }
        if (s.current != null && s.current.rpc.isAlive()) {
            readTurns(s.current.rpc, c.threadId)
                    .whenComplete((turns, error) -> s.run(() -> showChild(s, c, turns, error)));
            return;
        }
        readStored(s, s.workDir, c.threadId, (turns, error) -> showChild(s, c, turns, error));
    }

    private void showChild(final Session s, final Child c, final JsonNode turns, final Throwable error) {
        if (error != null) {
            LOG.log(System.Logger.Level.INFO, "codex sub-agent not read [session=" + s.name + ", thread="
                    + c.threadId + ']', error);
            note(s, "Codex sub-agent " + c.description + " not loaded: " + messageOf(error));
            return;
        }
        if (c.live) {
            return; // it ran again meanwhile: the live transcript is the current one
        }
        c.transcript.clear();
        replay(new CodexMapper(s.name, c.transcript, _ -> { }), turns, "subagent", c.threadId, _ -> { });
        c.transcript.changed();
        sink.dispatch(new Intent.ShowView("", c.title, c.spec(AGENT_STORED), Placement.LOWER));
    }

    /**
     * Reads a stored thread with a short-lived {@code codex app-server} of its own (no MCP ticket); {@code then} runs
     * on the strand with the result or the failure, and the server closes after it, or when the session is forgotten
     * first. A forgotten session reads nothing: no task would close what it started.
     */
    private void readStored(
            final Session s,
            final String dir,
            final String threadId,
            final BiConsumer<JsonNode, Throwable> then
    ) {
        // Removal publishes invalidation before the old strand drains, including when a name is reused.
        if (closed || sessions.get(s.name) != s) {
            return;
        }
        final CodexRpc rpc;
        try {
            rpc = CodexRpc.start(s.name + "-read", serverCommand(), Path.of(dir), IGNORED);
        } catch (final IOException | InvalidPathException e) {
            then.accept(null, e);
            return;
        }
        readers.put(rpc, s);
        if (closed && readers.remove(rpc, s)) {
            closeReader(rpc, s); // close() ran between the start and the add: it did not see this reader
            return;
        }
        final ObjectNode init = Json.object();
        init.putObject("clientInfo").put("name", "comando").put("version", CLIENT_VERSION);
        rpc.request("initialize", init).orTimeout(HISTORY_WAIT_SECONDS, TimeUnit.SECONDS)
                .thenCompose(_ -> {
                    rpc.notify("initialized", null);
                    return readTurns(rpc, threadId);
                })
                .whenComplete((result, error) -> s.run(() -> {
                    try {
                        then.accept(result, error);
                    } finally {
                        if (readers.remove(rpc, s)) {
                            closeReader(rpc, s);
                        }
                    }
                }));
    }

    private List<String> serverCommand() {
        final Path kit = settings.kitRoot();
        if (kit != null && File.separatorChar != '\\') {
            final Path launcher = kit.resolve("bin/kit-exec");
            final Path python = kit.resolve("bin/kit-python");
            final Path environment = kit.resolve("hooks/tool-path/tool-path.py");
            if (Files.isRegularFile(launcher) && Files.isExecutable(python) && Files.isRegularFile(environment)) {
                return List.of("/usr/bin/env", "CLAUDE_CONFIG_DIR=" + kit, python.toString(), environment.toString(),
                        "--exec", settings.codexExecutable(), "app-server");
            }
        }
        return List.of(settings.codexExecutable(), "app-server");
    }

    private void startServer(final Session s, final SessionSpec spec) {
        if (closed) {
            LOG.log(System.Logger.Level.DEBUG, "closing, start dropped [session=" + s.name + ']');
            return;
        }
        if (s.current != null && s.current.rpc.isAlive()) {
            sink.dispatch(new Intent.SessionStarted(s.name, System.currentTimeMillis()));
            return;
        }
        s.workDir = spec.workDir();
        final Path workDir;
        try {
            workDir = Path.of(spec.workDir());
        } catch (final InvalidPathException e) {
            failStart(s, null, "working directory is not a path: " + e.getMessage());
            return;
        }
        if (!Files.isDirectory(workDir)) {
            failStart(s, null, "working directory does not exist: " + workDir);
            return;
        }
        final String unsafe = unsafe(codexConfig, workDir);
        if (!unsafe.isEmpty()) {
            failStart(s, null, unsafe);
            return;
        }
        final Run run = new Run(mcp.register(s.name));
        try {
            run.rpc = CodexRpc.start(s.name, serverCommand(), workDir, listener(s, run));
        } catch (final IOException e) {
            failStart(s, run, "cannot start " + settings.codexExecutable() + ": " + e.getMessage()
                    + "; install the Codex CLI, or set COMANDO_CODEX to its path");
            return;
        }
        s.current = run;
        started.put(run, s.name);
        s.spec = spec;
        s.model = Engine.codexModelId(spec.model());
        s.effort = effortOf(spec.effort());
        s.ready = false;
        s.turnRunning = false;
        s.turnId = "";
        s.interruptAsked = false;
        s.queued.clear();
        LOG.log(System.Logger.Level.INFO, "codex started [session=" + s.name + ", pid=" + run.rpc.pid() + ", mode="
                + spec.startMode() + ']');
        sink.dispatch(new Intent.SessionStarted(s.name, System.currentTimeMillis()));
        final ObjectNode init = Json.object();
        init.putObject("clientInfo").put("name", "comando").put("version", CLIENT_VERSION);
        init.putObject("capabilities").put("experimentalApi", true);
        run.rpc.request("initialize", init)
                .whenComplete((result, error) -> s.run(() -> onInitialized(s, run, spec, result, error)));
    }

    private void onInitialized(
            final Session s,
            final Run run,
            final SessionSpec spec,
            final ObjectNode result,
            final Throwable error
    ) {
        if (s.current != run) {
            return;
        }
        if (error != null) {
            failRun(s, run, "Codex did not initialize: " + messageOf(error));
            return;
        }
        final String cli = cliVersion(result);
        run.rpc.notify("initialized", null);
        final Path skills = skillsRoot();
        if (skills == null) {
            requestThread(s, run, spec, cli);
            return;
        }
        final ObjectNode roots = Json.object();
        roots.putArray("extraRoots").add(skills.toString());
        run.rpc.request("skills/extraRoots/set", roots).whenComplete((_, failure) -> s.run(() -> {
            if (s.current != run) {
                return;
            }
            if (failure != null) {
                note(s, "Codex did not take the kit's skills (" + skills + "): " + messageOf(failure));
            }
            requestThread(s, run, spec, cli);
        }));
    }

    /** Starts, resumes or forks the session's thread, as its start mode says. */
    private void requestThread(final Session s, final Run run, final SessionSpec spec, final String cli) {
        final String method;
        if (spec.startMode() == StartMode.NEW) {
            method = "thread/start";
        } else {
            // a copied session forks the thread, so the original's stays as it was
            method = spec.startMode() == StartMode.FORK ? "thread/fork" : "thread/resume";
        }
        configuredThread(s, run, spec, method, (thread, failure) -> {
            if (failure == null && spec.startMode() == StartMode.NEW) {
                // a fork is written at once; a started thread only once named
                named(s, run, thread, () -> onThread(s, run, spec, cli, thread, null));
            } else {
                onThread(s, run, spec, cli, thread, failure);
            }
        });
    }

    /**
     * Uses the config layer set that Codex actually resolved. Turning off a server it never loaded would create
     * an incomplete MCP entry, which can prevent the thread from starting.
     */
    private void configuredThread(
            final Session s,
            final Run run,
            final SessionSpec spec,
            final String method,
            final BiConsumer<ObjectNode, Throwable> done
    ) {
        final ObjectNode read = Json.object().put("cwd", spec.workDir()).put("includeLayers", false);
        run.rpc.request("config/read", read).orTimeout(HISTORY_WAIT_SECONDS, TimeUnit.SECONDS)
                .whenComplete((response, error) -> s.run(() -> {
                    if (s.current != run) {
                        return;
                    }
                    final List<String> names;
                    if (legacyRequestError(error)) {
                        names = mcpServers(codexConfig, Path.of(spec.workDir()));
                    } else if (error != null) {
                        done.accept(null, error);
                        return;
                    } else {
                        final JsonNode config = response.path("config");
                        final JsonNode servers = config.path("mcp_servers");
                        if (!config.isObject()
                                || !(servers.isMissingNode() || servers.isNull() || servers.isObject())) {
                            done.accept(null, new IllegalStateException("invalid Codex configuration reply"));
                            return;
                        }
                        names = List.copyOf(servers.propertyNames());
                    }
                    final ObjectNode params = threadParams(s, run, spec, names);
                    if (!"thread/start".equals(method)) {
                        params.put("threadId", spec.claudeSessionId());
                    }
                    run.rpc.request(method, params).whenComplete((result, failure) -> s.run(() -> {
                        if (s.current == run) {
                            done.accept(result, failure);
                        }
                    }));
                }));
    }

    private void onThread(
            final Session s,
            final Run run,
            final SessionSpec spec,
            final String cli,
            final ObjectNode result,
            final Throwable error
    ) {
        if (s.current != run) {
            return;
        }
        if (error != null) {
            failRun(s, run, "Codex did not " + (spec.startMode() == StartMode.NEW ? "start" : "resume")
                    + " the thread: " + messageOf(error));
            return;
        }
        s.threadId = result.path("thread").path("id").asString("");
        s.cli = cli;
        final String model = result.path("model").asString(s.model);
        final String effort = result.path("reasoningEffort").asString(s.effort);
        LOG.log(System.Logger.Level.INFO, "codex thread ready [session=" + s.name + ", thread=" + s.threadId
                + ", model=" + model + ", executable=" + settings.codexExecutable() + ", version=" + cli + ']');
        sink.dispatch(new Intent.SessionInit(s.name, new SessionInfo(s.threadId, model,
                result.path("cwd").asString(spec.workDir()), cli, result.path("approvalPolicy").asString("never"),
                List.of(), effort)));
        s.events.serverVersion(cli);
        s.events.threadStarted(s.threadId, model, effort);
        s.transcript.changed();
        s.ready = true;
        startNext(s, run);
    }

    /**
     * The turn {@code /reflect [args]} runs as: the kit's reflect skill, read and followed as Claude Code follows it;
     * empty for any other text, or with no kit.
     */
    private String reflectPrompt(final String text) {
        final Path kit = settings.kitRoot();
        if (kit == null || !(text.equals("/reflect") || text.startsWith("/reflect "))) {
            return "";
        }
        final Path skill = kit.resolve("skills").resolve("reflect").resolve("SKILL.md");
        if (!Files.isRegularFile(skill)) {
            return ""; // refused as a command Codex lacks, so no checkpoint compacts after a reflection that never ran
        }
        final String args = text.substring("/reflect".length()).strip();
        return "Run the kit's reflect skill: read " + skill
                + " and follow it" + (args.isEmpty() ? "" : ", with the arguments: " + args)
                + ". Where it names a Claude Code tool you lack, use the nearest you have and say so in the report.";
    }

    /**
     * Handles {@code /model}, {@code /effort}, {@code /clear} and the Claude commands Codex lacks: null for a prompt,
     * empty for a command it handled (a refusal it notes included), else why Codex lacks the command: that turn ends in
     * error. {@code /compact} is {@link #compact}'s.
     */
    private String command(final Session s, final String text) {
        if (!text.startsWith("/")) {
            return null;
        }
        final int space = text.indexOf(' ');
        final String word = space < 0 ? text : text.substring(0, space);
        if (word.length() < 2 || word.indexOf('/', 1) >= 0) {
            return null; // a path, not a command
        }
        final String arg = space < 0 ? "" : text.substring(space + 1).strip();
        switch (word) {
            case "/model" -> {
                if (!arg.isEmpty() && Engine.of(arg) != Engine.CODEX) {
                    note(s, arg + " is a Claude model; a Codex session runs Codex models (sol, astra, luna): make a "
                            + "Claude session for it");
                } else {
                    if (!arg.isEmpty()) {
                        s.model = Engine.codexModelId(arg);
                    }
                    note(s, "The next turn runs on " + s.model);
                }
            }
            case "/effort" -> {
                if (!arg.isEmpty()) {
                    s.effort = effortOf(arg);
                }
                note(s, "The next turn runs at effort " + s.effort);
            }
            case "/clear" -> clear(s, s.current);
            default -> {
                final String refused = word + " is a Claude Code command; Codex sessions do not have it";
                note(s, refused);
                return refused;
            }
        }
        return "";
    }

    /**
     * Asks Codex to compact the thread. Codex compacts in a turn of its own, which refuses any other turn until it
     * completes, so the session's turn runs from the request: prompts sent meanwhile wait as they do behind any turn,
     * and the compaction's completion ends the command's turn with the context Codex estimates after it. A compaction
     * refused, or that Codex does not start, ends it at once.
     */
    private void compact(final Session s, final Run run) {
        if (!s.ready || s.turnRunning) {
            note(s, !s.ready ? "Not compacted: the Codex thread has not started"
                    : "Not compacted: a Codex thread is compacted between turns");
            sink.dispatch(new Intent.SessionTurnEnded(s.name, pending(s), -1.0, -1L, 0L, false, ""));
            return;
        }
        note(s, "Compacting the Codex thread");
        s.turnRunning = true;
        final long sequence = ++s.turnSequence;
        run.rpc.request("thread/compact/start", Json.object().put("threadId", s.threadId))
                .whenComplete((_, error) -> s.run(() -> {
                    if (error == null || s.current != run || !s.turnRunning || s.turnSequence != sequence) {
                        return;
                    }
                    s.turnRunning = false;
                    s.interruptAsked = false; // it was for the compaction, not the next queued turn
                    note(s, "Codex did not compact the thread: " + messageOf(error));
                    sink.dispatch(new Intent.SessionTurnEnded(s.name, s.queued.size(), -1.0, -1L, 0L, true,
                            "compaction not started"));
                    startNext(s, run);
                }));
    }

    /**
     * Starts a new thread on the running server with the parameters the session started with; the transcript empties,
     * and the new thread's id becomes the session's conversation id. Refused while a turn runs.
     */
    private void clear(final Session s, final Run run) {
        if (!s.ready || s.turnRunning) {
            note(s, "Not cleared: a Codex thread is cleared between turns; interrupt the running turn first");
            return;
        }
        s.ready = false; // prompts sent meanwhile wait for the new thread
        final SessionSpec spec = s.spec;
        final String old = s.threadId;
        configuredThread(s, run, spec, "thread/start", (result, error) -> {
            if (error != null) {
                s.ready = true;
                note(s, "Codex did not start a new thread; the conversation goes on: " + messageOf(error));
                startNext(s, run);
                return;
            }
            named(s, run, result, () -> {
                s.transcript.clear();
                s.transcript.changed();
                LOG.log(System.Logger.Level.INFO, "codex thread cleared [session=" + s.name + ", old=" + old + ']');
                onThread(s, run, spec, s.cli, result, null);
                note(s, "New Codex thread " + s.threadId + "; the previous one, " + old + ", stays stored");
            });
        });
    }

    /**
     * Names a thread that {@code thread/start} made after the session, then runs {@code then} on the strand while the
     * run is current. Codex writes a new thread to disk at its first turn or its naming, and resumes only a written
     * one: unnamed, a session stopped before its first turn (Clear, then Stop, as Wrap up does) would resume a thread
     * Codex never kept. A failed naming leaves the thread running, written at its first turn.
     */
    private void named(final Session s, final Run run, final ObjectNode started, final Runnable then) {
        final ObjectNode params = Json.object();
        params.put("threadId", started.path("thread").path("id").asString(""));
        params.put("name", s.name);
        run.rpc.request("thread/name/set", params).whenComplete((_, failure) -> s.run(() -> {
            if (s.current != run) {
                return;
            }
            if (failure != null) {
                note(s, "Codex did not name the new thread, so it is kept only from its first turn: "
                        + messageOf(failure));
            }
            then.run();
        }));
    }

    private void startTurn(final Session s, final Run run, final String prompt) {
        s.turnRunning = true;
        s.turnEffort = s.effort;
        final long sequence = ++s.turnSequence;
        publishTurn(s, run, "");
        final ObjectNode params = Json.object();
        params.put("threadId", s.threadId);
        params.putArray("input").add(Json.object().put("type", "text").put("text", prompt));
        params.put("model", s.model);
        params.put("effort", s.effort);
        if (settings.kitRoot() == null) {
            sendTurn(s, run, sequence, params);
            return;
        }
        final ObjectNode guidance = Json.object().put("threadId", s.threadId);
        final ObjectNode developer = guidance.putArray("items").addObject()
                .put("type", "message").put("role", "developer");
        developer.putArray("content").addObject().put("type", "input_text")
                .put("text", CodexInstructions.effortForTurn(s.effort, run.deep == null ? "" : run.deep.command()));
        // Mode instructions can be replaced by the model catalog or omitted by Codex configuration.
        final CompletableFuture<Void> guidanceLifetime = new CompletableFuture<>();
        guidanceLifetime.orTimeout(TurnEffortEndpoint.TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        run.rpc.request("thread/inject_items", guidance, guidanceLifetime).whenComplete((result, error) -> {
            guidanceLifetime.complete(null);
            s.run(() -> {
                if (s.current != run || !s.turnRunning || s.turnSequence != sequence) {
                    return;
                }
                if (s.interruptAsked) {
                    s.interruptAsked = false;
                    s.turnRunning = false;
                    sink.dispatch(new Intent.SessionTurnEnded(s.name, s.queued.size(), -1.0, -1L, 0L, true,
                            "interrupted before submitting prompt"));
                    startNext(s, run);
                    return;
                }
                if (error != null) {
                    LOG.log(System.Logger.Level.WARNING,
                            "cannot send turn effort instructions [session=" + s.name + ']', error);
                }
                sendTurn(s, run, sequence, params);
            });
        });
    }

    private void sendTurn(final Session s, final Run run, final long sequence, final ObjectNode params) {
        s.events.turnModel(params.path("model").asString());
        run.rpc.request("turn/start", params).whenComplete((result, error) -> s.run(() -> {
            if (s.current != run || !s.turnRunning || s.turnSequence != sequence) {
                return;
            }
            if (error != null) {
                s.turnRunning = false;
                publishTurn(s, run, "");
                note(s, "Codex did not start the turn: " + messageOf(error));
                sink.dispatch(new Intent.SessionTurnEnded(s.name, s.queued.size(), -1.0, -1L, 0L, true,
                        "turn not started"));
                s.interruptAsked = false; // it was for this turn, not the next queued one
                startNext(s, run);
                return;
            }
            if (s.turnId.isEmpty()) {
                publishTurn(s, run, result.path("turn").path("id").asString(""));
            }
            if (s.interruptAsked && !s.turnId.isEmpty()) {
                sendInterrupt(s, run);
            }
        }));
    }

    private void startNext(final Session s, final Run run) {
        final String next = s.queued.poll();
        if (next != null) {
            startTurn(s, run, next);
        }
    }

    private void publishTurn(final Session s, final Run run, final String turnId) {
        s.turnId = turnId;
        if (run.deep != null) {
            run.deep.publish(turnId.isEmpty() ? null : new TurnEffortEndpoint.Turn(s.threadId, turnId));
        }
    }

    private void raiseEffort(
            final Session s,
            final Run run,
            final TurnEffortEndpoint.Turn turn,
            final CompletableFuture<Boolean> result
    ) {
        if (CodexInstructions.isHighEffort(s.turnEffort)) {
            result.complete(true);
            return;
        }
        final ObjectNode params = Json.object().put("threadId", turn.threadId()).put("turnId", turn.turnId())
                .put("effort", "high");
        run.rpc.request("turn/settings/update", params, result).whenComplete((reply, failure) -> {
            if (result.isDone()) {
                return;
            }
            if (failure != null) {
                LOG.log(System.Logger.Level.WARNING, "cannot raise turn effort [session=" + s.name + ']', failure);
                result.complete(false);
            } else {
                result.complete("applied".equals(reply.path("status").asString("")));
            }
        });
    }

    private void sendInterrupt(final Session s, final Run run) {
        s.interruptAsked = false;
        final ObjectNode params = Json.object().put("threadId", s.threadId).put("turnId", s.turnId);
        run.rpc.request("turn/interrupt", params).whenComplete((_, error) -> {
            if (error != null) {
                LOG.log(System.Logger.Level.DEBUG, "codex interrupt failed [session=" + s.name + ", cause="
                        + messageOf(error) + ']');
            }
        });
    }

    private void onNotification(final Session s, final Run run, final String method, final ObjectNode params) {
        if (s.current != run) {
            return;
        }
        final String thread = params.path("threadId").asString("");
        if (!thread.isEmpty() && !thread.equals(s.threadId)) {
            final Child child = s.childByThread.get(thread);
            if (child != null && child.live) {
                child.events.notification(method, params);
                child.transcript.changed();
            }
            return; // else a thread the session left by /clear: its late items belong to no transcript
        }
        if (method.equals("turn/completed")) {
            final String completedId = params.path("turn").path("id").asString("");
            if (!s.turnRunning || (!completedId.isEmpty() && (completedId.equals(s.completedTurnId)
                    || (!s.turnId.isEmpty() && !completedId.equals(s.turnId))))) {
                return;
            }
            s.completedTurnId = completedId;
        }
        child(s, method, params.path("item"), true);
        s.events.notification(method, params);
        s.transcript.changed();
        switch (method) {
            case "thread/tokenUsage/updated" -> watermark(s, run, params.path("tokenUsage"));
            case "turn/started" -> {
                s.turnRunning = true;
                s.watermarkSent = false;
                publishTurn(s, run, params.path("turn").path("id").asString(s.turnId));
                if (s.interruptAsked && !s.turnId.isEmpty()) {
                    sendInterrupt(s, run);
                }
            }
            case "turn/completed" -> {
                s.turnRunning = false;
                publishTurn(s, run, "");
                s.interruptAsked = false;
                startNext(s, run);
            }
            default -> {
                // the mapper alone reads it
            }
        }
    }

    /**
     * Steers the running turn to its end once its context reaches the checkpoint threshold: Codex runs no kit hook
     * that reads the context, and comando's checkpoint waits for the turn's end. A context estimate (no input tokens)
     * is not a model call and steers nothing.
     */
    private void watermark(final Session s, final Run run, final JsonNode usage) {
        final long tokens = usage.path("last").path("inputTokens").asLong(0);
        final long window = usage.path("modelContextWindow").asLong(0);
        final int percent = checkpointPercent.getAsInt();
        if (s.watermarkSent || !s.turnRunning || s.turnId.isEmpty() || tokens <= 0
                || !Reflection.above(tokens, window, percent)) {
            return;
        }
        s.watermarkSent = true;
        final ObjectNode params = Json.object().put("threadId", s.threadId).put("expectedTurnId", s.turnId);
        final String text = watermarkText(tokens, window * percent / 100);
        params.putArray("input").add(Json.object().put("type", "text").put("text", text));
        run.rpc.request("turn/steer", params).whenComplete((reply, error) -> {
            if (error != null) {
                LOG.log(System.Logger.Level.WARNING, "cannot steer the turn to its checkpoint [session=" + s.name
                        + ", turn=" + params.path("expectedTurnId").asString("") + ']', error);
            }
        });
    }

    private void onServerRequest(final Session s, final Run run, final String method, final ObjectNode params) {
        if (s.current != run) {
            return;
        }
        s.events.notification(method, params);
        note(s, "Codex asked " + method + "; comando declined");
    }

    /** Runs on the strand after the server's last stdout line, or after a close reported its exit. */
    private void onExit(final Session s, final Run run, final int code, final String stderr) {
        if (run.ended) {
            return;
        }
        run.ended = true;
        started.remove(run);
        if (run.deep != null) {
            run.deep.close();
        }
        mcp.unregister(s.name, run.ticket);
        run.rpc.close(); // the input and the reader of a server that exited on its own
        LOG.log(System.Logger.Level.INFO, "codex exited [session=" + s.name + ", code=" + code + ']');
        if (s.current != run) {
            return;
        }
        s.current = null;
        clearTurns(s);
        endChildren(s);
        final boolean clean = code == 0;
        s.events.exited(clean ? "" : stderr.isBlank() ? "codex app-server exited [code=" + code + ']' : stderr);
        s.transcript.changed();
        sink.dispatch(new Intent.SessionExited(s.name, clean ? 0 : code, lastLine(stderr)));
    }

    private void stopServer(final Session s) {
        final Run run = s.current;
        if (run == null) {
            sink.dispatch(new Intent.SessionExited(s.name, 0, ""));
            return;
        }
        s.current = null;
        clearTurns(s);
        endChildren(s);
        end(s.name, run);
        LOG.log(System.Logger.Level.INFO, "codex stopped [session=" + s.name + ']');
        s.events.exited("");
        s.transcript.changed();
        sink.dispatch(new Intent.SessionExited(s.name, 0, ""));
    }

    private void failStart(final Session s, final Run run, final String message) {
        if (run != null) {
            mcp.unregister(s.name, run.ticket);
        }
        note(s, message);
        sink.dispatch(new Intent.SessionExited(s.name, -1, message));
    }

    /** A started server that cannot serve the session: stopped, and the session exits with {@code message}. */
    private void failRun(final Session s, final Run run, final String message) {
        s.current = null;
        clearTurns(s);
        endChildren(s);
        end(s.name, run);
        LOG.log(System.Logger.Level.WARNING, "codex session failed [session=" + s.name + ", cause=" + message + ']');
        s.events.exited(message);
        s.transcript.changed();
        sink.dispatch(new Intent.SessionExited(s.name, -1, message));
    }

    /** Closes the run's server and revokes its ticket; its exit, reported by the close, then changes nothing. */
    private void end(final String name, final Run run) {
        if (run.ended) {
            return;
        }
        run.ended = true;
        started.remove(run);
        if (run.deep != null) {
            run.deep.close();
        }
        if (run.rpc != null) {
            run.rpc.close();
        }
        mcp.unregister(name, run.ticket);
    }

    private void clearTurns(final Session s) {
        s.ready = false;
        s.turnRunning = false;
        s.turnId = "";
        s.interruptAsked = false;
        s.queued.clear();
    }

    /** The turns the session still holds: the running one and those queued behind it. */
    private int pending(final Session s) {
        return (s.turnRunning ? 1 : 0) + s.queued.size();
    }

    private void note(final Session s, final String text) {
        s.events.note(text);
        s.transcript.changed();
    }

    private CodexRpc.Listener listener(final Session s, final Run run) {
        return new CodexRpc.Listener() {
            @Override
            public void notification(final String method, final ObjectNode params) {
                s.run(() -> onNotification(s, run, method, params));
            }

            @Override
            public ObjectNode request(final String method, final ObjectNode params) {
                s.run(() -> onServerRequest(s, run, method, params));
                return null;
            }

            @Override
            public void exited(final int code, final String error) {
                s.run(() -> onExit(s, run, code, error));
            }
        };
    }

    /** One server of a session. Strand-confined, but for {@link #close}, which reads it after the strands stop. */
    private static final class Run {
        final McpGateway.Ticket ticket;
        CodexRpc rpc;
        TurnEffortEndpoint.Registration deep;
        boolean ended;

        Run(final McpGateway.Ticket ticket) {
            this.ticket = ticket;
        }
    }

    /** Per-session state; every field but {@link #forgotten} is confined to the strand. */
    private final class Session {
        final String name;
        final Transcript transcript;
        final CodexEvents events;
        final ExecutorService strand;
        /** Prompts sent while a turn runs or before the thread is ready, at most {@link #QUEUED_PROMPTS}. */
        final ArrayDeque<String> queued = new ArrayDeque<>();
        /** The sub-agents its threads spawned, by spawn call id and by thread id. */
        final Map<String, Child> children = new LinkedHashMap<>();
        final Map<String, Child> childByThread = new LinkedHashMap<>();
        Run current;
        /** What the running server started with; a new thread on Clear takes the same parameters. */
        SessionSpec spec;
        String threadId = "";
        /** The Codex CLI's version, as {@code initialize} reported it. */
        String cli = "";
        String model = "";
        String effort = "";
        /** The thread started: a prompt can become a turn. */
        boolean ready;
        boolean turnRunning;
        String completedTurnId = "";
        /** The effort sent with the active turn. Changing the session setting only affects the next turn. */
        String turnEffort = "";
        /** The running turn's id; empty until {@code turn/start} answers or {@code turn/started} arrives. */
        String turnId = "";
        long turnSequence;
        /** An interrupt came before the running turn's id did. */
        boolean interruptAsked;
        /** The folder the session last ran or was read in; a stored sub-agent thread is read there. */
        String workDir = "";
        /** The running turn was steered to its end at the checkpoint threshold; one steer per turn. */
        boolean watermarkSent;
        Session(final String name) {
            this.name = name;
            this.transcript = transcripts.of(name);
            this.events = mapperFactory.apply(name);
            this.strand = Threads.strand("codex-strand-" + name);
        }

        void run(final Runnable task) {
            try {
                strand.execute(() -> {
                    try {
                        task.run();
                    } catch (final RuntimeException e) {
                        LOG.log(System.Logger.Level.ERROR, "session task failed [session=" + name + ']', e);
                    }
                });
            } catch (final RejectedExecutionException e) {
                LOG.log(System.Logger.Level.DEBUG, "session closed, task dropped [session=" + name + ']');
            }
        }
    }

    /** A sub-agent of a session: its spawn call's id, its thread, and the transcript its view shows. */
    private final class Child {
        final String session;
        final String callId;
        final String threadId;
        final String description;
        final Transcript transcript;
        final CodexEvents events;
        /** Its notifications reach {@link #events} as they come: this server spawned it. */
        boolean live;
        boolean ended;
        /** Its view's title once shown, else empty. */
        String title = "";

        Child(final Session s, final String callId, final String threadId, final String description) {
            this.session = s.name;
            this.callId = callId;
            this.threadId = threadId;
            this.description = description;
            this.transcript = transcripts.of(TranscriptRegistry.subagentKey(s.name, callId));
            this.events = new CodexMapper(s.name, transcript, _ -> { });
            this.events.serverVersion(s.cli);
        }

        ViewSpec.Agent spec(final String state) {
            return new ViewSpec.Agent(session, callId, description, state);
        }
    }
}
