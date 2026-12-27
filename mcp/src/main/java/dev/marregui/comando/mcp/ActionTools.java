package dev.marregui.comando.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import dev.marregui.comando.core.action.Action;
import dev.marregui.comando.core.action.Actions;
import dev.marregui.comando.core.dispatch.Classifier;
import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.PagePort;
import dev.marregui.comando.core.port.ServerSwitch;
import dev.marregui.comando.core.port.TerminalPort;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.view.Placement;

/**
 * The actions of the registry that are not among comando's first tools (record 121): their schemas, and performing them
 * for a caller. Two rules hold for every caller: an approval card is never answered from the creation family of the
 * session that raised it (itself, its creators, and every session it or any of them made, siblings too), only by the
 * user or an unrelated session, and a destructive action runs only for a caller the user granted it
 * in the data root's {@code agents.json}, or, on a session, for one of that session's creators. A stopped session is
 * started again only for its creators (record 44), by whichever action reaches it. A connection's production flag and
 * TLS mode are lowered only through a card the user allows, and a connection pointed elsewhere loses its stored
 * password (records 20, 23). Text reaches a panel's Terminal only through a card the user allows, unless the user
 * granted the caller {@link #TERMINAL} (record 148). SQL runs in a panel under the policy of {@code db_run_sql}
 * ({@link SqlTools#refusal}). Every act posts a notice naming the caller.
 * <p>
 * An action asks the reducer first whether it would refuse the intent ({@link Reducer#refusal}) and answers that
 * refusal; otherwise it answers {@code sent: <intent>}: the intent is applied in order, after what the window queued
 * before it, and a refusal that arises meanwhile (a checkpoint that began, a panel closed or moved off the connection
 * its SQL was judged for, a statement someone else started there) is a notice naming the caller, which the user reads
 * and the caller does not. The answer for SQL in a panel therefore names those conditions and a request id, which the
 * panel's {@code lastRun} in {@code ui_get_state} carries when that very SQL is its last run, and its
 * {@code earlier} list once a later run has replaced it.
 */
final class ActionTools {

    /**
     * The grant that lets a caller run destructive actions, in {@code agents.json}:
     * {@code {"grants": {"<caller>": ["destructive"]}}}.
     */
    static final String DESTRUCTIVE = "destructive";
    /**
     * The grant that lets a caller type into a panel's Terminal without a card, in {@code agents.json}:
     * {@code {"grants": {"<caller>": ["terminal"]}}} (record 148).
     */
    static final String TERMINAL = "terminal";
    /** The grants schema this version reads. Files without a version use the original schema. */
    private static final int AGENTS_FILE_VERSION = 1;
    /** The actions that post their notice before their intent: one that it did not run is then the later. */
    private static final Set<String> TOLD_FIRST = Set.of("panel_run", "panel_refresh");
    private static final System.Logger LOG = System.getLogger(ActionTools.class.getName());

    private final IntentSink sink;
    private final Supplier<AppState> state;
    private final Asker asker;
    private final SqlTools sql;
    private final TerminalTools terminals;
    private final PageTools pages = new PageTools();
    private final Map<String, Runner> runners;
    /** Written once by the application's thread through {@link #agentsFile(Path)}; read by every MCP request thread. */
    private volatile Path agentsFile;
    /** Written once by the application's thread, after requests may have begun; read by every MCP request thread. */
    private volatile List<ServerSwitch> servers = List.of();

    ActionTools(final IntentSink sink, final Supplier<AppState> state, final Asker asker, final SqlTools sql) {
        this.sink = sink;
        this.state = state;
        this.asker = asker;
        this.sql = sql;
        this.terminals = new TerminalTools(asker, caller -> granted(caller, TERMINAL));
        this.runners = runners();
    }

    /** Where the user's grants live; without one no caller holds a grant. */
    void agentsFile(final Path file) {
        this.agentsFile = file;
    }

    /** The servers {@code server_start} and {@code server_stop} reach; none until the application sets them. */
    void servers(final List<ServerSwitch> servers) {
        this.servers = List.copyOf(servers);
    }

    /** The panels' Terminals the terminal tools reach; until the application sets them, every one answers not ready. */
    void terminals(final TerminalPort port) {
        terminals.port(port);
    }

    /** The panels' HTML pages the page tools reach; until the application sets them, every one answers not ready. */
    void pages(final PagePort port) {
        pages.port(port);
    }

    List<ServerSwitch> servers() {
        return servers;
    }

    /** Whether {@code tool} is one of the actions this class performs. */
    static boolean handles(final String tool, final Set<String> builtIn) {
        return !builtIn.contains(tool) && Actions.byTool(tool).isPresent();
    }

    /**
     * The tool definitions of the actions not in {@code builtIn}, in the registry's order. An action of the registry
     * without a runner fails here, before any session is offered it.
     */
    ArrayNode definitions(final Set<String> builtIn) {
        final ArrayNode out = Json.array();
        for (final Action a : Actions.ALL) {
            if (builtIn.contains(a.tool())) {
                continue;
            }
            if (!runners.containsKey(a.tool())) {
                throw new IllegalStateException("an action has no runner [tool=" + a.tool() + ']');
            }
            final ObjectNode d = out.addObject();
            d.put("name", a.tool());
            d.put("description", a.description() + (a.kind() == Action.Kind.DESTRUCTIVE
                    ? " Destructive: runs only if the user granted this caller \"destructive\" in agents.json"
                    + (onSession(a) ? ", or this caller created the session." : ".") : ""));
            final ObjectNode schema = d.putObject("inputSchema");
            schema.put("type", "object");
            final ObjectNode props = schema.putObject("properties");
            final ArrayNode required = Json.array();
            for (final Action.Arg arg : a.args()) {
                final ObjectNode p = props.putObject(arg.name());
                switch (arg.type()) {
                    case STRING -> p.put("type", "string");
                    case INTEGER -> p.put("type", "integer");
                    case BOOLEAN -> p.put("type", "boolean");
                    case STRINGS -> p.put("type", "array").putObject("items").put("type", "string");
                    case OBJECT -> p.put("type", "object");
                }
                if (!arg.description().isEmpty()) {
                    p.put("description", arg.description());
                }
                if (!arg.choices().isEmpty()) {
                    arg.choices().forEach(p.putArray("enum")::add);
                }
                if (arg.required()) {
                    required.add(arg.name());
                }
            }
            if (!required.isEmpty()) {
                schema.set("required", required);
            }
        }
        return out;
    }

    /**
     * Performs action {@code tool} for {@code caller}; bad input is an {@link IllegalArgumentException} the caller
     * turns into a tool error.
     */
    McpTools.Outcome run(final String caller, final String tool, final JsonNode args) {
        final Action action = Actions.byTool(tool)
                .orElseThrow(() -> new IllegalArgumentException("unknown tool " + tool));
        checkArgs(action, args);
        final AppState s = state.get();
        if (action.kind() == Action.Kind.DESTRUCTIVE && !granted(caller, DESTRUCTIVE)
                && !created(caller, action, s, args)) {
            return McpTools.Outcome.fail(tool + " is destructive: the user has not granted " + caller
                    + " \"destructive\" (agents.json in comando's "
                    + "data root, {\"grants\": {\"" + caller + "\": [\"destructive\"]}})"
                    + (onSession(action) ? " and " + caller
                    + " did not create the session" : "") + (grantsReadable() ? "; ask the user to do it or to grant it"
                    : "; agents.json cannot be read, so it grants nothing: ask the user to repair it"));
        }
        final Runner runner = runners.get(tool);
        if (runner == null) {
            throw new IllegalArgumentException(tool + " has no runner yet");
        }
        final String done = runner.run(caller, s, args);
        if (action.kind() != Action.Kind.READ && !done.startsWith("refused") && !TOLD_FIRST.contains(tool)) {
            tell(caller, tool, done);
        }
        // a page of a Terminal's text may itself begin with "refused": a read fails only for its own refusals
        final boolean refused = "terminal_read".equals(tool) ? !TerminalTools.isPage(done) : done.startsWith("refused");
        return refused ? McpTools.Outcome.fail(done) : McpTools.Outcome.ok(done);
    }

    /**
     * Refuses a call whose arguments break the published schema before anything reads them: a required argument absent
     * (or null), a value outside its choices, an integer that is none. An absent argument would otherwise read as
     * {@code ""} or {@code 0}, and move a tab to the front, unbind a panel or cancel run 0 for a call that named none.
     * An empty string given on purpose stays a value: "empty unbinds".
     */
    static void checkArgs(final Action action, final JsonNode args) {
        for (final Action.Arg arg : action.args()) {
            final JsonNode v = args == null ? null : args.get(arg.name());
            if (v == null || v.isNull()) {
                if (arg.required()) {
                    throw new IllegalArgumentException(action.tool() + " needs \"" + arg.name() + "\""
                            + (arg.description().isEmpty() ? "" : ": " + arg.description())
                            + (arg.choices().isEmpty() ? "" : "; one of " + arg.choices()));
                }
                continue;
            }
            if (arg.type() == Action.Type.STRING && !arg.choices().isEmpty()
                    && !arg.choices().contains(v.asString("").strip())) {
                throw new IllegalArgumentException(action.tool() + ": \"" + arg.name() + "\" is " + v + "; one of "
                        + arg.choices());
            }
            if (arg.type() == Action.Type.INTEGER && !v.isIntegralNumber()
                    && !(v.isString() && v.asString("").strip().matches("-?\\d{1,18}"))) {
                throw new IllegalArgumentException(action.tool() + ": \"" + arg.name() + "\" is " + v + "; an integer");
            }
        }
    }

    static PanelState panel(final AppState s, final JsonNode args, final boolean orClosed) {
        final String key = text(args, "panel");
        final Stream<PanelState> all = orClosed ? Stream.concat(s.panels().stream(), s.closed().stream())
                : s.panels().stream();
        return all.filter(p -> p.id().value().equals(key) || p.title().equalsIgnoreCase(key)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no " + (orClosed ? "" : "open ") + "panel '" + key
                        + "'; panels: " + s.panels().stream().map(PanelState::title).toList()
                        + (orClosed && !s.closed().isEmpty()
                                ? ", closed: " + s.closed().stream().map(PanelState::title).toList() : "")));
    }

    /**
     * Whether {@code agents.json} grants {@code caller} the grant {@code what}; an unreadable file grants nothing, and
     * is logged.
     */
    boolean granted(final String caller, final String what) {
        final Path file = agentsFile;
        if (file == null || !Files.isRegularFile(file)) {
            return false;
        }
        try {
            final JsonNode root = Json.readTree(Mapped.text(file));
            // a file of a later version grants nothing this comando could misread (record 133)
            if (root.path("version").asInt(1) > AGENTS_FILE_VERSION) {
                return false;
            }
            final JsonNode grants = root.path("grants").path(caller);
            for (final JsonNode g : grants) {
                if (what.equals(g.asString(""))) {
                    return true;
                }
            }
            return false;
        } catch (final IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read the grants, so none holds [path=" + file + ", caller="
                    + caller + ", grant=" + what + ']', e);
            return false;
        }
    }

    /** Whether the action works on one session, named by its {@code session} argument. */
    private static boolean onSession(final Action a) {
        return a.area().equals("session") && a.args().stream().anyMatch(x -> x.name().equals("session"));
    }

    /**
     * Whether {@code caller} created, directly or through others, the session a session action names: the creator of a
     * session may clear or remove it without a grant, as it may start it again (record 44).
     */
    private static boolean created(final String caller, final Action a, final AppState s, final JsonNode args) {
        final String name = args.path("session").asString("").strip();
        return onSession(a) && !name.isEmpty() && s.session(name).isPresent() && s.creators(name).contains(caller);
    }

    /** The spec a {@code connection_save} asks for: its fields, and {@code old}'s for what it does not name. */
    private static ConnectionSpec connectionSpec(final JsonNode args, final Optional<ConnectionSpec> old) {
        final String host = args.has("host") || old.isEmpty() ? text(args, "host") : old.get().host();
        final int port = args.has("port") ? args.path("port").asInt(ConnectionSpec.DEFAULT_PORT)
                : old.map(ConnectionSpec::port).orElse(ConnectionSpec.DEFAULT_PORT);
        final String database = args.has("database") || old.isEmpty() ? text(args, "database") : old.get().database();
        final String user = args.has("user") ? args.path("user").asString("").strip()
                : old.map(ConnectionSpec::user).orElse("");
        final boolean production = args.has("production") ? args.path("production").asBoolean(false)
                : old.map(ConnectionSpec::prod).orElse(false);
        final String ssl = args.has("ssl_mode") ? args.path("ssl_mode").asString("").strip()
                : old.map(ConnectionSpec::sslMode).orElse("");
        final ConnectionSpec asked = new ConnectionSpec(name(args, "name"), host, port, database, user, "", production,
                ssl);
        // the stored password stays only with the target it was stored for
        final String password = args.has("password") ? args.path("password").asString("")
                : old.filter(asked::sameTarget).map(ConnectionSpec::password).orElse("");
        return asked.withPassword(password);
    }

    private static boolean titled(final AppState s, final String title) {
        return Stream.concat(s.panels().stream(), s.closed().stream()).anyMatch(p -> p.title().equalsIgnoreCase(title));
    }

    private static SessionState session(final AppState s, final JsonNode args) {
        final String name = text(args, "session");
        return s.session(name)
                .orElseThrow(() -> new IllegalArgumentException("no session '" + name + "'; sessions: " + names(s)));
    }

    private static ConnectionState connection(final AppState s, final JsonNode args) {
        final String name = text(args, "name");
        return s.connection(name)
                .orElseThrow(() -> new IllegalArgumentException("no connection '" + name + "'; connections: "
                + s.connections().stream().map(ConnectionState::name).toList()));
    }

    /** The connection an open panel is bound to; empty when the panel is closed or its connection unknown. */
    private static Optional<ConnectionSpec> connectionOf(final AppState s, final PanelId panel) {
        return s.panel(panel).flatMap(p -> s.connection(p.connection())).map(ConnectionState::spec);
    }

    private static ViewState view(final AppState s, final JsonNode args) {
        final long id = args.path("id").asLong(-1);
        return s.views().stream().filter(v -> v.id() == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no view " + id + "; views: "
                        + s.views().stream().map(v -> v.id() + " " + v.title()).toList()));
    }

    private static Placement placement(final JsonNode args) {
        return "side".equals(text(args, "placement")) ? Placement.SIDE : Placement.LOWER;
    }

    private static Target target(final JsonNode args) {
        return switch (args.path("target").asString("").strip().toLowerCase(Locale.ROOT)) {
            case "sql" -> Target.SQL;
            case "claude" -> Target.CLAUDE;
            default -> Target.AUTO;
        };
    }

    private static String command(final JsonNode args) {
        final String c = text(args, "command");
        if (!c.startsWith("/")) {
            throw new IllegalArgumentException("a command starts with a slash: /compact, /clear, …");
        }
        return c;
    }

    private static String dir(final JsonNode args) {
        final String d = HomeDir.expand(text(args, "work_dir"));
        if (!Files.isDirectory(Path.of(d))) {
            throw new IllegalArgumentException("work_dir " + d + " is not a folder");
        }
        return Path.of(d).toAbsolutePath().normalize().toString();
    }

    /** A session's or connection's name; the spec's constructor checks its form, and its error reaches the caller. */
    private static String name(final JsonNode args, final String field) {
        return text(args, field);
    }

    private static String text(final JsonNode args, final String field) {
        final String t = args.path(field).asString("").strip();
        if (t.isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return t;
    }

    private static List<String> strings(final JsonNode args, final String field) {
        final JsonNode a = args.path(field);
        if (!a.isArray()) {
            throw new IllegalArgumentException(field + " is a list of strings");
        }
        final List<String> out = new ArrayList<>();
        a.forEach(x -> out.add(x.asString("").strip()));
        return out;
    }

    private static String names(final AppState s) {
        return s.sessions().stream().map(SessionState::name).toList().toString();
    }

    /** What performs each action, by its tool. */
    private Map<String, Runner> runners() {
        final Map<String, Runner> all = new HashMap<>();
        all.put("session_new", (caller, s, args) -> sessionNew(caller, s, args));
        all.put("session_edit", (caller, s, args) -> sessionEdit(caller, s, args));
        all.put("session_open", (_, s, args) ->
                send(new Intent.OpenSession(session(s, args).name(), s.focused(), PanelId.random())));
        all.put("session_start", (caller, s, args) ->
                startable(caller, s, session(s, args), "start", new Intent.StartSession(session(s, args).name())));
        all.put("session_fresh", (caller, s, args) ->
                startable(caller, s, session(s, args), "start fresh", new Intent.StartFresh(session(s, args).name(),
                        caller)));
        all.put("session_stop", (_, s, args) -> send(new Intent.StopSession(session(s, args).name())));
        all.put("session_interrupt", (_, s, args) -> send(new Intent.InterruptSession(session(s, args).name())));
        all.put("session_checkpoint", (caller, s, args) ->
                send(new Intent.Checkpoint(session(s, args).name(), caller)));
        all.put("session_command", (caller, s, args) ->
                send(new Intent.SessionCommand(session(s, args).name(), command(args), caller)));
        all.put("session_model", (caller, s, args) ->
                send(new Intent.SetSessionModel(session(s, args).name(), args.path("model").asString("").strip(),
                        caller)));
        all.put("session_effort", (caller, s, args) ->
                send(new Intent.SetSessionEffort(session(s, args).name(), args.path("effort").asString("").strip(),
                        caller)));
        all.put("session_eta", (_, s, args) ->
                send(new Intent.SessionEta(session(s, args).name(), args.path("step").asString("").strip(),
                        args.path("step_minutes").asInt(0), args.path("goal").asString("").strip(),
                        args.path("goal_minutes").asInt(0), args.path("box_minutes").asInt(0),
                        args.path("box_given_utc").asString("").strip(), args.path("percent").asInt(-1))));
        all.put("session_order", (_, _, args) -> send(new Intent.OrderSessions(strings(args, "names"))));
        all.put("session_import", (caller, _, args) ->
                send(new Intent.ImportSessions(List.of(SessionSpec.imported(name(args, "name"), dir(args),
                        text(args, "conversation")).withCreatedBy(caller)))));
        all.put("session_clear", (caller, s, args) ->
                send(new Intent.ClearTranscript(session(s, args).name(), caller)));
        all.put("session_remove", (caller, s, args) -> send(new Intent.RemoveSession(session(s, args).name(), caller)));
        all.put("session_subagent", (_, s, args) ->
                send(new Intent.OpenSubagent(session(s, args).name(), text(args, "tool_use_id"))));
        all.put("panel_add", (_, s, args) -> panelAdd(s, args));
        all.put("panel_close", (_, s, args) -> send(new Intent.ClosePanel(panel(s, args, false).id())));
        all.put("panel_reopen", (_, s, args) -> send(new Intent.ReopenPanel(panel(s, args, true).id())));
        all.put("panel_remove", (caller, s, args) -> send(new Intent.RemovePanel(panel(s, args, true).id(), caller)));
        all.put("panel_rename", (_, s, args) ->
                send(new Intent.RenamePanel(panel(s, args, false).id(), text(args, "title"))));
        all.put("panel_move", (_, s, args) ->
                send(new Intent.MovePanel(panel(s, args, false).id(), args.path("index").asInt(0))));
        all.put("panel_place", (_, s, args) ->
                send(new Intent.PlacePanel(panel(s, args, false).id(), args.path("side").asBoolean(true))));
        all.put("panel_pin", (_, s, args) -> send(new Intent.PinPanel(panel(s, args, false).id())));
        all.put("panel_focus", (_, s, args) -> send(new Intent.FocusPanel(panel(s, args, false).id())));
        all.put("panel_bind_session", (_, s, args) ->
                send(new Intent.BindSession(panel(s, args, false).id(), args.path("session").asString("").strip())));
        all.put("panel_bind_connection", (_, s, args) ->
                send(new Intent.BindConnection(panel(s, args, false).id(),
                        args.path("connection").asString("").strip())));
        all.put("panel_run", (caller, s, args) -> panelRun(caller, s, args));
        all.put("panel_cancel", (_, s, args) -> send(new Intent.CancelRun(panel(s, args, false).id())));
        all.put("panel_refresh", (caller, s, args) -> {
            final PanelId panel = panel(s, args, false).id();
            final String again = text(args, "sql");
            return sendSql(caller, "panel_refresh", s, panel, again,
                    (judged, request) -> new Intent.RefreshSql(panel, again, caller, Optional.of(judged),
                            request));
        });
        all.put("approval_answer", (caller, s, args) -> approvalAnswer(caller, s, args));
        all.put("connection_save", (caller, s, args) -> connectionSave(caller, s, args));
        all.put("connection_test", (_, s, args) -> send(new Intent.TestConnection(connection(s, args).spec())));
        all.put("connection_open", (_, s, args) -> send(new Intent.OpenConnection(connection(s, args).name())));
        all.put("connection_close", (_, s, args) -> send(new Intent.CloseConnection(connection(s, args).name())));
        all.put("connection_schema", (_, s, args) -> send(new Intent.ExploreSchema(connection(s, args).name())));
        all.put("connection_remove", (_, s, args) -> send(new Intent.RemoveConnection(connection(s, args).name())));
        all.put("view_pin", (_, s, args) ->
                send(new Intent.PinView(view(s, args).id(), args.path("pinned").asBoolean(true))));
        all.put("view_place", (_, s, args) -> send(new Intent.PlaceView(view(s, args).id(), placement(args))));
        all.put("view_close", (_, s, args) -> viewClose(s, args));
        all.put("notice_dismiss", (_, _, _) -> send(new Intent.DismissNotice()));
        all.put("gradle_run", (_, s, args) ->
                send(new Intent.RunGradle(panel(s, args, false).id(), text(args, "tasks"))));
        all.put("command_cancel", (_, _, args) -> send(new Intent.CancelCommand(args.path("run_id").asLong(0))));
        all.put("server_start", (_, _, args) -> server(args).want(true));
        all.put("server_stop", (_, _, args) -> server(args).want(false));
        all.put("folders_browse", (_, s, args) ->
                send(new Intent.BrowseFolders(args.has("names") ? strings(args, "names")
                        : s.folders().stream().map(f -> f.name()).toList())));
        all.put("terminal_list", (_, _, _) -> terminals.list());
        all.put("terminal_start", (_, s, args) -> terminals.start(s, args));
        all.put("terminal_send", (caller, s, args) -> terminals.send(caller, s, args));
        all.put("terminal_read", (_, s, args) -> terminals.read(s, args));
        all.put("terminal_interrupt", (_, s, args) -> terminals.interrupt(s, args));
        all.put("terminal_stop", (_, s, args) -> terminals.stop(s, args));
        all.put("page_list", (_, _, _) -> pages.list());
        all.put("page_snapshot", (_, s, args) -> pages.snapshot(s, args));
        all.put("page_read", (_, s, args) -> pages.read(s, args));
        return Map.copyOf(all);
    }

    private String sessionNew(final String caller, final AppState s, final JsonNode args) {
        final String name = name(args, "name");
        if (s.session(name).isPresent()) {
            throw new IllegalArgumentException("a session called " + name + " exists; sessions: " + names(s));
        }
        final SessionSpec spec = new SessionSpec(name, dir(args), args.path("model").asString("").strip(),
                args.path("effort").asString("").strip(),
                0.0, "", StartMode.NEW, args.has("checkpoint") ? args.path("checkpoint").asString("")
                : SessionSpec.DEFAULT_CHECKPOINT, "", caller);
        // a new session comes with its own panel (record 88), whose title no other panel may hold: refused as the
        // reducer would refuse it, so the answer never reports a session that is not made
        final Intent.SaveSession save = new Intent.SaveSession("", spec, caller);
        final Optional<String> refused = Reducer.refusal(s, save);
        if (refused.isPresent()) {
            return "refused: " + refused.get();
        }
        // the prompt goes to its panel, resolved when it is reduced
        sink.dispatch(save);
        final String prompt = args.path("prompt").asString("").strip();
        if (prompt.isEmpty()) {
            return "created session " + name + " in " + spec.workDir()
                    + ", open in its panel; start it with session_start or give it a prompt "
                    + "with session_send once started";
        }
        sink.dispatch(new Intent.PromptSession(name, "[from session " + caller + "]\n" + prompt, caller));
        return "created session " + name + " in " + spec.workDir()
                + " and started it with the prompt; read what it does with session_read "
                + "{\"session\": \"" + name + "\", \"wait_seconds\": 300}";
    }

    private String sessionEdit(final String caller, final AppState s, final JsonNode args) {
        final SessionSpec old = session(s, args).spec();
        final String name = args.has("new_name") ? name(args, "new_name") : old.name();
        final SessionSpec spec = new SessionSpec(name,
                args.has("work_dir") ? dir(args) : old.workDir(),
                args.has("model") ? args.path("model").asString("").strip() : old.model(),
                args.has("effort") ? args.path("effort").asString("").strip() : old.effort(),
                old.budgetUsd(), old.claudeSessionId(), old.startMode(),
                args.has("checkpoint") ? args.path("checkpoint").asString("") : old.checkpoint(), old.carried(),
                old.createdBy());
        return send(new Intent.SaveSession(old.name(), spec, caller));
    }

    private ServerSwitch server(final JsonNode args) {
        final String name = text(args, "server");
        return servers.stream().filter(x -> x.name().equalsIgnoreCase(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no server '" + name + "'; servers: "
                        + servers.stream().map(x -> x.name().toLowerCase(Locale.ROOT)).toList()));
    }

    /**
     * Record 44's circuit breaker, kept: a session someone stopped is started again by the user or by the session that
     * created it (directly or through others), never by an unrelated one. A session closed because comando quit, or
     * whose process ended on its own, was not stopped: any session starts it.
     */
    private String startable(final String caller, final AppState s, final SessionState target, final String what,
                             final Intent intent) {
        if (target.stopped() && !s.creators(target.name()).contains(caller)) {
            return "refused: " + caller + " did not create session " + target.name()
                    + "; only the user or its creator may " + what
                    + " it (record 44: stopping is the user's circuit breaker)";
        }
        return send(intent);
    }

    private String approvalAnswer(final String caller, final AppState s, final JsonNode args) {
        final long id = args.path("id").asLong(-1);
        final Approval card = s.approvals().stream().filter(a -> a.id() == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no approval card " + id + "; pending: "
                        + s.approvals().stream()
                        .map(a -> a.id() + " (" + a.session() + ", " + a.toolName() + ")").toList()));
        // anyone of the asker's creation family: itself, its creators, and every session it or any of them made,
        // siblings and cousins too; their work is one, so it would decide its own card (record 121, rule 1)
        final String relation = card.session().equals(caller) ? ", this caller"
                : s.creators(card.session()).contains(caller) ? ", which " + caller + " created"
                : s.creators(caller).contains(card.session()) ? ", which created " + caller
                : s.sameFamily(card.session(), caller) ? ", of " + caller + "'s creation family" : null;
        if (relation != null) {
            return "refused: card " + id + " was raised by " + card.session() + relation
                    + "; someone other than the asker decides (record 121, rule 1)";
        }
        if (card.kind() == ApprovalKind.CONNECTION) {
            // clearing production or lowering TLS guards the user's data against agents: no agent allows it
            return "refused: card " + id
                    + " weakens connection guards; only the user answers it, in the window (record 23)";
        }
        if (card.kind() == ApprovalKind.TERMINAL) {
            // what the card types runs with the user's rights: no agent allows it for another
            return "refused: card " + id + " types into a Terminal with the user's rights; only the user answers it, "
                    + "in the window (record 148)";
        }
        final ApprovalDecision decision = switch (args.path("decision").asString("").strip()) {
            case "allow" -> new ApprovalDecision.Allow(switch (args.path("scope").asString("once").strip()) {
                case "session" -> ApprovalDecision.Scope.SESSION;
                case "always" -> ApprovalDecision.Scope.ALWAYS;
                default -> ApprovalDecision.Scope.ONCE;
            });
            case "deny" -> new ApprovalDecision.Deny(args.path("message").asString("Denied by " + caller + "."));
            case "answer" -> {
                final Map<String, String> answers = new LinkedHashMap<>();
                args.path("answers").properties().forEach(e -> answers.put(e.getKey(), e.getValue().asString("")));
                if (answers.isEmpty()) {
                    throw new IllegalArgumentException("answer needs answers: {question text: chosen option label}");
                }
                yield new ApprovalDecision.Answer(answers);
            }
            default -> throw new IllegalArgumentException("decision is allow, deny or answer");
        };
        return send(new Intent.ApprovalAnswered(id, decision));
    }

    /**
     * Adds or changes a connection. A field the call does not name keeps its stored value. A change of host, port,
     * database or user drops the stored password, unless the call gives one: a password never follows a target the user
     * did not name with it (record 20). Clearing the production flag or weakening the TLS mode puts a card before the
     * user, and nothing changes until it is allowed: both guard the user's data against this very caller (record 23).
     */
    private String connectionSave(final String caller, final AppState s, final JsonNode args) {
        final String previous = args.path("previous_name").asString("").strip();
        final Optional<ConnectionState> found = previous.isEmpty() ? s.connection(name(args, "name"))
                : s.connection(previous);
        final ConnectionSpec spec = connectionSpec(args, found.map(ConnectionState::spec));
        final Intent.SaveConnection save = new Intent.SaveConnection(found.isPresent() ? found.get().name() : previous,
                spec, args.has("password"));
        if (found.isEmpty()) {
            return send(save);
        }
        final ConnectionSpec old = found.get().spec();
        final List<String> weakened = new ArrayList<>(2);
        if (old.prod() && !spec.prod()) {
            weakened.add("clears production, which refuses Claude's writes");
        }
        if (spec.weakerTls(old)) {
            weakened.add("lowers TLS from " + old.sslMode() + " to " + spec.sslMode());
        }
        if (weakened.isEmpty()) {
            return send(save);
        }
        final ObjectNode input = Json.object();
        input.put("connection", old.name());
        input.put("change", String.join("; ", weakened));
        input.put("host", spec.host());
        input.put("port", spec.port());
        input.put("database", spec.database());
        input.put("user", spec.user());
        input.put("production", spec.prod());
        input.put("ssl_mode", spec.sslMode());
        final ApprovalDecision d = asker.ask(caller, ApprovalKind.CONNECTION, "connection_save", input.toString(),
                old.name() + ": " + String.join("; ", weakened));
        if (!(d instanceof ApprovalDecision.Allow)) {
            return "refused: the user did not allow " + caller + " to change connection " + old.name() + " ("
                    + String.join("; ", weakened)
                    + "): " + (d instanceof ApprovalDecision.Deny n && !n.message().isBlank() ? n.message() : "denied");
        }
        // the connection may have changed while the card waited: the user's answer was about the one shown
        if (!state.get().connection(old.name()).map(c -> c.spec().equals(old)).orElse(false)) {
            return "refused: connection " + old.name() + " changed while the card waited; read it again and ask again";
        }
        return send(save);
    }

    private String panelAdd(final AppState s, final JsonNode args) {
        String title = args.path("title").asString("").strip();
        if (title.isEmpty()) {
            int n = 1;
            while (titled(s, "panel " + n)) {
                n++;
            }
            title = "panel " + n;
        } else if (titled(s, title)) {
            throw new IllegalArgumentException("a panel called " + title + " exists");
        }
        return send(new Intent.AddPanel(PanelId.random(), title, args.path("document").asBoolean(false)));
    }

    private String panelRun(final String caller, final AppState s, final JsonNode args) {
        final Intent.RunText run = new Intent.RunText(panel(s, args, false).id(), text(args, "text"), target(args),
                caller);
        final Classifier.Classification c = Classifier.classify(run.text(), run.target());
        // a prompt is no SQL, and a block of comments runs nothing: the reducer says so
        return c.target() != Target.SQL || Classifier.isCommentOnly(c.text())
                ? send(run, done -> tell(caller, "panel_run", done))
                : sendSql(caller, "panel_run", s, run.panel(), c.text(), (judged, request) ->
                        new Intent.RunText(run.panel(), run.text(), run.target(), caller, Optional.of(judged),
                                request));
    }

    /**
     * Sends the intent that runs {@code text} on the connection of {@code panel}, if the reducer would run it and the
     * SQL policy lets it.
     *
     * @param intent makes the intent for the connection judged and the request id the answer gives: it runs on that
     *               connection only, whatever is applied before it
     */
    private String sendSql(final String caller, final String tool, final AppState s, final PanelId panel,
                           final String text, final BiFunction<ConnectionSpec, String, Intent> intent) {
        final Optional<ConnectionSpec> spec = connectionOf(s, panel);
        if (spec.isEmpty()) {
            return "refused: the panel has no known connection; bind one with panel_bind_connection first";
        }
        final String request = UUID.randomUUID().toString();
        final Intent run = intent.apply(spec.get(), request);
        // asked before the policy, so no card is raised for a statement that would not run
        final Optional<String> refused = Reducer.refusal(s, run).or(() ->
                sql.refusal(caller, tool, spec.get(), text, () -> connectionOf(state.get(), panel)));
        if (refused.isPresent()) {
            return "refused: " + refused.get();
        }
        // read before the intent goes: after it, the last run may be this one
        final String last = state.get().runOf(panel).map(r -> "id " + r.requestId()).orElse("none");
        final String sent = send(run, done -> tell(caller, tool, done));
        return sent.startsWith("refused") ? sent : sent + "; request " + request
                + "; when its turn comes it runs only if the panel is still open on connection " + spec.get().name()
                + ", unchanged"
                + (run instanceof Intent.RefreshSql ? ", and its last statement is not another one or still running"
                        : ", and no statement someone else started is running there")
                + ". Read the outcome in the panel's lastRun in ui_get_state, now " + last
                + ": the same id means it has not run, not yet or not at all; a later id is this statement's run only "
                + "with its request there. A run that a later one replaced is in lastRun.earlier, which keeps the "
                + "panel's last " + SqlRun.EARLIER_KEPT + " replaced requests with the status each ended in: if it "
                + "is in neither, it has not run, unless " + SqlRun.EARLIER_KEPT
                + " are listed: an older one than those is no longer there";
    }

    private String viewClose(final AppState s, final JsonNode args) {
        final ViewState v = view(s, args);
        if (v.pinned()) {
            return "refused: view " + v.id() + " is pinned; unpin it with view_pin first";
        }
        return send(new Intent.CloseView(v.id()));
    }

    /**
     * Sends {@code intent} unless the reducer would refuse it on the latest state: the refusal is the answer. Otherwise
     * the intent is applied in order after what was queued before it; a refusal that arises meanwhile is a notice that
     * names the caller.
     */
    private String send(final Intent intent) {
        return send(intent, _ -> {
        });
    }

    /** As {@link #send(Intent)}; {@code before} is given the answer before the intent goes, unless it is refused. */
    private String send(final Intent intent, final Consumer<String> before) {
        final AppState s = state.get();
        final Optional<String> refused = Reducer.refusal(s, intent);
        if (refused.isPresent()) {
            Reducer.checkpointRefusal(s, intent)
                    .ifPresent(n -> sink.dispatch(new Intent.Notify(Notice.Level.WARN, n, false)));
            return "refused: " + refused.get();
        }
        final String done = "sent: " + intent.getClass().getSimpleName();
        before.accept(done);
        sink.dispatch(intent);
        return done;
    }

    /** Tells the user what {@code caller} did. */
    private void tell(final String caller, final String tool, final String done) {
        sink.dispatch(new Intent.Notify(Notice.Level.INFO, caller + ": " + tool.replace('_', ' ') + " — " + done,
                false, ""));
    }

    /** Whether {@code agents.json} is absent or is JSON: a broken one grants nothing, and the caller is told. */
    private boolean grantsReadable() {
        final Path file = agentsFile;
        if (file == null || !Files.isRegularFile(file)) {
            return true;
        }
        try {
            Json.readTree(Mapped.text(file));
            return true;
        } catch (final IOException | RuntimeException _) {
            return false; // logged by the look that refused the grant
        }
    }

    /**
     * Puts a card before the user for {@code session} and waits for the answer: {@link McpTools}' approval machinery.
     */
    @FunctionalInterface
    interface Asker {
        ApprovalDecision ask(String session, ApprovalKind kind, String tool, String inputJson, String summary);
    }

    /** Performs one action for {@code caller} on the state it was called in, and answers what it did. */
    @FunctionalInterface
    private interface Runner {
        String run(String caller, AppState s, JsonNode args);
    }
}
