package dev.marregui.comando.mcp;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import dev.marregui.comando.core.dispatch.Classifier;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.mcp.McpTools.Outcome;

/**
 * The database tools: {@code db_run_sql} parks on its query's future, behind a card first when the statement is not
 * read-only, and {@code db_describe} on its table's description.
 */
final class SqlTools {

    private final IntentSink sink;
    private final Supplier<AppState> state;
    private final QueryPort db;
    private final AuditLog audit;
    private final ApprovalCards cards;

    SqlTools(
            final IntentSink sink,
            final Supplier<AppState> state,
            final QueryPort db,
            final AuditLog audit,
            final ApprovalCards cards
    ) {
        this.sink = sink;
        this.state = state;
        this.db = db;
        this.audit = audit;
        this.cards = cards;
    }

    Outcome runSql(final String session, final JsonNode args) {
        final String sql = args.path("sql").asString("").strip();
        if (sql.isEmpty()) {
            return Outcome.fail("sql is required");
        }
        final ConnectionSpec spec = connectionFor(session, args.path("connection").asString(""));
        final int maxRows = Math.max(1, Math.min(args.path("max_rows").asInt(McpTools.MAX_SQL_ROWS),
                McpTools.MAX_PAGE_ROWS));
        if (!SqlPolicy.isReadOnly(sql)) {
            if (spec.prod()) {
                return Outcome.fail("connection " + spec.name()
                        + " is a production connection; comando refuses statements that are not read-only");
            }
            final ObjectNode input = Json.object();
            input.put("connection", spec.name());
            input.put("sql", sql);
            final ApprovalDecision d = cards.ask(session, ApprovalKind.SQL_WRITE, "db_run_sql", input.toString(),
                    "Run on " + spec.name() + ": " + McpTools.firstLine(sql), "");
            audit.record(session, "approval", "db_run_sql", sql, d.toString());
            if (d instanceof ApprovalDecision.Deny deny) {
                return Outcome.fail("The user denied the statement"
                        + (deny.message().isBlank() ? "." : ": " + deny.message()));
            }
            // the user approved the target the card named: a connection repointed or removed meanwhile is not it
            final ConnectionSpec now = connectionFor(session, args.path("connection").asString(""));
            if (!now.equals(spec)) {
                return Outcome.fail("connection " + spec.name()
                        + " changed while the card was open; nothing ran. Ask again.");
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
            return Outcome.fail("no result within 90 s on " + spec.name()
                    + "; a statement still queued behind the user's runs was withdrawn "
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
            sink.dispatch(new Intent.ShowView(session, args.path("title").asString(McpTools.firstLine(sql)),
                    new ViewSpec.Table(rows.columns(), viewRows(rows)), Placement.LOWER));
        }
        return Outcome.ok(CopyText.format(rows));
    }

    Outcome describe(final String session, final JsonNode args) {
        final String table = args.path("table").asString("").strip();
        if (table.isEmpty()) {
            return Outcome.fail("table is required");
        }
        final ConnectionSpec spec = connectionFor(session, args.path("connection").asString(""));
        final CompletableFuture<QueryPort.Rows> result = db.describe(spec, table);
        try {
            return Outcome.ok(CopyText.format(result.get(60, TimeUnit.SECONDS)));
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

    private static String connectionNames(final AppState s) {
        return String.join(", ", s.connections().stream().map(ConnectionState::name).toList());
    }

    /** The rows as a table view shows them: a SQL NULL stays a null cell, told apart from the text "null". */
    private static List<List<String>> viewRows(final QueryPort.Rows rows) {
        return rows.rows(); // ViewSpec.Table copies each row and keeps its null cells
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
                throw new IllegalArgumentException("this session is bound to no panel; pass connection (one of: "
                        + connectionNames(s) + ')');
            }
            // a closed panel keeps its bindings: its connection is still the session's
            chosen = s.panelsBoundToSession(session).isEmpty() ? closed.get().connection()
                    : UiTools.targetPanel(state.get(), session, "").connection();
        }
        if (chosen.isBlank()) {
            throw new IllegalArgumentException("no connection given and the panel has none; connections: "
                    + connectionNames(s));
        }
        final String finalName = chosen;
        final Optional<ConnectionState> c = s.connection(finalName);
        return c.map(ConnectionState::spec).orElseThrow(() -> new IllegalArgumentException("no connection '"
                + finalName + "'; connections: " + connectionNames(s)));
    }
}
