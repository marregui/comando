package dev.marregui.comando.mcp;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.result.ResultStats;
import dev.marregui.comando.core.result.ResultText;
import dev.marregui.comando.core.result.ResultView;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.mcp.McpTools.Outcome;

/**
 * The result tools (record 145): {@code result_list}, {@code result_read} and {@code result_stats} over the rows the
 * panels' runs hold, each answer within {@link McpTools#MAX_RESULT_CHARS}.
 */
final class ResultTools {

    private final Supplier<AppState> state;
    /** The rows of the panels' runs; null until the application sets them. */
    private final Supplier<ResultRegistry> results;
    /** Permits for {@link McpTools#MAX_SCANS} scans; a call that finds none is refused, never queued. */
    private final Semaphore scans = new Semaphore(McpTools.MAX_SCANS);

    ResultTools(final Supplier<AppState> state, final Supplier<ResultRegistry> results) {
        this.state = state;
        this.results = results;
    }

    /** {@code stats} as COPY text within {@link McpTools#MAX_RESULT_CHARS}, the closing line saying what it covered. */
    static String statsText(final ResultStats stats, final boolean fetching) {
        final StringBuilder sb = new StringBuilder();
        sb.append(CopyText.copyLine(List.of("column", "type", "nulls", "min", "max", "distinct"))).append('\n');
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
        final CopyText.Budget budget = CopyText.appendRows(sb, lines);
        sb.append('(').append(stats.scanned()).append(" of ").append(stats.rowCount()).append(" rows scanned");
        if (stats.partial()) {
            sb.append(", stopped at ").append(McpTools.STATS_LIMIT.toSeconds()).append(" s");
        }
        if (fetching) {
            sb.append(", still fetching");
        }
        final int whole = budget.cut() ? budget.appended() - 1 : budget.appended();
        if (whole < lines.size()) {
            sb.append("; ").append(lines.size() - whole).append(" columns cut or left out at ")
                    .append(McpTools.MAX_RESULT_CHARS / 1024).append(" kB: pass columns");
        }
        return sb.append(')').toString();
    }

    /**
     * Every panel's held result: its id, panel, connection, SQL, state, rows and columns with their types, as many as
     * fit in {@link McpTools#MAX_RESULT_CHARS}; {@code omitted} counts those left out.
     */
    String resultList() {
        final AppState s = state.get();
        final ResultRegistry registry = results.get();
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
            if (omitted > 0 || size + length > McpTools.MAX_RESULT_CHARS - 64) {
                omitted++;
                continue;
            }
            list.add(n);
            size += length;
        }
        root.put("omitted", omitted);
        return root.toString();
    }

    /**
     * Rows {@code offset} on of a held result as COPY text, as {@code db_run_sql} returns them, at most {@code limit}
     * and {@link McpTools#MAX_RESULT_CHARS}; the closing line names the next offset. A row cut at the budget is not
     * counted as read, so the next page starts with it, unless it is the page's first: then it can never fit, and the
     * next page starts after it.
     */
    Outcome resultRead(final JsonNode args) {
        final Held held = held(args);
        final int offset = Math.max(0, args.path("offset").asInt(0));
        final int limit = Math.max(1, Math.min(args.path("limit").asInt(McpTools.MAX_SQL_ROWS),
                McpTools.MAX_PAGE_ROWS));
        final int[] columns = columns(held.view(), args.path("columns"));
        // one read of the count: rows below it stay valid while the fetch appends more
        final int rows = held.view().rowCount();
        final List<String> names = new ArrayList<>(columns.length);
        for (final int c : columns) {
            names.add(held.view().columnName(c));
        }
        final String header = CopyText.copyLine(names);
        if (header.length() >= McpTools.MAX_RESULT_CHARS) {
            return Outcome.fail("the column names alone fill " + McpTools.MAX_RESULT_CHARS / 1024
                    + " kB; pass columns");
        }
        final StringBuilder sb = new StringBuilder(header).append('\n');
        final CopyText.Budget budget = CopyText.appendRows(sb,
                ResultText.page(held.view(), rows, offset, limit, columns));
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
            sb.append(", the last cut at ").append(McpTools.MAX_RESULT_CHARS / 1024).append(" kB");
        }
        if (end < rows) {
            sb.append("; next offset ").append(end);
        }
        return Outcome.ok(sb.append(')').toString());
    }

    /** Per column of a held result: type, nulls, min, max and distinct values, as COPY text. */
    Outcome resultStats(final JsonNode args) {
        final Held held = held(args);
        final int[] columns = columns(held.view(), args.path("columns"));
        if (!scans.tryAcquire()) {
            return Outcome.fail(McpTools.MAX_SCANS
                    + " result_stats scans are running; ask again when one has answered");
        }
        final ResultStats stats;
        try {
            stats = ResultStats.of(held.view(), held.view().rowCount(), columns,
                    System.nanoTime() + McpTools.STATS_LIMIT.toNanos());
        } finally {
            scans.release();
        }
        return Outcome.ok(statsText(stats, held.run().status().isActive()));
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

    private static ObjectNode resultEntry(final PanelState p, final SqlRun r, final ResultView view) {
        final ObjectNode n = Json.object();
        n.put("id", McpTools.RESULT_PREFIX + r.requestId());
        n.put("panel", p.title());
        n.put("connection", r.connection());
        n.put("sql", McpTools.clip(r.sql(), 500));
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

    /** The result {@code args.result} names, {@code r} and a run id, or the id alone. */
    private Held held(final JsonNode args) {
        final String id = args.path("result").asString("").strip();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("result is required; result_list names the results held");
        }
        final long requestId;
        try {
            requestId = Long.parseLong(id.startsWith(McpTools.RESULT_PREFIX)
                    ? id.substring(McpTools.RESULT_PREFIX.length()) : id);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("no result '" + id + "'; result_list names the results held", e);
        }
        final ResultRegistry registry = results.get();
        final Optional<SqlRun> run = state.get().run(requestId);
        final ResultView view = run.isEmpty() || registry == null ? null : registry.get(requestId);
        if (view == null) {
            throw new IllegalArgumentException("result " + McpTools.RESULT_PREFIX + requestId + " is not held: a panel"
                    + " lets its result go when it runs again or closes; result_list names those held");
        }
        return new Held(run.get(), view);
    }

    /** A held result and the run that made it. */
    private record Held(SqlRun run, ResultView view) {
    }
}
