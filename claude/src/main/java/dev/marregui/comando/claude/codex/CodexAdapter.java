package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

import dev.marregui.comando.claude.ChildStderr;
import dev.marregui.comando.claude.ChildTree;
import dev.marregui.comando.claude.FormerProcesses;
import dev.marregui.comando.claude.SessionProcesses;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Errands;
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
    /**
     * How long a Codex server may take to answer one request before comando gives up on it: each step of a session's
     * start and turns, and each history read. The wait history reads had, a choice, ample for a slow disk.
     */
    private static final long ANSWER_WAIT_SECONDS = 30;
    /**
     * How long a start waits for its thread's former server: two whole stops, each {@link CodexRpc#close}'s two waits
     * and the one after its kill, as the stop may begin only after a start under way on the removed session's strand.
     */
    private static final long FORMER_WAIT_MILLIS = 2 * 3 * CodexRpc.CLOSE_WAIT_MILLIS;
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
    /** The sessions' servers, and those a crashed comando left running. */
    private final SessionProcesses processes;
    private final Function<String, CodexEvents> mapperFactory;
    /** The user's Codex configuration, whose MCP servers each thread turns off; it may not exist. */
    private final Path codexConfig;
    /** The kit's IntelliJ MCP configuration, which may be absent. */
    private final Path ideaConfig;
    /** {@link #ANSWER_WAIT_SECONDS}, shorter in tests. */
    private final long answerWaitMillis;
    /** Whether a signal reaches a process of a session ({@link ChildTree#ANY}). */
    private final Predicate<ProcessHandle> reaches;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    /** Each run's session, from its start to its end; read by {@link #close} after the strands stop. */
    private final Map<Run, String> started = new ConcurrentHashMap<>();
    /**
     * The servers reading a stored thread, each with the session it reads for, from their start to their close; closed
     * by {@link #forget} and {@link #close} as well.
     */
    private final Map<CodexRpc, Session> readers = new ConcurrentHashMap<>();
    /**
     * The runs asked to end and the sessions removed, which a start on their thread waits for. The sessions are read
     * by {@link #close} as well, which ends their servers' stops.
     */
    private final FormerProcesses<Session, Run> former;
    private final TurnEffortEndpoint deep = new TurnEffortEndpoint(TurnEffortEndpoint.TIMEOUT);
    /** Written by {@link #close}; read by any thread that makes a session and by the strands' starts. */
    private volatile boolean closed;
    /**
     * The checkpoint threshold in percent of the context window, as comando's window sets it (record 129). Written
     * once by the app's start; read on the session strands.
     */
    private volatile IntSupplier checkpointPercent = () -> Reflection.DEFAULT_PERCENT;
    /**
     * Whether a session's turn that ends at the threshold is followed by its checkpoint. Written once by the app's
     * start; read on the session strands.
     */
    private volatile Predicate<String> awaitsCheckpoint = _ -> true;

    public CodexAdapter(
            final IntentSink sink,
            final TranscriptRegistry transcripts,
            final McpGateway mcp,
            final CodexSettings settings,
            final Function<String, CodexEvents> mapperFactory
    ) {
        this(sink, transcripts, mcp, settings, mapperFactory, CodexConfig.userCodexConfig(),
                CodexConfig.userIdeaConfig(), TimeUnit.SECONDS.toMillis(ANSWER_WAIT_SECONDS),
                Duration.ofMillis(FORMER_WAIT_MILLIS), ChildTree.ANY);
    }

    /**
     * As the public constructor, with explicit configuration paths and waits, and {@code reaches} in place of
     * {@link ChildTree#ANY}, for tests.
     */
    CodexAdapter(
            final IntentSink sink,
            final TranscriptRegistry transcripts,
            final McpGateway mcp,
            final CodexSettings settings,
            final Function<String, CodexEvents> mapperFactory,
            final Path codexConfig,
            final Path ideaConfig,
            final long answerWaitMillis,
            final Duration formerWait,
            final Predicate<ProcessHandle> reaches
    ) {
        this.sink = sink;
        this.transcripts = transcripts;
        this.mcp = mcp;
        this.settings = settings;
        this.mapperFactory = mapperFactory;
        this.codexConfig = codexConfig;
        this.ideaConfig = ideaConfig;
        this.answerWaitMillis = answerWaitMillis;
        this.reaches = reaches;
        this.former = new FormerProcesses<>(s -> s.conversation, run -> run.conversation, run -> run.rpc.ended(),
                run -> run.rpc.serverAlive(), run -> run.rpc.living(), formerWait);
        this.processes = SessionProcesses.in(settings.runDir());
    }

    /**
     * Reads the checkpoint threshold from {@code percent}: a running turn whose context reaches it is asked once to
     * end, so the checkpoint runs at the turn's end as the kit's watermark hook makes a Claude session do.
     * {@code awaits} tells, by the session's name, whether a checkpoint would follow; it is asked on session strands.
     */
    public void checkpointThreshold(final IntSupplier percent, final Predicate<String> awaits) {
        awaitsCheckpoint = awaits;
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
                addNote(s, "Session is not running; the prompt was not sent");
                sink.dispatch(new Intent.SessionTurnEnded(name, 0, -1.0, -1L, 0L, true, "session not running"));
                return;
            }
            final String reflect = reflectPrompt(text.strip());
            if (reflect.isEmpty()) {
                if (isCompact(text.strip())) {
                    compact(s, s.current);
                    return;
                }
                final String refused = handleCommand(s, text.strip());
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
                    addNote(s, "Not sent: " + QUEUED_PROMPTS + " prompts already wait for the running turn");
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

    /**
     * Drops the session. A server still running gets the time a stop gives, its ticket revoked first. A session started
     * on the same thread meanwhile waits for that end.
     */
    @Override
    public void forget(final String name) {
        final Session s = sessions.remove(name);
        if (s == null) {
            return;
        }
        former.leaving(s);
        s.run(() -> {
            final Run run = s.current;
            s.current = null;
            try {
                if (run != null) {
                    endRun(s.name, run);
                }
            } finally {
                former.left(s);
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
        // a removed session's server may be ending on its strand: the drain's interrupt kills it
        int removed = 0;
        for (final Session s : former.leaving()) {
            removed++;
            strands.put(s.name + "-removed-" + removed, s.strand);
        }
        ExecutorStop.drain("codex", ExecutorStop.WAIT, strands);
        // what still runs after the strands stopped: no exit handler runs for it any more. Its tickets are revoked
        // first, here; each server then closes on an errand of its own, all within one grace period, so a close with
        // many servers waits as long as with one: half the time a stop gives, so quitting stays short. At its end the
        // servers still running are killed, and the errands still closing are interrupted, which ends their waits at
        // once
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CodexRpc.CLOSE_WAIT_MILLIS);
        try (final Errands closing = new Errands("codex-close")) {
            final List<Thread> closers = new ArrayList<>();
            for (final Map.Entry<Run, String> e : Map.copyOf(started).entrySet()) {
                final Run run = e.getKey();
                revokeRun(e.getValue(), run);
                if (run.rpc != null) {
                    closers.add(closing.start("codex-close-" + e.getValue(), () -> run.close(deadlineNanos)));
                }
            }
            for (final CodexRpc rpc : List.copyOf(readers.keySet())) {
                final Session owner = readers.remove(rpc);
                if (owner != null) {
                    closers.add(closing.start("codex-close-reader-" + owner.name,
                            () -> closeReader(rpc, owner, deadlineNanos)));
                }
            }
            awaitClosers(closers, deadlineNanos);
        }
    }

    static String watermarkText(final long tokens, final long threshold) {
        return "Context reached " + tokens / 1000 + "k tokens during this turn, past the checkpoint threshold of "
                + threshold / 1000 + "k. If this turn is itself a /reflect, ignore this. Otherwise finish the step in "
                + "progress, start no new work, and end the turn with one line saying where the task stands: comando "
                + "then runs the automatic checkpoint (/reflect --auto, which asks nothing) and compacts.";
    }

    private static void closeReader(final CodexRpc rpc, final Session owner) {
        closeReader(rpc, owner, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * CodexRpc.CLOSE_WAIT_MILLIS));
    }

    private static void closeReader(final CodexRpc rpc, final Session owner, final long deadlineNanos) {
        try {
            rpc.close(deadlineNanos);
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot close codex history reader [session=" + owner.name + ']', e);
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

    /** Waits for {@code closers} until {@code deadlineNanos}; a null one never started. */
    private static void awaitClosers(final List<Thread> closers, final long deadlineNanos) {
        for (final Thread closer : closers) {
            final long leftNanos = deadlineNanos - System.nanoTime();
            if (closer == null || leftNanos <= 0) {
                continue;
            }
            try {
                closer.join(Duration.ofNanos(leftNanos));
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String messageOf(final Throwable t) {
        final Throwable cause = t.getCause() != null ? t.getCause() : t;
        return cause.getMessage() == null ? cause.toString() : cause.getMessage();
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
        final Path kit = settings.kitRoot();
        if (run.deep == null && kit != null && Files.isRegularFile(kit.resolve("skills/deep/SKILL.md"))) {
            try {
                run.deep = deep.register(s::run, (turn, result) -> raiseEffort(s, run, turn, result));
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot start effort endpoint [session=" + s.name + ']', e);
            }
        }
        return CodexConfig.threadParams(settings, ideaConfig, s.model, spec, serverNames, run.ticket);
    }

    /**
     * Sends {@code method} on the run's server; with no answer within {@link #answerWaitMillis} the run fails, its
     * session exiting with a message that names the method, and the future fails with a {@link TimeoutException}.
     */
    private CompletableFuture<ObjectNode> answer(
            final Session s,
            final Run run,
            final String method,
            final ObjectNode params
    ) {
        return answer(s, run, method, params, null);
    }

    /** As above, the request dropped once {@code lifetime}, when not null, completes. */
    private CompletableFuture<ObjectNode> answer(
            final Session s,
            final Run run,
            final String method,
            final ObjectNode params,
            final CompletableFuture<?> lifetime
    ) {
        return run.rpc.request(method, params, lifetime).orTimeout(answerWaitMillis, TimeUnit.MILLISECONDS)
                .exceptionallyCompose(error -> {
                    final Throwable cause = error.getCause() != null ? error.getCause() : error;
                    if (!(cause instanceof TimeoutException)) {
                        return CompletableFuture.failedFuture(error);
                    }
                    final String message = "Codex did not answer a request [method=" + method + ", waitMillis="
                            + answerWaitMillis + ']';
                    // queued before the caller's own handling, which then finds the run no longer current
                    s.run(() -> {
                        if (s.current == run) {
                            failRun(s, run, message);
                        }
                    });
                    return CompletableFuture.failedFuture(new TimeoutException(message));
                });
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
                addNote(s, "Stored Codex thread " + threadId + " not loaded: " + messageOf(error));
            }
            return;
        }
        if (s.current != null) {
            return; // started meanwhile: the live thread is what the transcript shows
        }
        s.transcript.clear();
        CodexHistory.replay(s.events, turns, HISTORY_ORIGIN, threadId,
                item -> trackSubagent(s, "item/completed", item, false));
        addNote(s, "Stored Codex thread " + threadId + " loaded; start the session to continue it");
    }

    /**
     * Keeps track of the sub-agents a parent thread's items name: a {@code started} activity gives the spawn call's id
     * and the child thread, whose notifications then reach a mapper of their own when {@code live}; an ended one
     * refreshes its open view.
     */
    private void trackSubagent(final Session s, final String method, final JsonNode item, final boolean live) {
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
            addNote(s, "This Codex sub-agent's thread is not known to the session");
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
            CodexHistory.readTurns(s.current.rpc, c.threadId, answerWaitMillis)
                    .whenComplete((turns, error) -> s.run(() -> showChild(s, c, turns, error)));
            return;
        }
        readStored(s, s.workDir, c.threadId, (turns, error) -> showChild(s, c, turns, error));
    }

    private void showChild(final Session s, final Child c, final JsonNode turns, final Throwable error) {
        if (error != null) {
            LOG.log(System.Logger.Level.INFO, "codex sub-agent not read [session=" + s.name + ", thread="
                    + c.threadId + ']', error);
            addNote(s, "Codex sub-agent " + c.description + " not loaded: " + messageOf(error));
            return;
        }
        if (c.live) {
            return; // it ran again meanwhile: the live transcript is the current one
        }
        c.transcript.clear();
        CodexHistory.replay(new CodexMapper(s.name, c.transcript, _ -> { }), turns, "subagent", c.threadId, _ -> { });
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
            rpc = CodexRpc.start(s.name + "-read", CodexConfig.serverCommand(settings), Path.of(dir), IGNORED);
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
        rpc.request("initialize", init).orTimeout(answerWaitMillis, TimeUnit.MILLISECONDS)
                .thenCompose(_ -> {
                    rpc.notify("initialized", null);
                    return CodexHistory.readTurns(rpc, threadId, answerWaitMillis);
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
        final String unsafe = CodexConfig.unsafe(codexConfig, workDir);
        if (!unsafe.isEmpty()) {
            failStart(s, null, unsafe);
            return;
        }
        final String conversation = spec.startMode() == StartMode.RESUME ? spec.claudeSessionId() : "";
        // before the look at whether the session was removed, below: a start on this thread after the removal finds it
        // here and waits, or this one finds the removal
        s.conversation = conversation;
        final String ended;
        try {
            ended = processes.endLeft(s.name, spec.claudeSessionId());
        } catch (final IOException e) {
            failStart(s, null, "cannot start beside the session's former process: " + e.getMessage());
            return;
        }
        if (!former.await(conversation, s, () -> dropped(s))) {
            failStart(s, null, "cannot start beside the conversation's former process, which has not ended");
            return;
        }
        if (dropped(s)) {
            LOG.log(System.Logger.Level.DEBUG, "closed or removed while the former process ended, start dropped "
                    + "[session=" + s.name + ']');
            return;
        }
        final Run run = new Run(mcp.register(s.name));
        run.conversation = conversation;
        try {
            run.rpc = CodexRpc.start(s.name, CodexConfig.serverCommand(settings), workDir, listener(s, run),
                    Process::descendants, reaches);
        } catch (final IOException e) {
            failStart(s, run, "cannot start " + settings.codexExecutable() + ": " + e.getMessage()
                    + "; install the Codex CLI, or set COMANDO_CODEX to its path");
            return;
        } catch (final RuntimeException e) {
            // after the ticket's registration: the failed start revokes it
            LOG.log(System.Logger.Level.ERROR, "codex start failed [session=" + s.name + ']', e);
            failStart(s, run, "cannot start " + settings.codexExecutable() + ": " + e);
            return;
        }
        s.current = run;
        started.put(run, s.name);
        // a new or forked thread's id comes with the server's answer: until then the session's name finds it
        run.kept = processes.started(s.name, conversation, run.rpc.handle());
        if (!ended.isEmpty()) {
            addNote(s, ended);
        }
        s.spec = spec;
        s.model = Engine.codexModelId(spec.model());
        s.effort = CodexConfig.effortOf(spec.effort());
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
        answer(s, run, "initialize", init)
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
        final Path skills = CodexConfig.skillsRoot(settings);
        if (skills == null) {
            requestThread(s, run, spec, cli);
            return;
        }
        final ObjectNode roots = Json.object();
        roots.putArray("extraRoots").add(skills.toString());
        answer(s, run, "skills/extraRoots/set", roots).whenComplete((_, failure) -> s.run(() -> {
            if (s.current != run) {
                return;
            }
            if (failure != null) {
                addNote(s, "Codex did not take the kit's skills (" + skills + "): " + messageOf(failure));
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
        configuredThread(s, run, spec, method, false, (thread, failure) -> {
            if (failure == null && spec.startMode() == StartMode.NEW) {
                // a fork is written at once; a started thread only once named
                nameThread(s, run, thread, () -> onThread(s, run, spec, cli, thread, null));
            } else {
                onThread(s, run, spec, cli, thread, failure);
            }
        });
    }

    /**
     * Uses the config layer set that Codex actually resolved. Turning off a server it never loaded would create
     * an incomplete MCP entry, which can prevent the thread from starting. An unanswered {@code method} fails the
     * run; an unanswered config read fails it too unless {@code clearing}, where {@code done} gets the timeout and
     * the thread already running stays.
     */
    private void configuredThread(
            final Session s,
            final Run run,
            final SessionSpec spec,
            final String method,
            final boolean clearing,
            final BiConsumer<ObjectNode, Throwable> done
    ) {
        final ObjectNode read = Json.object().put("cwd", spec.workDir()).put("includeLayers", false);
        (clearing
                ? run.rpc.request("config/read", read).orTimeout(answerWaitMillis, TimeUnit.MILLISECONDS)
                : answer(s, run, "config/read", read))
                .whenComplete((response, error) -> s.run(() -> {
                    if (s.current != run) {
                        return;
                    }
                    final List<String> names;
                    if (CodexHistory.legacyRequestError(error)) {
                        names = CodexConfig.mcpServers(codexConfig, Path.of(spec.workDir()));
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
                    answer(s, run, method, params).whenComplete((result, failure) -> s.run(() -> {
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
        s.conversation = s.threadId;
        run.conversation = s.threadId;
        run.kept.conversation(s.threadId);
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
    private String handleCommand(final Session s, final String text) {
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
                    addNote(s, arg + " is a Claude model; a Codex session runs Codex models (sol, astra, luna): make a "
                            + "Claude session for it");
                } else {
                    if (!arg.isEmpty()) {
                        s.model = Engine.codexModelId(arg);
                    }
                    addNote(s, "The next turn runs on " + s.model);
                }
            }
            case "/effort" -> {
                if (!arg.isEmpty()) {
                    s.effort = CodexConfig.effortOf(arg);
                }
                addNote(s, "The next turn runs at effort " + s.effort);
            }
            case "/clear" -> clear(s, s.current);
            default -> {
                final String refused = word + " is a Claude Code command; Codex sessions do not have it";
                addNote(s, refused);
                return refused;
            }
        }
        return "";
    }

    /**
     * Asks Codex to compact the thread. Codex compacts in a turn of its own, which refuses any other turn until it
     * completes, so the session's turn runs from the request: prompts sent meanwhile wait as they do behind any turn,
     * and the compaction's completion ends the command's turn with the context Codex estimates after it. A compaction
     * Codex refuses ends the turn at once and the session goes on; one Codex never answers fails the run.
     */
    private void compact(final Session s, final Run run) {
        if (!s.ready || s.turnRunning) {
            addNote(s, !s.ready ? "Not compacted: the Codex thread has not started"
                    : "Not compacted: a Codex thread is compacted between turns");
            sink.dispatch(new Intent.SessionTurnEnded(s.name, pending(s), -1.0, -1L, 0L, false, ""));
            return;
        }
        addNote(s, "Compacting the Codex thread");
        s.turnRunning = true;
        final long sequence = ++s.turnSequence;
        answer(s, run, "thread/compact/start", Json.object().put("threadId", s.threadId))
                .whenComplete((_, error) -> s.run(() -> {
                    if (error == null || s.current != run || !s.turnRunning || s.turnSequence != sequence) {
                        return;
                    }
                    s.turnRunning = false;
                    s.interruptAsked = false; // it was for the compaction, not the next queued turn
                    addNote(s, "Codex did not compact the thread: " + messageOf(error));
                    sink.dispatch(new Intent.SessionTurnEnded(s.name, s.queued.size(), -1.0, -1L, 0L, true,
                            "compaction not started"));
                    startNext(s, run);
                }));
    }

    /**
     * Starts a new thread on the running server with the parameters the session started with; the transcript empties,
     * and the new thread's id becomes the session's conversation id. Refused while a turn runs. When Codex refuses
     * the new thread, or does not answer the config read, the conversation goes on in the old thread; a new thread
     * or naming it never answers fails the run.
     */
    private void clear(final Session s, final Run run) {
        if (!s.ready || s.turnRunning) {
            addNote(s, "Not cleared: a Codex thread is cleared between turns; interrupt the running turn first");
            return;
        }
        s.ready = false; // prompts sent meanwhile wait for the new thread
        final SessionSpec spec = s.spec;
        final String old = s.threadId;
        configuredThread(s, run, spec, "thread/start", true, (result, error) -> {
            if (error != null) {
                s.ready = true;
                addNote(s, "Codex did not start a new thread; the conversation goes on: " + messageOf(error));
                startNext(s, run);
                return;
            }
            nameThread(s, run, result, () -> {
                s.transcript.clear();
                s.transcript.changed();
                LOG.log(System.Logger.Level.INFO, "codex thread cleared [session=" + s.name + ", old=" + old + ']');
                onThread(s, run, spec, s.cli, result, null);
                addNote(s, "New Codex thread " + s.threadId + "; the previous one, " + old + ", stays stored");
            });
        });
    }

    /**
     * Names a thread that {@code thread/start} made after the session, then runs {@code then} on the strand while the
     * run is current. Codex writes a new thread to disk at its first turn or its naming, and resumes only a written
     * one: unnamed, a session stopped before its first turn (Clear, then Stop, as Wrap up does) would resume a thread
     * Codex never kept. A refused naming leaves the thread running, written at its first turn; an unanswered one
     * fails the run.
     */
    private void nameThread(final Session s, final Run run, final ObjectNode started, final Runnable then) {
        final ObjectNode params = Json.object();
        params.put("threadId", started.path("thread").path("id").asString(""));
        params.put("name", s.name);
        answer(s, run, "thread/name/set", params).whenComplete((_, failure) -> s.run(() -> {
            if (s.current != run) {
                return;
            }
            if (failure != null) {
                addNote(s, "Codex did not name the new thread, so it is kept only from its first turn: "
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
        run.rpc.request("thread/inject_items", guidance, guidanceLifetime).whenComplete((_, error) -> {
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
        answer(s, run, "turn/start", params).whenComplete((result, error) -> s.run(() -> {
            if (s.current != run || !s.turnRunning || s.turnSequence != sequence) {
                return;
            }
            if (error != null) {
                s.turnRunning = false;
                publishTurn(s, run, "");
                addNote(s, "Codex did not start the turn: " + messageOf(error));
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
        answer(s, run, "turn/settings/update", params, result).whenComplete((reply, failure) -> {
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
        // an interrupt is answered once the turn has stopped, which may take a while: unanswered, it is logged and the
        // session goes on, since the user can still stop it
        run.rpc.request("turn/interrupt", params, null).orTimeout(answerWaitMillis, TimeUnit.MILLISECONDS)
                .whenComplete((_, error) -> {
                    if (error != null) {
                        LOG.log(System.Logger.Level.WARNING, "codex interrupt not answered [session=" + s.name
                                + ", cause=" + messageOf(error) + ']');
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
            params.put(CodexMapper.QUEUED_TURNS, s.queued.size());
        }
        trackSubagent(s, method, params.path("item"), true);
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
     * is not a model call and steers nothing. Nor is a turn steered when no checkpoint would follow it, as after one
     * that did not get below the threshold (record 129): each such turn would stop after one step, for nothing.
     */
    private void watermark(final Session s, final Run run, final JsonNode usage) {
        final long tokens = usage.path("last").path("inputTokens").asLong(0);
        final long window = usage.path("modelContextWindow").asLong(0);
        final int percent = checkpointPercent.getAsInt();
        if (s.watermarkSent || !s.turnRunning || s.turnId.isEmpty() || tokens <= 0
                || !Reflection.above(tokens, window, percent) || !awaitsCheckpoint.test(s.name)) {
            return;
        }
        s.watermarkSent = true;
        final ObjectNode params = Json.object().put("threadId", s.threadId).put("expectedTurnId", s.turnId);
        final String text = watermarkText(tokens, window * percent / 100);
        params.putArray("input").add(Json.object().put("type", "text").put("text", text));
        answer(s, run, "turn/steer", params).whenComplete((_, error) -> {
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
        addNote(s, "Codex asked " + method + "; comando declined");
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
        former.asked(run);
        run.close(); // the input and the reader of a server that exited on its own
        former.killed(run);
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
        sink.dispatch(new Intent.SessionExited(s.name, clean ? 0 : code, ChildStderr.lastLine(stderr)));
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
        endRun(s.name, run);
        LOG.log(System.Logger.Level.INFO, "codex stopped [session=" + s.name + ']');
        s.events.exited("");
        s.transcript.changed();
        sink.dispatch(new Intent.SessionExited(s.name, 0, ""));
    }

    /** Whether a start of {@code s} is to start nothing: the adapter closes, or the session was removed. */
    private boolean dropped(final Session s) {
        return closed || Thread.currentThread().isInterrupted() || sessions.get(s.name) != s;
    }

    private void failStart(final Session s, final Run run, final String message) {
        if (run != null) {
            mcp.unregister(s.name, run.ticket);
        }
        addNote(s, message);
        sink.dispatch(new Intent.SessionExited(s.name, -1, message));
    }

    /** A started server that cannot serve the session: stopped, and the session exits with {@code message}. */
    private void failRun(final Session s, final Run run, final String message) {
        s.current = null;
        clearTurns(s);
        endChildren(s);
        endRun(s.name, run);
        LOG.log(System.Logger.Level.WARNING, "codex session failed [session=" + s.name + ", cause=" + message + ']');
        s.events.exited(message);
        s.transcript.changed();
        sink.dispatch(new Intent.SessionExited(s.name, -1, message));
    }

    /** Revokes the run's ticket, then closes its server; its exit, reported by the close, then changes nothing. */
    private void endRun(final String name, final Run run) {
        if (revokeRun(name, run) && run.rpc != null) {
            former.asked(run);
            run.close();
            former.killed(run);
        }
    }

    /** Ends the run and revokes its ticket, leaving its server to the caller; false when the run had ended. */
    private boolean revokeRun(final String name, final Run run) {
        if (run.ended) {
            return false;
        }
        run.ended = true;
        started.remove(run);
        if (run.deep != null) {
            run.deep.close();
        }
        mcp.unregister(name, run.ticket);
        return true;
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

    private void addNote(final Session s, final String text) {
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

    /**
     * One server of a session. Strand-confined, but for {@link CodexAdapter#close}, which reads it after the strands
     * stop, and where a field says otherwise.
     */
    private static final class Run {
        final McpGateway.Ticket ticket;
        CodexRpc rpc;
        TurnEffortEndpoint.Registration deep;
        /** The server's file in the run folder; null until it started. */
        SessionProcesses.Kept kept;
        boolean ended;
        /** The thread it writes, empty until known. Written on its strand; read by the starts on the others'. */
        volatile String conversation = "";

        Run(final McpGateway.Ticket ticket) {
            this.ticket = ticket;
        }

        /** Closes the server, which must have started, and lets its file go. */
        void close() {
            close(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * CodexRpc.CLOSE_WAIT_MILLIS));
        }

        void close(final long deadlineNanos) {
            rpc.close(deadlineNanos);
            if (kept != null) {
                kept.release();
            }
        }
    }

    /** Per-session state; every field but {@link #conversation} is confined to the strand. */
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
        /**
         * The thread its last start is on, empty until known. Written on its strand; read by the starts on the others',
         * which wait for it once the session is removed.
         */
        volatile String conversation = "";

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
            } catch (final RejectedExecutionException _) {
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
