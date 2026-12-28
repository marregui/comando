package dev.marregui.comando.core.reduce;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;

import dev.marregui.comando.core.dispatch.Classifier;
import dev.marregui.comando.core.dispatch.Statements;
import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.RunStatus;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.state.SqlRun;
import dev.marregui.comando.core.view.Placement;

import static dev.marregui.comando.core.reduce.Shared.LONG_RUN_MILLIS;
import static dev.marregui.comando.core.reduce.Shared.clear;
import static dev.marregui.comando.core.reduce.Shared.notice;
import static dev.marregui.comando.core.reduce.Shared.savePanels;

/**
 * The connections' and statements' rules: text run from a panel, SQL runs and their events, and saving, removing,
 * opening, closing and testing connections.
 */
final class QueryRules {

    private static final String NOTHING_TO_RUN = "Nothing to run: the block holds only comments";

    private QueryRules() {
    }

    static Transition runText(final Clock clock, final AppState s, final Intent.RunText i) {
        // before the fallback below: SQL judged for one connection never moves to another panel or connection
        final Optional<String> moved = movedRefusal(s, i.panel(), i.judged());
        if (moved.isPresent()) {
            return notRun(clock, s, i.panel(), i.from(), moved.get());
        }
        final Optional<PanelState> found = runPanel(s, i);
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        final PanelState panel = found.get();
        final Classifier.Classification c = Classifier.classify(i.text(), i.target());
        if (nothingToRun(c)) {
            return Transition.of(notice(clock, s, Notice.Level.WARN, NOTHING_TO_RUN,
                    Notice.panel(panel.id().value())));
        }
        if (c.target() != Target.SQL) {
            return TurnRules.runPrompt(clock, s, panel, c.text(), i.from());
        }
        final Optional<String> running = runningRefusal(s, panel, i.from());
        return running.isPresent() ? notRun(clock, s, panel.id(), i.from(), running.get())
                : runSql(clock, s, panel, c.text(), true, i.from(), i.request());
    }

    /** Why {@code i} runs nothing, as {@link #runText} decides it; empty when it would run. */
    static Optional<String> runRefusal(final AppState s, final Intent.RunText i) {
        final Optional<String> moved = movedRefusal(s, i.panel(), i.judged());
        final Optional<PanelState> found = runPanel(s, i);
        if (moved.isPresent() || found.isEmpty()) {
            return moved;
        }
        final Classifier.Classification c = Classifier.classify(i.text(), i.target());
        if (nothingToRun(c)) {
            return Optional.of(NOTHING_TO_RUN);
        }
        return c.target() == Target.SQL
                ? runningRefusal(s, found.get(), i.from()).or(() -> connectionRefusal(s, found.get()))
                : TurnRules.promptRefusal(s, found.get(), i.from());
    }

    /**
     * A re-run of a panel's statement, a live plot's or an agent's: only while the panel's last run is that same
     * statement and no longer active, so a refresh decided on an older state never cancels or replaces a statement the
     * user ran since. An agent's that does not run is a notice to the user naming the agent; a live plot's is dropped
     * silently. A live plot repeats a statement, it does not send one: its run stays that of whoever sent the
     * statement, who may replace it and finds it by the same request.
     */
    static Transition refreshSql(final Clock clock, final AppState s, final Intent.RefreshSql i) {
        final Optional<String> stale = staleRefusal(s, i);
        if (stale.isPresent()) {
            return i.from().isEmpty() ? Transition.of(s) : notRun(clock, s, i.panel(), i.from(), stale.get());
        }
        final PanelState panel = s.panel(i.panel()).orElseThrow();
        if (i.from().isEmpty()) {
            final SqlRun repeated = s.runOf(i.panel()).orElseThrow();
            return runSql(clock, s, panel, i.sql(), false, repeated.from(), repeated.request());
        }
        return runSql(clock, s, panel, i.sql(), false, i.from(), i.request());
    }

    /** Why {@code i} runs nothing, as {@link #refreshSql} decides it; empty when it would run. */
    static Optional<String> refreshRefusal(final AppState s, final Intent.RefreshSql i) {
        if (Classifier.isCommentOnly(i.sql())) {
            return Optional.of(NOTHING_TO_RUN);
        }
        return staleRefusal(s, i).or(() -> s.panel(i.panel()).flatMap(p -> connectionRefusal(s, p)));
    }

    /**
     * Cancels the panel's active statement, else interrupts its session. A connection still logging in, for which that
     * statement alone waited, is closed too: a run opens its connection first, and the next one would wait for that
     * login while the server does not answer. A cdb inside comando has no login to end.
     */
    static Transition cancelRun(final Clock clock, final AppState s, final PanelId id) {
        final Optional<SqlRun> run = s.runOf(id);
        if (run.isPresent() && run.get().status().isActive()) {
            final AppState next = s.withRun(run.get().withStatus(RunStatus.CANCELLED));
            final String connection = run.get().connection();
            final List<Effect> effects = new ArrayList<>();
            effects.add(new Effect.CancelSql(run.get().requestId()));
            final boolean opening = run.get().status() == RunStatus.QUEUED
                    && next.connection(connection).filter(c -> c.status() == Status.OPENING
                            && !c.spec().insideComando()).isPresent();
            if (!opening || next.runs().stream()
                    .anyMatch(r -> r.connection().equals(connection) && r.status().isActive())) {
                return new Transition(next, effects);
            }
            final Transition closed = closeConnection(next, connection);
            effects.addAll(closed.effects());
            return new Transition(closed.state(), effects);
        }
        return s.panel(id)
                .flatMap(p -> s.session(p.session()))
                .filter(SessionState::isBusy)
                .map(sess -> TurnRules.interruptSession(clock, s, sess.name()))
                .orElse(Transition.of(s));
    }

    static Transition sqlStarted(final Clock clock, final AppState s, final Intent.SqlStarted i) {
        return onRun(s, i.requestId(), r -> r.started(clock.millis()));
    }

    static Transition sqlRows(final AppState s, final Intent.SqlRows i) {
        return onRun(s, i.requestId(), r -> r.withProgress(i.rows(), i.execMillis(), i.fetchMillis(), i.totalMillis()));
    }

    static Transition sqlCompleted(final Clock clock, final AppState s, final Intent.SqlCompleted i) {
        return notifyLongRun(s, completed(clock, s, i), i.requestId(), i.totalMillis(), i.rows() + " rows");
    }

    static Transition sqlFailed(final Clock clock, final AppState s, final Intent.SqlFailed i) {
        return notifyLongRun(s, failed(clock, s, i), i.requestId(), i.totalMillis(), "failed: " + i.message());
    }

    static Transition sqlCancelled(final AppState s, final Intent.SqlCancelled i) {
        return onRun(s, i.requestId(), r -> r.withStatus(RunStatus.CANCELLED));
    }

    static String blockNote(final int statements) {
        return "The block holds " + statements + " statements; the ones before the failing statement may have run.";
    }

    /** Statements after the first one: the run keeps the note for its status line; a failure is also a notice. */
    static Transition sqlWarning(final Clock clock, final AppState s, final Intent.SqlWarning i) {
        final Optional<SqlRun> run = s.run(i.requestId());
        if (run.isEmpty()) {
            return Transition.of(s);
        }
        final AppState next = s.withRun(run.get().withNote(i.text(), i.failed()));
        return Transition.of(notice(clock, next, i.failed() ? Notice.Level.ERROR : Notice.Level.WARN, i.text(),
                Notice.panel(run.get().panel().value())));
    }

    /**
     * Why {@code i} is refused, in the words of the reducer's notice: a name another connection has, or an edited
     * connection that is gone (removed or renamed since the form was filled); empty when it is saved.
     */
    static Optional<String> saveRefusal(final AppState s, final Intent.SaveConnection i) {
        final String name = i.spec().name();
        if (!i.previousName().isEmpty() && s.connection(i.previousName()).isEmpty()) {
            return Optional.of("No connection called " + i.previousName());
        }
        if (!i.previousName().equals(name) && s.connection(name).isPresent()) {
            return Optional.of("A connection called " + name + " exists");
        }
        return Optional.empty();
    }

    static Transition saveConnection(final Clock clock, final AppState s, final Intent.SaveConnection i) {
        final Optional<String> refused = saveRefusal(s, i);
        if (refused.isPresent()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, refused.get()));
        }
        ConnectionSpec spec = i.spec();
        if (i.previousName().isEmpty()) {
            final List<ConnectionState> conns = new ArrayList<>(s.connections());
            conns.add(ConnectionState.closed(spec));
            final AppState next = s.withConnections(conns);
            return new Transition(next, List.of(new Effect.SaveConnections(specs(next))));
        }
        final boolean renamed = !i.previousName().equals(spec.name());
        final List<Effect> effects = new ArrayList<>();
        final ConnectionState old = s.connection(i.previousName()).orElseThrow();
        // a stored password belongs to the host, port, database and user it was given for: pointed elsewhere, the
        // connection keeps it only when the save gives it again (record 20)
        final boolean dropped = !i.passwordGiven() && !spec.password().isEmpty() && spec.password()
                .equals(old.spec().password())
                && !spec.sameTarget(old.spec());
        if (dropped) {
            spec = spec.withPassword("");
        }
        ConnectionState updated = new ConnectionState(spec, old.status(), old.error());
        if (old.status().isUsable() && !old.spec().equals(spec)) {
            effects.add(new Effect.CloseDb(old.name()));
            updated = ConnectionState.closed(spec);
        }
        if (!old.spec().equals(spec)) {
            effects.add(new Effect.ForgetSchema(old.name()));
        }
        final List<ConnectionState> conns = new ArrayList<>(s.connections().size());
        for (final ConnectionState c : s.connections()) {
            conns.add(c.name().equals(i.previousName()) ? updated : c);
        }
        AppState next = s.withConnections(conns);
        effects.add(new Effect.SaveConnections(specs(next)));
        if (renamed) {
            next = rebindConnection(next, i.previousName(), spec.name());
            effects.add(savePanels(next));
        }
        if (dropped) {
            next = notice(clock, next, Notice.Level.INFO, spec.name() + " now logs in to " + spec.label()
                    + ": its saved password was for "
                    + old.spec().label() + " and is dropped; enter it again", Notice.connection(spec.name()));
        }
        return new Transition(next, effects);
    }

    static Transition removeConnection(final AppState s, final String name) {
        final Optional<ConnectionState> conn = s.connection(name);
        if (conn.isEmpty()) {
            return Transition.of(s);
        }
        final List<Effect> effects = new ArrayList<>();
        if (conn.get().status() != Status.CLOSED) {
            effects.add(new Effect.CloseDb(name));
        }
        effects.add(new Effect.ForgetSchema(name));
        AppState next = clear(s, Notice.connection(name)).withConnections(s.connections().stream()
                .filter(c -> !c.name().equals(name)).toList());
        next = rebindConnection(next, name, "");
        effects.add(new Effect.SaveConnections(specs(next)));
        effects.add(savePanels(next));
        return new Transition(next, effects);
    }

    static Transition openConnection(final AppState s, final String name) {
        return s.connection(name)
                .filter(c -> !c.status().isUsable())
                .map(c -> new Transition(s.withConnection(c.with(Status.OPENING, "")),
                        List.of(new Effect.OpenDb(c.spec()))))
                .orElse(Transition.of(s));
    }

    static Transition closeConnection(final AppState s, final String name) {
        final Optional<ConnectionState> conn = s.connection(name);
        if (conn.isEmpty() || conn.get().status() == Status.CLOSED) {
            return Transition.of(s);
        }
        final List<Effect> effects = new ArrayList<>();
        AppState next = s;
        for (final SqlRun r : s.runs()) {
            if (r.connection().equals(name) && r.status().isActive()) {
                effects.add(new Effect.CancelSql(r.requestId()));
                next = next.withRun(r.withStatus(RunStatus.CANCELLED));
            }
        }
        effects.add(new Effect.CloseDb(name));
        next = next.withConnection(conn.get().with(Status.CLOSING, ""));
        return new Transition(next, effects);
    }

    static Transition connectionStatus(final AppState s, final String name, final Status status, final String error) {
        return Transition.of(s.connection(name).map(c -> s.withConnection(c.with(status, error))).orElse(s));
    }

    static Transition connectionLost(final Clock clock, final AppState s, final Intent.ConnectionLost i) {
        if (s.connection(i.name()).isEmpty()) {
            return Transition.of(s);
        }
        final AppState next = notice(clock, connectionStatus(s, i.name(), Status.FAILED, i.error()).state(),
                Notice.Level.WARN,
                "Connection " + i.name() + " lost: " + i.error(), Notice.connection(i.name()));
        return new Transition(next, List.of(new Effect.DesktopNotify("Connection lost", i.name() + ": " + i.error())));
    }

    static Transition testConnection(final Clock clock, final AppState s, final Intent.TestConnection i) {
        return new Transition(notice(clock, s, Notice.Level.INFO, "Testing " + i.spec().label(),
                Notice.connection(i.spec().name())),
                List.of(new Effect.TestDb(i.spec())));
    }

    static Transition connectionOpened(final AppState s, final Intent.ConnectionOpened i) {
        if (s.connection(i.name()).isEmpty()) {
            // removed or renamed while a query logged in, before the state knew of an open one: nothing else closes it
            return new Transition(s, List.of(new Effect.CloseDb(i.name())));
        }
        // an open done after the user's Close is stale: the queued disconnect closes it; no schema load reopens it
        return s.connection(i.name()).map(c -> c.status() == Status.CLOSING).orElse(false)
                ? Transition.of(s)
                : withSchemaLoad(Transition.of(clear(connectionStatus(s, i.name(), Status.OPEN, "").state(),
                        Notice.connection(i.name()))),
                i.name(), false);
    }

    static Transition exploreSchema(final Clock clock, final AppState s, final Intent.ExploreSchema i) {
        return s.connection(i.connection()).isEmpty()
                ? Transition.of(notice(clock, s, Notice.Level.WARN, "No connection " + i.connection(),
                        Notice.connection(i.connection())))
                : withSchemaLoad(Transition.of(s), i.connection(), true);
    }

    static Transition connectionFailed(final Clock clock, final AppState s, final Intent.ConnectionFailed i) {
        return Transition.of(notice(clock, connectionStatus(s, i.name(), Status.FAILED, i.error()).state(),
                Notice.Level.ERROR, "Connection " + i.name() + " failed: " + i.error(), Notice.connection(i.name())));
    }

    static Transition schemaChanged(final AppState s, final Intent.SchemaChanged i) {
        return withSchemaLoad(Transition.of(s), i.connection(), explorerShows(s, i.connection()));
    }

    static Transition connectionTested(final Clock clock, final AppState s, final Intent.ConnectionTested i) {
        return Transition.of(notice(clock, s, i.ok() ? Notice.Level.INFO : Notice.Level.ERROR,
                "Test " + i.name() + ": " + i.message(), Notice.connection(i.name())));
    }

    /**
     * Why {@code i} does not fit its panel: gone, moved to another connection, without a run, or its last run is not
     * this one or still active.
     */
    private static Optional<String> staleRefusal(final AppState s, final Intent.RefreshSql i) {
        final Optional<String> moved = movedRefusal(s, i.panel(), i.judged());
        if (moved.isPresent()) {
            return moved;
        }
        final Optional<PanelState> panel = s.panel(i.panel());
        if (panel.isEmpty()) {
            return Optional.of("the panel is closed");
        }
        final Optional<SqlRun> last = s.runOf(i.panel());
        if (last.isEmpty()) {
            return Optional.of("panel " + panel.get().title() + " has run no statement to refresh");
        }
        if (!last.get().sql().equals(i.sql())) {
            return Optional.of("the last statement of panel " + panel.get().title() + " is another one");
        }
        return last.get().status().isActive()
                ? Optional.of("the statement is still running in panel " + panel.get().title()) : Optional.empty();
    }

    /**
     * Why SQL judged for the connection {@code judged} must not run in {@code panel}: the panel is closed or no longer
     * bound to that connection, as it was judged. The password does not count: it is not part of where the SQL goes.
     * Empty for text judged for none.
     */
    private static Optional<String> movedRefusal(final AppState s, final PanelId panel,
            final Optional<ConnectionSpec> judged) {
        if (judged.isEmpty()) {
            return Optional.empty();
        }
        final Optional<PanelState> open = Optional.ofNullable(panel).flatMap(s::panel);
        if (open.isEmpty()) {
            return Optional.of("the panel it was for is closed");
        }
        final Optional<ConnectionSpec> now = s.connection(open.get().connection())
                .map(c -> c.spec().withPassword(""));
        return now.equals(judged) ? Optional.empty() : Optional.of("panel " + open.get().title()
                + " is no longer on connection " + judged.get().name() + " as it was when the statement was sent");
    }

    /**
     * Runs nothing, and tells the user so in a notice naming the agent {@code from}. The agent is not told: its answer
     * named the condition and where to read the run.
     */
    private static Transition notRun(final Clock clock, final AppState s, final PanelId panel, final String from,
            final String reason) {
        final String subject = Optional.ofNullable(panel).flatMap(s::panel).map(p -> Notice.panel(p.id().value()))
                .orElse("");
        return Transition.of(notice(clock, s, Notice.Level.WARN, from + ": the SQL did not run: " + reason, subject));
    }

    /** The panel {@code i} runs in: one closed since the text was sent (a console's origin) gives the focused one. */
    private static Optional<PanelState> runPanel(final AppState s, final Intent.RunText i) {
        return s.panel(i.panel() != null && s.panel(i.panel()).isPresent() ? i.panel() : s.focused());
    }

    /** Forced to SQL (⌥⏎), a block of comments would reach the database and report "0 rows changed". */
    private static boolean nothingToRun(final Classifier.Classification c) {
        return c.text().isBlank() || c.target() == Target.SQL && Classifier.isCommentOnly(c.text());
    }

    /** Why SQL cannot run in {@code panel}: it is on no connection, or on one that is gone. */
    private static Optional<String> connectionRefusal(final AppState s, final PanelState panel) {
        if (panel.connection().isEmpty()) {
            return Optional.of("Panel " + panel.title()
                    + " has no connection: pick one from its header, or add one with Connections… (⌘⇧O)");
        }
        return s.connection(panel.connection()).isPresent() ? Optional.empty()
                : Optional.of("No connection called " + panel.connection());
    }

    /**
     * Why SQL that {@code from} sends may not replace what runs in {@code panel}: a run cancels the panel's active
     * statement, and an agent's run may do that to its own only. The user's ({@code from} empty) replaces any.
     */
    private static Optional<String> runningRefusal(final AppState s, final PanelState panel, final String from) {
        return from.isEmpty() ? Optional.empty() : s.runOf(panel.id())
                .filter(r -> r.status().isActive() && !r.from().equals(from))
                .map(_ -> "a statement someone else started is still running in panel " + panel.title());
    }

    private static Transition runSql(final Clock clock, final AppState s, final PanelState panel, final String sql,
            final boolean showResults, final String from, final String request) {
        final String subject = Notice.panel(panel.id().value());
        final Optional<String> refused = connectionRefusal(s, panel);
        if (refused.isPresent()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, refused.get(), subject));
        }
        final List<Effect> effects = new ArrayList<>();
        // a live plot's refresh leaves the status bar alone; the user's own run clears its panel's notice
        AppState next = showResults ? clear(s, subject) : s;
        final Optional<SqlRun> previous = s.runOf(panel.id());
        if (previous.isPresent()) {
            if (previous.get().status().isActive()) {
                effects.add(new Effect.CancelSql(previous.get().requestId()));
                if (showResults) {
                    next = notice(clock, next, Notice.Level.WARN, "Stopped the statement still running in "
                            + panel.title(), subject);
                }
            }
            effects.add(new Effect.ReleaseResult(previous.get().requestId()));
        }
        final ConnectionState c = s.connection(panel.connection()).orElseThrow();
        if (!c.status().isUsable()) {
            effects.add(new Effect.OpenDb(c.spec()));
            next = next.withConnection(c.with(Status.OPENING, ""));
        }
        final long id = next.nextId();
        final SqlRun run = SqlRun.queued(id, panel.id(), c.name(), sql, !showResults, from, request);
        next = next.withIdTaken().withRun(previous.map(run::replacing).orElse(run));
        if (showResults) {
            next = next.withLowerTab(LowerTab.RESULTS);
        }
        effects.add(new Effect.ExecuteSql(id, c.spec(), sql));
        return new Transition(next, effects);
    }

    private static Transition onRun(final AppState s, final long requestId, final UnaryOperator<SqlRun> change) {
        final Optional<SqlRun> run = s.run(requestId);
        if (run.isEmpty() || !run.get().status().isActive()) {
            return Transition.of(s); // superseded, cancelled or already finished: drop
        }
        return Transition.of(s.withRun(change.apply(run.get())));
    }

    /** Adds a schema read after a connection opened (for completion) or on request (to show it). */
    private static Transition withSchemaLoad(final Transition t, final String connection, final boolean show) {
        return t.state().connection(connection).map(c -> {
            final List<Effect> effects = new ArrayList<>(t.effects());
            effects.add(new Effect.LoadSchema(c.spec(), show));
            return new Transition(t.state(), effects);
        }).orElse(t);
    }

    /** A query that ran {@link Shared#LONG_RUN_MILLIS} or more ends with a desktop notification naming its panel. */
    private static Transition notifyLongRun(final AppState before, final Transition t, final long requestId,
            final long totalMillis, final String outcome) {
        // a live plot's refresh is a run nobody typed: no desktop notification for it
        if (totalMillis < LONG_RUN_MILLIS || t.state() == before || before.run(requestId).map(SqlRun::background)
                .orElse(false)) {
            return t;
        }
        final String panel = before.run(requestId).flatMap(r -> before.panel(r.panel())).map(PanelState::title)
                .orElse("query");
        final List<Effect> effects = new ArrayList<>(t.effects());
        effects.add(new Effect.DesktopNotify(panel + ": query finished", outcome + " in " + totalMillis / 1000 + " s"));
        return new Transition(t.state(), effects);
    }

    /**
     * A failed run keeps the database's error. In a block of several statements the driver stops at the failing one
     * and the ones before it may have committed, so the error says so, and a block holding a schema change reloads
     * the schema. A failed refresh, a live plot's or an agent's, is a warning, so a broken plot never raises a desktop
     * notification each period.
     */
    private static Transition failed(final Clock clock, final AppState s, final Intent.SqlFailed i) {
        final Optional<SqlRun> run = s.run(i.requestId());
        if (run.isEmpty() || !run.get().status().isActive()) {
            return Transition.of(s);
        }
        final SqlRun r = run.get();
        final List<String> statements = Statements.split(r.sql());
        final String message = statements.size() > 1 ? i.message() + "\n" + blockNote(statements.size()) : i.message();
        final String subject = Notice.panel(r.panel().value());
        AppState next = s.withRun(r.failed(message, i.totalMillis()));
        if (r.background()) {
            final String title = s.panel(r.panel()).map(PanelState::title).orElse("a closed panel");
            next = notice(clock, next, Notice.Level.WARN, "The refresh in " + title + " failed: " + i.message(),
                    subject);
        } else {
            next = notice(clock, next, Notice.Level.ERROR, statements.size() > 1 ? i.message() + " — "
                    + blockNote(statements.size()) : i.message(),
                    subject);
        }
        final Transition t = Transition.of(next);
        return statements.size() > 1 && statements.stream().anyMatch(Classifier::isDdl)
                ? withSchemaLoad(t, r.connection(), explorerShows(next, r.connection())) : t;
    }

    /** True when the explorer shows the connection's schema, so a reload after a schema change shows it again. */
    private static boolean explorerShows(final AppState s, final String connection) {
        final String title = Effect.LoadSchema.viewTitle(connection);
        // found by its home: the user may have moved the explorer to the lower panel (record 141)
        return s.views().stream().anyMatch(v -> !v.pinned() && v.session().isEmpty() && v.home() == Placement.SIDE
                && v.title().equals(title));
    }

    /**
     * A finished statement clears its panel's earlier error; a block holding a statement that changes the schema
     * reloads the schema behind completion, and the explorer when it shows that connection. A live plot's refresh
     * finishes without a word unless its rows were cut short.
     */
    private static Transition completed(final Clock clock, final AppState s, final Intent.SqlCompleted i) {
        final Optional<SqlRun> run = s.run(i.requestId());
        final Transition t = onRun(s, i.requestId(),
                r -> r.completed(i.rows(), i.updateCount(), i.truncated(), i.execMillis(), i.fetchMillis(),
                        i.totalMillis()));
        if (run.isEmpty() || t.state() == s) {
            return t;
        }
        final String subject = Notice.panel(run.get().panel().value());
        AppState next = clear(t.state(), subject);
        final String title = s.panel(run.get().panel()).map(PanelState::title).orElse("a closed panel");
        if (i.truncated()) {
            next = notice(clock, next, Notice.Level.WARN, "Showing the first " + String.format(Locale.ROOT, "%,d",
                    i.rows()) + " rows in " + title
                    + "; the query returned more (add a LIMIT, or export from the grid for what is shown)", subject);
        } else if (!run.get().background() && !run.get().panel().equals(s.focused())) {
            next = notice(clock, next, Notice.Level.INFO, "Query finished in " + title, subject);
        }
        if (Classifier.anyDdl(run.get().sql())) {
            return withSchemaLoad(new Transition(next, t.effects()), run.get().connection(),
                    explorerShows(next, run.get().connection()));
        }
        return new Transition(next, t.effects());
    }

    private static AppState rebindConnection(final AppState s, final String from, final String to) {
        final List<PanelState> panels = new ArrayList<>(s.panels().size());
        for (final PanelState p : s.panels()) {
            panels.add(p.connection().equals(from) ? p.withConnection(to) : p);
        }
        // closed panels keep their bindings, so they follow renames and removals too
        final List<PanelState> closed = s.closed().stream().map(p -> p.connection().equals(from) ? p.withConnection(to)
                : p).toList();
        return s.withPanels(panels, s.focused()).withClosed(closed);
    }

    private static List<ConnectionSpec> specs(final AppState s) {
        return s.connections().stream().map(ConnectionState::spec).toList();
    }
}
