package dev.marregui.comando.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.port.DatabasePort;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.QueryPort;
import dev.marregui.comando.core.result.ResultRegistry;
import dev.marregui.comando.core.schema.Schema;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * The database port: a lane per connection name while the connection is open or has work queued, a timer for
 * health checks and cancel escalation, and virtual threads for connection tests and cancels. Every method returns at
 * once; outcomes come back as intents, and Claude's queries as futures.
 */
public final class DbAdapter implements DatabasePort, QueryPort, AutoCloseable {


    /** Rows kept of a schema query, one a column; the rest are left out. A choice, not measured. */
    static final int MAX_SCHEMA_ROWS = 50_000;
    /**
     * QuestDB's own catalogue costs one statement per table on the connection's single lane, where the user's next
     * statement waits; above this many tables the schema comes from one information-schema query instead. A choice, not
     * measured; settled by the time a description takes on a user's server.
     */
    static final int MAX_CATALOGUE_TABLES = 50;
    static final String COLUMNS_SQL = "SELECT table_name, column_name, data_type FROM information_schema.columns "
            + "WHERE table_schema NOT IN ('pg_catalog', 'information_schema') ORDER BY table_name, ordinal_position";

    private static final System.Logger LOG = System.getLogger(DbAdapter.class.getName());
    /**
     * How long a server may take to answer a connection test after its login. A choice, not measured: longer than a
     * health check's bound, as the user waits for this answer and nothing else does.
     */
    private static final int TEST_SECONDS = 10;

    private final IntentSink sink;
    private final Requests requests;
    private final SchemaRegistry schemas;
    private final DbSettings settings;
    /** The spec each connect uses, from the one asked for; see the constructor that takes it. */
    private final UnaryOperator<ConnectionSpec> credentials;
    private final int maxCatalogueTables;
    private final ConcurrentHashMap<String, Lane> lanes = new ConcurrentHashMap<>();
    /** Each connection's count of closes and forgets, so a schema load can tell it was overtaken. */
    private final ConcurrentHashMap<String, AtomicLong> changes = new ConcurrentHashMap<>();
    /** The schema loads asked for so far, which numbers them in their order. */
    private final AtomicLong loads = new AtomicLong();
    private final ScheduledExecutorService timer;
    /** Connection tests: one blocking connect per gesture, named, interrupted and waited for at close. */
    private final Errands testers = new Errands("db");
    private final ExecutorService cancellers = Threads.perTask("db-cancel");
    /** Written by the thread that closes the adapter; read by every thread that asks for work, before it is queued. */
    private volatile boolean closed;

    public DbAdapter(final IntentSink sink, final ResultRegistry results, final DbSettings settings) {
        this(sink, results, new SchemaRegistry(), settings);
    }

    public DbAdapter(
            final IntentSink sink,
            final ResultRegistry results,
            final SchemaRegistry schemas,
            final DbSettings settings
    ) {
        this(sink, results, schemas, settings, UnaryOperator.identity());
    }

    /**
     * With {@code credentials}, which gives the spec each connect and connection test uses from the one asked for:
     * a password filled in for a server whose secret comando holds. It runs on the connecting thread, never the
     * EDT, and what it returns serves that connect only: the filled-in password is never kept or logged.
     */
    public DbAdapter(
            final IntentSink sink,
            final ResultRegistry results,
            final SchemaRegistry schemas,
            final DbSettings settings,
            final UnaryOperator<ConnectionSpec> credentials
    ) {
        this(sink, results, schemas, settings, credentials, MAX_CATALOGUE_TABLES);
    }

    @TestOnly
    DbAdapter(
            final IntentSink sink,
            final ResultRegistry results,
            final SchemaRegistry schemas,
            final DbSettings settings,
            final int maxCatalogueTables
    ) {
        this(sink, results, schemas, settings, UnaryOperator.identity(), maxCatalogueTables);
    }

    private DbAdapter(
            final IntentSink sink,
            final ResultRegistry results,
            final SchemaRegistry schemas,
            final DbSettings settings,
            final UnaryOperator<ConnectionSpec> credentials,
            final int maxCatalogueTables
    ) {
        this.sink = sink;
        this.requests = new Requests(results);
        this.schemas = schemas;
        this.settings = settings;
        this.credentials = credentials;
        this.maxCatalogueTables = maxCatalogueTables;
        this.timer = Threads.timedStrand("db-timer");
        final long periodSeconds = settings.healthPeriodSeconds();
        timer.scheduleWithFixedDelay(this::checkHealth, periodSeconds, periodSeconds, TimeUnit.SECONDS);
    }

    @Override
    public void open(final ConnectionSpec spec) {
        onLane(spec.name(), lane -> lane.open(spec));
    }

    @Override
    public void close(final String name) {
        changed(name);
        final Lane lane = lanes.get(name);
        if (lane == null || !lane.disconnect()) {
            sink.dispatch(new Intent.ConnectionClosed(name)); // no lane, or one that stopped: nothing is open
        }
    }

    @Override
    public void forgetSchema(final String name) {
        synchronized (changes) {
            changed(name);
            schemas.forget(name);
        }
    }

    @Override
    public void test(final ConnectionSpec spec) {
        if (closed) {
            return;
        }
        testers.start("db-test-" + spec.name(), () -> {
            try (final Connection c = DriverManager.getConnection(spec.jdbcUrl(),
                    Lane.driverProperties(credentials.apply(spec)))) {
                final boolean ok = c.isValid(TEST_SECONDS);
                sink.dispatch(new Intent.ConnectionTested(spec.name(), ok, ok ? "reachable" : "not valid"));
            } catch (final SQLException | RuntimeException | Error e) {
                sink.dispatch(new Intent.ConnectionTested(spec.name(), false, Lane.message(e)));
                if (e instanceof final Error error) {
                    throw error;
                }
            }
        });
    }

    @Override
    public void execute(final long requestId, final ConnectionSpec spec, final String sql) {
        requests.queue(requestId, () -> sink.dispatch(new Intent.SqlCancelled(requestId)));
        if (!onLane(spec.name(), lane -> lane.execute(requestId, spec, sql))) {
            requests.end(requestId);
        }
    }

    @Override
    public void cancel(final long requestId) {
        requests.cancel(requestId);
    }

    @Override
    public void release(final long requestId) {
        requests.release(requestId);
    }

    @Override
    public CompletableFuture<Rows> query(final ConnectionSpec spec, final String sql, final int maxRows) {
        return query(spec, sql, maxRows, null);
    }

    @Override
    public CompletableFuture<Rows> describe(final ConnectionSpec spec, final String table) {
        return describe(spec, table, null);
    }

    /**
     * QuestDB's own catalogue first, so the explorer and completion show its types ({@code SYMBOL}, {@code TIMESTAMP})
     * rather than the PostgreSQL names its information schema maps them to, for up to {@link #MAX_CATALOGUE_TABLES}
     * tables; a larger QuestDB and any other server answer the information schema, in one round trip. A Disconnect,
     * removal or change of the connection while it loads overtakes the load: its remaining queries do not run (they
     * would open the connection again, on the settings it had), and its tables are not kept. On QuestDB a load asked
     * while the user has a transaction open waits for its end, and takes the place of one that waits already: it runs
     * alone, and shows the tree when either was asked to, see {@link Lane}.
     */
    @Override
    public void loadSchema(final ConnectionSpec spec, final boolean show) {
        final long at = changes(spec.name());
        final BooleanSupplier wanted = () -> changes(spec.name()) == at;
        final Lane.Load load = new Lane.Load(loads.incrementAndGet(), wanted, show);
        questDbSchema(spec, load)
                .exceptionallyCompose(e -> overtaken(e) ? CompletableFuture.failedFuture(e)
                        : query(spec, COLUMNS_SQL, MAX_SCHEMA_ROWS, load).thenApply(DbAdapter::fromColumns))
                .whenComplete((schema, e) -> {
                    if (e != null && overtaken(e)) {
                        return;
                    }
                    if (e != null) {
                        sink.dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                                "Cannot read the schema of " + spec.name() + ": " + rootMessage(e), e));
                        return;
                    }
                    // checked and kept as one step against a close or forget: an overtaken load keeps nothing
                    synchronized (changes) {
                        if (!wanted.getAsBoolean()) {
                            return;
                        }
                        schemas.put(spec.name(), schema);
                    }
                    if (load.show()) {
                        sink.dispatch(new Intent.ShowView("", Effect.LoadSchema.viewTitle(spec.name()),
                                new ViewSpec.Tree(tree(spec.name(), schema)), Placement.SIDE));
                    }
                });
    }

    /**
     * Closes every lane and stops the timer. Idempotent. Every lane begins its close before any is waited for, so the
     * statements are cancelled together and the whole close waits one lane's bound, not one per lane.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        // one snapshot for both passes: a lane made meanwhile sees closed and closes itself (onLane)
        final List<Lane> closing = List.copyOf(lanes.values());
        for (final Lane lane : closing) {
            lane.beginClose();
        }
        final long deadlineNanos = System.nanoTime() + Lane.CLOSE_WAIT_NANOS;
        for (final Lane lane : closing) {
            lane.finishClose(deadlineNanos);
        }
        lanes.clear();
        ExecutorStop.now("db", Map.of("db-timer", timer));
        testers.close();
        // a cancel the lanes' close handed over is let finish, so the server stops the statement it was sent for
        ExecutorStop.drain("db", ExecutorStop.WAIT, Map.of("db-cancel", cancellers));
    }

    /** Lanes alive now; a closed connection's lane leaves once its last task ends. */
    @TestOnly
    int laneCount() {
        return lanes.size();
    }

    /** Rows of (table, column, type), in table order, grouped into tables. */
    static Schema fromColumns(final QueryPort.Rows rows) {
        final Map<String, List<Schema.Column>> tables = new LinkedHashMap<>();
        for (final List<String> r : rows.rows()) {
            tables.computeIfAbsent(r.get(0), _ -> new ArrayList<>()).add(new Schema.Column(r.get(1), r.get(2)));
        }
        if (tables.isEmpty()) {
            throw new IllegalStateException("the information schema lists no columns");
        }
        final List<Schema.Table> out = new ArrayList<>();
        tables.forEach((name, columns) -> out.add(new Schema.Table(name, columns)));
        return new Schema(out);
    }

    static ViewSpec.TreeNode tree(final String connection, final Schema schema) {
        final List<ViewSpec.TreeNode> tables = new ArrayList<>();
        for (final Schema.Table t : schema.tables()) {
            final List<ViewSpec.TreeNode> columns = new ArrayList<>();
            for (final Schema.Column c : t.columns()) {
                columns.add(new ViewSpec.TreeNode(c.name(), c.type(), "comando-insert:" + quoteIfNeeded(c.name()),
                        List.of()));
            }
            tables.add(new ViewSpec.TreeNode(t.name(), count(t.columns().size(), "column"),
                    "comando-insert:SELECT * FROM " + quoteIfNeeded(t.name()) + " LIMIT 100;", columns));
        }
        return new ViewSpec.TreeNode(connection, count(schema.tables().size(), "table"), tables);
    }

    private static IllegalStateException closedError() {
        return new IllegalStateException("comando is closing; the database is no longer reached");
    }

    private static String count(final int n, final String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    private static String quoteIfNeeded(final String name) {
        return name.matches("[a-z_][a-z0-9_]*") ? name : Lane.quote(name);
    }

    private static boolean overtaken(final Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof Lane.Overtaken) {
                return true;
            }
        }
        return false;
    }

    private static String rootMessage(final Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t != t.getCause()) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    /**
     * Queues work on the lane of {@code name}; a lane that has stopped refuses it and a new lane takes it. Once the
     * adapter is closed no lane is made and nothing is queued: answers false.
     */
    private boolean onLane(final String name, final Predicate<Lane> work) {
        if (closed) {
            return false;
        }
        Lane lane = lanes.computeIfAbsent(name, this::newLane);
        while (!work.test(lane)) {
            lanes.remove(name, lane);
            if (closed) {
                return false;
            }
            lane = lanes.computeIfAbsent(name, this::newLane);
        }
        if (closed) {
            lane.close(); // made while close walked the lanes: it would hold a connection nobody closes
        }
        return true;
    }

    private Lane newLane(final String name) {
        return new Lane(name, sink, requests, settings, timer, cancellers, stopped -> lanes.remove(name, stopped),
                credentials);
    }

    private CompletableFuture<Rows> query(
            final ConnectionSpec spec,
            final String sql,
            final int maxRows,
            final Lane.Load load
    ) {
        final CompletableFuture<Rows> out = load == null ? new QueryFuture() : new CompletableFuture<>();
        if (!onLane(spec.name(), lane -> lane.query(spec, sql, maxRows, out, load))) {
            out.completeExceptionally(closedError());
        }
        return out;
    }

    private CompletableFuture<Rows> describe(
            final ConnectionSpec spec,
            final String table,
            final Lane.Load load
    ) {
        final CompletableFuture<Rows> out = new CompletableFuture<>();
        if (!onLane(spec.name(), lane -> lane.describe(spec, table, out, load))) {
            out.completeExceptionally(closedError());
        }
        return out;
    }

    /** The connection's count of closes and forgets: a schema load started before one of them is overtaken by it. */
    private long changes(final String name) {
        return changes.computeIfAbsent(name, _ -> new AtomicLong()).get();
    }

    /** Under the lock of {@link #changes}, so a load's last check and its publishing are one step against it. */
    private void changed(final String name) {
        synchronized (changes) {
            changes.computeIfAbsent(name, _ -> new AtomicLong()).incrementAndGet();
        }
    }

    /** QuestDB's own catalogue: {@code tables()}, then the columns of each; fails above the table limit. */
    private CompletableFuture<Schema> questDbSchema(final ConnectionSpec spec, final Lane.Load load) {
        final String sql = "SELECT table_name FROM tables() ORDER BY table_name";
        return query(spec, sql, MAX_SCHEMA_ROWS, load).thenCompose(t -> {
            final List<String> names = t.rows().stream().map(List::getFirst).toList();
            if (names.size() > maxCatalogueTables) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "too many tables for the catalogue, the information schema answers [tables=" + names.size()
                                + ", limit=" + maxCatalogueTables + ']'));
            }
            final List<CompletableFuture<Schema.Table>> each = new ArrayList<>();
            for (final String name : names) {
                each.add(describe(spec, name, load).thenApply(d -> new Schema.Table(name, d.rows().stream()
                        .map(r -> new Schema.Column(r.get(0), r.size() > 1 ? r.get(1) : ""))
                        .toList())));
            }
            return CompletableFuture.allOf(each.toArray(CompletableFuture[]::new))
                    .thenApply(_ -> new Schema(each.stream().map(CompletableFuture::join).toList()));
        });
    }

    private void checkHealth() {
        for (final Lane lane : lanes.values()) {
            lane.checkHealth();
        }
    }
}
