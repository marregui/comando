package dev.marregui.comando.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.ServerSwitch;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.view.DayIndex;
import dev.marregui.comando.core.view.FileView;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.mcp.McpTools.Outcome;

/**
 * The {@code ui_*} tools: each validates its input against the window's state, sends an intent and returns at once;
 * {@code ui_get_state} answers with that state as JSON.
 */
final class UiTools {

    /** The largest page a panel opens: the panel's own limit for a file it edits (ui {@code OpenFiles}). */
    private static final long MAX_PAGE_PANEL_BYTES = 2L * 1024 * 1024;
    private final IntentSink sink;
    private final Supplier<AppState> state;
    /** Panels that take no text: a log follows its program and is never written. */
    private final Predicate<PanelId> readOnly;
    /** The rows of the panels' runs; null until the application sets them. */
    private final Supplier<ResultRegistry> results;
    private final Supplier<List<ServerSwitch>> servers;
    /**
     * The kit's day index, regenerated before it opens; written once by the application thread when it has resolved the
     * kit root, read by the request threads that open files, which open every file as it is before then.
     */
    private volatile DayIndex dayIndex = DayIndex.NONE;

    UiTools(
            final IntentSink sink,
            final Supplier<AppState> state,
            final Predicate<PanelId> readOnly,
            final Supplier<ResultRegistry> results,
            final Supplier<List<ServerSwitch>> servers
    ) {
        this.sink = sink;
        this.state = state;
        this.readOnly = readOnly;
        this.results = results;
        this.servers = servers;
    }

    /**
     * A named panel; else the focused one when it is bound to the caller; else the caller's first. A session
     * bound to no panel must name one, so it never writes into another session's panel by default.
     */
    static PanelState targetPanel(final AppState s, final String session, final String name) {
        if (!name.isBlank()) {
            return panelNamed(s, name).orElseThrow(() -> new IllegalArgumentException("no panel '" + name
                    + "'; panels: " + String.join(", ", s.panels().stream().map(PanelState::title).toList())));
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
                    ? "this session's panel " + closed.get().title() + " is closed; the user reopens it by opening the"
                    + " session in the sidebar, or pass panel (one of: " + panels + ')'
                    : "this session is bound to no panel; pass panel (one of: " + panels + ')');
        }
        return mine.getFirst();
    }

    void dayIndex(final DayIndex dayIndex) {
        this.dayIndex = dayIndex;
    }

    Outcome show(final String session, final String asked, final ViewSpec spec, final JsonNode args) {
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

    Outcome edit(final String session, final JsonNode args, final EditMode mode) {
        final JsonNode text = args.path("text");
        if (!text.isString()) {
            return Outcome.fail("text is required");
        }
        final PanelState panel = targetPanel(state.get(), session, args.path("panel").asString(""));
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
     * Shows a file where the user's click on a link shows it ({@link FileView}): a video in the lower panel, any other
     * file in the side pane.
     */
    Outcome openFile(final String session, final JsonNode args) {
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
        final StringBuilder asItIs = new StringBuilder();
        try {
            // the kit's newest day INDEX.md is a view of the task index, generated as it opens
            file = dayIndex.open(path, line, why -> {
                sink.dispatch(new Intent.Notify(Notice.Level.WARN, why, false));
                asItIs.append("; ").append(why);
            });
        } catch (final IOException e) {
            return Outcome.fail("cannot open " + path + ": " + e.getMessage() + asItIs);
        }
        sink.dispatch(new Intent.ShowView(session, file.title(), file.spec(), file.placement()));
        final String opened = file.binary()
                ? "opened " + path + ": a binary file, so the view says so instead of showing it"
                : "opened " + path + " (" + file.spec().type() + ")" + (line > 0 ? " at line " + line : "");
        return Outcome.ok(opened + asItIs);
    }

    /**
     * Focuses a panel, selects a lower tab, shows or hides panes and moves the split; every argument is
     * optional. Every argument is checked before anything changes, so a refused call changed nothing.
     */
    Outcome layout(final String session, final JsonNode args) {
        final AppState s = state.get();
        final String panel = args.path("panel").asString("");
        PanelState target = null;
        if (!panel.isEmpty()) {
            target = panelNamed(s, panel)
                    .orElseThrow(() -> new IllegalArgumentException("no panel with id or title '" + panel + "'"));
        }
        final String tab = args.path("lower_tab").asString("");
        LowerTab lower = null;
        if (!tab.isEmpty()) {
            lower = switch (tab.toLowerCase(Locale.ROOT)) {
                case "results" -> LowerTab.RESULTS;
                case "session" -> LowerTab.SESSION;
                case "approvals" -> LowerTab.APPROVALS;
                case "terminal" -> LowerTab.TERMINAL;
                default -> lowerView(s.views(), tab);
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
            return Outcome.fail("panel " + target.title()
                    + " is not bound to this session; a session may focus only its own panels");
        }
        sink.dispatch(new Intent.SessionLayout(session, target == null ? null : target.id(), lower,
                layout.changesNothing() ? null : layout));
        final StringBuilder done = new StringBuilder();
        if (target != null && s.focused().equals(target.id())) {
            done.append("panel ").append(target.title()).append(" already has the focus")
                    .append(lower != null ? "; selected lower tab " + tab : "").append("; ");
        } else if (target != null) {
            // the focus, and a tab with it, wait for a pause in the user's typing
            done.append("will focus panel ").append(target.title())
                    .append(lower != null ? " and select lower tab " + tab : "")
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
    Outcome closeView(final String session, final JsonNode args) {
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

    Outcome notify(final JsonNode args) {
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
                run.put("id", r.requestId());
                run.put("sql", McpTools.clip(r.sql(), 500));
                run.put("status", r.status().name());
                run.put("rows", r.rowCount());
                if (!r.from().isEmpty()) {
                    run.put("from", r.from());
                }
                if (!r.request().isEmpty()) {
                    run.put("request", r.request());
                }
                if (!r.earlier().isEmpty()) {
                    final ArrayNode earlier = run.putArray("earlier");
                    for (final SqlRun.Earlier e : r.earlier()) {
                        earlier.addObject().put("request", e.request()).put("status", e.status().name());
                    }
                }
                final ResultRegistry registry = results.get();
                if (registry != null && registry.get(r.requestId()) != null) {
                    run.put("result", McpTools.RESULT_PREFIX + r.requestId());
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
            n.put("summary", McpTools.clip(a.summary(), 300));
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
        final ArrayNode servers = root.putArray("servers");
        for (final ServerSwitch x : this.servers.get()) {
            servers.addObject().put("name", x.name().toLowerCase(Locale.ROOT)).put("running", x.isRunning())
                    .put("status", x.status());
        }
        root.put("lowerTab", s.lowerTab().kind().name().toLowerCase(Locale.ROOT));
        try {
            return Json.pretty(root);
        } catch (final JsonException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The panel with id {@code name}, or titled {@code name} in any case: every tool naming a panel looks it up so. */
    private static Optional<PanelState> panelNamed(final AppState s, final String name) {
        return s.panels().stream().filter(p -> p.id().value().equals(name) || p.title().equalsIgnoreCase(name))
                .findFirst();
    }

    /** The file's size in bytes; past the panel limit when it cannot be read, so the side pane reports why. */
    private static long sizeOf(final Path path) {
        try {
            return Files.size(path);
        } catch (final IOException _) {
            return Long.MAX_VALUE;
        }
    }

    /** A view id takes precedence over a title that happens to be the same number. */
    private static LowerTab lowerView(final List<ViewState> views, final String selector) {
        ViewState byTitle = null;
        for (final ViewState view : views) {
            if (Long.toString(view.id()).equals(selector)) {
                if (view.placement() != Placement.LOWER) {
                    throw new IllegalArgumentException("select a view in the lower panel [id=" + selector + "]");
                }
                return LowerTab.view(view.id());
            }
            if (byTitle == null && view.placement() == Placement.LOWER && view.title().equals(selector)) {
                byTitle = view;
            }
        }
        if (byTitle != null) {
            return LowerTab.view(byTitle.id());
        }
        throw new IllegalArgumentException("lower_tab is results, session, approvals, terminal, "
                + "or the id or title of a view in the lower panel; no view '" + selector + "'");
    }

    private static Layout.Toggle toggle(final JsonNode n) {
        return n.isBoolean() ? (n.asBoolean(false) ? Layout.Toggle.SHOW : Layout.Toggle.HIDE) : Layout.Toggle.KEEP;
    }
}
