package dev.marregui.comando.mcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.PagePort;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.port.ServerSwitch;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.port.WaitLog;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultStats;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.DayIndex;

/**
 * comando's MCP tools. A UI tool validates its input and sends an intent; it returns at once. The approval tool
 * parks the calling (virtual) thread on a future the user's answer completes, up to a deadline; a database call parks
 * on its query's future, behind a card first when the statement is not read-only.
 * <p>
 * This class routes each call to the collaborator that runs its tool family and records it in the audit log:
 * {@link ApprovalTools} with {@link ApprovalCards}, {@link UiTools}, {@link SqlTools}, {@link ResultTools},
 * {@link SessionTools} and {@link ActionTools}.
 */
public final class McpTools {

    static final String APPROVE = "approve";
    /** What the audit log says of a call comando allowed itself. */
    static final String SELF_ALLOWED = "Allow[self: session in bypass]";
    /** The rows a call returns when it names no limit: set with the tool's first version, no measurement recorded. */
    static final int MAX_SQL_ROWS = 200;
    /**
     * The most rows one call returns, {@code db_run_sql}'s {@code max_rows} and {@code result_read}'s {@code limit}:
     * set with the tool's first version, not measured; the {@link #MAX_RESULT_CHARS} budget cuts a page sooner.
     */
    static final int MAX_PAGE_ROWS = 10_000;
    /** The text one answer holds: set with the tools' first version, no measurement recorded. */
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
    /** The longest wait {@code session_read} grants (record 41); a peer's answer is given up after the same time. */
    static final int MAX_WAIT_SECONDS = 600;
    static final String REDACTED = "***";

    private static final System.Logger LOG = System.getLogger(McpTools.class.getName());
    /** A field whose name says it holds a credential; the audit log writes its value as {@link #REDACTED}. */
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)(password|secret|token|api[_-]?key)");

    private final AuditLog audit;
    private final ArrayNode definitions;
    /** The first tools' names, from {@code tools.json}; the registry's other actions are {@link ActionTools}'. */
    private final Set<String> builtIn;
    private final ActionTools actions;
    private final ApprovalCards cards;
    private final ApprovalTools approvals;
    private final UiTools ui;
    private final SqlTools sql;
    private final ResultTools resultTools;
    private final SessionTools sessions;

    /**
     * The rows of the panels' runs (record 145), written once by the application thread before the server starts and
     * read by the request threads; null until then.
     */
    private volatile ResultRegistry results;
    /**
     * Panels that take no text: a log follows its program and is never written. Written once by the application thread
     * before the server starts, read by the request threads.
     */
    private volatile Predicate<PanelId> readOnly = _ -> false;

    public McpTools(final IntentSink sink, final Supplier<AppState> state, final TranscriptRegistry transcripts,
                    final QueryPort db, final AuditLog audit, final Clock clock, final Duration approvalTimeout) {
        this.audit = audit;
        cards = new ApprovalCards(sink, clock, approvalTimeout);
        approvals = new ApprovalTools(sink, state, audit, cards);
        sql = new SqlTools(sink, state, db, audit, cards);
        resultTools = new ResultTools(state, () -> results);
        sessions = new SessionTools(sink, state, transcripts, audit, panel -> readOnly.test(panel));
        try (final var in = McpTools.class.getResourceAsStream("/mcp/tools.json")) {
            final ArrayNode first = (ArrayNode) Json.readTree(in);
            final Set<String> names = new LinkedHashSet<>();
            first.forEach(d -> names.add(d.path("name").asString("")));
            builtIn = Set.copyOf(names);
            actions = new ActionTools(sink, state,
                    (session, kind, tool, input, summary) -> cards.ask(session, kind, tool, input, summary, ""),
                    sql);
            definitions = first.deepCopy();
            definitions.addAll(actions.definitions(builtIn));
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the tool definitions", e);
        }
        ui = new UiTools(sink, state, panel -> readOnly.test(panel), () -> results, actions::servers);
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

    /** The rows of the panels' runs, which the result tools read (record 145); the application sets it once. */
    public void results(final ResultRegistry results) {
        this.results = results;
    }

    /** Where each card's wait is kept once it closes (record 110); the application sets it once. */
    public void waits(final WaitLog waits) {
        cards.waits(waits);
    }

    /** The kit's day index, regenerated before {@code ui_open_file} opens it; the application sets it once. */
    public void dayIndex(final DayIndex dayIndex) {
        ui.dayIndex(dayIndex);
    }

    /** Tells the tools which panels take no text (a log); the application calls it once, with the store's view. */
    public void readOnly(final Predicate<PanelId> readOnly) {
        this.readOnly = readOnly;
    }

    /** The first tools' names, from {@code tools.json}; every other action of the registry is {@link ActionTools}'. */
    Set<String> builtIn() {
        return builtIn;
    }

    ArrayNode definitions() {
        return definitions;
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
        return cards.call(callKey, () -> invoke(session, name, args));
    }

    /**
     * The client cancelled a call (an interrupt): a card it waits on is withdrawn and the call denied, so a
     * statement it asked to run cannot run after the turn that wanted it was stopped.
     */
    void cancelled(final McpServer.CallKey callKey) {
        cards.cancelled(callKey);
    }

    /** How long a card waited, as its denial says it: whole hours in h, else whole minutes in min, else in ms. */
    @TestOnly
    static String waited(final Duration d) {
        return ApprovalCards.waited(d);
    }

    /** Tells the tools which sessions still run; the server calls it once, with its view of the tickets. */
    void live(final Predicate<String> live) {
        cards.live(live);
    }

    /** A session's process ended: every card it still waits on is denied, and withdrawn by the request it answers. */
    void sessionEnded(final String session) {
        cards.sessionEnded(session);
    }

    void resolve(final Approval approval, final ApprovalDecision decision) {
        cards.resolve(approval, decision);
    }

    /** Denies every waiting card; used at shutdown so no call outlives the server. */
    void denyAll(final String reason) {
        cards.denyAll(reason);
    }

    /** The JSON Claude Code expects back from a permission-prompt tool. */
    String permissionResult(final String session, final String tool, final ObjectNode input,
                            final ApprovalDecision decision) {
        return approvals.permissionResult(session, tool, input, decision);
    }

    String stateJson() {
        return ui.stateJson();
    }

    /**
     * Every panel's held result: its id, panel, connection, SQL, state, rows and columns with their types, as many as
     * fit in {@link #MAX_RESULT_CHARS}; {@code omitted} counts those left out.
     */
    String resultList() {
        return resultTools.resultList();
    }

    /** {@code stats} as COPY text within {@link #MAX_RESULT_CHARS}, the closing line saying what the scan covered. */
    @TestOnly
    static String statsText(final ResultStats stats, final boolean fetching) {
        return ResultTools.statsText(stats, fetching);
    }

    /** Rows as COPY text with a header, clipped to {@link #MAX_RESULT_CHARS}: {@link CopyText#format}. */
    @TestOnly
    static String format(final QueryPort.Rows rows) {
        return CopyText.format(rows);
    }

    /** {@code line} of COPY text cut to {@code max}, never inside an escape: {@link CopyText#copyClip}. */
    @TestOnly
    static String copyClip(final String line, final int max) {
        return CopyText.copyClip(line, max);
    }

    static String firstLine(final String s) {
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
     * ({@code connection_save}). {@code node} itself is not changed. Only as much of a large node is copied and written
     * as the log keeps: the first {@link AuditLog#MAX_FIELD} characters are those of the whole node's text, and what is
     * left out lies past them.
     */
    static String redacted(final JsonNode node) {
        return new Redaction().copy(node).toString();
    }

    /** For tests: approvals waiting for an answer. */
    @TestOnly
    Map<Long, CompletableFuture<ApprovalDecision>> pending() {
        return cards.pending();
    }

    private Outcome invoke(final String session, final String name, final JsonNode args) {
        Outcome out;
        try {
            out = switch (name) {
                case APPROVE -> approvals.approve(session, args);
                case ApprovalKind.ASK_USER -> approvals.askUser(session, args);
                case "ui_show_table" -> ui.show(session, args.path("title").asString("table"),
                        ViewSpecs.table(args.path("columns"), args.path("rows")), args);
                case "ui_plot" -> ui.show(session, args.path("title").asString("plot"), ViewSpecs.plot(args), args);
                case "ui_show_view" -> ui.show(session, args.path("title").asString(args.path("type").asString("view")),
                        ViewSpecs.parse(args.path("type").asString(""), args.path("data")), args);
                case "ui_set_editor" -> ui.edit(session, args, EditMode.REPLACE);
                // neither lands inside the user's text: append at the end, insert after the block the user ran last
                case "ui_insert" -> ui.edit(session, args,
                        "insert".equals(args.path("mode").asString("append")) ? EditMode.INSERT : EditMode.APPEND);
                case "ui_open_file" -> ui.openFile(session, args);
                case "ui_notify" -> ui.notify(args);
                case "ui_get_state" -> Outcome.ok(stateJson());
                case "ui_set_layout" -> ui.layout(session, args);
                case "ui_close_view" -> ui.closeView(session, args);
                case "db_run_sql" -> sql.runSql(session, args);
                case "db_describe" -> sql.describe(session, args);
                case "result_list" -> Outcome.ok(resultList());
                case "result_read" -> resultTools.resultRead(args);
                case "result_stats" -> resultTools.resultStats(args);
                case "session_send" -> sessions.sessionSend(session, args);
                case "session_read" -> sessions.sessionRead(args);
                case "slack_read_thread" -> sessions.slackReadThread(session, args);
                default -> ActionTools.handles(name, builtIn)
                        ? actions.run(session, name, args)
                        : Outcome.fail("unknown tool " + name);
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

    /** A tool's outcome: text for Claude, and whether it is an error. */
    record Outcome(String text, boolean error) {
        static Outcome ok(final String text) {
            return new Outcome(text, false);
        }

        static Outcome fail(final String text) {
            return new Outcome(text == null || text.isBlank() ? "failed without a message" : text, true);
        }
    }

    /** One copy of a node without its secrets, which stops once its text is sure to pass {@link AuditLog#MAX_FIELD}. */
    private static final class Redaction {

        /** At least one more than the log keeps, so what is cut here is cut there too, with its mark. */
        private static final int KEPT = AuditLog.MAX_FIELD + 1;

        /** The characters copied so far, counted low: a value's quotes, escapes and commas are not in it. */
        private int copied;

        JsonNode copy(final JsonNode node) {
            if (node instanceof final ObjectNode o) {
                final ObjectNode out = Json.object();
                for (final Map.Entry<String, JsonNode> e : o.properties()) {
                    if (copied >= KEPT) {
                        break;
                    }
                    final String key = clip(e.getKey(), KEPT);
                    copied += key.length();
                    if (SECRET_KEY.matcher(e.getKey()).find()) {
                        out.put(key, REDACTED);
                    } else {
                        out.set(key, copy(e.getValue()));
                    }
                }
                return out;
            }
            if (node.isArray()) {
                final ArrayNode out = Json.array();
                for (final JsonNode child : node) {
                    if (copied >= KEPT) {
                        break;
                    }
                    copied++;
                    out.add(copy(child));
                }
                return out;
            }
            if (node.isString()) {
                final String text = node.asString("");
                copied += Math.min(text.length(), KEPT);
                return text.length() <= KEPT ? node : Json.array().add(clip(text, KEPT)).get(0);
            }
            return node;
        }
    }
}
