package dev.marregui.comando.mcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.dispatch.Classifier;
import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.PermissionRules;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.LabPort;
import dev.marregui.comando.core.port.MachinesPort;
import dev.marregui.comando.core.port.PagePort;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.port.ServerSwitch;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.port.WaitLog;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultStats;
import dev.marregui.comando.core.result.ResultText;
import dev.marregui.comando.core.result.ResultView;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.FileView;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * comando's MCP tools. A UI tool validates its input and sends an intent; it returns at once. The approval tool
 * parks the calling (virtual) thread on a future the user's answer completes, up to a deadline; a database call parks
 * on its query's future, behind a card first when the statement is not read-only.
 */
public final class McpTools {

    private static final System.Logger LOG = System.getLogger(McpTools.class.getName());
    static final String APPROVE = "approve";
    private static final String BYPASS = "bypassPermissions";
    private static final String PLAN_MODE = "plan";
    /**
     * The tools whose card, in a session in bypass, is Claude Code's own check and never a rule the user set (record
     * 164): the kit's ask rules name MCP tools (Slack and Gmail sends), whose cards still go to the user.
     */
    private static final Set<String> SELF_ALLOWED_TOOLS = Set.of("Bash", "Edit", "Write", "MultiEdit", "NotebookEdit");
    /**
     * {@code rm} or {@code rmdir} as a word anywhere in a command, a path to either included, {@code git rm} not: the
     * Bash card of a session in bypass that still goes to the user (record 164), as a removal is the call that cannot
     * be undone; the word inside a string matches too, which costs one card.
     */
    private static final Pattern REMOVES = Pattern.compile("(?<![\\w.-])(?<!\\bgit\\s)(?:\\S*/)?rm(?:dir)?(?![\\w.-])");
    /** What the audit log says of a call comando allowed itself. */
    static final String SELF_ALLOWED = "Allow[self: session in bypass]";
    static final int MAX_SQL_ROWS = 200;
    /**
     * The most rows one call returns, {@code db_run_sql}'s {@code max_rows} and {@code result_read}'s {@code limit}:
     * set with the tool's first version, not measured; the {@link #MAX_RESULT_CHARS} budget cuts a page sooner.
     */
    static final int MAX_PAGE_ROWS = 10_000;
    static final int MAX_RESULT_CHARS = 64 * 1024;
    /** The id prefix of a held result: {@code r} and the run's request id. */
    static final String RESULT_PREFIX = "r";
    /**
     * How long {@code result_stats} scans before it answers with the rows it reached: well under the 90 s that
     * {@code db_run_sql} gives a statement. Not measured on a 5 M-row result; a timed scan of one wide text result
     * would settle whether it is ever reached.
     */
    static final Duration STATS_LIMIT = Duration.ofSeconds(20);
    /**
     * Scans running at once: each holds a virtual thread's carrier for its CPU work, and two leave the other carriers
     * (one per core) to the fetches and tool calls. Not measured; a timed fetch beside concurrent scans would settle
     * it.
     */
    static final int MAX_SCANS = 2;
    /** Blocks {@code session_read} shows without a cursor: the end of the transcript. */
    static final int READ_TAIL = 40;
    static final int MAX_WAIT_SECONDS = 600;
    /** A field whose name says it holds a credential; the audit log writes its value as {@link #REDACTED}. */
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)(password|secret|token|api[_-]?key)");
    static final String REDACTED = "***";

    /** A tool's outcome: text for Claude, and whether it is an error. */
    record Outcome(String text, boolean error) {
        static Outcome ok(final String text) {
            return new Outcome(text, false);
        }

        static Outcome fail(final String text) {
            return new Outcome(text == null || text.isBlank() ? "failed without a message" : text, true);
        }
    }

    /** The largest page a panel opens: the panel's own limit for a file it edits (ui {@code OpenFiles}). */
    private static final long MAX_PAGE_PANEL_BYTES = 2L * 1024 * 1024;
    private final IntentSink sink;
    private final Supplier<AppState> state;
    private final TranscriptRegistry transcripts;
    private final QueryPort db;
    private final AuditLog audit;
    private final Clock clock;
    private final Duration approvalTimeout;
    private final ArrayNode definitions;
    /** The first tools' names, from {@code tools.json}; the registry's other actions are {@link ActionTools}'. */
    private final Set<String> builtIn;
    private final ActionTools actions;
    /** The other comando instances, through frontear (records 123 and 186); null until the application wires them. */
    private volatile Peers peers;
    /**
     * The rows of the panels' runs (record 145), written once by the application thread before the server starts and
     * read by the request threads; null until then.
     */
    private volatile ResultRegistry results;
    /**
     * This instance's frontear node, for {@code frontear_read} (record 187): written once by the application thread
     * when the node's watch is built, read by the request threads; {@link LabPort#NONE} until then.
     */
    private volatile LabPort lab = LabPort.NONE;
    /**
     * This machine and the machines paired with it, for {@code machines} (record 189): written once by the application
     * thread at wiring, read by the request threads; {@link MachinesPort#NONE} until then.
     */
    private volatile MachinesPort machines = MachinesPort.NONE;
    /** Permits for {@link #MAX_SCANS} scans; a call that finds none is refused, never queued. */
    private final Semaphore scans = new Semaphore(MAX_SCANS);
    private final AtomicLong approvalIds = new AtomicLong(1_000_000L);
    private final ConcurrentHashMap<Long, CompletableFuture<ApprovalDecision>> pending = new ConcurrentHashMap<>();
    /** Cancellation signals for in-flight JSON-RPC calls, including calls still preparing their approval. */
    private final ConcurrentHashMap<McpServer.CallKey, CompletableFuture<ApprovalDecision>> cancellations =
            new ConcurrentHashMap<>();
    /** The session each pending approval was asked by, so a session's exit denies what it still waits on. */
    private final ConcurrentHashMap<Long, String> askedBy = new ConcurrentHashMap<>();
    /** Whether a session's process still runs; set by the server, which knows its tickets. */
    private volatile Predicate<String> live = session -> true;
    /** Panels that take no text: a log follows its program and is never written. */
    private volatile Predicate<PanelId> readOnly = panel -> false;
    /**
     * Where each card's wait goes once it closes; written once by the application thread when its metrics log is
     * built, read by the request threads that wait on cards, which keep nothing before then.
     */
    private volatile WaitLog waits = WaitLog.NONE;
    /** The answer to every card of a session that ended while the card waited. */
    private static final ApprovalDecision.Deny SESSION_ENDED = new ApprovalDecision.Deny("The session ended before the user answered.");
    /** The answer to a card whose call Claude Code cancelled. */
    private static final ApprovalDecision.Deny CANCELLED = new ApprovalDecision.Deny("The call was cancelled.");
    /** The cancellation signal the request thread passes to its eventual card. */
    private static final ScopedValue<CompletableFuture<ApprovalDecision>> CALL_CANCELLATION = ScopedValue.newInstance();

    public McpTools(final IntentSink sink, final Supplier<AppState> state, final TranscriptRegistry transcripts, final QueryPort db, final AuditLog audit, final Clock clock,
                    final Duration approvalTimeout) {
        this.sink = sink;
        this.state = state;
        this.transcripts = transcripts;
        this.db = db;
        this.audit = audit;
        this.clock = clock;
        this.approvalTimeout = approvalTimeout;
        try (final var in = McpTools.class.getResourceAsStream("/mcp/tools.json")) {
            final ArrayNode first = (ArrayNode) Json.readTree(in);
            final Set<String> names = new LinkedHashSet<>();
            first.forEach(d -> names.add(d.path("name").asString("")));
            builtIn = Set.copyOf(names);
            actions = new ActionTools(sink, state, (session, kind, tool, input, summary) -> ask(session, kind, tool, input, summary, ""));
            definitions = first.deepCopy();
            definitions.addAll(actions.definitions(builtIn));
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the tool definitions", e);
        }
    }

    /** The first tools' names, from {@code tools.json}; every other action of the registry is {@link ActionTools}'. */
    Set<String> builtIn() {
        return builtIn;
    }

    ArrayNode definitions() {
        return definitions;
    }

    /** The data root's {@code agents.json}, where the user grants callers destructive actions (record 121, rule 2). */
    public void agentsFile(final Path file) {
        actions.agentsFile(file);
    }

    /** The local servers agents start and stop as the toggles do (record 121); the application sets them once. */
    public void servers(final List<ServerSwitch> servers) {
        actions.servers(servers);
    }

    /** The panels' Terminals agents drive (record 148); the application sets it once its window is built. */
    public void terminals(final TerminalPort port) {
        actions.terminals(port);
    }

    /** The panels' HTML pages agents see and read; the application sets it once its window is built. */
    public void pages(final PagePort port) {
        actions.pages(port);
    }

    /** The other comando instances this one consults and answers (record 123); the application sets it once. */
    public void peers(final Peers peers) {
        this.peers = peers;
    }

    /** This instance's frontear node, which {@code frontear_read} reads (record 187); the application sets it once. */
    public void lab(final LabPort lab) {
        this.lab = lab;
    }

    /** This machine and its paired machines, which {@code machines} reads and changes (record 189); set once. */
    public void machines(final MachinesPort port) {
        this.machines = port == null ? MachinesPort.NONE : port;
    }

    /** The rows of the panels' runs, which the result tools read (record 145); the application sets it once. */
    public void results(final ResultRegistry results) {
        this.results = results;
    }

    /** Where each card's wait is kept once it closes (record 110); the application sets it once. */
    public void waits(final WaitLog waits) {
        this.waits = waits;
    }

    /** Runs tool {@code name} for {@code session}; never throws for bad input, which becomes an error outcome. */
    Outcome call(final String session, final String name, final JsonNode args) {
        return call(session, name, args, null);
    }

    /** As {@link #call(String, String, JsonNode)}, for a cancellable JSON-RPC request. */
    Outcome call(final String session, final String name, final JsonNode args, final McpServer.CallKey callKey) {
        if (callKey == null) {
            return invoke(session, name, args);
        }
        final CompletableFuture<ApprovalDecision> cancellation = new CompletableFuture<>();
        if (cancellations.putIfAbsent(callKey, cancellation) != null) {
            return Outcome.fail("A tool call with this request ID is already pending.");
        }
        try {
            return ScopedValue.where(CALL_CANCELLATION, cancellation).call(() -> invoke(session, name, args));
        } finally {
            cancellations.remove(callKey, cancellation);
        }
    }

    /**
     * The client cancelled a call (an interrupt): a card it waits on is withdrawn and the call denied, so a
     * statement it asked to run cannot run after the turn that wanted it was stopped.
     */
    void cancelled(final McpServer.CallKey callKey) {
        final CompletableFuture<ApprovalDecision> f = callKey == null ? null : cancellations.get(callKey);
        if (f != null) {
            f.complete(CANCELLED);
        }
    }

    private Outcome invoke(final String session, final String name, final JsonNode args) {
        Outcome out;
        try {
            out = switch (name) {
                case APPROVE -> approve(session, args);
                case ApprovalKind.ASK_USER -> askUser(session, args);
                case "ui_show_table" -> show(session, args.path("title").asString("table"),
                        ViewSpecs.table(args.path("columns"), args.path("rows")), args);
                case "ui_plot" -> show(session, args.path("title").asString("plot"), ViewSpecs.plot(args), args);
                case "ui_show_view" -> show(session, args.path("title").asString(args.path("type").asString("view")),
                        ViewSpecs.parse(args.path("type").asString(""), args.path("data")), args);
                case "ui_set_editor" -> edit(session, args, EditMode.REPLACE);
                // neither lands inside the user's text: append at the end, insert after the block the user ran last
                case "ui_insert" -> edit(session, args, "insert".equals(args.path("mode").asString("append")) ? EditMode.INSERT : EditMode.APPEND);
                case "ui_open_file" -> openFile(session, args);
                case "ui_notify" -> notify(args);
                case "ui_get_state" -> Outcome.ok(stateJson());
                case "ui_set_layout" -> layout(session, args);
                case "ui_close_view" -> closeView(session, args);
                case "db_run_sql" -> runSql(session, args);
                case "db_describe" -> describe(session, args);
                case "result_list" -> Outcome.ok(resultList());
                case "result_read" -> resultRead(args);
                case "result_stats" -> resultStats(args);
                case "session_send" -> sessionSend(session, args);
                case "session_read" -> sessionRead(args);
                case "slack_read_thread" -> slackReadThread(session, args);
                case "instances_list" -> peers().list();
                case "instance_ask" -> peers().ask(session, args);
                case "instance_reply" -> peers().replyOf(session, args);
                case "frontear_read" -> LabTools.read(lab, args);
                case "machines" -> machines(session, args);
                default -> ActionTools.handles(name, builtIn) ? actions.run(session, name, args) : Outcome.fail("unknown tool " + name);
            };
        } catch (final IllegalArgumentException e) {
            out = Outcome.fail(e.getMessage());
        } catch (final RuntimeException e) {
            // every call gets an answer: an unexpected failure is a tool error, not a dropped request
            LOG.log(System.Logger.Level.WARNING, "tool failed [tool=" + name + ", session=" + session + ']', e);
            out = Outcome.fail(name + " failed: " + e);
        }
        if (!name.equals(APPROVE)) {
            audit.record(session, "tool", name, redacted(args), out.error() ? "error: " + clip(out.text(), 200) : "ok");
        }
        return out;
    }

    private Outcome askUser(final String session, final JsonNode args) {
        final JsonNode questions = args.path("questions");
        if (!questions.isArray() || questions.isEmpty() || questions.size() > 4) {
            return Outcome.fail("Provide one to four questions.");
        }
        final Set<String> seen = new LinkedHashSet<>();
        for (final JsonNode question : questions) {
            final JsonNode wording = question.path("question");
            if (!wording.isString() || wording.asString("").isBlank() || !seen.add(wording.asString("").strip())) {
                return Outcome.fail("Each question needs distinct, non-empty wording.");
            }
            final JsonNode options = question.path("options");
            if (!options.isMissingNode() && (!options.isArray() || options.size() > 5)) {
                return Outcome.fail("A question can have up to five options.");
            }
            final Set<String> labels = new LinkedHashSet<>();
            for (final JsonNode option : options) {
                final JsonNode label = option.path("label");
                if (!label.isString() || label.asString("").isBlank() || !labels.add(label.asString("").strip())) {
                    return Outcome.fail("Each option needs a distinct, non-empty label.");
                }
            }
        }
        final String tool = ApprovalKind.ASK_USER;
        final ApprovalDecision decision = ask(session, ApprovalKind.QUESTION, tool, args.toString(),
                Summaries.of(tool, args), "");
        return switch (decision) {
            case ApprovalDecision.Answer answer -> {
                final ObjectNode result = Json.object();
                answer.answers().forEach(result.putObject("answers")::put);
                answer.feedback().forEach(result.putObject("feedback")::put);
                yield Outcome.ok(result.toString());
            }
            case ApprovalDecision.Deny deny ->
                    Outcome.fail(deny.message().isBlank() ? "The user skipped the question." : deny.message());
            case ApprovalDecision.Allow _ -> Outcome.fail("The question was closed without an answer.");
        };
    }

    private Outcome approve(final String session, final JsonNode args) {
        final String tool = args.path("tool_name").asString("");
        final JsonNode input = args.path("input");
        if (tool.isEmpty() || !input.isObject()) {
            return Outcome.fail("approve takes {tool_name, input}");
        }
        final ApprovalKind kind = ApprovalKind.ofTool(tool);
        if (allowsItself(session, kind, tool, input)) {
            audit.record(session, "approval", tool, redacted(input), SELF_ALLOWED);
            final String call = firstLine(Summaries.of(tool, input));
            sink.dispatch(new Intent.Notify(Notice.Level.INFO, "Allowed for " + session + ": " + call, false));
            return Outcome.ok(permissionResult(session, tool, (ObjectNode) input, ApprovalDecision.allowOnce()));
        }
        final ApprovalDecision decision = ask(session, kind, tool, input.toString(), Summaries.of(tool, input), args.path("tool_use_id").asString(""));
        audit.record(session, "approval", tool, redacted(input), decision.toString());
        return Outcome.ok(permissionResult(session, tool, (ObjectNode) input, decision));
    }

    /**
     * Whether comando answers Claude Code's card itself, allowing the call once (record 164): a call of a file or
     * shell tool from a session in bypass (the mode it reported, the kit's before it reported one), where a card is
     * Claude Code's own check (a command its parser cannot read). An MCP tool, a question, a plan, a session in plan
     * mode and a command that removes files still go to the user.
     */
    private boolean allowsItself(
            final String session,
            final ApprovalKind kind,
            final String tool,
            final JsonNode input
    ) {
        if (kind != ApprovalKind.TOOL || !SELF_ALLOWED_TOOLS.contains(tool)) {
            return false;
        }
        final String reported = state.get().session(session).map(s -> s.info().permissionMode()).orElse("");
        // unlike a plan's approval, a session in plan mode keeps its cards whatever the kit's mode
        final String mode = reported.isEmpty() ? SessionKind.INSTANCE.defaults().permissionMode() : reported;
        final boolean removes = "Bash".equals(tool) && REMOVES.matcher(input.path("command").asString("")).find();
        return BYPASS.equals(mode) && !removes;
    }

    /** Puts a card in the inbox and waits for the user's answer, or denies at the deadline. */
    private ApprovalDecision ask(final String session, final ApprovalKind kind, final String tool, final String inputJson, final String summary, final String toolUseId) {
        final long id = approvalIds.incrementAndGet();
        final CompletableFuture<ApprovalDecision> answer = new CompletableFuture<>();
        pending.put(id, answer);
        askedBy.put(id, session);
        if (CALL_CANCELLATION.isBound()) {
            CALL_CANCELLATION.get().thenAccept(answer::complete);
        }
        Approval card = null;
        long shownNanos = 0L;
        WaitLog.Outcome outcome = WaitLog.Outcome.FAILED;
        try {
            // a session that ended before its card was shown gets none: its process is gone and nothing it asked runs
            if (!live.test(session)) {
                return SESSION_ENDED;
            }
            if (answer.getNow(null) == CANCELLED) {
                return CANCELLED;
            }
            card = new Approval(id, session, kind, tool, inputJson, summary, clock.millis(), toolUseId);
            shownNanos = System.nanoTime();
            sink.dispatch(new Intent.ApprovalRequested(card));
            final ApprovalDecision d = answer.get(approvalTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (d == SESSION_ENDED) {
                sink.dispatch(new Intent.ApprovalWithdrawn(id, "the session ended"));
            } else if (d == CANCELLED) {
                // Publish and withdraw on the waiter so cancellation cannot overtake the card.
                sink.dispatch(new Intent.ApprovalWithdrawn(id, "the client cancelled the call"));
            }
            outcome = outcomeOf(d);
            return d;
        } catch (final TimeoutException e) {
            // nothing is kept for later: a question the session still needs is asked again as a new card
            outcome = WaitLog.Outcome.NO_ANSWER;
            final String waited = waited(approvalTimeout);
            sink.dispatch(new Intent.ApprovalWithdrawn(id, "no answer within " + waited));
            return new ApprovalDecision.Deny("No answer from the user within " + waited + ".");
        } catch (final InterruptedException e) {
            outcome = WaitLog.Outcome.SHUTDOWN;
            Thread.currentThread().interrupt();
            sink.dispatch(new Intent.ApprovalWithdrawn(id, "comando is shutting down"));
            return new ApprovalDecision.Deny("comando is shutting down.");
        } catch (final ExecutionException e) {
            return new ApprovalDecision.Deny("Approval failed: " + e.getCause().getMessage());
        } finally {
            pending.remove(id);
            askedBy.remove(id);
            if (card != null) {
                waits.waited(card, outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - shownNanos));
            }
        }
    }

    /** How a wait that got a decision ended: the session's end and a cancel are told by their own answers. */
    private static WaitLog.Outcome outcomeOf(final ApprovalDecision d) {
        if (d == SESSION_ENDED) {
            return WaitLog.Outcome.SESSION_ENDED;
        }
        if (d == CANCELLED) {
            return WaitLog.Outcome.CANCELLED;
        }
        return switch (d) {
            case ApprovalDecision.Allow _ -> WaitLog.Outcome.ALLOWED;
            case ApprovalDecision.Deny _ -> WaitLog.Outcome.DENIED;
            case ApprovalDecision.Answer _ -> WaitLog.Outcome.ANSWERED;
        };
    }

    /** How long a card waited, as its denial says it: whole hours in h, else whole minutes in min, else in ms. */
    static String waited(final Duration d) {
        final long ms = d.toMillis();
        return ms >= 3_600_000 && ms % 3_600_000 == 0 ? ms / 3_600_000 + " h"
                : ms >= 60_000 && ms % 60_000 == 0 ? ms / 60_000 + " min" : ms + " ms";
    }

    /** Tells the tools which panels take no text (a log); the application calls it once, with the store's view. */
    public void readOnly(final Predicate<PanelId> readOnly) {
        this.readOnly = readOnly;
    }

    /** Tells the tools which sessions still run; the server calls it once, with its view of the tickets. */
    void live(final Predicate<String> live) {
        this.live = live;
    }

    /** A session's process ended: every card it still waits on is denied, and withdrawn by the request it answers. */
    void sessionEnded(final String session) {
        askedBy.forEach((id, asker) -> {
            if (asker.equals(session)) {
                final CompletableFuture<ApprovalDecision> answer = pending.get(id);
                if (answer != null) {
                    answer.complete(SESSION_ENDED);
                }
            }
        });
    }

    void resolve(final Approval approval, final ApprovalDecision decision) {
        final CompletableFuture<ApprovalDecision> f = pending.get(approval.id());
        if (f != null) {
            f.complete(decision);
        }
    }

    /** Denies every waiting card; used at shutdown so no call outlives the server. */
    void denyAll(final String reason) {
        for (final CompletableFuture<ApprovalDecision> f : pending.values()) {
            f.complete(new ApprovalDecision.Deny(reason));
        }
    }

    /**
     * Whether the session runs in bypass. Claude Code ignores a switch to bypass in a session not launched in it, so
     * the mode the session reported decides; one that reported nothing yet, or the plan it is in, goes by the kit.
     */
    private boolean runsInBypass(final String session) {
        final String reported = state.get().session(session).map(s -> s.info().permissionMode()).orElse("");
        final boolean unknown = reported.isEmpty() || PLAN_MODE.equals(reported);
        return BYPASS.equals(unknown ? SessionKind.INSTANCE.defaults().permissionMode() : reported);
    }

    /** Whether {@code session}'s spec has it only plan, so no approval may move it out of plan mode. */
    private boolean onlyPlans(final String session) {
        return state.get().session(session).map(s -> s.spec().planMode()).orElse(false);
    }

    /** The JSON Claude Code expects back from a permission-prompt tool. */
    String permissionResult(final String session, final String tool, final ObjectNode input, final ApprovalDecision decision) {
        final ObjectNode r = Json.object();
        switch (decision) {
            case ApprovalDecision.Deny d -> {
                r.put("behavior", "deny");
                r.put("message", d.message().isBlank() ? "The user denied this." : d.message());
            }
            case ApprovalDecision.Answer a -> {
                r.put("behavior", "allow");
                final ObjectNode updated = input.deepCopy();
                final ObjectNode answers = updated.putObject("answers");
                a.answers().forEach(answers::put);
                r.set("updatedInput", updated);
            }
            case ApprovalDecision.Allow a -> {
                r.put("behavior", "allow");
                r.set("updatedInput", input);
                final boolean plan = ApprovalKind.ofTool(tool) == ApprovalKind.PLAN;
                if (plan && onlyPlans(session)) {
                    // a session made to only plan (a peer's consult session) stays in plan mode: the plan runs once
                    break;
                }
                // accept edits asks for more than bypass does, so a session in bypass goes back to it
                final boolean keepsBypass = plan && runsInBypass(session);
                if (a.scope() == ApprovalDecision.Scope.ONCE && !keepsBypass) {
                    break;
                }
                final ObjectNode update = r.putArray("updatedPermissions").addObject();
                if (plan) {
                    // a plan approved beyond once sets the session to accept edits, as the terminal's third choice does;
                    // a session in bypass gets that mode back on either approval
                    update.put("type", "setMode");
                    update.put("mode", keepsBypass ? BYPASS : "acceptEdits");
                    update.put("destination", "session");
                    break;
                }
                final PermissionRules.Rules rules = PermissionRules.rules(tool, field -> input.path(field).asString(""));
                update.put("type", "addRules");
                final ArrayNode entries = update.putArray("rules");
                for (final PermissionRules.Rule rule : rules.rules()) {
                    final ObjectNode entry = entries.addObject();
                    entry.put("toolName", rule.toolName());
                    if (!rule.ruleContent().isEmpty()) {
                        entry.put("ruleContent", rule.ruleContent());
                    }
                }
                update.put("behavior", "allow");
                // the card offers no Always for a rule that may not be saved; an Always for one stays in the session
                final boolean save = a.scope() == ApprovalDecision.Scope.ALWAYS && rules.persistable();
                update.put("destination", save ? "localSettings" : "session");
            }
        }
        return r.toString();
    }

    private Outcome show(final String session, final String asked, final ViewSpec spec, final JsonNode args) {
        final Placement placement = ViewSpecs.placement(spec, args);
        // one Files written view whatever title the call gives: a view is found again by its title
        final String title = spec instanceof ViewSpec.Deliverables ? ViewSpec.Deliverables.TITLE : asked;
        final Intent.ShowView shown = new Intent.ShowView(session, title, spec, placement);
        // a view the user moved is updated where it is now (record 141)
        final Placement where = Reducer.shownAt(state.get(), shown);
        sink.dispatch(shown);
        return Outcome.ok("shown '" + title + "' (" + spec.type() + ") in the " + where.name().toLowerCase(Locale.ROOT)
                + " panel");
    }

    private Outcome edit(final String session, final JsonNode args, final EditMode mode) {
        final JsonNode text = args.path("text");
        if (!text.isString()) {
            return Outcome.fail("text is required");
        }
        final PanelState panel = targetPanel(session, args.path("panel").asString(""));
        if (!panel.session().isEmpty() && !panel.session().equals(session) && !args.path("force").asBoolean(false)) {
            return Outcome.fail("panel '" + panel.title() + "' belongs to session " + panel.session()
                    + "; pass force: true only when the user asked you to write there");
        }
        if (readOnly.test(panel.id())) {
            return Outcome.fail("panel '" + panel.title() + "' shows a log, which is read-only; nothing was written");
        }
        sink.dispatch(new Intent.EditPanel(panel.id(), text.asString(""), mode, session));
        return Outcome.ok(mode.name().toLowerCase(Locale.ROOT) + " in panel '" + panel.title() + "'");
    }

    /**
     * A named panel; else the focused one when it is bound to the caller; else the caller's first. A session
     * bound to no panel must name one, so it never writes into another session's panel by default.
     */
    private PanelState targetPanel(final String session, final String name) {
        final AppState s = state.get();
        if (!name.isBlank()) {
            return panelNamed(s, name).orElseThrow(() -> new IllegalArgumentException("no panel '" + name + "'; panels: "
                    + String.join(", ", s.panels().stream().map(PanelState::title).toList())));
        }
        final PanelState focused = s.focusedPanel();
        if (focused.session().equals(session)) {
            return focused;
        }
        final List<PanelState> mine = s.panelsBoundToSession(session);
        if (mine.isEmpty()) {
            final String panels = String.join(", ", s.panels().stream().map(PanelState::title).toList());
            final Optional<PanelState> closed = s.closedPanelOfSession(session);
            throw new IllegalArgumentException(closed.isPresent()
                    ? "this session's panel " + closed.get().title() + " is closed; the user reopens it by opening the session in the sidebar, or pass panel (one of: " + panels + ')'
                    : "this session is bound to no panel; pass panel (one of: " + panels + ')');
        }
        return mine.getFirst();
    }

    /** The panel with id {@code name}, or titled {@code name} in any case: every tool naming a panel looks it up so. */
    private static Optional<PanelState> panelNamed(final AppState s, final String name) {
        return s.panels().stream().filter(p -> p.id().value().equals(name) || p.title().equalsIgnoreCase(name)).findFirst();
    }

    /**
     * Shows a file where the user's click on a link shows it ({@link FileView}): a video in the lower panel, any other
     * file in the side pane.
     */
    private Outcome openFile(final String session, final JsonNode args) {
        final String p = args.path("path").asString("");
        if (p.isBlank()) {
            return Outcome.fail("path is required");
        }
        final String base = state.get().session(session).map(x -> x.spec().workDir()).orElse(HomeDir.home());
        final Path path = FileView.resolve(p, base);
        final int line = args.path("line").asInt(0);
        // an HTML page at no line opens rendered in a panel, as a page a session names does (record 190); one too
        // large for a panel shows in the side pane, as the sidebar shows it
        if (line <= 0 && FileView.isPage(path) && Files.isRegularFile(path) && sizeOf(path) <= MAX_PAGE_PANEL_BYTES) {
            sink.dispatch(new Intent.OpenFile(session, path.toString(), 0));
            return Outcome.ok("opened " + path + " (page, rendered in a panel; page_snapshot and page_read reach it)");
        }
        FileView file;
        try {
            file = FileView.read(path, line);
        } catch (final IOException e) {
            return Outcome.fail("cannot open " + path + ": " + e.getMessage());
        }
        sink.dispatch(new Intent.ShowView(session, file.title(), file.spec(), file.placement()));
        return Outcome.ok(file.binary() ? "opened " + path + ": a binary file, so the view says so instead of showing it"
                : "opened " + path + " (" + file.spec().type() + ")" + (line > 0 ? " at line " + line : ""));
    }

    /** The file's size in bytes; past the panel limit when it cannot be read, so the side pane reports why. */
    private static long sizeOf(final Path path) {
        try {
            return Files.size(path);
        } catch (final IOException _) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Focuses a panel, selects a lower tab, shows or hides panes and moves the split; every argument is
     * optional. Every argument is checked before anything changes, so a refused call changed nothing.
     */
    private Outcome layout(final String session, final JsonNode args) {
        final AppState s = state.get();
        final String panel = args.path("panel").asString("");
        PanelState target = null;
        if (!panel.isEmpty()) {
            target = panelNamed(s, panel).orElseThrow(() -> new IllegalArgumentException("no panel with id or title '" + panel + "'"));
        }
        final String tab = args.path("lower_tab").asString("");
        LowerTab lower = null;
        if (!tab.isEmpty()) {
            lower = switch (tab.toLowerCase(Locale.ROOT)) {
                case "results" -> LowerTab.RESULTS;
                case "session" -> LowerTab.SESSION;
                case "approvals" -> LowerTab.APPROVALS;
                case "terminal" -> LowerTab.TERMINAL;
                case "frontear" -> LowerTab.FRONTEAR;
                default -> s.views().stream().filter(v -> v.placement() == Placement.LOWER
                                && (String.valueOf(v.id()).equals(tab) || v.title().equals(tab))).findFirst()
                        .map(v -> LowerTab.view(v.id()))
                        .orElseThrow(() -> new IllegalArgumentException("lower_tab is results, session, approvals, "
                                + "terminal, frontear, or the id or title of a view in the lower panel; no view '"
                                + tab + "'"));
            };
        }
        final Layout layout = new Layout(toggle(args.path("sidebar")), toggle(args.path("side_pane")),
                args.path("lower_share").isNumber() ? args.path("lower_share").asDouble(0) : Double.NaN, null, null, "",
                toggle(args.path("transcript_above")));
        if (target == null && lower == null && layout.changesNothing()) {
            return Outcome.fail(
                    "nothing to change: pass panel, lower_tab, sidebar, side_pane, lower_share or transcript_above");
        }
        // the user's window: a session may focus only its own panels, and select a tab only while the user looks at
        // one of them; the user sees a notice and can undo an arrangement with View > Restore layout
        if (target != null && !target.session().equals(session)) {
            return Outcome.fail("panel " + target.title() + " is not bound to this session; a session may focus only its own panels");
        }
        sink.dispatch(new Intent.SessionLayout(session, target == null ? null : target.id(), lower, layout.changesNothing() ? null : layout));
        final StringBuilder done = new StringBuilder();
        if (target != null && s.focused().equals(target.id())) {
            done.append("panel ").append(target.title()).append(" already has the focus")
                    .append(lower != null ? "; selected lower tab " + tab : "").append("; ");
        } else if (target != null) {
            // the focus, and a tab with it, wait for a pause in the user's typing
            done.append("will focus panel ").append(target.title()).append(lower != null ? " and select lower tab " + tab : "")
                    .append(" once the user pauses typing; ");
        } else if (lower != null) {
            final boolean mine = s.focusedPanel().session().equals(session);
            done.append(mine ? "selected lower tab " + tab : "did not select lower tab " + tab
                    + ": the user is looking at a panel of another session").append("; ");
        }
        if (!layout.changesNothing()) {
            done.append("arranged ").append(layout).append(" once the user pauses typing; ");
        }
        return Outcome.ok(done.substring(0, done.length() - 2));
    }

    /**
     * Closes a view this session placed and the user has not pinned; the user's own views are not Claude's to close.
     */
    private Outcome closeView(final String session, final JsonNode args) {
        final JsonNode id = args.path("id");
        if (!id.canConvertToLong() && !(id.isString() && id.asString("").matches("\\d+"))) {
            throw new IllegalArgumentException("id must be a view id from ui_get_state");
        }
        final long viewId = id.asLong(0);
        final ViewState v = state.get().views().stream().filter(x -> x.id() == viewId).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no view with id " + viewId));
        if (!v.session().equals(session)) {
            throw new IllegalArgumentException("view " + viewId + " was not placed by this session");
        }
        if (v.pinned()) {
            throw new IllegalArgumentException("view " + viewId + " is pinned by the user");
        }
        sink.dispatch(new Intent.CloseView(viewId));
        return Outcome.ok("closed view " + viewId + " '" + v.title() + "'");
    }

    private static Layout.Toggle toggle(final JsonNode n) {
        return n.isBoolean() ? (n.asBoolean(false) ? Layout.Toggle.SHOW : Layout.Toggle.HIDE) : Layout.Toggle.KEEP;
    }

    private Outcome notify(final JsonNode args) {
        final String text = args.path("text").asString("");
        if (text.isBlank()) {
            return Outcome.fail("text is required");
        }
        final Notice.Level level = switch (args.path("level").asString("info").toLowerCase(Locale.ROOT)) {
            case "warn", "warning" -> Notice.Level.WARN;
            case "error" -> Notice.Level.ERROR;
            default -> Notice.Level.INFO;
        };
        sink.dispatch(new Intent.Notify(level, text, true));
        return Outcome.ok("notified");
    }

    String stateJson() {
        final AppState s = state.get();
        final ObjectNode root = Json.object();
        final ArrayNode panels = root.putArray("panels");
        for (final PanelState p : s.panels()) {
            final ObjectNode n = panels.addObject();
            n.put("id", p.id().value());
            n.put("title", p.title());
            n.put("connection", p.connection());
            n.put("session", p.session());
            n.put("focused", p.id().equals(s.focused()));
            n.put("side", p.side());
            n.put("preview", p.preview());
            s.runOf(p.id()).ifPresent(r -> {
                final ObjectNode run = n.putObject("lastRun");
                run.put("sql", clip(r.sql(), 500));
                run.put("status", r.status().name());
                run.put("rows", r.rowCount());
                final ResultRegistry registry = results;
                if (registry != null && registry.get(r.requestId()) != null) {
                    run.put("result", RESULT_PREFIX + r.requestId());
                }
                if (!r.error().isEmpty()) {
                    run.put("error", r.error());
                }
            });
        }
        final ArrayNode conns = root.putArray("connections");
        for (final ConnectionState c : s.connections()) {
            final ObjectNode n = conns.addObject();
            n.put("name", c.name());
            n.put("target", c.spec().label());
            n.put("status", c.status().name());
            n.put("prod", c.spec().prod());
        }
        final ArrayNode sessions = root.putArray("sessions");
        for (final SessionState x : s.sessions()) {
            final ObjectNode n = sessions.addObject();
            n.put("name", x.name());
            n.put("status", x.status().name());
            n.put("workDir", x.spec().workDir());
            n.put("busy", x.isBusy());
            if (x.isWaiting()) {
                n.put("waitingOn", x.waitingFor());
            }
            n.put("model", x.spec().model());
            n.put("effort", x.spec().effort());
            n.put("createdBy", x.spec().createdBy());
        }
        final ArrayNode closed = root.putArray("closedPanels");
        for (final PanelState p : s.closed()) {
            closed.addObject().put("id", p.id().value()).put("title", p.title()).put("session", p.session());
        }
        final ArrayNode approvals = root.putArray("approvals");
        for (final Approval a : s.approvals()) {
            final ObjectNode n = approvals.addObject();
            n.put("id", a.id());
            n.put("session", a.session());
            n.put("kind", a.kind().name().toLowerCase(Locale.ROOT));
            n.put("tool", a.toolName());
            n.put("summary", clip(a.summary(), 300));
        }
        final ArrayNode folders = root.putArray("folders");
        s.folders().forEach(f -> folders.addObject().put("name", f.name()).put("path", f.path()));
        final ArrayNode views = root.putArray("views");
        for (final ViewState v : s.views()) {
            final ObjectNode n = views.addObject();
            n.put("id", v.id());
            n.put("title", v.title());
            n.put("type", v.spec().type());
            n.put("placement", v.placement().name().toLowerCase(Locale.ROOT));
            n.put("pinned", v.pinned());
        }
        // the other comando instances on frontear (record 124)
        final ObjectNode instances = root.putObject("instances");
        instances.put("connected", s.instances().connected());
        final ArrayNode others = instances.putArray("others");
        s.instances().others().forEach(o -> others.addObject().put("name", o.name()).put("instance", o.slug()).put("role", o.role())
                .put("version", o.version()).put("busy", o.busy()).put("denied", s.instances().denied().contains(o.slug()))
                .put("present", o.present()).put("host", o.host()));
        final ArrayNode servers = root.putArray("servers");
        for (final ServerSwitch x : actions.servers()) {
            servers.addObject().put("name", x.name().toLowerCase(Locale.ROOT)).put("running", x.isRunning()).put("status", x.status());
        }
        root.put("lowerTab", s.lowerTab().kind().name().toLowerCase(Locale.ROOT));
        try {
            return Json.pretty(root);
        } catch (final JsonException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The first line of a prompt one session sends another: the receiving session and the user both see who sent it.
     */
    static String fromLine(final String session) {
        return "[from session " + session + "]";
    }

    /**
     * Sends a prompt to another session through its panel, without asking: the sessions are trusted with each other
     * (record 44). The prompt, headed with the sender, is added to that panel as a block of its own and run there, so
     * the user sees what was sent, by whom, and what the session does with it; the audit log records it.
     */
    private Outcome sessionSend(final String session, final JsonNode args) {
        final String to = args.path("session").asString("").strip();
        final String text = args.path("text").asString("").strip();
        if (to.isEmpty() || text.isEmpty()) {
            return Outcome.fail("session and text are required");
        }
        final Intent.PromptSession prompt = new Intent.PromptSession(to, fromLine(session) + '\n' + text, session);
        final SentPrompt sent = sendSessionPrompt(state.get(), prompt, "session_send");
        return Outcome.ok("sent to " + to + " in panel " + sent.panel()
                + (sent.busy() ? "; it is busy, so the prompt waits for its turn" : "")
                + "; read what it does with session_read {\"session\": \"" + to + "\", \"after\": " + sent.cursor()
                + ", \"wait_seconds\": 300}");
    }

    private SentPrompt sendSessionPrompt(
            final AppState s,
            final Intent.PromptSession send,
            final String tool
    ) {
        final String session = send.from();
        final String to = send.session();
        if (to.equals(session)) {
            throw new IllegalArgumentException(
                    "session " + to + " is this session; " + tool + " prompts another session");
        }
        if (s.session(to).isEmpty()) {
            throw new IllegalArgumentException("no session '" + to + "'; sessions: " + sessionNames(s));
        }
        final SessionState target = s.session(to).orElseThrow();
        if (!target.status().isUsable() && target.stopped() && !s.creators(to).contains(session)) {
            // stopping a session is the circuit breaker for sessions that keep prompting each other: a session that did
            // not create it never starts it again (record 44); one closed because comando quit was not stopped
            throw new IllegalArgumentException("session " + to + " was stopped; "
                    + "only the user or its creator starts it again (record 44)");
        }
        // the prompt goes through the session's own panel, where the reducer puts it (PromptSession); a log panel takes no
        // text, so the user would not see the prompt there
        final Optional<PanelState> home = s.homePanel(to).filter(p -> !readOnly.test(p.id()));
        if (home.isEmpty()) {
            throw new IllegalArgumentException("session " + to + " has no open panel that takes text; "
                    + "the prompt goes through its panel so the user sees it: the user opens one for it first");
        }
        final PanelState panel = home.get();
        final String prompt = send.text();
        final ObjectNode input = Json.object();
        input.put("session", to);
        input.put("panel", panel.title());
        input.put("text", prompt);
        // PromptSession, not RunText: a prompt from another session goes through while the session's checkpoint
        // runs, and queues behind it (record 130); RunText from a locked session's panel is refused. The checkpoint
        // command itself is refused, and the user told: no checkpoint interrupts or follows another (2026-11-30)
        final Optional<String> checkpoint = Reducer.checkpointRefusal(s, send);
        if (checkpoint.isPresent()) {
            audit.record(session, "call", tool, input.toString(), "refused");
            sink.dispatch(new Intent.Notify(Notice.Level.WARN, checkpoint.get(), false));
            throw new IllegalArgumentException("refused: " + checkpoint.get());
        }
        audit.record(session, "call", tool, input.toString(), "sent");
        final Transcript transcript = transcripts.of(to);
        final int cursor = transcript.size();
        sink.dispatch(send);
        final boolean busy = s.session(to).map(x -> x.isBusy() || x.isCheckpointing()).orElse(false);
        return new SentPrompt(panel.title(), busy, transcript, cursor, prompt);
    }

    private Outcome slackReadThread(final String session, final JsonNode args) {
        final SlackThreadRead request = SlackThreadRead.from(args);
        final AppState s = state.get();
        final SessionState provider = s.session(request.provider()).orElse(null);
        if (provider == null || Engine.of(provider.spec().model()) != Engine.CLAUDE) {
            return Outcome.fail("choose a Claude session with the Slack connector [provider="
                    + request.provider() + ']');
        }
        if (provider.status() != Status.OPEN) {
            return Outcome.fail("wait for the Claude provider to be running [provider=" + request.provider() + ']');
        }
        final Intent.PromptSession.ProviderRun run =
                new Intent.PromptSession.ProviderRun(Engine.CLAUDE, provider.startedMillis());
        final Intent.PromptSession prompt = new Intent.PromptSession(
                request.provider(), fromLine(session) + '\n' + request.prompt(), session, Optional.of(run));
        final SentPrompt sent = sendSessionPrompt(s, prompt, "slack_read_thread");
        final Outcome out = request.await(sent.transcript(), sent.cursor(), sent.text(), () -> state.get()
                .session(request.provider())
                .filter(p -> p.startedMillis() == run.startedMillis() && p.status() == Status.OPEN
                        && Engine.of(p.spec().model()) == run.engine())
                .isPresent());
        final ObjectNode auditId = Json.object().put("request", request.id().toString());
        audit.record(session, "call", "slack_read_thread", auditId.toString(), out.error() ? out.text() : "completed");
        return out;
    }

    /**
     * Another session's transcript from a cursor on, after waiting, when asked, for that session to finish its turns.
     */
    private Outcome sessionRead(final JsonNode args) {
        final String of = args.path("session").asString("").strip();
        if (of.isEmpty()) {
            return Outcome.fail("session is required");
        }
        if (state.get().session(of).isEmpty()) {
            return Outcome.fail("no session '" + of + "'; sessions: " + sessionNames(state.get()));
        }
        final Transcript t = transcripts.of(of);
        final JsonNode cursor = args.path("after");
        final int after = cursor.canConvertToInt() ? Math.max(0, cursor.asInt(0)) : Math.max(0, t.size() - READ_TAIL);
        final int wait = Math.max(0, Math.min(args.path("wait_seconds").asInt(0), MAX_WAIT_SECONDS));
        final boolean settled = wait == 0 || Turns.awaitTurnEnd(state, of, t, after, Duration.ofSeconds(wait));
        final SessionState x = state.get().session(of).orElse(null);
        String status = x == null ? "removed" : x.isBusy() ? "busy" : x.isWaiting() ? "waiting on background work: " + x.waitingFor()
                : x.status().isUsable() ? "idle" : x.status().name().toLowerCase(Locale.ROOT);
        if (!settled) {
            status += ", still working after " + wait + " s";
        }
        final String assistant = x != null && Engine.of(x.spec().model()) == Engine.CODEX ? "Codex" : "Claude";
        return Outcome.ok(TranscriptText.read(of, status, assistant, t, after, MAX_RESULT_CHARS).text());
    }

    private Peers peers() {
        final Peers p = peers;
        if (p == null) {
            throw new IllegalArgumentException("this comando has no connection to other instances");
        }
        return p;
    }

    /**
     * {@code machines} (record 189): a view, or an action on this machine's pairings; listening on an address and
     * pairing open this machine to another, so each waits for the user's yes on a card.
     */
    private Outcome machines(final String session, final JsonNode args) {
        final String refusal = MachinesTools.refusal(args);
        if (!refusal.isEmpty()) {
            return Outcome.fail(refusal);
        }
        final MachinesPort port = machines;
        final String card = MachinesTools.card(port, args);
        if (!card.isEmpty()) {
            final ApprovalDecision d = ask(session, ApprovalKind.CONNECTION, "machines", args.toString(), card, "");
            audit.record(session, "approval", "machines", redacted(args), d.toString());
            if (d instanceof ApprovalDecision.Deny deny) {
                return Outcome.fail("The user denied it" + (deny.message().isBlank() ? "." : ": " + deny.message()));
            }
        }
        final Peers p = peers;
        return MachinesTools.run(port, p == null ? 0L : p.dropped(), args);
    }

    private static String sessionNames(final AppState s) {
        return String.join(", ", s.sessions().stream().map(SessionState::name).toList());
    }

    private Outcome runSql(final String session, final JsonNode args) {
        final String sql = args.path("sql").asString("").strip();
        if (sql.isEmpty()) {
            return Outcome.fail("sql is required");
        }
        final ConnectionSpec spec = connectionFor(session, args.path("connection").asString(""));
        final int maxRows = Math.max(1, Math.min(args.path("max_rows").asInt(MAX_SQL_ROWS), MAX_PAGE_ROWS));
        if (!SqlPolicy.isReadOnly(sql)) {
            if (spec.prod()) {
                return Outcome.fail("connection " + spec.name() + " is a production connection; comando refuses statements that are not read-only");
            }
            final ObjectNode input = Json.object();
            input.put("connection", spec.name());
            input.put("sql", sql);
            final ApprovalDecision d = ask(session, ApprovalKind.SQL_WRITE, "db_run_sql", input.toString(),
                    "Run on " + spec.name() + ": " + firstLine(sql), "");
            audit.record(session, "approval", "db_run_sql", sql, d.toString());
            if (d instanceof ApprovalDecision.Deny deny) {
                return Outcome.fail("The user denied the statement" + (deny.message().isBlank() ? "." : ": " + deny.message()));
            }
            // the user approved the target the card named: a connection repointed or removed meanwhile is not it
            final ConnectionSpec now = connectionFor(session, args.path("connection").asString(""));
            if (!now.equals(spec)) {
                return Outcome.fail("connection " + spec.name() + " changed while the card was open; nothing ran. Ask again.");
            }
        }
        QueryPort.Rows rows;
        final CompletableFuture<QueryPort.Rows> result = db.query(spec, sql, maxRows);
        // a schema change reloads the schema behind completion and an open explorer, as a panel's run does; a failed
        // block may have run its earlier statements
        final boolean ddl = Classifier.anyDdl(sql);
        try {
            rows = result.get(90, TimeUnit.SECONDS);
        } catch (final ExecutionException e) {
            if (ddl) {
                sink.dispatch(new Intent.SchemaChanged(spec.name()));
            }
            return Outcome.fail(e.getCause().getMessage());
        } catch (final TimeoutException e) {
            // withdrawn: a statement still queued behind the user's runs will not run after Claude was told it failed
            result.cancel(false);
            return Outcome.fail("no result within 90 s on " + spec.name() + "; a statement still queued behind the user's runs was withdrawn "
                    + "and will not run; one already running ends at its 60 s statement timeout");
        } catch (final InterruptedException e) {
            // comando is closing: a statement still queued must not run after the caller was told it failed
            result.cancel(false);
            Thread.currentThread().interrupt();
            return Outcome.fail("interrupted");
        }
        if (ddl) {
            sink.dispatch(new Intent.SchemaChanged(spec.name()));
        }
        if (args.path("show").asBoolean(false) && !rows.columns().isEmpty()) {
            sink.dispatch(new Intent.ShowView(session, args.path("title").asString(firstLine(sql)),
                    new ViewSpec.Table(rows.columns(), viewRows(rows)), Placement.LOWER));
        }
        return Outcome.ok(format(rows));
    }

    private Outcome describe(final String session, final JsonNode args) {
        final String table = args.path("table").asString("").strip();
        if (table.isEmpty()) {
            return Outcome.fail("table is required");
        }
        final ConnectionSpec spec = connectionFor(session, args.path("connection").asString(""));
        final CompletableFuture<QueryPort.Rows> result = db.describe(spec, table);
        try {
            return Outcome.ok(format(result.get(60, TimeUnit.SECONDS)));
        } catch (final ExecutionException e) {
            return Outcome.fail(e.getCause().getMessage());
        } catch (final TimeoutException e) {
            result.cancel(false);
            return Outcome.fail("no answer within 60 s");
        } catch (final InterruptedException e) {
            result.cancel(false);
            Thread.currentThread().interrupt();
            return Outcome.fail("interrupted");
        }
    }

    /**
     * Every panel's held result: its id, panel, connection, SQL, state, rows and columns with their types, as many as
     * fit in {@link #MAX_RESULT_CHARS}; {@code omitted} counts those left out.
     */
    String resultList() {
        final AppState s = state.get();
        final ResultRegistry registry = results;
        final ObjectNode root = Json.object();
        final ArrayNode list = root.putArray("results");
        int size = 0;
        int omitted = 0;
        for (final PanelState p : s.panels()) {
            final Optional<SqlRun> run = s.runOf(p.id());
            final ResultView view = run.isEmpty() || registry == null ? null : registry.get(run.get().requestId());
            if (view == null) {
                continue;
            }
            final ObjectNode n = resultEntry(p, run.get(), view);
            // an entry is kept whole or left out, so the answer stays valid JSON
            final int length = n.toString().length() + 1;
            if (omitted > 0 || size + length > MAX_RESULT_CHARS - 64) {
                omitted++;
                continue;
            }
            list.add(n);
            size += length;
        }
        root.put("omitted", omitted);
        return root.toString();
    }

    private ObjectNode resultEntry(final PanelState p, final SqlRun r, final ResultView view) {
        final ObjectNode n = Json.object();
        n.put("id", RESULT_PREFIX + r.requestId());
        n.put("panel", p.title());
        n.put("connection", r.connection());
        n.put("sql", clip(r.sql(), 500));
        n.put("status", r.status().name());
        n.put("rows", view.rowCount());
        n.put("truncated", r.truncated());
        // a wall-clock timestamp a reader compares with others, in UTC
        n.put("started", Instant.ofEpochMilli(r.startedMillis()).toString());
        final ArrayNode columns = n.putArray("columns");
        for (int c = 0; c < view.columnCount(); c++) {
            columns.addObject().put("name", view.columnName(c)).put("type", view.typeName(c));
        }
        return n;
    }

    /**
     * Rows {@code offset} on of a held result as COPY text, as {@code db_run_sql} returns them, at most {@code limit}
     * and {@link #MAX_RESULT_CHARS}; the closing line names the next offset. A row cut at the budget is not counted as
     * read, so the next page starts with it, unless it is the page's first: then it can never fit, and the next page
     * starts after it.
     */
    private Outcome resultRead(final JsonNode args) {
        final Held held = held(args);
        final int offset = Math.max(0, args.path("offset").asInt(0));
        final int limit = Math.max(1, Math.min(args.path("limit").asInt(MAX_SQL_ROWS), MAX_PAGE_ROWS));
        final int[] columns = columns(held.view(), args.path("columns"));
        // one read of the count: rows below it stay valid while the fetch appends more
        final int rows = held.view().rowCount();
        final List<String> names = new ArrayList<>(columns.length);
        for (final int c : columns) {
            names.add(held.view().columnName(c));
        }
        final String header = copyLine(names);
        if (header.length() >= MAX_RESULT_CHARS) {
            return Outcome.fail("the column names alone fill " + MAX_RESULT_CHARS / 1024 + " kB; pass columns");
        }
        final StringBuilder sb = new StringBuilder(header).append('\n');
        final Budget budget = appendRows(sb, ResultText.page(held.view(), rows, offset, limit, columns));
        final int read = budget.cut() ? Math.max(1, budget.appended() - 1) : budget.appended();
        final int end = offset + read;
        sb.append('(');
        if (budget.appended() == 0) {
            sb.append("no rows from offset ").append(offset).append(" of ").append(rows);
        } else {
            sb.append("rows ").append(offset).append('-').append(offset + budget.appended() - 1)
                    .append(" of ").append(rows);
        }
        if (held.run().status().isActive()) {
            sb.append(", still fetching");
        } else if (held.run().truncated()) {
            sb.append(", the fetch stopped at its row limit");
        }
        if (budget.cut()) {
            sb.append(", the last cut at ").append(MAX_RESULT_CHARS / 1024).append(" kB");
        }
        if (end < rows) {
            sb.append("; next offset ").append(end);
        }
        return Outcome.ok(sb.append(')').toString());
    }

    /** Per column of a held result: type, nulls, min, max and distinct values, as COPY text. */
    private Outcome resultStats(final JsonNode args) {
        final Held held = held(args);
        final int[] columns = columns(held.view(), args.path("columns"));
        if (!scans.tryAcquire()) {
            return Outcome.fail(MAX_SCANS + " result_stats scans are running; ask again when one has answered");
        }
        final ResultStats stats;
        try {
            stats = ResultStats.of(held.view(), held.view().rowCount(), columns,
                    System.nanoTime() + STATS_LIMIT.toNanos());
        } finally {
            scans.release();
        }
        return Outcome.ok(statsText(stats, held.run().status().isActive()));
    }

    /** {@code stats} as COPY text within {@link #MAX_RESULT_CHARS}, the closing line saying what the scan covered. */
    static String statsText(final ResultStats stats, final boolean fetching) {
        final StringBuilder sb = new StringBuilder();
        sb.append(copyLine(List.of("column", "type", "nulls", "min", "max", "distinct"))).append('\n');
        final List<List<String>> lines = new ArrayList<>(stats.columns().size());
        for (final ResultStats.Column c : stats.columns()) {
            final List<String> cells = new ArrayList<>(6);
            cells.add(c.name());
            cells.add(c.type());
            cells.add(Integer.toString(c.nulls()));
            cells.add(c.min());
            cells.add(c.max());
            cells.add(c.distinctCapped() ? "at least " + c.distinct() : Integer.toString(c.distinct()));
            lines.add(cells);
        }
        final Budget budget = appendRows(sb, lines);
        sb.append('(').append(stats.scanned()).append(" of ").append(stats.rowCount()).append(" rows scanned");
        if (stats.partial()) {
            sb.append(", stopped at ").append(STATS_LIMIT.toSeconds()).append(" s");
        }
        if (fetching) {
            sb.append(", still fetching");
        }
        final int whole = budget.cut() ? budget.appended() - 1 : budget.appended();
        if (whole < lines.size()) {
            sb.append("; ").append(lines.size() - whole).append(" columns cut or left out at ")
                    .append(MAX_RESULT_CHARS / 1024).append(" kB: pass columns");
        }
        return sb.append(')').toString();
    }

    /** What {@link #appendRows} wrote: the lines appended, and whether the last of them was cut. */
    private record Budget(int appended, boolean cut) {
    }

    /**
     * Appends {@code rows} to {@code sb} as COPY lines until {@link #MAX_RESULT_CHARS}: the budget holds for every
     * character, so a line that does not fit is cut, not passed whole, and the lines after it are left out.
     */
    private static Budget appendRows(final StringBuilder sb, final List<List<String>> rows) {
        int appended = 0;
        for (final List<String> row : rows) {
            final int room = MAX_RESULT_CHARS - sb.length();
            if (room <= 0) {
                return new Budget(appended, false);
            }
            final String line = copyLine(row);
            sb.append(copyClip(line, room)).append('\n');
            appended++;
            if (line.length() > room) {
                return new Budget(appended, true);
            }
        }
        return new Budget(appended, false);
    }

    /** A held result and the run that made it. */
    private record Held(SqlRun run, ResultView view) {
    }

    /** The result {@code args.result} names, {@code r} and a run id, or the id alone. */
    private Held held(final JsonNode args) {
        final String id = args.path("result").asString("").strip();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("result is required; result_list names the results held");
        }
        final long requestId;
        try {
            requestId = Long.parseLong(id.startsWith(RESULT_PREFIX) ? id.substring(RESULT_PREFIX.length()) : id);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("no result '" + id + "'; result_list names the results held", e);
        }
        final ResultRegistry registry = results;
        final Optional<SqlRun> run = state.get().run(requestId);
        final ResultView view = run.isEmpty() || registry == null ? null : registry.get(requestId);
        if (view == null) {
            throw new IllegalArgumentException("result " + RESULT_PREFIX + requestId + " is not held: a panel lets"
                    + " its result go when it runs again or closes; result_list names those held");
        }
        return new Held(run.get(), view);
    }

    /** The indexes of the columns {@code names} lists, in its order; every column when it is empty. */
    private static int[] columns(final ResultView view, final JsonNode names) {
        if (!names.isArray() || names.isEmpty()) {
            final int[] all = new int[view.columnCount()];
            for (int c = 0; c < all.length; c++) {
                all[c] = c;
            }
            return all;
        }
        final int[] picked = new int[names.size()];
        for (int i = 0; i < picked.length; i++) {
            final String name = names.get(i).asString("");
            int found = -1;
            for (int c = 0; c < view.columnCount() && found < 0; c++) {
                if (view.columnName(c).equals(name)) {
                    found = c;
                }
            }
            if (found < 0) {
                throw new IllegalArgumentException("no column '" + name + "'; columns: "
                        + String.join(", ", ResultText.columns(view)));
            }
            picked[i] = found;
        }
        return picked;
    }

    /**
     * The named connection; else that of the caller's panel: the focused one when it is the caller's, else its first,
     * else its closed one.
     */
    private ConnectionSpec connectionFor(final String session, final String name) {
        final AppState s = state.get();
        String chosen = name;
        if (chosen.isBlank()) {
            final Optional<PanelState> closed = s.closedPanelOfSession(session);
            if (s.panelsBoundToSession(session).isEmpty() && closed.isEmpty()) {
                throw new IllegalArgumentException("this session is bound to no panel; pass connection (one of: " + connectionNames(s) + ')');
            }
            // a closed panel keeps its bindings: its connection is still the session's
            chosen = s.panelsBoundToSession(session).isEmpty() ? closed.get().connection() : targetPanel(session, "").connection();
        }
        if (chosen.isBlank()) {
            throw new IllegalArgumentException("no connection given and the panel has none; connections: " + connectionNames(s));
        }
        final String finalName = chosen;
        final Optional<ConnectionState> c = s.connection(finalName);
        return c.map(ConnectionState::spec).orElseThrow(() -> new IllegalArgumentException("no connection '" + finalName
                + "'; connections: " + connectionNames(s)));
    }

    private static String connectionNames(final AppState s) {
        return String.join(", ", s.connections().stream().map(ConnectionState::name).toList());
    }

    /** The rows as a table view shows them: a SQL NULL stays a null cell, told apart from the text "null". */
    private static List<List<String>> viewRows(final QueryPort.Rows rows) {
        return rows.rows(); // ViewSpec.Table copies each row and keeps its null cells
    }

    /**
     * Rows as tab-separated text with a header, clipped to {@link #MAX_RESULT_CHARS}. Cells and names are in
     * PostgreSQL's COPY text form, so every value reads back unambiguously: SQL NULL is {@code \N}; a backslash,
     * tab, newline and carriage return in a value are {@code \\}, {@code \t}, {@code \n} and {@code \r}.
     */
    static String format(final QueryPort.Rows rows) {
        if (rows.columns().isEmpty()) {
            return rows.updateCount() >= 0 ? rows.updateCount() + " rows changed" : "done";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append(copyClip(copyLine(rows.columns()), MAX_RESULT_CHARS)).append('\n');
        final Budget budget = appendRows(sb, rows.rows());
        final int shown = budget.appended();
        sb.append('(').append(shown).append(shown == 1 ? " row" : " rows");
        if (budget.cut()) {
            sb.append(", the last cut at " + MAX_RESULT_CHARS / 1024 + " kB");
        }
        if (shown < rows.rows().size() || rows.truncated()) {
            sb.append(", more rows exist; refine the query or raise max_rows");
        }
        return sb.append(')').toString();
    }

    /** One line of COPY text: each cell escaped, SQL NULL as {@code \N}, cells joined by tabs. */
    static String copyLine(final List<String> cells) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append('\t');
            }
            final String cell = cells.get(i);
            if (cell == null) {
                sb.append("\\N");
                continue;
            }
            for (int k = 0; k < cell.length(); k++) {
                final char ch = cell.charAt(k);
                switch (ch) {
                    case '\\' -> sb.append("\\\\");
                    case '\t' -> sb.append("\\t");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    default -> sb.append(ch);
                }
            }
        }
        return sb.toString();
    }

    /**
     * {@code line} of COPY text cut to {@code max} as {@link #clip} cuts, never inside an escape: a cut that would leave
     * a lone backslash before the ellipsis drops it, as {@code \N} cut to {@code \…} would read as the text
     * {@code …}.
     */
    static String copyClip(final String line, final int max) {
        final String cut = clip(line, max);
        if (cut.length() == line.length()) {
            return cut;
        }
        String head = cut.substring(0, cut.length() - 1);
        int backslashes = 0;
        while (backslashes < head.length() && head.charAt(head.length() - 1 - backslashes) == '\\') {
            backslashes++;
        }
        if (backslashes % 2 == 1) {
            head = head.substring(0, head.length() - 1);
        }
        return head + cut.substring(cut.length() - 1);
    }

    private static String firstLine(final String s) {
        final int eol = s.indexOf('\n');
        return clip(eol < 0 ? s : s.substring(0, eol), 120);
    }

    static String clip(final String s, final int max) {
        if (s == null) {
            return "";
        }
        return Clip.keepStart(s, max);
    }

    /**
     * {@code node} as JSON text, every field whose name matches {@link #SECRET_KEY}, at any depth, holding
     * {@link #REDACTED}: the audit log is a plain file on disk, and Claude's arguments can carry a password
     * ({@code connection_save}). {@code node} itself is not changed.
     */
    static String redacted(final JsonNode node) {
        final JsonNode copy = node.deepCopy();
        blankSecrets(copy);
        return copy.toString();
    }

    private static void blankSecrets(final JsonNode node) {
        if (node instanceof final ObjectNode o) {
            for (final String key : List.copyOf(o.propertyNames())) {
                if (SECRET_KEY.matcher(key).find()) {
                    o.put(key, REDACTED);
                } else {
                    blankSecrets(o.get(key));
                }
            }
        } else if (node.isArray()) {
            node.forEach(McpTools::blankSecrets);
        }
    }

    /** For tests: approvals waiting for an answer. */
    @TestOnly
    Map<Long, CompletableFuture<ApprovalDecision>> pending() {
        return pending;
    }

    private record SentPrompt(String panel, boolean busy, Transcript transcript, int cursor, String text) {
    }
}
