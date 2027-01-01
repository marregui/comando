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
 * read-only, and {@code db_describe} on its table's description. {@link #refusal} is the one policy for SQL an agent
 * sends, by these tools or into a panel.
 */
final class SqlTools {

    /** Keeps the tool's 90 s wait, allowing time beyond a backend's 60 s execution budget. */
    private static final int SQL_WAIT_SECONDS = 90;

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
        final Optional<String> refused = refusal(session, "db_run_sql", spec, sql,
                () -> Optional.of(connectionFor(session, args.path("connection").asString(""))));
        if (refused.isPresent()) {
            return Outcome.fail(refused.get());
        }
        QueryPort.Rows rows;
        final CompletableFuture<QueryPort.Rows> result = db.query(spec, sql, maxRows);
        // a schema change reloads the schema behind completion and an open explorer, as a panel's run does; a failed
        // block may have run its earlier statements
        final boolean ddl = Classifier.anyDdl(sql);
        try {
            try {
                rows = result.get(SQL_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (final TimeoutException _) {
                final String noResult = "no result within " + SQL_WAIT_SECONDS + " s on " + spec.name();
                if (result.cancel(false)) {
                    return Outcome.fail(noResult + "; the statement was withdrawn before execution");
                }
                if (!result.isDone()) {
                    refreshOnCompletion(result, spec, ddl);
                    return Outcome.fail(noResult
                            + "; cancellation requested, final outcome unknown. Check before retrying a write");
                }
                // The database finished as the wait expired. Read its answer without waiting again.
                rows = result.get();
            }
        } catch (final ExecutionException e) {
            if (ddl) {
                sink.dispatch(new Intent.SchemaChanged(spec.name()));
            }
            return Outcome.fail(e.getCause().getMessage());
        } catch (final InterruptedException _) {
            final boolean withdrawn = result.cancel(false);
            if (!withdrawn) {
                refreshOnCompletion(result, spec, ddl);
            }
            Thread.currentThread().interrupt();
            return Outcome.fail(withdrawn ? "interrupted; statement withdrawn before execution"
                    : "interrupted; final outcome unknown. Check before retrying a write");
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
        } catch (final TimeoutException _) {
            result.cancel(false);
            return Outcome.fail("no answer within 60 s");
        } catch (final InterruptedException _) {
            result.cancel(false);
            Thread.currentThread().interrupt();
            return Outcome.fail("interrupted");
        }
    }

    /**
     * Why {@code sql}, sent by {@code session} through {@code tool}, must not run on {@code spec}; empty when it may.
     * A read may at once; anything else never on a production connection, and elsewhere only after a card is answered
     * with an allow, for which this call waits: any other answer is a refusal.
     *
     * @param now the connection the SQL would reach, read again once the card is answered; empty when there is none
     */
    Optional<String> refusal(final String session, final String tool, final ConnectionSpec spec, final String sql,
                             final Supplier<Optional<ConnectionSpec>> now) {
        if (SqlPolicy.isReadOnly(sql)) {
            return Optional.empty();
        }
        if (spec.prod()) {
            return Optional.of("connection " + spec.name()
                    + " is a production connection; comando refuses statements that are not read-only");
        }
        final ObjectNode input = Json.object();
        input.put("connection", spec.name());
        input.put("sql", sql);
        final ApprovalDecision d = cards.ask(session, ApprovalKind.SQL_WRITE, tool, input.toString(),
                "Run on " + spec.name() + ": " + McpTools.firstLine(sql), "");
        audit.record(session, "approval", tool, sql, d.toString());
        final Optional<String> refused = switch (d) {
            case ApprovalDecision.Allow _ -> Optional.empty();
            case final ApprovalDecision.Deny deny -> Optional.of("The user denied the statement"
                    + (deny.message().isBlank() ? "." : ": " + deny.message()));
            // options chosen, as on a question's card: no word on whether the statement may run
            case final ApprovalDecision.Answer answer -> Optional.of("The card was answered without allowing the "
                    + "statement; nothing ran. The answer: " + answer.answers());
        };
        if (refused.isPresent()) {
            return refused;
        }
        // the user approved the target the card named: a connection repointed or removed meanwhile is not it
        if (!now.get().equals(Optional.of(spec))) {
            return Optional.of("connection " + spec.name()
                    + " changed while the card was open; nothing ran. Ask again.");
        }
        return Optional.empty();
    }

    private static String connectionNames(final AppState s) {
        return String.join(", ", s.connections().stream().map(ConnectionState::name).toList());
    }

    /** The rows as a table view shows them: a SQL NULL stays a null cell, told apart from the text "null". */
    private static List<List<String>> viewRows(final QueryPort.Rows rows) {
        return rows.rows(); // ViewSpec.Table copies each row and keeps its null cells
    }

    private void refreshOnCompletion(final CompletableFuture<QueryPort.Rows> result,
                                     final ConnectionSpec spec, final boolean ddl) {
        if (ddl) {
            result.whenComplete((_, _) -> sink.dispatch(new Intent.SchemaChanged(spec.name())));
        }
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
