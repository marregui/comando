package dev.marregui.comando.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.action.Actions;
import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.reduce.Transition;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.ConnectionState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.RecordingSink;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// An agent's SQL in a panel, through `panel_run` and `panel_refresh`, from the call to what reaches a database.
///
/// - a write runs on the connection its card named or on none, whatever is queued before it
/// - only an allow of its card runs it
/// - a statement that would not run is refused, never answered as sent
class PanelSqlTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final ConnectionSpec PROD =
            new ConnectionSpec("prod", "db.internal", 5432, "sales", "app", "", true, "verify-full");
    private static final String RUN = "{\"panel\":\"two\",\"text\":\"DELETE FROM t\",\"target\":\"sql\"}";
    private static final String REFRESH = "{\"panel\":\"two\",\"sql\":\"DELETE FROM t\"}";
    private static final Pattern REQUEST = Pattern.compile("; request ([0-9a-f-]{36});");

    private final RecordingSink sink = new RecordingSink();
    private final AtomicReference<AppState> state = new AtomicReference<>();
    private McpTools tools;

    @BeforeEach
    void start() {
        tools = new McpTools(sink, state::get, new TranscriptRegistry(), null, AuditLog.none(), new FakeClock(),
                Duration.ofMinutes(1));
        state.set(initial());
    }

    /// The panel is bound to production by an intent sent before the card is allowed and not applied yet when the
    /// tool looks again: the write reaches no database, and the notice tells the caller why.
    @Test
    void anAllowedWriteBehindAQueuedRebindRunsNowhere() throws Exception {
        PanelRuns.ranInPanelTwo(state, "DELETE FROM t");
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            sink.clear();
            final CompletableFuture<McpTools.Outcome> run = async(tool, tool.equals("panel_run") ? RUN : REFRESH);
            final Approval asked = asked();
            assertThat(call("mine", "panel_bind_connection", "{\"panel\":\"two\",\"connection\":\"prod\"}").text())
                    .startsWith("sent");
            tools.resolve(asked, ApprovalDecision.allowOnce());
            assertThat(run.get(WAIT.toSeconds(), TimeUnit.SECONDS).error()).as("the rebind is not seen yet").isFalse();
            assertThat(targets()).as(tool).isEmpty();
            assertThat(reduced().state().notices()).extracting(Notice::text).as(tool)
                    .contains("foreman: the SQL did not run: panel two is no longer on connection local as it was when "
                            + "the statement was sent");
        }
    }

    /// The panel is closed by an intent queued before the allowed write, and the panel in front is on production: the
    /// write does not go there.
    @Test
    void anAllowedWriteBehindAQueuedCloseNeverRunsInThePanelInFront() throws Exception {
        apply(new Intent.BindConnection(States.P1, "prod"));
        PanelRuns.ranInPanelTwo(state, "DELETE FROM t");
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            sink.clear();
            final CompletableFuture<McpTools.Outcome> run = async(tool, tool.equals("panel_run") ? RUN : REFRESH);
            final Approval asked = asked();
            assertThat(call("mine", "panel_close", "{\"panel\":\"two\"}").text()).startsWith("sent");
            tools.resolve(asked, ApprovalDecision.allowOnce());
            assertThat(run.get(WAIT.toSeconds(), TimeUnit.SECONDS).error()).as("the close is not seen yet").isFalse();
            assertThat(targets()).as(tool).isEmpty();
            assertThat(reduced().state().notices()).extracting(Notice::text).as(tool)
                    .contains("foreman: the SQL did not run: the panel it was for is closed");
        }
    }

    /// On the running state loop, a session binds the panel to and fro between a test connection and production while
    /// its writes ask and every card is allowed at once: none of 2,000 reaches production, and some reach the
    /// connection they were allowed for.
    @Test
    void noneOfManyAllowedWritesReachesProductionWhileThePanelIsRebound() throws Exception {
        final AtomicReference<McpTools> live = new AtomicReference<>();
        final List<String> ran = new CopyOnWriteArrayList<>();
        final AtomicBoolean stop = new AtomicBoolean();
        try (final StateLoop loop = new StateLoop(initial(), new Reducer(new FakeClock()), e -> {
            if (e instanceof Effect.ResolveApproval(final Approval a, final ApprovalDecision d)) {
                live.get().resolve(a, d);
            } else if (e instanceof final Effect.ExecuteSql x) {
                ran.add(x.spec().name());
            }
        })) {
            live.set(new McpTools(i -> {
                loop.dispatch(i);
                if (i instanceof final Intent.ApprovalRequested r) {
                    loop.dispatch(new Intent.ApprovalAnswered(r.approval().id(), ApprovalDecision.allowOnce()));
                }
            }, loop::state, new TranscriptRegistry(), null, AuditLog.none(), new FakeClock(), Duration.ofMinutes(1)));
            loop.start();
            final CompletableFuture<Void> binds = CompletableFuture.runAsync(() -> {
                while (!stop.get()) {
                    for (final String name : List.of("prod", "local")) {
                        live.get().call("foreman", "panel_bind_connection",
                                Json.object().put("panel", "two").put("connection", name));
                        awaitBound(loop, name);
                    }
                }
            });
            try {
                for (int i = 0; i < 2_000; i++) {
                    live.get().call("foreman", "panel_run", Json.readTree(RUN));
                }
            } finally {
                stop.set(true);
            }
            binds.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
        assertThat(ran).as("writes that ran").isNotEmpty().doesNotContain("prod");
    }

    /// A refresh of a statement that is not the panel's last, and of one still running, is refused with the reason and
    /// no card; once the statement ends, its refresh runs.
    @Test
    void aRefreshThatWouldBeDroppedIsRefusedWithoutACard() throws Exception {
        apply(new Intent.RunText(States.P2, "SELECT 1", Target.SQL));
        refused("panel_refresh", REFRESH, "the last statement of panel two is another one");
        final String same = "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}";
        refused("panel_refresh", same, "still running in panel two");

        apply(new Intent.SqlCompleted(state.get().runOf(States.P2).orElseThrow().requestId(), 1, -1L, false, 1, 1, 2));
        assertThat(call("foreman", "panel_refresh", same).text()).startsWith("sent");
        assertThat(targets()).containsExactly("local: SELECT 1");
    }

    /// A refresh for a panel that never ran anything is refused with the reason and no card, a read and a write alike.
    @Test
    void aRefreshOfAPanelThatNeverRanAnythingIsRefusedWithoutACard() throws Exception {
        final String reason = "panel two has run no statement to refresh";
        refused("panel_refresh", REFRESH, reason);
        refused("panel_refresh", "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}", reason);
    }

    /// The panel's statement changes while the card of a refresh waits: the allowed refresh is refused, not sent.
    @Test
    void aRefreshOvertakenWhileItsCardWaitsIsRefused() throws Exception {
        PanelRuns.ranInPanelTwo(state, "DELETE FROM t");
        final CompletableFuture<McpTools.Outcome> run = async("panel_refresh", REFRESH);
        final Approval asked = asked();
        apply(new Intent.RunText(States.P2, "SELECT 1", Target.SQL));
        tools.resolve(asked, ApprovalDecision.allowOnce());
        final McpTools.Outcome out = run.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(out.error()).as(out.text()).isTrue();
        assertThat(out.text()).contains("is another one");
        assertThat(sink.of(Intent.RefreshSql.class)).isEmpty();
    }

    /// An agent's run in a panel where the user's statement, or another agent's, still runs is refused with the reason
    /// and no card, a read and a write alike; once that statement ends, the run goes.
    @Test
    void aRunOverAStatementAnotherStartedIsRefusedWithoutACard() throws Exception {
        final String reason = "a statement someone else started is still running in panel two";
        final String read = "{\"panel\":\"two\",\"text\":\"SELECT 1\"}";
        for (final String other : List.of("", "mine")) {
            apply(new Intent.RunText(States.P2, "SELECT 2", Target.SQL, other));
            refused("panel_run", RUN, reason);
            refused("panel_run", read, reason);
            apply(new Intent.SqlCompleted(state.get().runOf(States.P2).orElseThrow().requestId(), 1, -1L, false, 1, 1,
                    2));
            assertThat(call("foreman", "panel_run", read).text()).startsWith("sent");
            assertThat(targets()).as("after '%s'", other).containsExactly("local: SELECT 1");
        }
    }

    /// The user starts a statement while the card of an agent's run waits: the allowed run is refused, not sent.
    @Test
    void aRunOvertakenWhileItsCardWaitsIsRefused() throws Exception {
        final CompletableFuture<McpTools.Outcome> run = async("panel_run", RUN);
        final Approval asked = asked();
        apply(new Intent.RunText(States.P2, "SELECT 1", Target.SQL));
        tools.resolve(asked, ApprovalDecision.allowOnce());
        final McpTools.Outcome out = run.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(out.error()).as(out.text()).isTrue();
        assertThat(out.text()).contains("a statement someone else started is still running in panel two");
        assertThat(sink.of(Intent.RunText.class)).isEmpty();
    }

    /// A read for a panel with no connection, and a block of comments, run nothing: both tools refuse them.
    @Test
    void aReadWithoutAConnectionAndABlockOfCommentsAreRefused() throws Exception {
        refused("panel_run", "{\"panel\":\"two\",\"text\":\"-- x\",\"target\":\"sql\"}", "only comments");
        refused("panel_refresh", "{\"panel\":\"two\",\"sql\":\"-- x\"}", "only comments");
        apply(new Intent.BindConnection(States.P2, ""));
        refused("panel_run", "{\"panel\":\"two\",\"text\":\"SELECT 1\"}", "no known connection");
        refused("panel_refresh", "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}", "no known connection");
    }

    /// A session of another family answers the write's card with a text, "no", instead of a decision: the write does
    /// not run, and its caller reads the answer.
    @Test
    void aCardAnsweredWithATextRunsNothing() throws Exception {
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            state.set(initial());
            PanelRuns.ranInPanelTwo(state, "DELETE FROM t");
            sink.clear();
            final CompletableFuture<McpTools.Outcome> run = async(tool, tool.equals("panel_run") ? RUN : REFRESH);
            final Approval asked = asked();
            apply(new Intent.ApprovalRequested(asked));
            assertThat(call("users", "approval_answer", "{\"id\":" + asked.id()
                    + ",\"decision\":\"answer\",\"answers\":{\"run?\":\"no\"}}").text()).startsWith("sent");
            new Reducer(new FakeClock()).apply(state.get(), sink.of(Intent.ApprovalAnswered.class).getFirst()).effects()
                    .stream().filter(Effect.ResolveApproval.class::isInstance).map(Effect.ResolveApproval.class::cast)
                    .forEach(e -> tools.resolve(e.approval(), e.decision()));
            final McpTools.Outcome out = run.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(out.error()).as(out.text()).isTrue();
            assertThat(out.text()).contains("answered without allowing the statement").contains("no");
            assertThat(targets()).as(tool).isEmpty();
        }
    }

    /// The tools' descriptions tell an agent that a write waits for the user and is refused on production.
    @Test
    void theToolsSayThatSqlPassesThePolicy() {
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            assertThat(Actions.byTool(tool).orElseThrow().description()).as(tool)
                    .contains("asks the user first", "refused on a production connection");
        }
    }

    /// The answer to SQL that goes to a panel says on what it depends and where its outcome is read, and what it names
    /// is in `ui_get_state`; the user's notice does not carry it.
    @Test
    void theAnswerToSqlNamesItsConditionAndWhereTheOutcomeIsRead() throws Exception {
        apply(new Intent.RunText(States.P2, "SELECT 1", Target.SQL));
        apply(new Intent.SqlCompleted(state.get().runOf(States.P2).orElseThrow().requestId(), 1, -1L, false, 1, 1, 2));
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            sink.clear();
            final String answer = call("foreman", tool, tool.equals("panel_run")
                    ? "{\"panel\":\"two\",\"text\":\"SELECT 1\"}" : "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}").text();
            assertThat(answer).as(tool).startsWith("sent: ")
                    .contains("only if the panel is still open on connection local", "lastRun", "ui_get_state");
            assertThat(sink.of(Intent.Notify.class)).extracting(Intent.Notify::text).as(tool)
                    .singleElement().asString().startsWith("foreman: ").doesNotContain("lastRun");
        }
        assertThat(lastRun().path("status").asString("")).isEqualTo("DONE");
    }

    /// SQL that repeats the panel's last statement: its caller tells a run from none by the id of `lastRun`, which the
    /// answer names as it was. The id stays when the panel was rebound first, and is a later one when the SQL ran, with
    /// the request id the answer gave and the caller's name.
    @Test
    void theAnswerLetsACallerTellARunOfRepeatedSqlFromNone() throws Exception {
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            final String args = tool.equals("panel_run")
                    ? "{\"panel\":\"two\",\"text\":\"SELECT 1\"}" : "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}";
            state.set(initial());
            String now = "none";
            if (tool.equals("panel_refresh")) {
                PanelRuns.ranInPanelTwo(state, "SELECT 1");
                now = "id " + state.get().runOf(States.P2).orElseThrow().requestId();
            }
            sink.clear();
            final String first = call("foreman", tool, args).text();
            assertThat(first).as(tool).contains("lastRun in ui_get_state, now " + now + ':');
            state.set(reduced().state());
            assertThat(lastRun().path("request").asString("")).as(tool).isEqualTo(request(first));
            assertThat(lastRun().path("from").asString("")).as(tool).isEqualTo("foreman");
            final long before = lastRun().path("id").asLong(-1);
            assertThat(before).as(tool).isEqualTo(state.get().runOf(States.P2).orElseThrow().requestId());
            apply(new Intent.SqlCompleted(before, 1, -1L, false, 1, 1, 2));

            sink.clear();
            call("mine", "panel_bind_connection", "{\"panel\":\"two\",\"connection\":\"prod\"}");
            final String second = call("foreman", tool, args).text();
            assertThat(second).as(tool).contains("lastRun in ui_get_state, now id " + before + ':',
                    "the same id means it has not run, not yet or not at all");
            assertThat(request(second)).as("one id for each request").isNotEqualTo(request(first));
            state.set(reduced().state());
            assertThat(lastRun().path("id").asLong(-1)).as("not run").isEqualTo(before);
            assertThat(lastRun().path("request").asString("")).as("not run").isEqualTo(request(first));

            apply(new Intent.BindConnection(States.P2, "local"));
            sink.clear();
            final String third = call("foreman", tool, args).text();
            state.set(reduced().state());
            assertThat(lastRun().path("id").asLong(-1)).as("run").isGreaterThan(before);
            assertThat(lastRun().path("request").asString("")).as("run").isEqualTo(request(third));
            assertThat(lastRun().path("sql").asString("")).isEqualTo("SELECT 1");
        }
    }

    /// Another statement comes in before a refresh, which then runs nothing: the answer named that condition, and what
    /// `lastRun` shows then, a later id with another request, is not read as the refresh's run.
    @Test
    void theAnswerToARefreshHoldsWhenAnotherStatementComesInFirst() throws Exception {
        PanelRuns.ranInPanelTwo(state, "SELECT 1");
        call("mine", "panel_run", "{\"panel\":\"two\",\"text\":\"SELECT 2\"}");
        final String answer = call("foreman", "panel_refresh", "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}").text();

        assertThat(targets()).containsExactly("local: SELECT 2");
        state.set(reduced().state());
        assertThat(lastRun().path("sql").asString("")).isEqualTo("SELECT 2");
        assertThat(answer).contains("its last statement is not another one or still running",
                "if it is in neither, it has not run");
        assertThat(lastRun().path("request").asString("")).isNotEmpty().isNotEqualTo(request(answer));
        assertThat(lastRun().has("earlier")).as("no run of the refresh was replaced").isFalse();
        apply(new Intent.SqlCompleted(state.get().runOf(States.P2).orElseThrow().requestId(), 1, -1L, false, 1, 1, 2));
        sink.clear();
        assertThat(call("foreman", "panel_run", "{\"panel\":\"two\",\"text\":\"SELECT 1\"}").text())
                .as("a run does not depend on the last statement").doesNotContain("its last statement");
    }

    /// An agent's statement ends, a live plot repeats it, and later runs of others replace it: the agent still finds
    /// its request and how it ended, in `lastRun` during the live plot's refresh and among its `earlier` ones after.
    @Test
    void aRunReplacedByLaterOnesIsStillFoundByItsRequest() throws Exception {
        final String answer = call("foreman", "panel_run", "{\"panel\":\"two\",\"text\":\"SELECT 1\"}").text();
        assertThat(answer).contains("lastRun.earlier");
        state.set(reduced().state());
        state.updateAndGet(PanelRuns::ended);
        apply(new Intent.RefreshSql(States.P2, "SELECT 1"));
        assertThat(lastRun().path("request").asString("")).as("while a live plot repeats it")
                .isEqualTo(request(answer));

        // the refresh is cut short, which is not how the agent's own run ended
        apply(new Intent.RunText(States.P2, "SELECT 2", Target.SQL));
        state.updateAndGet(PanelRuns::ended);
        apply(new Intent.RunText(States.P2, "SELECT 3", Target.SQL));
        assertThat(lastRun().has("request")).as("the user's").isFalse();
        assertThat(lastRun().path("earlier").valueStream().toList()).singleElement().satisfies(e -> {
            assertThat(e.path("request").asString("")).isEqualTo(request(answer));
            assertThat(e.path("status").asString("")).isEqualTo("DONE");
        });
    }

    /// The user's statement replaces an agent's that still runs: the agent finds its request as cancelled.
    @Test
    void aRunReplacedWhileItRunsIsFoundAsCancelled() throws Exception {
        final String answer = call("foreman", "panel_run", "{\"panel\":\"two\",\"text\":\"SELECT 1\"}").text();
        state.set(reduced().state());
        apply(new Intent.RunText(States.P2, "SELECT 2", Target.SQL));
        assertThat(lastRun().path("earlier").valueStream().toList()).singleElement().satisfies(e -> {
            assertThat(e.path("request").asString("")).isEqualTo(request(answer));
            assertThat(e.path("status").asString("")).isEqualTo("CANCELLED");
        });
    }

    /// A panel keeps the last 16 requests whose runs were replaced: one more drops the oldest, which the answer names.
    @Test
    void theEarlierRequestsOfAPanelAreTheLastSixteen() throws Exception {
        final List<String> requests = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            sink.clear();
            final String answer = call("foreman", "panel_run", "{\"panel\":\"two\",\"text\":\"SELECT 1\"}").text();
            assertThat(answer).contains("unless 16 are listed");
            requests.add(request(answer));
            state.set(reduced().state());
            state.updateAndGet(PanelRuns::ended);
        }
        assertThat(lastRun().path("request").asString("")).isEqualTo(requests.getLast());
        assertThat(lastRun().path("earlier").valueStream().map(e -> e.path("request").asString("")).toList())
                .isEqualTo(requests.subList(1, 17));
    }

    /// The user's run of the same SQL comes in first and the agent's runs nothing: `lastRun` has a later id with the
    /// agent's SQL and no request, so it is not the agent's.
    @Test
    void theAnswerDoesNotClaimAnotherCallersRunOfTheSameSql() throws Exception {
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            final String answer = answerBehindTheUsersRun(tool, "SELECT 1", "SELECT 1");
            assertThat(answer).as(tool).contains("a later id is this statement's run only with its request there");
            assertThat(request(answer)).as(tool).isNotEmpty();
            assertThat(lastRun().has("request")).as("the user's run names no request").isFalse();
            assertThat(lastRun().has("from")).as("the user's run names no sender").isFalse();
        }
    }

    /// Two agents send the same text to one panel and only the first one's runs: `lastRun` carries the first one's
    /// request, so each tells whether the run is its own.
    @Test
    void twoAgentsWithTheSameTextTellWhoseRunItIs() throws Exception {
        final String args = "{\"panel\":\"two\",\"text\":\"SELECT 1\"}";
        final String first = call("mine", "panel_run", args).text();
        final String second = call("foreman", "panel_run", args).text();

        assertThat(targets()).as("the second does not replace the first").containsExactly("local: SELECT 1");
        state.set(reduced().state());
        assertThat(lastRun().path("request").asString("")).isEqualTo(request(first)).isNotEqualTo(request(second));
        assertThat(lastRun().path("from").asString("")).isEqualTo("mine");
        assertThat(state.get().notice().text()).startsWith("foreman: the SQL did not run: ");
    }

    /// The user's statement comes in first, shares its first 500 characters with the agent's, and the agent's runs
    /// nothing: `lastRun` shows the same text for both, and no request, so the agent does not take it for its own.
    @Test
    void statementsWithTheSameStartAreToldApartByTheirRequest() throws Exception {
        final String start = "SELECT '" + "x".repeat(600);
        final String answer = answerBehindTheUsersRun("panel_run", start + "a'", start + "b'");
        assertThat(request(answer)).isNotEmpty();
        assertThat(lastRun().has("request")).isFalse();
    }

    /// The notice that the SQL did not run is the one that stands: the caller's own notice comes before it.
    @Test
    void theNoticeThatTheSqlDidNotRunStands() throws Exception {
        PanelRuns.ranInPanelTwo(state, "SELECT 1");
        for (final String tool : List.of("panel_run", "panel_refresh")) {
            sink.clear();
            call("mine", "panel_bind_connection", "{\"panel\":\"two\",\"connection\":\"prod\"}");
            call("foreman", tool, tool.equals("panel_run")
                    ? "{\"panel\":\"two\",\"text\":\"SELECT 1\"}" : "{\"panel\":\"two\",\"sql\":\"SELECT 1\"}");
            assertThat(reduced().state().notice().text()).as(tool).startsWith("foreman: the SQL did not run: ");
        }
    }

    /// `panel_run` says that without a target the text decides, and `approval_answer` that the whole creation family of
    /// the asking session is refused.
    @Test
    void theDescriptionsSayHowATargetIsChosenAndWhoMayNotAnswerACard() {
        assertThat(Actions.byTool("panel_run").orElseThrow().args()).filteredOn(a -> a.name().equals("target"))
                .singleElement().satisfies(a -> assertThat(a.description()).contains("from the text")
                        .doesNotContain("binding"));
        assertThat(Actions.byTool("approval_answer").orElseThrow().description())
                .contains("creation family: itself, its creators and every session it or they made");
    }

    private static AppState initial() {
        final AppState s = States.twoPanels();
        final List<SessionState> sessions = new ArrayList<>(s.sessions());
        sessions.add(SessionState.closed(SessionSpec.fresh("foreman", "/tmp")));
        sessions.add(SessionState.closed(SessionSpec.fresh("mine", "/tmp").withCreatedBy("foreman")));
        sessions.add(SessionState.closed(SessionSpec.fresh("users", "/tmp")));
        return s.withSessions(sessions).withConnections(List.of(ConnectionState.closed(States.LOCAL),
                ConnectionState.closed(PROD)));
    }

    private static void awaitBound(final StateLoop loop, final String connection) {
        final long deadlineNanos = System.nanoTime() + WAIT.toNanos();
        while (!loop.state().panel(States.P2).orElseThrow().connection().equals(connection)) {
            if (System.nanoTime() - deadlineNanos > 0) {
                throw new IllegalStateException("panel not bound in time [connection=" + connection + "]");
            }
            LockSupport.parkNanos(1_000);
        }
    }

    /// The request id a tool's answer gives.
    private static String request(final String answer) {
        final Matcher m = REQUEST.matcher(answer);
        assertThat(m.find()).as(answer).isTrue();
        return m.group(1);
    }

    private void refused(final String tool, final String args, final String reason) throws Exception {
        sink.clear();
        final McpTools.Outcome out = call("foreman", tool, args);
        assertThat(out.error()).as(out.text()).isTrue();
        assertThat(out.text()).contains(reason);
        assertThat(sink.intents()).as("nothing sent, no card").isEmpty();
    }

    /// The answer to `sql` sent by an agent while the user's run of `users`, and a rebind after it, wait their turn:
    /// checks that only the user's ran and that `lastRun` then shows a later id with the text it shows for `sql`.
    private String answerBehindTheUsersRun(final String tool, final String sql, final String users) throws Exception {
        state.set(initial());
        apply(new Intent.RunText(States.P2, sql, Target.SQL));
        final long before = state.get().runOf(States.P2).orElseThrow().requestId();
        apply(new Intent.SqlCompleted(before, 1, -1L, false, 1, 1, 2));
        final String shown = lastRun().path("sql").asString("");
        sink.clear();
        sink.dispatch(new Intent.RunText(States.P2, users, Target.SQL));
        sink.dispatch(new Intent.BindConnection(States.P2, "prod"));

        final String answer = call("foreman", tool, Json.object().put("panel", "two")
                .put(tool.equals("panel_run") ? "text" : "sql", sql).toString()).text();

        assertThat(answer).startsWith("sent: ");
        assertThat(targets()).as("only the user's ran").containsExactly("local: " + users);
        state.set(reduced().state());
        assertThat(lastRun().path("id").asLong(-1)).isGreaterThan(before);
        assertThat(lastRun().path("sql").asString("")).isEqualTo(shown);
        return answer;
    }

    private void apply(final Intent i) {
        state.updateAndGet(s -> new Reducer(new FakeClock()).apply(s, i).state());
    }

    private Approval asked() {
        return sink.await(Intent.ApprovalRequested.class, WAIT).approval();
    }

    private McpTools.Outcome call(final String caller, final String tool, final String args) throws Exception {
        return tools.call(caller, tool, Json.readTree(args));
    }

    private CompletableFuture<McpTools.Outcome> async(final String tool, final String args) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return call("foreman", tool, args);
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /// The last run of panel two as `ui_get_state` tells it.
    private JsonNode lastRun() throws Exception {
        return Json.readTree(call("foreman", "ui_get_state", "{}").text()).path("panels").valueStream()
                .filter(p -> p.path("title").asString("").equals("two")).findFirst().orElseThrow().path("lastRun");
    }

    /// Each statement that reaches a database once every intent sent so far is reduced, with its connection.
    private List<String> targets() {
        return reduced().effects().stream().filter(Effect.ExecuteSql.class::isInstance)
                .map(Effect.ExecuteSql.class::cast).map(e -> e.spec().name() + ": " + e.sql()).toList();
    }

    /// The state and all the effects once every intent sent so far is reduced, in the order sent.
    private Transition reduced() {
        AppState s = state.get();
        final List<Effect> effects = new ArrayList<>();
        for (final Intent i : sink.intents()) {
            final Transition t = new Reducer(new FakeClock()).apply(s, i);
            s = t.state();
            effects.addAll(t.effects());
        }
        return new Transition(s, effects);
    }
}
